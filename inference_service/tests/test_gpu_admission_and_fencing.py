"""M5 Stage 3C tests for process-wide CUDA mutex, admission control, and GPU fencing headers."""

from __future__ import annotations

import threading
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import numpy as np
import pytest
from fastapi.testclient import TestClient

from somnisense_inference.config import ServiceSettings
from somnisense_inference.gpu_admission import acquire_cuda_execution_slot, parse_gpu_lease_headers
from somnisense_inference.main import create_app
from somnisense_inference.security import InternalSecurityError
from tests.test_api_and_quality_audit import _write_pcm16_wav, _write_spo2_csv
from tests.test_inference_and_stress_matrix import _create_runnable_bundle

_TOKEN = "stage3c-internal-test-token-0123456789"


def _make_infer_payload(storage_root: Path, bundle_sha: str, session_id: uuid.UUID, run_id: uuid.UUID) -> dict:
    sdir = storage_root / f"sessions/{session_id}/streams"
    wav = sdir / "audio.wav"
    csv = sdir / "spo2.csv"
    rng = np.random.default_rng(11)
    wav_sha = _write_pcm16_wav(wav, (0.04 * rng.standard_normal(4000 * 30)).astype(np.float32), sr_hz=4000)
    csv_sha = _write_spo2_csv(csv, ["96.0"] * 30)
    return {
        "run_id": str(run_id),
        "session_id": str(session_id),
        "patient_pseudonym": "ADV_3C_0001",
        "cohort_origin": "SCIENCEDB_19070",
        "assets": {
            "raw_audio_uri": f"sessions/{session_id}/streams/audio.wav",
            "raw_audio_sha256": wav_sha,
            "spo2_uri": f"sessions/{session_id}/streams/spo2.csv",
            "spo2_sha256": csv_sha,
        },
        "sync_contract": "CONTRACT_A_RETROSPECTIVE",
        "sync_slope": 1.0,
        "sync_intercept_s": 0.0,
        "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
        "bundle_sha256": bundle_sha,
        "qc_rule_profile": "R6_Composite_Hardened6B",
        "apply_quality_safety_rules": True,
        "operating_regime": "MAXF1",
        "calibration_mode": "CALIBRATED_TRAIN_ONLY",
        "output_npz_uri": f"sessions/{session_id}/runs/{run_id}.npz",
    }


def test_parse_gpu_lease_headers_enforces_paired_uuid_and_positive_generation() -> None:
    assert parse_gpu_lease_headers(None, None) == (None, None)
    assert parse_gpu_lease_headers("   ", "") == (None, None)

    tok = str(uuid.uuid4())
    assert parse_gpu_lease_headers(tok, "3") == (tok, 3)

    with pytest.raises(InternalSecurityError) as exc_missing:
        parse_gpu_lease_headers(tok, None)
    assert exc_missing.value.status_code == 400
    assert exc_missing.value.error_code == "INVALID_GPU_LEASE_HEADER"

    with pytest.raises(InternalSecurityError) as exc_bad_uuid:
        parse_gpu_lease_headers("not-a-uuid", "1")
    assert exc_bad_uuid.value.status_code == 400

    with pytest.raises(InternalSecurityError) as exc_bad_gen:
        parse_gpu_lease_headers(tok, "0")
    assert exc_bad_gen.value.status_code == 400

    with pytest.raises(InternalSecurityError) as exc_neg_gen:
        parse_gpu_lease_headers(tok, "-1")
    assert exc_neg_gen.value.status_code == 400

    with pytest.raises(InternalSecurityError) as exc_nonint_gen:
        parse_gpu_lease_headers(tok, "abc")
    assert exc_nonint_gen.value.status_code == 400


def test_concurrent_cuda_inference_is_rejected_and_slot_recovers_after_release(tmp_path: Path) -> None:
    storage = tmp_path / "storage"
    bundles = tmp_path / "bundles"
    _, bsha, _ = _create_runnable_bundle(bundles, runtime_enabled=True)

    cfg = ServiceSettings(
        storage_root=storage,
        runtime_bundles_root=bundles,
        internal_service_token=_TOKEN,
    )
    app = create_app(cfg)
    payload = _make_infer_payload(storage, bsha, uuid.uuid4(), uuid.uuid4())

    entered = threading.Event()
    release_holder = threading.Event()

    def hold_slot() -> None:
        with acquire_cuda_execution_slot(run_id="holder"):
            entered.set()
            assert release_holder.wait(timeout=5.0)

    with TestClient(app) as client:
        with ThreadPoolExecutor(max_workers=1) as pool:
            fut = pool.submit(hold_slot)
            assert entered.wait(timeout=5.0)
            busy_resp = client.post(
                "/internal/v1/infer",
                json=payload,
                headers={"X-Internal-Service-Token": _TOKEN},
            )
            release_holder.set()
            fut.result(timeout=5.0)

        assert busy_resp.status_code == 503
        assert busy_resp.json()["error_code"] == "CUDA_INFERENCE_BUSY"

        # Verify slot is released cleanly and sequential inference succeeds
        ok_resp = client.post(
            "/internal/v1/infer",
            json=payload,
            headers={"X-Internal-Service-Token": _TOKEN},
        )
        assert ok_resp.status_code == 200
        assert ok_resp.json()["model_tag"] == "P6B_Hardened6B_DualPath_PlattCal_v1"


