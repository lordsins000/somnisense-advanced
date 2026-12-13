"""C5-A audio inference resource safety, chunked resampling parity, and admission tests."""

from __future__ import annotations

import struct
import threading
import uuid
from pathlib import Path

import numpy as np
import pytest
from fastapi.testclient import TestClient

from somnisense_advanced.features.audio_causal import resample_audio_onto_reference_1hz_timeline
from somnisense_inference import inference_engine, quality_audit
from somnisense_inference.audio_safety import (
    acquire_audio_memory_budget,
    bounded_resample_audio_onto_reference_1hz_timeline,
)
from somnisense_inference.config import ServiceSettings
from somnisense_inference.main import create_app
from somnisense_inference.security import compute_file_sha256
from tests.test_api_and_quality_audit import _write_pcm16_wav, _write_spo2_csv
from tests.test_inference_and_stress_matrix import _make_runnable_client


def _make_sparse_csv(path: Path, last_t_s: int) -> str:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(f"t_rel_s,spo2_pct\n0.0,97.0\n{float(last_t_s)},96.5\n", encoding="utf-8")
    return compute_file_sha256(path)


def test_chunked_resampling_exact_bitwise_parity() -> None:
    """Chunked runtime affine resampling matches frozen audio_causal.py bit-for-bit."""
    rng = np.random.default_rng(77)
    pcm_full = rng.integers(-25000, 25000, size=25 * 4000, dtype=np.int16)
    pcm_short = pcm_full[: 12 * 4000]

    cases = [
        (pcm_full, 25, 1.0, 0.0, 7),
        (pcm_full, 25, 1.0007, 1.35, 7),
        (pcm_full, 25, 0.9993, -2.25, 8),
        (pcm_short, 25, 1.015, 3.1, 6),
    ]
    for pcm, n_target, slope, intercept_s, chunk_s in cases:
        ref_out, ref_valid = resample_audio_onto_reference_1hz_timeline(
            pcm,
            sample_rate_hz=4000,
            n_target_1hz=n_target,
            slope=slope,
            intercept_s=intercept_s,
        )
        chk_out, chk_valid = bounded_resample_audio_onto_reference_1hz_timeline(
            pcm,
            sample_rate_hz=4000,
            n_target_1hz=n_target,
            slope=slope,
            intercept_s=intercept_s,
            chunk_seconds=chunk_s,
        )
        assert chk_out.dtype == np.float32
        assert chk_valid.dtype == np.float32
        assert float(np.max(np.abs(ref_out - chk_out))) == 0.0
        assert np.array_equal(ref_valid, chk_valid)


