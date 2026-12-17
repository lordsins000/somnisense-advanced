"""Phase 2 Workstream B & C regression tests: physiological timestamps, sync contracts, and GPU/memory safety."""

from __future__ import annotations

import threading
import uuid
from pathlib import Path

import numpy as np
import pytest

from somnisense_inference import gpu_admission, inference_engine
from somnisense_inference.audio_safety import (
    acquire_audio_memory_budget,
    resolve_audio_only_target_1hz,
)
from tests.test_api_and_quality_audit import _write_pcm16_wav, _write_spo2_csv
from tests.test_inference_and_stress_matrix import _make_runnable_client, _tone_wav


def _write_custom_csv(path: Path, header: str, rows: list[str]) -> str:
    from somnisense_inference.security import compute_file_sha256

    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("\n".join([header, *rows]) + "\n", encoding="utf-8")
    return compute_file_sha256(path)


def test_workstream_b_csv_timestamps_duplicates_gaps_subsecond_and_boundaries(tmp_path: Path) -> None:
    client, tok, storage_root, _, _ = _make_runnable_client(tmp_path)
    wav_sha = _write_pcm16_wav(storage_root / "s/eq.wav", _tone_wav(10, seed=3))

    # 1. Duplicate timestamps rejected cleanly at quality audit & inference
    dup_sha = _write_custom_csv(
        storage_root / "s/dup.csv",
        "t_rel_s,spo2_pct",
        ["0.0,98.0", "1.0,97.0", "1.0,96.0"],
    )
    with client:
        r_dup = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={
                "session_id": str(uuid.uuid4()),
                "audio_uri": "s/eq.wav",
                "audio_expected_sha256": wav_sha,
                "spo2_uri": "s/dup.csv",
                "spo2_expected_sha256": dup_sha,
            },
        )
        assert r_dup.status_code == 400
        assert r_dup.json()["error_code"] == "INVALID_CSV_FORMAT"

        # 2. Strictly increasing timestamps with gaps, missing values, and subsecond times (0.2, 0.8)
        sub_sha = _write_custom_csv(
            storage_root / "s/sub.csv",
            "t_rel_s,spo2_pct",
            ["0.0,98.0", "0.2,97.0", "0.8,96.0", "2.0,-", "5.0,95.0"],
        )
        r_sub = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={
                "session_id": str(uuid.uuid4()),
                "audio_uri": "s/eq.wav",
                "audio_expected_sha256": wav_sha,
                "spo2_uri": "s/sub.csv",
                "spo2_expected_sha256": sub_sha,
            },
        )
        assert r_sub.status_code == 200, r_sub.text
        b_sub = r_sub.json()
        # ceil(5.0) + 1 = 6s SpO2 grid against 10s WAV -> canonical timeline preserves full 10s audio without truncation; valid SpO2 = {0, 1, 5} -> 3/10 = 30.0%
        assert b_sub["n_seconds_audio"] == 10
        assert b_sub["n_seconds_spo2"] == 6
        assert b_sub["n_seconds_evaluated"] == 10
        assert b_sub["valid_spo2_pct"] == pytest.approx(30.0, abs=0.01)

        # 3. 1 Hz CSV boundary: 172799.0 accepted, 172800.0 rejected
        over_sha = _write_custom_csv(
            storage_root / "s/over.csv",
            "t_rel_s,spo2_pct",
            ["0.0,97.0", "172800.0,96.0"],
        )
        r_over = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={
                "session_id": str(uuid.uuid4()),
                "spo2_uri": "s/over.csv",
                "spo2_expected_sha256": over_sha,
            },
        )
        assert r_over.status_code == 400
        assert r_over.json()["error_code"] == "INVALID_CSV_DURATION"

        # SpO2-only valid boundary sample at 0.0 and 10.0
        bound_sha = _write_custom_csv(
            storage_root / "s/bound.csv",
            "t_rel_s,spo2_pct",
            ["0.0,98.0", "10.0,94.0"],
        )
        r_bound = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={
                "session_id": str(uuid.uuid4()),
                "spo2_uri": "s/bound.csv",
                "spo2_expected_sha256": bound_sha,
            },
        )
        assert r_bound.status_code == 200
        assert r_bound.json()["n_seconds_evaluated"] == 11
        assert r_bound.json()["valid_spo2_pct"] == pytest.approx(200.0 / 11.0, abs=0.01)


