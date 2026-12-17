"""P3 Timeline Integrity (NEW-8), Reservation Lifetime (NEW-9), and Concurrent Quality-Audit Safety Tests."""

from __future__ import annotations

import threading
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import numpy as np
import pytest

from somnisense_inference import audio_safety, gpu_admission, inference_engine, quality_audit
from somnisense_inference.security import InternalSecurityError
from tests.test_api_and_quality_audit import _write_pcm16_wav, _write_spo2_csv
from tests.test_inference_and_stress_matrix import _make_runnable_client, _tone_wav


def test_p3a_asymmetric_60s_wav_10s_spo2_preserves_full_audio_and_causal_prefix(tmp_path: Path) -> None:
    """60s WAV + 10s SpO2 evaluates all 60s without truncating audio or inventing SpO2 rows."""
    client, tok, storage_root, bundle_sha, _ = _make_runnable_client(tmp_path)
    wav_60 = _tone_wav(60, seed=31)
    wav_10 = wav_60[: 10 * 4000]
    sha_w60 = _write_pcm16_wav(storage_root / "p3a/w60.wav", wav_60)
    sha_w10 = _write_pcm16_wav(storage_root / "p3a/w10.wav", wav_10)
    sha_c10 = _write_spo2_csv(storage_root / "p3a/c10.csv", ["96.0"] * 10)

    with client:
        r_qc = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={
                "session_id": str(uuid.uuid4()),
                "audio_uri": "p3a/w60.wav",
                "audio_expected_sha256": sha_w60,
                "spo2_uri": "p3a/c10.csv",
                "spo2_expected_sha256": sha_c10,
            },
        )
        assert r_qc.status_code == 200, r_qc.text
        qc = r_qc.json()
        assert qc["n_seconds_audio"] == 60
        assert qc["n_seconds_spo2"] == 10
        assert qc["n_seconds_evaluated"] == 60
        assert qc["valid_audio_pct"] == pytest.approx(100.0)
        assert qc["valid_spo2_pct"] == pytest.approx(100.0 * 10.0 / 60.0, abs=0.01)

        r_base = client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": str(uuid.uuid4()),
                "session_id": str(uuid.uuid4()),
                "patient_pseudonym": "ADV_SIM_P3A_01",
                "cohort_origin": "SYNTHETIC_SIM",
                "assets": {
                    "raw_audio_uri": "p3a/w10.wav",
                    "raw_audio_sha256": sha_w10,
                    "spo2_uri": "p3a/c10.csv",
                    "spo2_sha256": sha_c10,
                },
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": bundle_sha,
                "output_npz_uri": "p3a/out10.npz",
            },
        )
        assert r_base.status_code == 200, r_base.text

        r_inf = client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": str(uuid.uuid4()),
                "session_id": str(uuid.uuid4()),
                "patient_pseudonym": "ADV_SIM_P3A_01",
                "cohort_origin": "SYNTHETIC_SIM",
                "assets": {
                    "raw_audio_uri": "p3a/w60.wav",
                    "raw_audio_sha256": sha_w60,
                    "spo2_uri": "p3a/c10.csv",
                    "spo2_sha256": sha_c10,
                },
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": bundle_sha,
                "output_npz_uri": "p3a/out60.npz",
            },
        )
        assert r_inf.status_code == 200, r_inf.text
        inf = r_inf.json()
        assert inf["n_seconds_total"] == 60
        assert inf["valid_audio_pct"] == pytest.approx(100.0)
        assert inf["valid_phys_pct"] == pytest.approx(100.0 * 10.0 / 60.0, abs=0.01)
        assert inf["abstained_full"] is False
        assert "spo2_partial_coverage" in inf["hard_quality_masked_reasons"]

        with (
            np.load(storage_root / "p3a/out10.npz", allow_pickle=False) as z10,
            np.load(storage_root / "p3a/out60.npz", allow_pickle=False) as z60,
        ):
            assert len(z60["t_rel_s"]) == 60
            assert np.array_equal(z60["t_rel_s"], np.arange(60, dtype=np.float64))
            assert np.allclose(z60["spo2_1hz"][:10], 96.0)
            assert np.all(np.isnan(z60["spo2_1hz"][10:]))
            assert np.all(z60["phys_mask_effective"][:10])
            assert not np.any(z60["phys_mask_effective"][10:])
            assert np.all(z60["audio_mask_effective"][10:])
            assert not np.any(z60["abstain_mask"][10:])
            assert np.all(np.isfinite(z60["probs_abstain"][10:]))
            assert np.max(np.abs(z60["probs_abstain"][:10] - z10["probs_abstain"])) <= 1e-6