def test_cuda_status_reflects_active_execution_and_slow_cuda_completes_under_mutex(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    storage = tmp_path / "storage"
    bundles = tmp_path / "bundles"
    _, bsha, _ = _create_runnable_bundle(bundles, runtime_enabled=True)

    cfg = ServiceSettings(
        storage_root=storage,
        runtime_bundles_root=bundles,
        internal_service_token=_TOKEN,
    )
    app = create_app(cfg)
    payload1 = _make_infer_payload(storage, bsha, uuid.uuid4(), uuid.uuid4())
    payload2 = _make_infer_payload(storage, bsha, uuid.uuid4(), uuid.uuid4())

    import somnisense_inference.inference_engine as engine

    orig_save = engine._save_npz_atomic
    inside_cuda = threading.Event()
    allow_finish = threading.Event()

    def slow_save(*args, **kwargs):
        inside_cuda.set()
        assert allow_finish.wait(timeout=5.0)
        return orig_save(*args, **kwargs)

    monkeypatch.setattr(engine, "_save_npz_atomic", slow_save)

    with TestClient(app) as client:
        # Unauthenticated cuda-status must fail closed with 401
        assert client.get("/internal/v1/cuda-status").status_code == 401

        s_free = client.get("/internal/v1/cuda-status", headers={"X-Internal-Service-Token": _TOKEN})
        assert s_free.status_code == 200
        assert s_free.json()["busy"] is False

        with ThreadPoolExecutor(max_workers=1) as pool:
            fut1 = pool.submit(
                client.post,
                "/internal/v1/infer",
                json=payload1,
                headers={
                    "X-Internal-Service-Token": _TOKEN,
                    "X-GPU-Lease-Token": str(uuid.uuid4()),
                    "X-GPU-Fencing-Generation": "1",
                },
            )
            assert inside_cuda.wait(timeout=5.0)

            s_busy = client.get("/internal/v1/cuda-status", headers={"X-Internal-Service-Token": _TOKEN})
            assert s_busy.status_code == 200
            assert s_busy.json()["busy"] is True
            assert s_busy.json()["active_slot"]["run_id"] == payload1["run_id"]
            m_busy = client.get("/internal/v1/metrics", headers={"X-Internal-Service-Token": _TOKEN})
            assert m_busy.status_code == 200
            assert m_busy.json()["gpu_execution"] == {"active": 1, "max_concurrency": 1}

            # Competing request (even with higher fencing generation) cannot overlap active CUDA execution
            r_competing = client.post(
                "/internal/v1/infer",
                json=payload2,
                headers={
                    "X-Internal-Service-Token": _TOKEN,
                    "X-GPU-Lease-Token": str(uuid.uuid4()),
                    "X-GPU-Fencing-Generation": "2",
                },
            )
            assert r_competing.status_code == 503
            assert r_competing.json()["error_code"] == "CUDA_INFERENCE_BUSY"

            allow_finish.set()
            r1 = fut1.result(timeout=10.0)
            assert r1.status_code == 200

        s_after = client.get("/internal/v1/cuda-status", headers={"X-Internal-Service-Token": _TOKEN})
        assert s_after.status_code == 200
        assert s_after.json()["busy"] is False
        m_after = client.get("/internal/v1/metrics", headers={"X-Internal-Service-Token": _TOKEN})
        assert m_after.json()["gpu_execution"] == {"active": 0, "max_concurrency": 1}


def test_stale_gpu_fencing_generation_or_token_is_rejected_by_fastapi(tmp_path: Path) -> None:
    storage = tmp_path / "storage"
    bundles = tmp_path / "bundles"
    _, bsha, _ = _create_runnable_bundle(bundles, runtime_enabled=True)

    cfg = ServiceSettings(
        storage_root=storage,
        runtime_bundles_root=bundles,
        internal_service_token=_TOKEN,
    )
    app = create_app(cfg)

    tok1 = str(uuid.uuid4())
    tok2 = str(uuid.uuid4())
    sid = uuid.uuid4()

    with TestClient(app) as client:
        # Generation 2 accepted first (simulates newer lease holder already running)
        p2 = _make_infer_payload(storage, bsha, sid, uuid.uuid4())
        r2 = client.post(
            "/internal/v1/infer",
            json=p2,
            headers={
                "X-Internal-Service-Token": _TOKEN,
                "X-GPU-Lease-Token": tok2,
                "X-GPU-Fencing-Generation": "2",
            },
        )
        assert r2.status_code == 200

        # Stale worker from generation 1 is rejected with 409 STALE_GPU_LEASE_GENERATION
        p1 = _make_infer_payload(storage, bsha, sid, uuid.uuid4())
        r1 = client.post(
            "/internal/v1/infer",
            json=p1,
            headers={
                "X-Internal-Service-Token": _TOKEN,
                "X-GPU-Lease-Token": tok1,
                "X-GPU-Fencing-Generation": "1",
            },
        )
        assert r1.status_code == 409
        assert r1.json()["error_code"] == "STALE_GPU_LEASE_GENERATION"

        # Same generation with different token is also rejected
        r2_diff = client.post(
            "/internal/v1/infer",
            json=_make_infer_payload(storage, bsha, sid, uuid.uuid4()),
            headers={
                "X-Internal-Service-Token": _TOKEN,
                "X-GPU-Lease-Token": tok1,
                "X-GPU-Fencing-Generation": "2",
            },
        )
        assert r2_diff.status_code == 409
        assert r2_diff.json()["error_code"] == "STALE_GPU_LEASE_GENERATION"

        # Headerless replay after fencing is active must also fail closed with 409
        r_no_hdr = client.post(
            "/internal/v1/infer",
            json=_make_infer_payload(storage, bsha, sid, uuid.uuid4()),
            headers={"X-Internal-Service-Token": _TOKEN},
        )
        assert r_no_hdr.status_code == 409
        assert r_no_hdr.json()["error_code"] == "STALE_GPU_LEASE_GENERATION"