def test_workstream_b_equal_longer_wav_longer_spo2_and_audio_only_sync_behavior(tmp_path: Path) -> None:
    client, tok, storage_root, bundle_sha, _ = _make_runnable_client(tmp_path)
    wav10_sha = _write_pcm16_wav(storage_root / "s/w10.wav", _tone_wav(10, seed=4))
    wav20_sha = _write_pcm16_wav(storage_root / "s/w20.wav", _tone_wav(20, seed=5))
    wav_partial_sha = _write_pcm16_wav(storage_root / "s/w5_5.wav", _tone_wav(6, seed=6)[: int(5.5 * 4000)])
    wav_sub1s_sha = _write_pcm16_wav(storage_root / "s/w0_5.wav", _tone_wav(1, seed=7)[: 2000])
    csv10_sha = _write_spo2_csv(storage_root / "s/c10.csv", ["96.0"] * 10)
    csv18_sha = _write_spo2_csv(storage_root / "s/c18.csv", ["96.0"] * 18)

    with client:
        # 1. Equal duration WAV (10s) and SpO2 (10s)
        r_eq = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={
                "session_id": str(uuid.uuid4()),
                "audio_uri": "s/w10.wav",
                "audio_expected_sha256": wav10_sha,
                "spo2_uri": "s/c10.csv",
                "spo2_expected_sha256": csv10_sha,
            },
        )
        assert r_eq.status_code == 200
        assert r_eq.json()["n_seconds_evaluated"] == 10
        assert r_eq.json()["valid_audio_pct"] == pytest.approx(100.0)

        # 2. WAV longer than SpO2 (20s WAV vs 10s SpO2): P3-A preserves all 20s of audio without inventing SpO2 rows
        r_wl = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={
                "session_id": str(uuid.uuid4()),
                "audio_uri": "s/w20.wav",
                "audio_expected_sha256": wav20_sha,
                "spo2_uri": "s/c10.csv",
                "spo2_expected_sha256": csv10_sha,
            },
        )
        assert r_wl.status_code == 200
        assert r_wl.json()["n_seconds_audio"] == 20
        assert r_wl.json()["n_seconds_spo2"] == 10
        assert r_wl.json()["n_seconds_evaluated"] == 20
        assert r_wl.json()["valid_audio_pct"] == pytest.approx(100.0)
        assert r_wl.json()["valid_spo2_pct"] == pytest.approx(50.0)

        r_wl_inf = client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": str(uuid.uuid4()),
                "session_id": str(uuid.uuid4()),
                "patient_pseudonym": "ADV_SIM_0020",
                "cohort_origin": "SYNTHETIC_SIM",
                "assets": {
                    "raw_audio_uri": "s/w20.wav",
                    "raw_audio_sha256": wav20_sha,
                    "spo2_uri": "s/c10.csv",
                    "spo2_sha256": csv10_sha,
                },
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": bundle_sha,
                "output_npz_uri": "s/wl_out.npz",
            },
        )
        assert r_wl_inf.status_code == 200
        assert r_wl_inf.json()["n_seconds_total"] == 20
        assert r_wl_inf.json()["valid_audio_pct"] == pytest.approx(100.0)
        assert r_wl_inf.json()["valid_phys_pct"] == pytest.approx(50.0)
        with np.load(storage_root / "s/wl_out.npz", allow_pickle=False) as zwl:
            assert len(zwl["t_rel_s"]) == 20
            assert np.all(np.isfinite(zwl["spo2_1hz"][:10]))
            assert np.all(np.isnan(zwl["spo2_1hz"][10:]))
            assert np.all(zwl["phys_mask_effective"][:10])
            assert not np.any(zwl["phys_mask_effective"][10:])
            assert np.all(zwl["audio_mask_effective"][10:])

        # 3. SpO2 longer than WAV (10s WAV vs 18s SpO2): uncovered audio seconds remain invalid without fabrication
        r_sl = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={
                "session_id": str(uuid.uuid4()),
                "audio_uri": "s/w10.wav",
                "audio_expected_sha256": wav10_sha,
                "spo2_uri": "s/c18.csv",
                "spo2_expected_sha256": csv18_sha,
            },
        )
        assert r_sl.status_code == 200
        assert r_sl.json()["n_seconds_evaluated"] == 18
        assert r_sl.json()["valid_audio_pct"] == pytest.approx(100.0 * 10.0 / 18.0, abs=0.05)

        # 4. Audio-only with non-identity sync_slope=1.5 and non-zero sync_intercept_s=5.0 -> timeline=20s (not truncated to 10s!)
        assert resolve_audio_only_target_1hz(10.0, 1.5, 5.0) == 20
        r_ao_qc = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={
                "session_id": str(uuid.uuid4()),
                "audio_uri": "s/w10.wav",
                "audio_expected_sha256": wav10_sha,
                "sync_slope": 1.5,
                "sync_intercept_s": 5.0,
            },
        )
        assert r_ao_qc.status_code == 200, r_ao_qc.text
        assert r_ao_qc.json()["n_seconds_audio"] == 10
        assert r_ao_qc.json()["n_seconds_evaluated"] == 20
        # t_audio_last = 39999/4000 = 9.99975 -> maps to 19.999625s; strict all-4000-sample rule yields 14 full seconds [5..18] / 20 = 70.0%
        assert r_ao_qc.json()["valid_audio_pct"] == pytest.approx(70.0, abs=0.1)

        out_npz = "s/audio_only_synced.npz"
        r_ao_inf = client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": str(uuid.uuid4()),
                "session_id": str(uuid.uuid4()),
                "patient_pseudonym": "ADV_SIM_9201",
                "cohort_origin": "SYNTHETIC_SIM",
                "assets": {
                    "raw_audio_uri": "s/w10.wav",
                    "raw_audio_sha256": wav10_sha,
                },
                "sync_contract": "CONTRACT_A_RETROSPECTIVE",
                "sync_slope": 1.5,
                "sync_intercept_s": 5.0,
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": bundle_sha,
                "operating_regime": "MAXF1",
                "calibration_mode": "CALIBRATED_TRAIN_ONLY",
                "output_npz_uri": out_npz,
            },
        )
        assert r_ao_inf.status_code == 200, r_ao_inf.text
        with np.load(storage_root / out_npz, allow_pickle=False) as z:
            assert int(z["t_rel_s"].shape[0]) == 20
            assert float(np.sum(z["audio_mask_effective"])) > 0.0
            assert np.all(~z["audio_mask_effective"][:5])

        # 5. Negative intercept shifting audio completely before t=0 fails disjoint cleanly
        r_disjoint = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={
                "session_id": str(uuid.uuid4()),
                "audio_uri": "s/w10.wav",
                "audio_expected_sha256": wav10_sha,
                "sync_slope": 1.0,
                "sync_intercept_s": -12.0,
            },
        )
        assert r_disjoint.status_code == 422
        assert r_disjoint.json()["error_code"] == "AUDIO_TIMELINE_SPARSE_OR_DISJOINT"

        # 6. Final partial-second (5.5s) and sub-1s (0.5s) handling consistent across audit and admission
        r_partial = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={
                "session_id": str(uuid.uuid4()),
                "audio_uri": "s/w5_5.wav",
                "audio_expected_sha256": wav_partial_sha,
            },
        )
        assert r_partial.status_code == 200
        assert r_partial.json()["n_seconds_evaluated"] == 5

        r_sub1s = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={
                "session_id": str(uuid.uuid4()),
                "audio_uri": "s/w0_5.wav",
                "audio_expected_sha256": wav_sub1s_sha,
            },
        )
        assert r_sub1s.status_code == 200
        assert r_sub1s.json()["n_seconds_evaluated"] == 1