def test_p3a_spo2_longer_than_wav_and_positive_negative_intercepts_and_slope_bounds(tmp_path: Path) -> None:
    """Covers SpO2>WAV, positive intercept extending beyond SpO2, audio-only non-zero intercept, slope=2.0, and zero-slope fail-closed."""
    client, tok, storage_root, bundle_sha, _ = _make_runnable_client(tmp_path)
    sha_w10 = _write_pcm16_wav(storage_root / "p3a2/w10.wav", _tone_wav(10, seed=41))
    sha_w20 = _write_pcm16_wav(storage_root / "p3a2/w20.wav", _tone_wav(20, seed=42))
    sha_c10 = _write_spo2_csv(storage_root / "p3a2/c10.csv", ["96.5"] * 10)
    sha_c45 = _write_spo2_csv(storage_root / "p3a2/c45.csv", ["95.0"] * 15 + ["NaN"] * 10 + ["96.5"] * 20)

    # Direct domain guard rejects zero and negative slope fail-closed
    with pytest.raises(InternalSecurityError) as exc_zero:
        audio_safety.resolve_canonical_target_1hz(10.0, n_spo2=0, sync_slope=0.0, sync_intercept_s=0.0)
    assert exc_zero.value.error_code == "INVALID_SYNC_PARAMS"

    with pytest.raises(InternalSecurityError) as exc_neg:
        audio_safety.resolve_canonical_target_1hz(10.0, n_spo2=10, sync_slope=-1.0, sync_intercept_s=0.0)
    assert exc_neg.value.error_code == "INVALID_SYNC_PARAMS"

    with client:
        # 1. Schema rejects zero/negative slope with 422
        r_bad_slope = client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": str(uuid.uuid4()),
                "session_id": str(uuid.uuid4()),
                "patient_pseudonym": "ADV_SIM_P3A_02",
                "cohort_origin": "SYNTHETIC_SIM",
                "assets": {"raw_audio_uri": "p3a2/w10.wav", "raw_audio_sha256": sha_w10},
                "sync_slope": 0.0,
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": bundle_sha,
                "output_npz_uri": "p3a2/bad_slope.npz",
            },
        )
        assert r_bad_slope.status_code == 422

        # 2. SpO2 (45s with missing block) > WAV (10s)
        r_sl = client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": str(uuid.uuid4()),
                "session_id": str(uuid.uuid4()),
                "patient_pseudonym": "ADV_SIM_P3A_02",
                "cohort_origin": "SYNTHETIC_SIM",
                "assets": {
                    "raw_audio_uri": "p3a2/w10.wav",
                    "raw_audio_sha256": sha_w10,
                    "spo2_uri": "p3a2/c45.csv",
                    "spo2_sha256": sha_c45,
                },
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": bundle_sha,
                "output_npz_uri": "p3a2/spo2_longer.npz",
            },
        )
        assert r_sl.status_code == 200, r_sl.text
        assert r_sl.json()["n_seconds_total"] == 45
        assert r_sl.json()["valid_audio_pct"] == pytest.approx(100.0 * 10.0 / 45.0, abs=0.01)
        assert r_sl.json()["valid_phys_pct"] == pytest.approx(100.0 * 35.0 / 45.0, abs=0.01)

        # 3. Positive intercept +5.0 with 20s WAV + 10s SpO2 extends mapped audio to [5, 25) without truncating [10..25)
        r_pos_int = client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": str(uuid.uuid4()),
                "session_id": str(uuid.uuid4()),
                "patient_pseudonym": "ADV_SIM_P3A_02",
                "cohort_origin": "SYNTHETIC_SIM",
                "assets": {
                    "raw_audio_uri": "p3a2/w20.wav",
                    "raw_audio_sha256": sha_w20,
                    "spo2_uri": "p3a2/c10.csv",
                    "spo2_sha256": sha_c10,
                },
                "sync_slope": 1.0,
                "sync_intercept_s": 5.0,
                "apply_quality_safety_rules": False,
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": bundle_sha,
                "output_npz_uri": "p3a2/pos_int.npz",
            },
        )
        assert r_pos_int.status_code == 200, r_pos_int.text
        assert r_pos_int.json()["n_seconds_total"] == 25
        assert r_pos_int.json()["valid_audio_pct"] == pytest.approx(100.0 * 20.0 / 25.0, abs=0.01)
        assert r_pos_int.json()["valid_phys_pct"] == pytest.approx(100.0 * 10.0 / 25.0, abs=0.01)
        with np.load(storage_root / "p3a2/pos_int.npz", allow_pickle=False) as zp:
            assert not np.any(zp["audio_mask_effective"][:5])
            assert np.all(zp["audio_mask_effective"][5:25])
            assert np.all(zp["phys_mask_effective"][:10])
            assert not np.any(zp["phys_mask_effective"][10:])
            assert np.all(np.isnan(zp["spo2_1hz"][10:]))

        # 4. Audio-only non-zero positive & negative intercepts honored without SpO2
        r_ao_pos = client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": str(uuid.uuid4()),
                "session_id": str(uuid.uuid4()),
                "patient_pseudonym": "ADV_SIM_P3A_02",
                "cohort_origin": "SYNTHETIC_SIM",
                "assets": {"raw_audio_uri": "p3a2/w20.wav", "raw_audio_sha256": sha_w20},
                "sync_slope": 1.0,
                "sync_intercept_s": 5.0,
                "apply_quality_safety_rules": False,
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": bundle_sha,
                "output_npz_uri": "p3a2/ao_pos.npz",
            },
        )
        assert r_ao_pos.status_code == 200, r_ao_pos.text
        assert r_ao_pos.json()["n_seconds_total"] == 25
        assert "spo2_unavailable_or_all_missing" in r_ao_pos.json()["hard_quality_masked_reasons"]
        with np.load(storage_root / "p3a2/ao_pos.npz", allow_pickle=False) as zao:
            assert np.all(zao["abstain_mask"][:5])
            assert np.all(np.isnan(zao["probs_abstain"][:5]))
            assert not np.any(zao["abstain_mask"][5:25])
            assert np.all(zao["audio_mask_effective"][5:25])

        r_ao_neg = client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": str(uuid.uuid4()),
                "session_id": str(uuid.uuid4()),
                "patient_pseudonym": "ADV_SIM_P3A_02",
                "cohort_origin": "SYNTHETIC_SIM",
                "assets": {"raw_audio_uri": "p3a2/w20.wav", "raw_audio_sha256": sha_w20},
                "sync_slope": 1.0,
                "sync_intercept_s": -6.0,
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": bundle_sha,
                "output_npz_uri": "p3a2/ao_neg.npz",
            },
        )
        assert r_ao_neg.status_code == 200, r_ao_neg.text
        assert r_ao_neg.json()["n_seconds_total"] == 14
        assert r_ao_neg.json()["valid_audio_pct"] == pytest.approx(100.0)

        # 5. Non-unit positive slope (2.0) + intercept (1.0) with 20s WAV + 10s SpO2 -> [1, 41)
        r_slope2 = client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": str(uuid.uuid4()),
                "session_id": str(uuid.uuid4()),
                "patient_pseudonym": "ADV_SIM_P3A_02",
                "cohort_origin": "SYNTHETIC_SIM",
                "assets": {
                    "raw_audio_uri": "p3a2/w20.wav",
                    "raw_audio_sha256": sha_w20,
                    "spo2_uri": "p3a2/c10.csv",
                    "spo2_sha256": sha_c10,
                },
                "sync_slope": 2.0,
                "sync_intercept_s": 1.0,
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": bundle_sha,
                "output_npz_uri": "p3a2/slope2.npz",
            },
        )
        assert r_slope2.status_code == 200, r_slope2.text
        assert r_slope2.json()["n_seconds_total"] == 41


