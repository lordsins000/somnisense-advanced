"""FastAPI contract, Phase 6B quality parity, causality, and deferral tests (M1-B1)."""

from __future__ import annotations

import json
import logging
import struct
import uuid
from pathlib import Path

import numpy as np
from fastapi.testclient import TestClient

from somnisense_advanced.features.audio_causal import CausalAudioConfig
from somnisense_advanced.features.audio_quality_phase6b import (
    PHASE6B_QC_TEMPORAL_SUPPORT_S,
    evaluate_audio_quality_rule_mask,
    extract_causal_audio_quality_6b,
)
from somnisense_inference.config import ServiceSettings
from somnisense_inference.main import create_app
from somnisense_inference.security import compute_file_sha256
from tests.test_security_and_bundle import _create_synthetic_bundle


def _write_pcm16_wav(path: Path, samples_f32: np.ndarray, *, sr_hz: int = 4000, channels: int = 1) -> str:
    path.parent.mkdir(parents=True, exist_ok=True)
    pcm = np.clip(np.round(samples_f32 * 32768.0), -32768, 32767).astype("<i2")
    if channels == 2:
        pcm = np.column_stack([pcm, pcm]).astype("<i2")
    raw = pcm.tobytes()
    block_align = channels * 2
    byte_rate = sr_hz * block_align
    hdr = struct.pack(
        "<4sI4s4sIHHIIHH4sI",
        b"RIFF",
        36 + len(raw),
        b"WAVE",
        b"fmt ",
        16,
        1,
        channels,
        sr_hz,
        byte_rate,
        block_align,
        16,
        b"data",
        len(raw),
    )
    path.write_bytes(hdr + raw)
    return compute_file_sha256(path)


def _write_spo2_csv(path: Path, values: list[str]) -> str:
    path.parent.mkdir(parents=True, exist_ok=True)
    lines = ["t_rel_s,spo2_pct"]
    for idx, tok in enumerate(values):
        lines.append(f"{idx},{tok}")
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return compute_file_sha256(path)


def _make_client(tmp_path: Path, *, bundle_id: str = "TestBundle_v1") -> tuple[TestClient, str]:
    storage_root = tmp_path / "storage"
    storage_root.mkdir(parents=True, exist_ok=True)
    bundles_root = tmp_path / "bundles"
    _create_synthetic_bundle(bundles_root, "TestBundle_v1")
    token = "test-internal-service-token-123456"
    settings = ServiceSettings(
        storage_root=storage_root,
        runtime_bundles_root=bundles_root,
        active_bundle_id=bundle_id,
        internal_service_token=token,
    )
    app = create_app(settings_override=settings)
    return TestClient(app), token


def test_health_requires_token_and_verifies_bundle(tmp_path: Path) -> None:
    client, tok = _make_client(tmp_path)
    with client:
        assert client.get("/internal/v1/health").status_code == 401
        assert client.get("/internal/v1/health", headers={"X-Internal-Service-Token": "wrong"}).status_code == 401

        valid_request_id = "123e4567-e89b-12d3-a456-426614174000"
        res = client.get("/internal/v1/health", headers={"X-Internal-Service-Token": tok, "X-Request-ID": valid_request_id})
        assert res.status_code == 200
        assert res.headers["X-Request-ID"] == valid_request_id
        body = res.json()
        assert body["status"] == "UP"
        assert body["allow_pickle"] is False
        assert body["inference_enabled"] is False
        assert body["runtime_bundle"]["manifest_verified"] is True
        assert body["runtime_bundle"]["active_for_research"] is False

    # Missing bundle OR corrupt manifest schema degrades cleanly to 200 DEGRADED (never 500)
    client_deg, tok2 = _make_client(tmp_path, bundle_id="NonExistentBundle")
    with client_deg:
        res2 = client_deg.get("/internal/v1/health", headers={"X-Internal-Service-Token": tok2})
        assert res2.status_code == 200
        assert res2.json()["status"] == "DEGRADED"
        assert res2.json()["runtime_bundle"]["manifest_verified"] is False
        assert client_deg.get("/internal/v1/liveness", headers={"X-Internal-Service-Token": tok2}).status_code == 200
        not_ready = client_deg.get("/internal/v1/readiness", headers={"X-Internal-Service-Token": tok2})
        assert not_ready.status_code == 503
        assert not_ready.json() == {"status": "DOWN"}

    # Oversized/unsafe X-Request-ID is sanitized instead of reflected blindly
    with client:
        r_san = client.get(
            "/internal/v1/health",
            headers={"X-Internal-Service-Token": tok, "X-Request-ID": "bad\nheader value!!"},
        )
        assert r_san.status_code == 200
        assert len(r_san.headers["X-Request-ID"]) == 36