def test_sparse_48h_spo2_with_short_audio_rejected_before_model_load_or_pcm_read(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Sparse 48h CSV + short 2s WAV fails with 413 AUDIO_WORKLOAD_EXCEEDS_BUDGET and 0 model loads."""
    client, tok, storage_root, bundle_sha, _ = _make_runnable_client(tmp_path)
    tone = (0.15 * np.sin(2.0 * np.pi * 200.0 * np.arange(2 * 4000) / 4000.0)).astype(np.float32)
    wav_sha = _write_pcm16_wav(storage_root / "s/short.wav", tone)
    csv_sha = _make_sparse_csv(storage_root / "s/sparse48h.csv", 172_799)

    model_loads = 0
    pcm_reads = 0

    def _forbid_bundle(*args, **kwargs):
        nonlocal model_loads
        model_loads += 1
        raise AssertionError("_BUNDLE_CACHE.get_or_load must not execute on rejected workloads.")

    def _forbid_pcm(*args, **kwargs):
        nonlocal pcm_reads
        pcm_reads += 1
        raise AssertionError("_stream_summary_and_4khz_mono must not execute on rejected workloads.")

    monkeypatch.setattr(inference_engine._BUNDLE_CACHE, "get_or_load", _forbid_bundle)
    monkeypatch.setattr(quality_audit, "_stream_summary_and_4khz_mono", _forbid_pcm)
    monkeypatch.setattr(inference_engine, "_stream_summary_and_4khz_mono", _forbid_pcm)

    r_qc = client.post(
        "/internal/v1/quality-audit",
        headers={"X-Internal-Service-Token": tok},
        json={
            "session_id": str(uuid.uuid4()),
            "audio_uri": "s/short.wav",
            "audio_expected_sha256": wav_sha,
            "spo2_uri": "s/sparse48h.csv",
            "spo2_expected_sha256": csv_sha,
            "sync_slope": 1.0005,
            "sync_intercept_s": 0.25,
        },
    )
    assert r_qc.status_code == 413
    assert r_qc.json()["error_code"] == "AUDIO_WORKLOAD_EXCEEDS_BUDGET"

    npz_uri = "s/should_not_exist.npz"
    r_inf = client.post(
        "/internal/v1/infer",
        headers={"X-Internal-Service-Token": tok},
        json={
            "run_id": str(uuid.uuid4()),
            "session_id": str(uuid.uuid4()),
            "patient_pseudonym": "ADV_SIM_9001",
            "cohort_origin": "SYNTHETIC_SIM",
            "assets": {
                "raw_audio_uri": "s/short.wav",
                "raw_audio_sha256": wav_sha,
                "spo2_uri": "s/sparse48h.csv",
                "spo2_sha256": csv_sha,
            },
            "sync_slope": 1.0005,
            "sync_intercept_s": 0.25,
            "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
            "bundle_sha256": bundle_sha,
            "output_npz_uri": npz_uri,
        },
    )
    assert r_inf.status_code == 413
    assert r_inf.json()["error_code"] == "AUDIO_WORKLOAD_EXCEEDS_BUDGET"
    assert model_loads == 0
    assert pcm_reads == 0
    assert not (storage_root / npz_uri).exists()


def test_non_identity_affine_sparse_and_disjoint_timelines_rejected(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Sparse >30min coverage (<5%) and disjoint affine overlaps fail 422 before model load."""
    client, tok, storage_root, bundle_sha, _ = _make_runnable_client(tmp_path)
    tone = (0.15 * np.sin(2.0 * np.pi * 200.0 * np.arange(20 * 4000) / 4000.0)).astype(np.float32)
    wav_sha = _write_pcm16_wav(storage_root / "s2/short20.wav", tone)
    csv_2h_sha = _make_sparse_csv(storage_root / "s2/sparse2h.csv", 7199)
    csv_20s_sha = _write_spo2_csv(storage_root / "s2/ok20s.csv", ["97.0"] * 20)

    monkeypatch.setattr(
        inference_engine._BUNDLE_CACHE,
        "get_or_load",
        lambda *a, **k: (_ for _ in ()).throw(AssertionError("unexpected bundle load")),
    )
    monkeypatch.setattr(
        quality_audit,
        "_stream_summary_and_4khz_mono",
        lambda *a, **k: (_ for _ in ()).throw(AssertionError("unexpected wav read")),
    )
    monkeypatch.setattr(
        inference_engine,
        "_stream_summary_and_4khz_mono",
        lambda *a, **k: (_ for _ in ()).throw(AssertionError("unexpected wav read")),
    )

    # 20s / 7200s = 0.0028 < 0.05 coverage threshold -> 422
    r_sparse = client.post(
        "/internal/v1/infer",
        headers={"X-Internal-Service-Token": tok},
        json={
            "run_id": str(uuid.uuid4()),
            "session_id": str(uuid.uuid4()),
            "patient_pseudonym": "ADV_SIM_9002",
            "cohort_origin": "SYNTHETIC_SIM",
            "assets": {
                "raw_audio_uri": "s2/short20.wav",
                "raw_audio_sha256": wav_sha,
                "spo2_uri": "s2/sparse2h.csv",
                "spo2_sha256": csv_2h_sha,
            },
            "sync_slope": 1.002,
            "sync_intercept_s": 0.5,
            "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
            "bundle_sha256": bundle_sha,
            "output_npz_uri": "s2/sparse_fail.npz",
        },
    )
    assert r_sparse.status_code == 422
    assert r_sparse.json()["error_code"] == "AUDIO_TIMELINE_SPARSE_OR_DISJOINT"

    # Disjoint affine offset beyond 20s timeline -> 422 on QC and infer
    r_disjoint = client.post(
        "/internal/v1/quality-audit",
        headers={"X-Internal-Service-Token": tok},
        json={
            "session_id": str(uuid.uuid4()),
            "audio_uri": "s2/short20.wav",
            "audio_expected_sha256": wav_sha,
            "spo2_uri": "s2/ok20s.csv",
            "spo2_expected_sha256": csv_20s_sha,
            "sync_slope": 1.0,
            "sync_intercept_s": 50.0,
        },
    )
    assert r_disjoint.status_code == 422
    assert r_disjoint.json()["error_code"] == "AUDIO_TIMELINE_SPARSE_OR_DISJOINT"


def test_configurable_sample_and_memory_budget_boundary_and_normal_affine(tmp_path: Path) -> None:
    """Exactly at configured limit passes with affine sync; 1s above limit rejects 413."""
    _, tok, storage_root, bundle_sha, _ = _make_runnable_client(tmp_path)
    bundles_root = tmp_path / "bundles"
    cfg = ServiceSettings(
        storage_root=storage_root,
        runtime_bundles_root=bundles_root,
        active_bundle_id="P6B_Hardened6B_DualPath_PlattCal_v1",
        internal_service_token=tok,
        allow_symlinks=False,
        max_processed_audio_samples=30 * 4000,
        max_audio_memory_budget_mb=6144,
    )
    client = TestClient(create_app(cfg))

    tone_30 = (0.15 * np.sin(2.0 * np.pi * 210.0 * np.arange(30 * 4000) / 4000.0)).astype(np.float32)
    tone_31 = (0.15 * np.sin(2.0 * np.pi * 210.0 * np.arange(31 * 4000) / 4000.0)).astype(np.float32)
    sha_w30 = _write_pcm16_wav(storage_root / "b/w30.wav", tone_30)
    sha_w31 = _write_pcm16_wav(storage_root / "b/w31.wav", tone_31)
    sha_c30 = _write_spo2_csv(storage_root / "b/c30.csv", ["97.5"] * 30)
    sha_c31 = _write_spo2_csv(storage_root / "b/c31.csv", ["97.5"] * 31)

    # Exactly 30s (120,000 samples == max_processed_audio_samples) with non-identity affine passes QC & infer
    r_qc_ok = client.post(
        "/internal/v1/quality-audit",
        headers={"X-Internal-Service-Token": tok},
        json={
            "session_id": str(uuid.uuid4()),
            "audio_uri": "b/w30.wav",
            "audio_expected_sha256": sha_w30,
            "spo2_uri": "b/c30.csv",
            "spo2_expected_sha256": sha_c30,
            "sync_slope": 1.0005,
            "sync_intercept_s": 0.1,
        },
    )
    assert r_qc_ok.status_code == 200
    assert r_qc_ok.json()["n_seconds_evaluated"] == 30

    r_inf_ok = client.post(
        "/internal/v1/infer",
        headers={"X-Internal-Service-Token": tok},
        json={
            "run_id": str(uuid.uuid4()),
            "session_id": str(uuid.uuid4()),
            "patient_pseudonym": "ADV_SIM_9003",
            "cohort_origin": "SYNTHETIC_SIM",
            "assets": {
                "raw_audio_uri": "b/w30.wav",
                "raw_audio_sha256": sha_w30,
                "spo2_uri": "b/c30.csv",
                "spo2_sha256": sha_c30,
            },
            "sync_slope": 1.0005,
            "sync_intercept_s": 0.1,
            "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
            "bundle_sha256": bundle_sha,
            "output_npz_uri": "b/ok30.npz",
        },
    )
    assert r_inf_ok.status_code == 200
    assert r_inf_ok.json()["n_seconds_total"] == 30

    # Just above limit (31s = 124,000 > 120,000) fails cleanly with 413
    r_qc_over = client.post(
        "/internal/v1/quality-audit",
        headers={"X-Internal-Service-Token": tok},
        json={
            "session_id": str(uuid.uuid4()),
            "audio_uri": "b/w31.wav",
            "audio_expected_sha256": sha_w31,
            "spo2_uri": "b/c31.csv",
            "spo2_expected_sha256": sha_c31,
        },
    )
    assert r_qc_over.status_code == 413
    assert r_qc_over.json()["error_code"] == "AUDIO_WORKLOAD_EXCEEDS_BUDGET"

    r_inf_over = client.post(
        "/internal/v1/infer",
        headers={"X-Internal-Service-Token": tok},
        json={
            "run_id": str(uuid.uuid4()),
            "session_id": str(uuid.uuid4()),
            "patient_pseudonym": "ADV_SIM_9004",
            "cohort_origin": "SYNTHETIC_SIM",
            "assets": {
                "raw_audio_uri": "b/w31.wav",
                "raw_audio_sha256": sha_w31,
                "spo2_uri": "b/c31.csv",
                "spo2_sha256": sha_c31,
            },
            "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
            "bundle_sha256": bundle_sha,
            "output_npz_uri": "b/over31.npz",
        },
    )
    assert r_inf_over.status_code == 413
    assert r_inf_over.json()["error_code"] == "AUDIO_WORKLOAD_EXCEEDS_BUDGET"

    # Tight memory budget (256 MB) rejects even 30s with high fixed overhead estimator before allocation
    tight_cfg = ServiceSettings(
        storage_root=storage_root,
        runtime_bundles_root=bundles_root,
        active_bundle_id="P6B_Hardened6B_DualPath_PlattCal_v1",
        internal_service_token=tok,
        allow_symlinks=False,
        max_processed_audio_samples=144_000_000,
        max_audio_memory_budget_mb=256,
    )
    tight_client = TestClient(create_app(tight_cfg))
    r_mem = tight_client.post(
        "/internal/v1/infer",
        headers={"X-Internal-Service-Token": tok},
        json={
            "run_id": str(uuid.uuid4()),
            "session_id": str(uuid.uuid4()),
            "patient_pseudonym": "ADV_SIM_9005",
            "cohort_origin": "SYNTHETIC_SIM",
            "assets": {
                "raw_audio_uri": "b/w30.wav",
                "raw_audio_sha256": sha_w30,
                "spo2_uri": "b/c30.csv",
                "spo2_sha256": sha_c30,
            },
            "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
            "bundle_sha256": bundle_sha,
            "output_npz_uri": "b/mem_over.npz",
        },
    )
    assert r_mem.status_code == 413
    assert r_mem.json()["error_code"] == "AUDIO_WORKLOAD_EXCEEDS_BUDGET"


def test_missing_audio_modality_48h_spo2_only_remains_supported(tmp_path: Path) -> None:
    """Missing audio modality is exempt from audio memory budget caps (SpO2-only 48h QC passes)."""
    client, tok, storage_root, _, _ = _make_runnable_client(tmp_path)
    csv_sha = _make_sparse_csv(storage_root / "m/spo2_only_48h.csv", 172_799)

    r_qc = client.post(
        "/internal/v1/quality-audit",
        headers={"X-Internal-Service-Token": tok},
        json={
            "session_id": str(uuid.uuid4()),
            "spo2_uri": "m/spo2_only_48h.csv",
            "spo2_expected_sha256": csv_sha,
        },
    )
    assert r_qc.status_code == 200
    body = r_qc.json()
    assert body["audio_present"] is False
    assert body["spo2_present"] is True
    assert body["n_seconds_evaluated"] == 172_800


def test_wav_header_64kib_and_data_before_fmt_parity(tmp_path: Path) -> None:
    """Verify Python 64 KiB header cap and data-before-fmt rejection match Java StreamValidator."""
    client, tok, storage_root, _, _ = _make_runnable_client(tmp_path)

    # 1. Valid WAV with JUNK metadata <= 1024 bytes before fmt + data -> accepted
    pcm = (0.1 * np.sin(2.0 * np.pi * 200.0 * np.arange(4000 * 5) / 4000.0)).astype(np.float32)
    pcm_bytes = (np.clip(np.round(pcm * 32768.0), -32768, 32767).astype("<i2")).tobytes()
    junk_ok = b"JUNK" + struct.pack("<I", 1024) + (b"\x00" * 1024)
    fmt = struct.pack("<4sIHHIIHH", b"fmt ", 16, 1, 1, 4000, 8000, 2, 16)
    data = struct.pack("<4sI", b"data", len(pcm_bytes)) + pcm_bytes
    body_ok = b"WAVE" + junk_ok + fmt + data
    wav_ok = storage_root / "p/junk_ok.wav"
    wav_ok.parent.mkdir(parents=True, exist_ok=True)
    wav_ok.write_bytes(b"RIFF" + struct.pack("<I", len(body_ok)) + body_ok)
    sha_ok = compute_file_sha256(wav_ok)
    assert client.post(
        "/internal/v1/quality-audit",
        headers={"X-Internal-Service-Token": tok},
        json={"session_id": str(uuid.uuid4()), "audio_uri": "p/junk_ok.wav", "audio_expected_sha256": sha_ok},
    ).status_code == 200

    # 2. Metadata > 64 KiB pushing fmt past 65,536-byte header window -> rejected (400 INVALID_WAV_FORMAT)
    junk_big = b"JUNK" + struct.pack("<I", 66_000) + (b"\x00" * 66_000)
    body_big = b"WAVE" + junk_big + fmt + data
    wav_big = storage_root / "p/junk_big.wav"
    wav_big.write_bytes(b"RIFF" + struct.pack("<I", len(body_big)) + body_big)
    sha_big = compute_file_sha256(wav_big)
    r_big = client.post(
        "/internal/v1/quality-audit",
        headers={"X-Internal-Service-Token": tok},
        json={"session_id": str(uuid.uuid4()), "audio_uri": "p/junk_big.wav", "audio_expected_sha256": sha_big},
    )
    assert r_big.status_code == 400 and r_big.json()["error_code"] == "INVALID_WAV_FORMAT"

    # 3. data chunk before fmt chunk -> rejected (400 INVALID_WAV_FORMAT)
    body_order = b"WAVE" + data + fmt
    wav_order = storage_root / "p/order_bad.wav"
    wav_order.write_bytes(b"RIFF" + struct.pack("<I", len(body_order)) + body_order)
    sha_order = compute_file_sha256(wav_order)
    r_order = client.post(
        "/internal/v1/quality-audit",
        headers={"X-Internal-Service-Token": tok},
        json={"session_id": str(uuid.uuid4()), "audio_uri": "p/order_bad.wav", "audio_expected_sha256": sha_order},
    )
    assert r_order.status_code == 400 and r_order.json()["error_code"] == "INVALID_WAV_FORMAT"


def test_process_wide_audio_concurrency_budget_lease_and_sync_bounds(tmp_path: Path) -> None:
    """Concurrent audio requests exceeding shared RAM budget fail 503 and schemas bound sync_slope."""
    _, tok, storage_root, _, _ = _make_runnable_client(tmp_path)
    bundles_root = tmp_path / "bundles"
    cfg = ServiceSettings(
        storage_root=storage_root,
        runtime_bundles_root=bundles_root,
        active_bundle_id="P6B_Hardened6B_DualPath_PlattCal_v1",
        internal_service_token=tok,
        allow_symlinks=False,
        max_processed_audio_samples=144_000_000,
        max_audio_memory_budget_mb=512,
    )
    client = TestClient(create_app(cfg))
    tone = (0.15 * np.sin(2.0 * np.pi * 210.0 * np.arange(10 * 4000) / 4000.0)).astype(np.float32)
    wav_sha = _write_pcm16_wav(storage_root / "c/ok10.wav", tone)

    # Active lease reserving 300 MB leaves insufficient room for another 260+ MB job inside 512 MB budget -> 503
    hold_entered = threading.Event()
    release_hold = threading.Event()

    def _holder():
        with acquire_audio_memory_budget(300 * 1024 * 1024, max_audio_memory_budget_mb=512):
            hold_entered.set()
            release_hold.wait(timeout=5.0)

    t = threading.Thread(target=_holder, daemon=True)
    t.start()
    assert hold_entered.wait(timeout=2.0)
    try:
        r_busy = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={"session_id": str(uuid.uuid4()), "audio_uri": "c/ok10.wav", "audio_expected_sha256": wav_sha},
        )
        assert r_busy.status_code == 503
        assert r_busy.json()["error_code"] == "AUDIO_CONCURRENCY_BUDGET_EXHAUSTED"
    finally:
        release_hold.set()
        t.join(timeout=2.0)

    # Once active lease releases, sequential request succeeds (200)
    r_ok = client.post(
        "/internal/v1/quality-audit",
        headers={"X-Internal-Service-Token": tok},
        json={"session_id": str(uuid.uuid4()), "audio_uri": "c/ok10.wav", "audio_expected_sha256": wav_sha},
    )
    assert r_ok.status_code == 200

    # Extreme sync_slope outside [0.1, 10.0] rejected at schema layer (422)
    r_bad_slope = client.post(
        "/internal/v1/quality-audit",
        headers={"X-Internal-Service-Token": tok},
        json={
            "session_id": str(uuid.uuid4()),
            "audio_uri": "c/ok10.wav",
            "audio_expected_sha256": wav_sha,
            "sync_slope": 1e-4,
        },
    )
    assert r_bad_slope.status_code == 422