def test_p3b_reservation_held_across_4fold_and_npz_serialization_and_released_on_failures(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """NEW-9: Both CUDA slot and audio memory lease stay held across 4-fold inference and _save_npz_atomic, and clean up on errors/cancellation."""
    client, tok, storage_root, bundle_sha, _ = _make_runnable_client(tmp_path)
    sha_w10 = _write_pcm16_wav(storage_root / "p3b/w10.wav", _tone_wav(10, seed=51))
    sha_c10 = _write_spo2_csv(storage_root / "p3b/c10.csv", ["96.5"] * 10)

    observed_during_folds: list[tuple[dict, dict]] = []
    observed_during_npz: list[tuple[dict, dict]] = []

    orig_save = inference_engine._save_npz_atomic
    orig_seq_pred = inference_engine.predict_patient_sequence_causal

    def spy_save(root: Path, uri: str, arrays: dict[str, np.ndarray]) -> tuple[Path, str]:
        observed_during_npz.append((gpu_admission.get_cuda_execution_snapshot(), audio_safety.get_audio_memory_snapshot()))
        return orig_save(root, uri, arrays)

    monkeypatch.setattr(inference_engine, "_save_npz_atomic", spy_save)

    # Spy inside P4B02 + inside DualPath fusion by wrapping run_runtime_inference fold model? Easier: wrap np.mean or np.hstack after 527?
    # Wrap predict_patient_sequence_causal (pre-fold) AND FittedDualPathBoundaryFusion.predict_safe (each of 4 folds)
    from somnisense_advanced.models.multimodal_fusion_phase6a import FittedDualPathBoundaryFusion

    orig_dual_pred = FittedDualPathBoundaryFusion.predict_safe

    def spy_dual(self, **kwargs):
        observed_during_folds.append((gpu_admission.get_cuda_execution_snapshot(), audio_safety.get_audio_memory_snapshot()))
        return orig_dual_pred(self, **kwargs)

    monkeypatch.setattr(FittedDualPathBoundaryFusion, "predict_safe", spy_dual)

    def _post_infer(out_uri: str, run_id: str | None = None):
        rid = run_id or str(uuid.uuid4())
        return client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": rid,
                "session_id": str(uuid.uuid4()),
                "patient_pseudonym": "ADV_SIM_P3B_01",
                "cohort_origin": "SYNTHETIC_SIM",
                "assets": {
                    "raw_audio_uri": "p3b/w10.wav",
                    "raw_audio_sha256": sha_w10,
                    "spo2_uri": "p3b/c10.csv",
                    "spo2_sha256": sha_c10,
                },
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": bundle_sha,
                "output_npz_uri": out_uri,
            },
        )

    with client:
        rid_ok = str(uuid.uuid4())
        r_ok = _post_infer("p3b/ok.npz", run_id=rid_ok)
        assert r_ok.status_code == 200, r_ok.text
        assert len(observed_during_folds) == 4
        assert len(observed_during_npz) == 1
        for cuda_snap, mem_snap in observed_during_folds + observed_during_npz:
            assert cuda_snap["busy"] is True
            assert cuda_snap["active_slot"]["run_id"] == rid_ok
            assert mem_snap["active_jobs"] == 1
            assert mem_snap["reserved_bytes"] > 0

        # Immediately idle after response
        assert gpu_admission.get_cuda_execution_snapshot()["busy"] is False
        assert gpu_admission.get_cuda_execution_snapshot()["active_slot"] is None
        assert audio_safety.get_audio_memory_snapshot() == {"active_jobs": 0, "reserved_bytes": 0}

        # 1. Inference failure releases both reservations cleanly
        def fail_fold(self, **kwargs):
            raise RuntimeError("injected fold inference error")

        monkeypatch.setattr(FittedDualPathBoundaryFusion, "predict_safe", fail_fold)
        with pytest.raises(RuntimeError, match="injected fold inference error"):
            _post_infer("p3b/fail_inf.npz")
        assert not (storage_root / "p3b/fail_inf.npz").exists()
        assert gpu_admission.get_cuda_execution_snapshot()["busy"] is False
        assert audio_safety.get_audio_memory_snapshot() == {"active_jobs": 0, "reserved_bytes": 0}

        # 2. .npz serialization failure cleans staging temp & releases both reservations
        monkeypatch.setattr(FittedDualPathBoundaryFusion, "predict_safe", orig_dual_pred)
        monkeypatch.setattr(inference_engine, "_save_npz_atomic", orig_save)

        def fail_npz_write(*args, **kwargs):
            raise OSError("injected disk write failure")

        orig_np_savez = inference_engine.np.savez
        monkeypatch.setattr(inference_engine.np, "savez", fail_npz_write)
        with pytest.raises(OSError, match="injected disk write failure"):
            _post_infer("p3b/fail_npz.npz")
        monkeypatch.setattr(inference_engine.np, "savez", orig_np_savez)
        assert not (storage_root / "p3b/fail_npz.npz").exists()
        staging_files = list((storage_root / ".staging").glob("infer_*.npz.tmp"))
        assert staging_files == []
        assert gpu_admission.get_cuda_execution_snapshot()["busy"] is False
        assert audio_safety.get_audio_memory_snapshot() == {"active_jobs": 0, "reserved_bytes": 0}

        # 3. Cancellation / BaseException (KeyboardInterrupt) during execution still releases reservations cleanly
        def cancel_mid_run(*args, **kwargs):
            raise KeyboardInterrupt("injected cancellation/shutdown")

        monkeypatch.setattr(inference_engine, "predict_patient_sequence_causal", cancel_mid_run)
        from somnisense_inference.schemas import InferRequest

        cancel_req = InferRequest.model_validate(
            {
                "run_id": uuid.uuid4(),
                "session_id": uuid.uuid4(),
                "patient_pseudonym": "ADV_SIM_P3B_01",
                "cohort_origin": "SYNTHETIC_SIM",
                "assets": {
                    "raw_audio_uri": "p3b/w10.wav",
                    "raw_audio_sha256": sha_w10,
                    "spo2_uri": "p3b/c10.csv",
                    "spo2_sha256": sha_c10,
                },
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": bundle_sha,
                "output_npz_uri": "p3b/cancel.npz",
            }
        )
        with pytest.raises(KeyboardInterrupt):
            inference_engine.run_runtime_inference(
                cancel_req,
                storage_root=storage_root,
                bundles_root=tmp_path / "bundles",
                active_bundle_id="P6B_Hardened6B_DualPath_PlattCal_v1",
                max_wav_bytes=10_000_000,
                max_csv_bytes=1_000_000,
            )
        assert gpu_admission.get_cuda_execution_snapshot()["busy"] is False
        assert audio_safety.get_audio_memory_snapshot() == {"active_jobs": 0, "reserved_bytes": 0}

        # 4. Normal inference & QC recover cleanly right after all error modes
        monkeypatch.setattr(inference_engine, "predict_patient_sequence_causal", orig_seq_pred)
        r_recover = _post_infer("p3b/recover.npz")
        assert r_recover.status_code == 200, r_recover.text