def test_request_id_normalization_and_telemetry_allowlist(tmp_path: Path, caplog) -> None:
    from somnisense_inference.main import _log_event

    client, tok = _make_client(tmp_path)
    with caplog.at_level(logging.INFO, logger="somnisense_inference"):
        with client:
            for supplied in (None, "bad id", "req-123", "x" * 65):
                headers = {"X-Internal-Service-Token": tok}
                if supplied is not None:
                    headers["X-Request-ID"] = supplied
                response = client.get("/internal/v1/health", headers=headers)
                assert response.status_code == 200
                assert len(response.headers["X-Request-ID"]) == 36
            _log_event("123e4567-e89b-12d3-a456-426614174000", "infer_complete", run_id="RUN_SENTINEL", patient="PATIENT_SENTINEL",
                       token="TOKEN_SENTINEL", body="RAW_SIGNAL_SENTINEL", path="C:/PRIVATE")
    rendered = "\n".join(record.getMessage() for record in caplog.records)
    for sentinel in ("RUN_SENTINEL", "PATIENT_SENTINEL", "TOKEN_SENTINEL", "RAW_SIGNAL_SENTINEL", "C:/PRIVATE"):
        assert sentinel not in rendered
    record = json.loads(next(line for line in rendered.splitlines() if '"correlation_id":"123e4567-e89b-12d3-a456-426614174000"' in line))
    assert set(record) == {"service", "event", "correlation_id", "outcome", "error_code", "error_type", "duration_ms"}


def test_health_bundle_hash_is_cached_and_metrics_are_bounded(tmp_path: Path, monkeypatch) -> None:
    import somnisense_inference.main as inference_main

    client, token = _make_client(tmp_path)
    original = inference_main.verify_runtime_bundle
    calls = 0

    def counted_verify(*args, **kwargs):
        nonlocal calls
        calls += 1
        return original(*args, **kwargs)

    monkeypatch.setattr(inference_main, "verify_runtime_bundle", counted_verify)
    with client:
        for _ in range(4):
            response = client.get("/internal/v1/health", headers={"X-Internal-Service-Token": token})
            assert response.status_code == 200
        assert calls == 1
        assert client.get("/internal/v1/metrics").status_code == 401
        metrics = client.get("/internal/v1/metrics", headers={"X-Internal-Service-Token": token})
        assert metrics.status_code == 200
        body = metrics.json()
        assert body["gpu_execution"] == {"active": 0, "max_concurrency": 1}
        assert all(item["operation"] in {"health", "cuda_status", "liveness", "readiness", "quality_audit", "infer", "timeline_slice", "metrics", "other"}
                   for item in body["requests"])
        assert not any(any(key in item for key in ("tenant", "session", "run", "patient", "request_id", "playback_id"))
                       for item in body["requests"])