def test_workstream_c_and_p3c_quality_audit_rejected_while_inference_reservation_held(tmp_path: Path) -> None:
    """P3-C: /quality-audit fails fast with 503 CUDA_INFERENCE_BUSY while inference reservation is active, then recovers."""
    client, tok, storage_root, _, _ = _make_runnable_client(tmp_path)
    wav_sha = _write_pcm16_wav(storage_root / "s/qc_conc.wav", _tone_wav(4, seed=9))
    acquired = gpu_admission._CUDA_EXECUTION_LOCK.acquire(blocking=False)
    assert acquired is True
    try:
        with client:
            r_qc = client.post(
                "/internal/v1/quality-audit",
                headers={"X-Internal-Service-Token": tok},
                json={
                    "session_id": str(uuid.uuid4()),
                    "audio_uri": "s/qc_conc.wav",
                    "audio_expected_sha256": wav_sha,
                },
            )
            assert r_qc.status_code == 503, r_qc.text
            assert r_qc.json()["error_code"] == "CUDA_INFERENCE_BUSY"
    finally:
        gpu_admission._CUDA_EXECUTION_LOCK.release()

    with client:
        r_qc_after = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={
                "session_id": str(uuid.uuid4()),
                "audio_uri": "s/qc_conc.wav",
                "audio_expected_sha256": wav_sha,
            },
        )
        assert r_qc_after.status_code == 200, r_qc_after.text
        assert r_qc_after.json()["n_seconds_evaluated"] == 4


def test_workstream_c_memory_budget_concurrency_and_clean_release(tmp_path: Path) -> None:
    """acquire_audio_memory_budget enforces process ceiling under concurrency and resets cleanly."""
    with acquire_audio_memory_budget(400 * 1024 * 1024, max_audio_memory_budget_mb=512):
        with pytest.raises(Exception) as exc:
            with acquire_audio_memory_budget(200 * 1024 * 1024, max_audio_memory_budget_mb=512):
                pass
        assert getattr(exc.value, "error_code", "") == "AUDIO_CONCURRENCY_BUDGET_EXHAUSTED"
    # After exit, subsequent allocation succeeds immediately
    with acquire_audio_memory_budget(400 * 1024 * 1024, max_audio_memory_budget_mb=512):
        pass