def test_p3c_concurrent_quality_audit_blocked_through_npz_serialization_and_recovers(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """P3-C: Concurrent /quality-audit and /infer fail fast (503) while inference holds reservation through .npz save, then succeed cleanly."""
    client, tok, storage_root, bundle_sha, _ = _make_runnable_client(tmp_path)
    sha_w10 = _write_pcm16_wav(storage_root / "p3c/w10.wav", _tone_wav(10, seed=61))
    sha_c10 = _write_spo2_csv(storage_root / "p3c/c10.csv", ["97.0"] * 10)

    entered_npz = threading.Event()
    release_npz = threading.Event()
    orig_save = inference_engine._save_npz_atomic

    def gated_save(root: Path, uri: str, arrays: dict[str, np.ndarray]) -> tuple[Path, str]:
        entered_npz.set()
        assert release_npz.wait(timeout=10.0), "Timed out waiting for concurrent test assertions"
        return orig_save(root, uri, arrays)

    monkeypatch.setattr(inference_engine, "_save_npz_atomic", gated_save)

    with client:
        with ThreadPoolExecutor(max_workers=2) as pool:
            fut_infer = pool.submit(
                client.post,
                "/internal/v1/infer",
                headers={"X-Internal-Service-Token": tok},
                json={
                    "run_id": str(uuid.uuid4()),
                    "session_id": str(uuid.uuid4()),
                    "patient_pseudonym": "ADV_SIM_P3C_01",
                    "cohort_origin": "SYNTHETIC_SIM",
                    "assets": {
                        "raw_audio_uri": "p3c/w10.wav",
                        "raw_audio_sha256": sha_w10,
                        "spo2_uri": "p3c/c10.csv",
                        "spo2_sha256": sha_c10,
                    },
                    "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                    "bundle_sha256": bundle_sha,
                    "output_npz_uri": "p3c/gated.npz",
                },
            )
            assert entered_npz.wait(timeout=15.0)

            try:
                assert gpu_admission.get_cuda_execution_snapshot()["busy"] is True
                assert audio_safety.get_audio_memory_snapshot()["active_jobs"] == 1

                # Concurrent /quality-audit (with audio and SpO2-only) rejected deterministically with 503 CUDA_INFERENCE_BUSY
                r_qc_conc = client.post(
                    "/internal/v1/quality-audit",
                    headers={"X-Internal-Service-Token": tok},
                    json={
                        "session_id": str(uuid.uuid4()),
                        "audio_uri": "p3c/w10.wav",
                        "audio_expected_sha256": sha_w10,
                    },
                )
                assert r_qc_conc.status_code == 503
                assert r_qc_conc.json()["error_code"] == "CUDA_INFERENCE_BUSY"

                r_qc_spo2 = client.post(
                    "/internal/v1/quality-audit",
                    headers={"X-Internal-Service-Token": tok},
                    json={
                        "session_id": str(uuid.uuid4()),
                        "spo2_uri": "p3c/c10.csv",
                        "spo2_expected_sha256": sha_c10,
                    },
                )
                assert r_qc_spo2.status_code == 503
                assert r_qc_spo2.json()["error_code"] == "CUDA_INFERENCE_BUSY"
                assert gpu_admission.get_quality_audit_active_count() == 0

                # Concurrent second /infer also rejected (max GPU concurrency == 1)
                r_inf_conc = client.post(
                    "/internal/v1/infer",
                    headers={"X-Internal-Service-Token": tok},
                    json={
                        "run_id": str(uuid.uuid4()),
                        "session_id": str(uuid.uuid4()),
                        "patient_pseudonym": "ADV_SIM_P3C_02",
                        "cohort_origin": "SYNTHETIC_SIM",
                        "assets": {"spo2_uri": "p3c/c10.csv", "spo2_sha256": sha_c10},
                        "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                        "bundle_sha256": bundle_sha,
                        "output_npz_uri": "p3c/conc.npz",
                    },
                )
                assert r_inf_conc.status_code == 503
                assert r_inf_conc.json()["error_code"] == "CUDA_INFERENCE_BUSY"
            finally:
                release_npz.set()

            r_done = fut_infer.result(timeout=15.0)
            assert r_done.status_code == 200, r_done.text

        # Immediately after reservation release, /quality-audit succeeds
        r_qc_ok = client.post(
            "/internal/v1/quality-audit",
            headers={"X-Internal-Service-Token": tok},
            json={
                "session_id": str(uuid.uuid4()),
                "audio_uri": "p3c/w10.wav",
                "audio_expected_sha256": sha_w10,
                "spo2_uri": "p3c/c10.csv",
                "spo2_expected_sha256": sha_c10,
            },
        )
        assert r_qc_ok.status_code == 200, r_qc_ok.text
        assert r_qc_ok.json()["n_seconds_evaluated"] == 10

    # Reverse direction: while quality-audit is actively executing, /infer fails fast with 503 CUDA_INFERENCE_BUSY
    entered_qc = threading.Event()
    release_qc = threading.Event()
    orig_qc_stream = quality_audit._stream_summary_and_4khz_mono

    def gated_qc_stream(wav_path: Path, hdr):
        entered_qc.set()
        assert release_qc.wait(timeout=10.0)
        return orig_qc_stream(wav_path, hdr)

    monkeypatch.setattr(quality_audit, "_stream_summary_and_4khz_mono", gated_qc_stream)

    with client:
        with ThreadPoolExecutor(max_workers=2) as pool:
            fut_qc = pool.submit(
                client.post,
                "/internal/v1/quality-audit",
                headers={"X-Internal-Service-Token": tok},
                json={
                    "session_id": str(uuid.uuid4()),
                    "audio_uri": "p3c/w10.wav",
                    "audio_expected_sha256": sha_w10,
                },
            )
            assert entered_qc.wait(timeout=15.0)
            try:
                assert gpu_admission.get_quality_audit_active_count() == 1
                r_inf_during_qc = client.post(
                    "/internal/v1/infer",
                    headers={"X-Internal-Service-Token": tok},
                    json={
                        "run_id": str(uuid.uuid4()),
                        "session_id": str(uuid.uuid4()),
                        "patient_pseudonym": "ADV_SIM_P3C_03",
                        "cohort_origin": "SYNTHETIC_SIM",
                        "assets": {"spo2_uri": "p3c/c10.csv", "spo2_sha256": sha_c10},
                        "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                        "bundle_sha256": bundle_sha,
                        "output_npz_uri": "p3c/after_qc.npz",
                    },
                )
                assert r_inf_during_qc.status_code == 503
                assert r_inf_during_qc.json()["error_code"] == "CUDA_INFERENCE_BUSY"
            finally:
                release_qc.set()

            assert fut_qc.result(timeout=15.0).status_code == 200
            assert gpu_admission.get_quality_audit_active_count() == 0