def test_quality_audit_exact_phase6b_parity_and_degradation_sensitivity(tmp_path: Path) -> None:
    client, tok = _make_client(tmp_path)
    storage_root = tmp_path / "storage"
    rng = np.random.default_rng(101)
    sr = 4000
    n_sec = 75
    t = np.arange(n_sec * sr, dtype=np.float64) / sr
    # Low-amplitude tonal breathing-like waveform
    clean = (0.04 * np.sin(2.0 * np.pi * 160.0 * t) + rng.normal(0.0, 0.002, size=t.size)).astype(np.float32)
    clean_sha = _write_pcm16_wav(storage_root / "sessions/s1/clean.wav", clean, sr_hz=sr)
    spo2_vals = ["97.0"] * 70 + ["NaN"] * 5
    spo2_sha = _write_spo2_csv(storage_root / "sessions/s1/spo2.csv", spo2_vals)

    # White noise waveform triggers R6 spectral flatness (>= 0.45) cleanly while R0 allows it
    noise = rng.normal(0.0, 0.05, size=n_sec * sr).astype(np.float32)
    noise_sha = _write_pcm16_wav(storage_root / "sessions/s1/noise.wav", noise, sr_hz=sr)

    with client:
        sid = str(uuid.uuid4())
        r_clean = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={
                "session_id": sid,
                "audio_uri": "sessions/s1/clean.wav",
                "audio_expected_sha256": clean_sha,
                "spo2_uri": "sessions/s1/spo2.csv",
                "spo2_expected_sha256": spo2_sha,
                "qc_rule_profile": "R6_Composite_Hardened6B",
            },
        )
        assert r_clean.status_code == 200
        b_clean = r_clean.json()
        assert b_clean["n_seconds_evaluated"] == 75
        assert b_clean["valid_audio_pct"] == 100.0
        assert abs(b_clean["valid_spo2_pct"] - (70.0 / 75.0) * 100.0) < 0.01
        assert len(b_clean["feature_quantiles"]) == len(PHASE6B_QC_TEMPORAL_SUPPORT_S)

        # Direct research-code parity check (0 tolerance drift)
        pcm_int = np.clip(np.round(clean * 32768.0), -32768, 32767).astype(np.int16)
        q_direct = extract_causal_audio_quality_6b(pcm_int.astype(np.float32) / 32768.0, cfg=CausalAudioConfig())
        r_direct = evaluate_audio_quality_rule_mask(
            q_direct.features_1hz,
            q_direct.feature_names,
            clip_rail_30s_max=0.01,
            clip_near85_30s_max=0.005,
            clip_half50_30s_max=0.05,
            spec_flatness_30s_max=0.45,
            min_support_60s=0.70,
        )
        assert abs(b_clean["effective_audio_pct"] - 100.0 * float(np.mean(r_direct))) < 1e-3
        assert abs(
            b_clean["feature_quantiles"]["qc6b_spec_flatness_30s"]["p50"]
            - float(np.median(q_direct.features_1hz[:, list(q_direct.feature_names).index("qc6b_spec_flatness_30s")]))
        ) < 1e-5

        # White-noise audio: masked 100% under R6, unmasked under R0
        r_noise_r6 = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={
                "session_id": sid,
                "audio_uri": "sessions/s1/noise.wav",
                "audio_expected_sha256": noise_sha,
                "qc_rule_profile": "R6_Composite_Hardened6B",
            },
        )
        assert r_noise_r6.status_code == 200
        assert r_noise_r6.json()["rule_masked_pct"] == 100.0
        assert r_noise_r6.json()["effective_audio_pct"] == 0.0

        r_noise_r0 = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={
                "session_id": sid,
                "audio_uri": "sessions/s1/noise.wav",
                "qc_rule_profile": "R0_Phase6A_Rail01",
            },
        )
        assert r_noise_r0.status_code == 200
        assert r_noise_r0.json()["rule_masked_pct"] == 0.0


def test_quality_audit_rejects_tamper_traversal_bad_streams_and_all_nan_spo2_succeeds(tmp_path: Path) -> None:
    client, tok = _make_client(tmp_path)
    storage_root = tmp_path / "storage"
    rng = np.random.default_rng(7)
    sig_16k = (0.03 * rng.normal(size=10 * 16000)).astype(np.float32)
    _write_pcm16_wav(storage_root / "sessions/s2/stereo16k.wav", sig_16k, sr_hz=16000, channels=2)
    _write_spo2_csv(storage_root / "sessions/s2/all_nan.csv", ["NaN"] * 10)
    (storage_root / "sessions/s2/bad.wav").write_bytes(b"NOT_A_WAV")

    with client:
        sid = str(uuid.uuid4())
        # Non-4kHz stereo WAV resamples causally to 4000 Hz, and 100% NaN SpO2 still succeeds cleanly
        r_ok = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={
                "session_id": sid,
                "audio_uri": "sessions/s2/stereo16k.wav",
                "spo2_uri": "sessions/s2/all_nan.csv",
            },
        )
        assert r_ok.status_code == 200
        assert r_ok.json()["sample_rate_hz_input"] == 16000
        assert r_ok.json()["sample_rate_hz_canonical"] == 4000
        assert r_ok.json()["valid_spo2_pct"] == 0.0

        # Expected SHA-256 mismatch rejected fail-closed
        r_bad_sha = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={
                "session_id": sid,
                "audio_uri": "sessions/s2/stereo16k.wav",
                "audio_expected_sha256": "0" * 64,
            },
        )
        assert r_bad_sha.status_code == 500
        assert r_bad_sha.json()["error_code"] == "ARTIFACT_CHECKSUM_MISMATCH"

        # Path traversal & malformed WAV rejected 400
        r_trav = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={"session_id": sid, "audio_uri": "../escape.wav"},
        )
        assert r_trav.status_code == 400

        r_badwav = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={"session_id": sid, "audio_uri": "sessions/s2/bad.wav"},
        )
        assert r_badwav.status_code == 400
        assert r_badwav.json()["error_code"] == "INVALID_WAV_FORMAT"

        # /internal/v1/infer validates contract cleanly (rejects NaN sync_slope -> 422) and refuses unpromoted bundle (501)
        r_nan_infer = client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            content=json.dumps(
                {
                    "run_id": str(uuid.uuid4()),
                    "session_id": sid,
                    "patient_pseudonym": "ADV_SIM_0001",
                    "cohort_origin": "SYNTHETIC_SIM",
                    "assets": {"raw_audio_uri": "sessions/s2/stereo16k.wav", "raw_audio_sha256": "0" * 64},
                    "sync_slope": float("nan"),
                    "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                    "bundle_sha256": "a" * 64,
                    "output_npz_uri": "sessions/s2/run_out.npz",
                }
            ),
        )
        assert r_nan_infer.status_code == 422

        r_infer = client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": str(uuid.uuid4()),
                "session_id": sid,
                "patient_pseudonym": "ADV_SIM_0001",
                "cohort_origin": "SYNTHETIC_SIM",
                "assets": {"raw_audio_uri": "sessions/s2/stereo16k.wav", "raw_audio_sha256": "0" * 64},
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": "a" * 64,
                "output_npz_uri": "sessions/s2/run_out.npz",
            },
        )
        assert r_infer.status_code == 501
        assert r_infer.json()["error_code"] == "RUNTIME_BUNDLE_INACTIVE"


def test_quality_audit_strict_causality_wav_edge_cases_and_csv_errors(tmp_path: Path) -> None:
    client, tok = _make_client(tmp_path)
    storage_root = tmp_path / "storage"
    rng = np.random.default_rng(42)

    # 1. WAV (>= 44 bytes) with fmt + JUNK chunk and NO data chunk -> must fail 400 INVALID_WAV_FORMAT (never decode header!)
    fmt_and_junk = struct.pack("<4sI4s4sIHHIIHH4sI", b"RIFF", 60, b"WAVE", b"fmt ", 16, 1, 1, 4000, 8000, 2, 16, b"JUNK", 24) + (b"\x00" * 24)
    (storage_root / "sessions/s3").mkdir(parents=True, exist_ok=True)
    (storage_root / "sessions/s3/no_data.wav").write_bytes(fmt_and_junk)

    # 2. Asymmetric stereo WAV (left channel silent zero, right channel tonal 160 Hz) -> downmix matches single-pass stats
    n_s = 10 * 4000
    right = (0.10 * np.sin(2.0 * np.pi * 160.0 * np.arange(n_s) / 4000.0)).astype(np.float32)
    stereo_asym = np.column_stack([np.zeros(n_s, dtype="<i2"), np.clip(np.round(right * 32768.0), -32768, 32767).astype("<i2")])
    raw_asym = stereo_asym.tobytes()
    hdr_asym = struct.pack("<4sI4s4sIHHIIHH4sI", b"RIFF", 36 + len(raw_asym), b"WAVE", b"fmt ", 16, 1, 2, 4000, 16000, 4, 16, b"data", len(raw_asym))
    (storage_root / "sessions/s3/asym_stereo.wav").write_bytes(hdr_asym + raw_asym)

    # 3. Non-integer 44100 Hz WAV + causal tail mutation invariance + R7 profile + SpO2-only + CSV edge cases
    sr44 = 44100
    pre_44 = (0.04 * np.sin(2.0 * np.pi * 150.0 * np.arange(35 * sr44) / sr44)).astype(np.float32)
    _write_pcm16_wav(storage_root / "sessions/s3/prefix44k.wav", pre_44, sr_hz=sr44)
    tail_44 = np.concatenate([pre_44, np.ones(10 * sr44, dtype=np.float32)])
    _write_pcm16_wav(storage_root / "sessions/s3/corrupt_tail44k.wav", tail_44, sr_hz=sr44)

    dup_csv = storage_root / "sessions/s3/dup.csv"
    dup_csv.write_text("t_rel_s,spo2\n0,96\n0,95\n", encoding="utf-8")
    nul_csv = storage_root / "sessions/s3/nul.csv"
    nul_csv.write_bytes(b"t_rel_s,spo2\n0,96\x00\n")
    ok_csv = storage_root / "sessions/s3/ok.csv"
    _write_spo2_csv(ok_csv, ["97.0", "na", "null", "none", "95.0"])

    with client:
        sid = str(uuid.uuid4())
        r_nodata = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={"session_id": sid, "audio_uri": "sessions/s3/no_data.wav"},
        )
        assert r_nodata.status_code == 400
        assert r_nodata.json()["error_code"] == "INVALID_WAV_FORMAT"

        r_asym = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={"session_id": sid, "audio_uri": "sessions/s3/asym_stereo.wav"},
        )
        assert r_asym.status_code == 200
        assert r_asym.json()["silence_pct"] == 0.0  # Left was silent, but mono mix (L+R)/2 has active 160 Hz tone

        # Non-integer 44100 Hz causal resampling + R7 profile
        r_44_r7 = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={
                "session_id": sid,
                "audio_uri": "sessions/s3/prefix44k.wav",
                "sync_slope": 1.0,
                "sync_intercept_s": 2.0,
                "qc_rule_profile": "R7_Composite_Plus_FloorJump120s",
            },
        )
        assert r_44_r7.status_code == 200
        assert r_44_r7.json()["sample_rate_hz_input"] == 44100
        # Phase 2 Workstream B: audio-only timeline applies sync_intercept_s=2.0 -> 37s total without truncating [35, 37)
        assert r_44_r7.json()["n_seconds_evaluated"] == 37
        assert r_44_r7.json()["valid_audio_pct"] == round(35.0 / 37.0 * 100.0, 4)

        # Direct causal invariance on 44.1 kHz via quality_audit._stream_summary_and_4khz_mono (no future sample leak)
        from somnisense_inference.quality_audit import _read_and_validate_wav_header, _stream_summary_and_4khz_mono

        h_a = _read_and_validate_wav_header(storage_root / "sessions/s3/prefix44k.wav", "p", 10_000_000)
        h_b = _read_and_validate_wav_header(storage_root / "sessions/s3/corrupt_tail44k.wav", "c", 20_000_000)
        _, p4k_a = _stream_summary_and_4khz_mono(storage_root / "sessions/s3/prefix44k.wav", h_a)
        _, p4k_b = _stream_summary_and_4khz_mono(storage_root / "sessions/s3/corrupt_tail44k.wav", h_b)
        assert np.array_equal(p4k_a, p4k_b[: p4k_a.size])

        # SpO2-only mode + null/na/none missing tokens
        r_spo2_only = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={"session_id": sid, "spo2_uri": "sessions/s3/ok.csv"},
        )
        assert r_spo2_only.status_code == 200
        assert r_spo2_only.json()["audio_present"] is False
        assert r_spo2_only.json()["valid_spo2_pct"] == 40.0

        # Duplicate timestamps & NUL csv.Error return 400 INVALID_CSV_FORMAT
        assert (
            client.post(
                "/internal/v1/quality-audit",
                headers={"X-Internal-Service-Token": tok},
                json={"session_id": sid, "spo2_uri": "sessions/s3/dup.csv"},
            ).status_code
            == 400
        )
        assert (
            client.post(
                "/internal/v1/quality-audit",
                headers={"X-Internal-Service-Token": tok},
                json={"session_id": sid, "spo2_uri": "sessions/s3/nul.csv"},
            ).status_code
            == 400
        )

