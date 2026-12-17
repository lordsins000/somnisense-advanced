"""M1-B2 FastAPI E2E inference, Strategy B ensemble, consensus hysteresis, causality, and 15-scenario stress suite."""

from __future__ import annotations

import hashlib
import json
import uuid
from pathlib import Path

import numpy as np
import torch
from fastapi.testclient import TestClient

from somnisense_advanced.evaluation.postprocessing import HysteresisConfig
from somnisense_advanced.models.audio_baselines import CausalAudioMelCNN1D
from somnisense_advanced.models.calibration_phase6b import FittedCalibrator6B, save_phase6b_calibrator_json
from somnisense_advanced.models.causal_temporal import CausalCNN1D, save_frozen_causal_artifact
from somnisense_advanced.models.multimodal_fusion import FUSION_QC_COLUMNS
from somnisense_advanced.models.multimodal_fusion_phase6a import (
    BoundedQualityGateFusion,
    DualPathBoundaryFusion,
    FittedBoundedQualityGateFusion,
    FittedDualPathBoundaryFusion,
    save_phase6a_fusion_checkpoint,
)
from somnisense_inference.bundle import compute_bundle_commitment_sha256
from somnisense_inference.config import ServiceSettings
from somnisense_inference.main import create_app
from somnisense_inference.security import compute_file_sha256
from tests.test_api_and_quality_audit import _write_pcm16_wav, _write_spo2_csv


def _create_runnable_bundle(
    bundles_root: Path,
    bundle_id: str = "P6B_Hardened6B_DualPath_PlattCal_v1",
    *,
    runtime_enabled: bool = True,
) -> tuple[Path, str, list[str]]:
    """Build a genuine weights_only=True neural-net runnable test bundle in tmp_path."""
    bdir = bundles_root / bundle_id
    art = bdir / "artifacts"
    art.mkdir(parents=True, exist_ok=True)

    torch.manual_seed(7)
    p4_net = CausalCNN1D(in_channels=2, hidden_channels=64)
    save_frozen_causal_artifact(
        art / "p4b02",
        model=p4_net,
        arch="causal_cnn",
        modality_mode="spo2_only",
        in_channels=2,
        hidden_channels=64,
        stats={"spo2": (93.0, 4.0)},
        hysteresis=HysteresisConfig(),
        training_metadata={"synthetic_test": True},
    )

    files: list[tuple[str, Path]] = [
        ("artifacts/p4b02/frozen_model_manifest.json", art / "p4b02/frozen_model_manifest.json"),
        ("artifacts/p4b02/model_weights.pt", art / "p4b02/model_weights.pt"),
    ]
    fold_pipelines = []
    cal_hashes = []
    test_pids_by_fold = [
        ["ADV_APSAA_0001"],
        ["ADV_APSAA_0002"],
        ["ADV_APSAA_0003"],
        ["ADV_APSAA_0004"],
    ]

    for k in range(4):
        torch.manual_seed(100 + k)
        fdir = art / f"fold_{k}"
        fdir.mkdir(parents=True, exist_ok=True)

        aud_net = CausalAudioMelCNN1D()
        aw_path = fdir / "audio_mel_cnn.pt"
        torch.save({name: t.detach().cpu().contiguous() for name, t in aud_net.state_dict().items()}, aw_path)
        aw_sha = compute_file_sha256(aw_path)
        an_path = fdir / "audio_norm_and_cal.json"
        an_path.write_text(
            json.dumps(
                {
                    "weights_sha256": aw_sha,
                    "mel_mean": [-35.0] * 40,
                    "mel_std": [10.0] * 40,
                    "platt_slope": 0.9 + 0.05 * k,
                    "platt_intercept": -0.1 * k,
                }
            ),
            encoding="utf-8",
        )

        gate_net = BoundedQualityGateFusion(n_qc_features=7, g_max=2.0)
        bg = FittedBoundedQualityGateFusion(
            model_state={n: t.detach().cpu().clone() for n, t in gate_net.state_dict().items()},
            n_qc=7,
            qc_mean=np.zeros(7, dtype=np.float32),
            qc_std=np.ones(7, dtype=np.float32),
            qc_names=FUSION_QC_COLUMNS,
            g_max=2.0,
            clip_threshold=0.01,
        )
        dual_net = DualPathBoundaryFusion(in_edge_dims=6, hidden=12, delta_max=1.5)
        dp = FittedDualPathBoundaryFusion(
            base_gate=bg,
            boundary_state={n: t.detach().cpu().clone() for n, t in dual_net.state_dict().items()},
            edge_mean=np.zeros(5, dtype=np.float32),
            edge_std=np.ones(5, dtype=np.float32),
            delta_max=1.5,
        )
        save_phase6a_fusion_checkpoint(fdir, gate=bg, dual=dp)

        cp = fdir / "calibrator_platt.json"
        c_sha = save_phase6b_calibrator_json(
            cp,
            FittedCalibrator6B(kind="platt", slope=0.80 + 0.02 * k, intercept=-0.20 + 0.03 * k),
            fold=k,
        )
        cal_hashes.append(c_sha)

        files.extend(
            [
                (f"artifacts/fold_{k}/audio_mel_cnn.pt", aw_path),
                (f"artifacts/fold_{k}/audio_norm_and_cal.json", an_path),
                (f"artifacts/fold_{k}/bounded_gate_weights.pt", fdir / "bounded_gate_weights.pt"),
                (f"artifacts/fold_{k}/dual_path_boundary_weights.pt", fdir / "dual_path_boundary_weights.pt"),
                (f"artifacts/fold_{k}/fusion_checkpoint_meta.json", fdir / "fusion_checkpoint_meta.json"),
                (f"artifacts/fold_{k}/calibrator_platt.json", cp),
            ]
        )
        fold_pipelines.append(
            {
                "fold": k,
                "test_apsaa_pids": test_pids_by_fold[k],
                "audio_weights_path": f"artifacts/fold_{k}/audio_mel_cnn.pt",
                "audio_norm_and_cal_path": f"artifacts/fold_{k}/audio_norm_and_cal.json",
                "bounded_gate_weights_path": f"artifacts/fold_{k}/bounded_gate_weights.pt",
                "dual_path_weights_path": f"artifacts/fold_{k}/dual_path_boundary_weights.pt",
                "fusion_meta_path": f"artifacts/fold_{k}/fusion_checkpoint_meta.json",
                "calibrator_path": f"artifacts/fold_{k}/calibrator_platt.json",
                "calibrator_payload_sha256": c_sha,
            }
        )

    art_records = [
        {"relative_path": rel, "byte_size": p.stat().st_size, "sha256": compute_file_sha256(p)}
        for rel, p in files
    ]
    bundle_sha = compute_bundle_commitment_sha256(art_records)
    manifest = {
        "schema_version": "1.0.0",
        "bundle_id": bundle_id,
        "bundle_version": "1.0.0",
        "architecture": "CausalCNN1D+CausalAudioMelCNN1D+DualPathBoundaryFusion+FittedCalibrator6B",
        "qualification_status": "M1B2_SYNTHETIC_TEST_QUALIFIED" if runtime_enabled else "M1B1_SPECIFIED_PENDING_M1B2_PARITY",
        "active_for_research": runtime_enabled,
        "runtime_inference_enabled": runtime_enabled,
        "source_models": {"multimodal_fusion": {"excluded_patients": ["ADV_APSAA_0019"]}},
        "preprocessing_version": "phase6b_causal_1hz_4hz_v1",
        "physiological_input": {
            "manifest_path": "artifacts/p4b02/frozen_model_manifest.json",
            "weights_path": "artifacts/p4b02/model_weights.pt",
        },
        "audio_input": {"canonical_sample_rate_hz": 4000},
        "fusion_qc_columns": list(FUSION_QC_COLUMNS),
        "quality_rule_profiles": {},
        "calibration_policy": {"kind": "platt"},
        "aggregation_policy": {
            "apsaa_enrolled_subjects": "strict_outer_fold_oof_routing_only",
            "unseen_external_or_synthetic_subjects": "paired_4fold_calibrated_prob_mean",
        },
        "operating_regimes": {},
        "sync_contract": {"supported": ["CONTRACT_A_RETROSPECTIVE"]},
        "artifacts": art_records,
        "fold_pipelines": fold_pipelines,
        "bundle_sha256": bundle_sha,
        "environment": {"allow_pickle": False, "weights_only": True},
        "non_clinical_disclaimer": "NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY",
    }
    (bdir / "bundle_manifest.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    return bdir, bundle_sha, cal_hashes


def _make_runnable_client(tmp_path: Path, *, runtime_enabled: bool = True) -> tuple[TestClient, str, Path, str, list[str]]:
    storage_root = tmp_path / "storage"
    storage_root.mkdir(parents=True, exist_ok=True)
    bundles_root = tmp_path / "bundles"
    _, bundle_sha, cal_hashes = _create_runnable_bundle(bundles_root, runtime_enabled=runtime_enabled)
    token = "test-internal-service-token-123456"
    settings = ServiceSettings(
        storage_root=storage_root,
        runtime_bundles_root=bundles_root,
        active_bundle_id="P6B_Hardened6B_DualPath_PlattCal_v1",
        internal_service_token=token,
    )
    return TestClient(create_app(settings_override=settings)), token, storage_root, bundle_sha, cal_hashes


def _tone_wav(n_sec: int, *, sr: int = 4000, seed: int = 1, amp: float = 0.05) -> np.ndarray:
    t = np.arange(n_sec * sr, dtype=np.float64) / float(sr)
    rng = np.random.default_rng(seed)
    return (amp * np.sin(2.0 * np.pi * 160.0 * t) + rng.normal(0.0, 0.002, size=t.size)).astype(np.float32)


def test_apsaa_oof_routing_vs_strategy_b_ensemble_and_governance(tmp_path: Path) -> None:
    client, tok, storage_root, bundle_sha, cal_hashes = _make_runnable_client(tmp_path)
    wav_sha = _write_pcm16_wav(storage_root / "sessions/s1/audio.wav", _tone_wav(90, seed=11))
    spo2_sha = _write_spo2_csv(storage_root / "sessions/s1/spo2.csv", ["96.5"] * 60 + ["88.0"] * 20 + ["97.0"] * 10)

    with client:
        assert client.get("/internal/v1/health", headers={"X-Internal-Service-Token": tok}).json()["inference_enabled"] is True

        # 1. Enrolled APSAA subject routes STRICTLY to its outer fold (fold 1 for ADV_APSAA_0002)
        r_apsaa = client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": str(uuid.uuid4()),
                "session_id": str(uuid.uuid4()),
                "patient_pseudonym": "ADV_APSAA_0002",
                "cohort_origin": "APSAA_V2",
                "assets": {
                    "raw_audio_uri": "sessions/s1/audio.wav",
                    "raw_audio_sha256": wav_sha,
                    "spo2_uri": "sessions/s1/spo2.csv",
                    "spo2_sha256": spo2_sha,
                },
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": bundle_sha,
                "calibrator_sha256": cal_hashes[1],
                "output_npz_uri": "sessions/s1/apsaa_out.npz",
            },
        )
        assert r_apsaa.status_code == 200
        b_apsaa = r_apsaa.json()
        assert b_apsaa["aggregation_policy"] == "strict_outer_fold_oof_routing_only"
        assert b_apsaa["folds_executed"] == [1]

        # Enrolled APSAA subject also accepts bundle-level all-calibrators commitment SHA-256 sent by Spring Boot
        all_cal_sha = hashlib.sha256(
            json.dumps(cal_hashes, separators=(",", ":"), allow_nan=False).encode("utf-8")
        ).hexdigest()
        r_apsaa_comm = client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": str(uuid.uuid4()),
                "session_id": str(uuid.uuid4()),
                "patient_pseudonym": "ADV_APSAA_0001",
                "cohort_origin": "APSAA_V2",
                "assets": {"spo2_uri": "sessions/s1/spo2.csv", "spo2_sha256": spo2_sha},
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": bundle_sha,
                "calibrator_sha256": all_cal_sha,
                "output_npz_uri": "sessions/s1/apsaa_comm.npz",
            },
        )
        assert r_apsaa_comm.status_code == 200
        assert r_apsaa_comm.json()["folds_executed"] == [0]
        assert r_apsaa_comm.json()["calibrator_sha256"] == cal_hashes[0]

        # 2. Synthetic/external subject executes paired 4-fold calibrated probability averaging
        r_sim = client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": str(uuid.uuid4()),
                "session_id": str(uuid.uuid4()),
                "patient_pseudonym": "ADV_SIM_0001",
                "cohort_origin": "SYNTHETIC_SIM",
                "assets": {
                    "raw_audio_uri": "sessions/s1/audio.wav",
                    "raw_audio_sha256": wav_sha,
                    "spo2_uri": "sessions/s1/spo2.csv",
                    "spo2_sha256": spo2_sha,
                },
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": bundle_sha,
                "output_npz_uri": "sessions/s1/sim_out.npz",
            },
        )
        assert r_sim.status_code == 200
        b_sim = r_sim.json()
        assert b_sim["aggregation_policy"] == "paired_4fold_calibrated_prob_mean"
        assert b_sim["folds_executed"] == [0, 1, 2, 3]
        assert b_sim["operating_regime"] == "MAXF1"

        # 3. Governance rejections: missing digest -> 422, cohort mismatch -> 400, excluded ADV_APSAA_0019 -> 400, bad sync -> 400
        assert client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": str(uuid.uuid4()),
                "session_id": str(uuid.uuid4()),
                "patient_pseudonym": "ADV_SIM_0001",
                "cohort_origin": "SYNTHETIC_SIM",
                "assets": {"spo2_uri": "sessions/s1/spo2.csv"},
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": bundle_sha,
                "output_npz_uri": "sessions/s1/missing_sha.npz",
            },
        ).status_code == 422

        assert client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": str(uuid.uuid4()),
                "session_id": str(uuid.uuid4()),
                "patient_pseudonym": "ADV_APSAA_0001",
                "cohort_origin": "SYNTHETIC_SIM",
                "assets": {"spo2_uri": "sessions/s1/spo2.csv", "spo2_sha256": spo2_sha},
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": bundle_sha,
                "output_npz_uri": "sessions/s1/bad_cohort.npz",
            },
        ).status_code == 400

        r_excl = client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": str(uuid.uuid4()),
                "session_id": str(uuid.uuid4()),
                "patient_pseudonym": "ADV_APSAA_0019",
                "cohort_origin": "APSAA_V2",
                "assets": {"spo2_uri": "sessions/s1/spo2.csv", "spo2_sha256": spo2_sha},
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": bundle_sha,
                "output_npz_uri": "sessions/s1/excl.npz",
            },
        )
        assert r_excl.status_code == 400
        assert r_excl.json()["error_code"] == "EXCLUDED_COHORT_SUBJECT"

        for bad_sync in ("CONTRACT_B_STREAMING", "CONTRACT_B_LIVE_UNVALIDATED", "UNSYNCHRONIZED"):
            r_sync = client.post(
                "/internal/v1/infer",
                headers={"X-Internal-Service-Token": tok},
                json={
                    "run_id": str(uuid.uuid4()),
                    "session_id": str(uuid.uuid4()),
                    "patient_pseudonym": "ADV_SIM_0002",
                    "cohort_origin": "SYNTHETIC_SIM",
                    "assets": {"spo2_uri": "sessions/s1/spo2.csv", "spo2_sha256": spo2_sha},
                    "sync_contract": bad_sync,
                    "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                    "bundle_sha256": bundle_sha,
                    "output_npz_uri": "sessions/s1/bad_sync.npz",
                },
            )
            assert r_sync.status_code == 400
            assert r_sync.json()["error_code"] == "UNAPPROVED_SYNC_CONTRACT"


def test_strict_end_to_end_prefix_causality_all_modalities(tmp_path: Path) -> None:
    """M1-B2-05: Mutating both WAV and SpO2 after t0=60 must produce <= 1e-6 diff for all t < 60."""
    client, tok, storage_root, bundle_sha, _ = _make_runnable_client(tmp_path)
    t0 = 60
    wav_base = _tone_wav(120, seed=5)
    wav_mut = wav_base.copy()
    rng_m = np.random.default_rng(99)
    wav_mut[t0 * 4000 :] = rng_m.normal(0.0, 0.4, size=(120 - t0) * 4000).astype(np.float32)

    spo2_base = ["97.0"] * 45 + ["87.0"] * 15 + ["96.0"] * 60
    spo2_mut = spo2_base[:t0] + ["NaN"] * 30 + ["75.0"] * 30

    sha_wb = _write_pcm16_wav(storage_root / "c/wav_base.wav", wav_base)
    sha_wm = _write_pcm16_wav(storage_root / "c/wav_mut.wav", wav_mut)
    sha_sb = _write_spo2_csv(storage_root / "c/spo2_base.csv", spo2_base)
    sha_sm = _write_spo2_csv(storage_root / "c/spo2_mut.csv", spo2_mut)

    with client:
        for tag, assets_b, assets_m in (
            (
                "multimodal",
                {"raw_audio_uri": "c/wav_base.wav", "raw_audio_sha256": sha_wb, "spo2_uri": "c/spo2_base.csv", "spo2_sha256": sha_sb},
                {"raw_audio_uri": "c/wav_mut.wav", "raw_audio_sha256": sha_wm, "spo2_uri": "c/spo2_mut.csv", "spo2_sha256": sha_sm},
            ),
            (
                "audio_only",
                {"raw_audio_uri": "c/wav_base.wav", "raw_audio_sha256": sha_wb},
                {"raw_audio_uri": "c/wav_mut.wav", "raw_audio_sha256": sha_wm},
            ),
            (
                "phys_only",
                {"spo2_uri": "c/spo2_base.csv", "spo2_sha256": sha_sb},
                {"spo2_uri": "c/spo2_mut.csv", "spo2_sha256": sha_sm},
            ),
        ):
            r_b = client.post(
                "/internal/v1/infer",
                headers={"X-Internal-Service-Token": tok},
                json={
                    "run_id": str(uuid.uuid4()),
                    "session_id": str(uuid.uuid4()),
                    "patient_pseudonym": "ADV_SIM_0003",
                    "cohort_origin": "SYNTHETIC_SIM",
                    "assets": assets_b,
                    "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                    "bundle_sha256": bundle_sha,
                    "output_npz_uri": f"c/{tag}_base.npz",
                },
            )
            r_m = client.post(
                "/internal/v1/infer",
                headers={"X-Internal-Service-Token": tok},
                json={
                    "run_id": str(uuid.uuid4()),
                    "session_id": str(uuid.uuid4()),
                    "patient_pseudonym": "ADV_SIM_0003",
                    "cohort_origin": "SYNTHETIC_SIM",
                    "assets": assets_m,
                    "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                    "bundle_sha256": bundle_sha,
                    "output_npz_uri": f"c/{tag}_mut.npz",
                },
            )
            assert r_b.status_code == 200 and r_m.status_code == 200
            with np.load(storage_root / f"c/{tag}_base.npz", allow_pickle=False) as zb, np.load(
                storage_root / f"c/{tag}_mut.npz", allow_pickle=False
            ) as zm:
                assert np.array_equal(zb["abstain_mask"][:t0], zm["abstain_mask"][:t0])
                diff = np.max(np.abs(zb["probs_abstain"][:t0] - zm["probs_abstain"][:t0]))
                assert float(diff) <= 1e-6, f"Prefix causality violated for {tag}: max_diff={diff}"


def test_15_scenario_stress_matrix_and_timeline_contract(tmp_path: Path) -> None:
    """M1-B2-06 (Gate B2-4): 15-scenario clinical degradation, abstention, determinism, and security suite."""
    client, tok, storage_root, bundle_sha, _ = _make_runnable_client(tmp_path)
    rng = np.random.default_rng(2026)
    n_sec = 90
    tone = _tone_wav(n_sec, seed=10)
    spo2_clean = ["97.0"] * n_sec
    sha_tone = _write_pcm16_wav(storage_root / "m/tone.wav", tone)
    sha_spo2 = _write_spo2_csv(storage_root / "m/spo2_clean.csv", spo2_clean)

    white_noise = rng.normal(0.0, 0.08, size=n_sec * 4000).astype(np.float32)
    sha_noise = _write_pcm16_wav(storage_root / "m/noise.wav", white_noise)

    clipped_8x = np.clip(tone * 40.0, -1.0, 1.0).astype(np.float32)
    sha_clip8 = _write_pcm16_wav(storage_root / "m/clip8.wav", clipped_8x)

    near85 = tone.copy()
    near85[::5] = 0.90  # > 0.5% near-85 peaks
    sha_near85 = _write_pcm16_wav(storage_root / "m/near85.wav", near85)

    part50 = tone.copy()
    part50[: 45 * 4000] = 0.0
    sha_part50 = _write_pcm16_wav(storage_root / "m/part50.wav", part50)

    spo2_all_nan = ["NaN"] * n_sec
    sha_all_nan = _write_spo2_csv(storage_root / "m/spo2_nan.csv", spo2_all_nan)

    spo2_gap = ["97.0"] * 30 + ["NaN"] * 30 + ["97.0"] * 30
    sha_spo2_gap = _write_spo2_csv(storage_root / "m/spo2_gap.csv", spo2_gap)

    tone_44k = _tone_wav(n_sec, sr=44100, seed=12)
    sha_44k = _write_pcm16_wav(storage_root / "m/tone44k.wav", tone_44k, sr_hz=44100)

    spo2_extreme = ["97.0"] * 30 + ["40.0", "105.0", "null", "na", "-"] * 6 + ["96.0"] * 30
    sha_extreme = _write_spo2_csv(storage_root / "m/spo2_ext.csv", spo2_extreme)

    def _run(name: str, assets: dict, *, regime: str = "MAXF1", slope: float = 1.0, intercept: float = 0.0) -> dict:
        resp = client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": str(uuid.uuid4()),
                "session_id": str(uuid.uuid4()),
                "patient_pseudonym": "ADV_SIM_0010",
                "cohort_origin": "SYNTHETIC_SIM",
                "assets": assets,
                "sync_slope": slope,
                "sync_intercept_s": intercept,
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": bundle_sha,
                "operating_regime": regime,
                "output_npz_uri": f"m/{name}.npz",
            },
        )
        assert resp.status_code == 200, f"Scenario {name} failed: {resp.text}"
        return resp.json()

    with client:
        # 1. Normal multimodal
        s1 = _run("01_normal", {"raw_audio_uri": "m/tone.wav", "raw_audio_sha256": sha_tone, "spo2_uri": "m/spo2_clean.csv", "spo2_sha256": sha_spo2})
        assert s1["valid_phys_pct"] == 100.0 and s1["effective_audio_pct"] > 95.0 and not s1["abstained_full"]

        # 2. White noise masked >= 99% under R6 with physiological fallback
        s2 = _run("02_noise_r6", {"raw_audio_uri": "m/noise.wav", "raw_audio_sha256": sha_noise, "spo2_uri": "m/spo2_clean.csv", "spo2_sha256": sha_spo2})
        assert s2["rule_masked_pct"] >= 99.0 and s2["effective_audio_pct"] == 0.0 and not s2["abstained_full"]

        # 3. Rail clipping >= 99% masked with physiological fallback
        s3 = _run("03_clip8_r6", {"raw_audio_uri": "m/clip8.wav", "raw_audio_sha256": sha_clip8, "spo2_uri": "m/spo2_clean.csv", "spo2_sha256": sha_spo2})
        assert s3["rule_masked_pct"] >= 99.0 and not s3["abstained_full"]

        # 4. Near-85 clipping masked under R6
        s4 = _run("04_near85", {"raw_audio_uri": "m/near85.wav", "raw_audio_sha256": sha_near85, "spo2_uri": "m/spo2_clean.csv", "spo2_sha256": sha_spo2})
        assert s4["rule_masked_pct"] >= 99.0

        # 5. Partial 50% audio dropout stays stable
        s5 = _run("05_part50", {"raw_audio_uri": "m/part50.wav", "raw_audio_sha256": sha_part50, "spo2_uri": "m/spo2_clean.csv", "spo2_sha256": sha_spo2})
        assert not s5["abstained_full"]

        # 6. 100% dual missingness -> all NaN in .npz and JSON null in timeline-slice (NEVER 0.5)
        s6 = _run("06_dual_miss_full", {"spo2_uri": "m/spo2_nan.csv", "spo2_sha256": sha_all_nan})
        assert s6["abstained_full"] is True and s6["n_seconds_abstained"] == n_sec and s6["predicted_events"] == []
        with np.load(storage_root / "m/06_dual_miss_full.npz", allow_pickle=False) as z6:
            assert np.all(z6["abstain_mask"]) and np.all(np.isnan(z6["probs_abstain"]))
        ts6 = client.post(
            "/internal/v1/timeline-slice",
            headers={"X-Internal-Service-Token": tok},
            json={"run_id": s6["run_id"], "npz_uri": s6["output_npz_uri"], "expected_npz_sha256": s6["output_npz_sha256"]},
        )
        assert ts6.status_code == 200
        assert all(p is None for p in ts6.json()["prob_1hz"])
        assert all(a is True for a in ts6.json()["abstain_mask"])

        # 7. White noise + partial SpO2 gap [30..60) -> dual-missing segment abstained (NaN / JSON null), rest falls back to SpO2
        s7 = _run("07_dual_miss_gap", {"raw_audio_uri": "m/noise.wav", "raw_audio_sha256": sha_noise, "spo2_uri": "m/spo2_gap.csv", "spo2_sha256": sha_spo2_gap})
        assert 30 <= s7["n_seconds_abstained"] < n_sec and not s7["abstained_full"]
        ts7 = client.post(
            "/internal/v1/timeline-slice",
            headers={"X-Internal-Service-Token": tok},
            json={"run_id": s7["run_id"], "npz_uri": s7["output_npz_uri"], "expected_npz_sha256": s7["output_npz_sha256"], "start_s": 30.0, "end_s": 60.0},
        )
        assert ts7.status_code == 200 and ts7.json()["n_points"] == 30
        assert all(p is None for p in ts7.json()["prob_1hz"])

        # 8. Audio-only fallback
        s8 = _run("08_aud_only", {"raw_audio_uri": "m/tone.wav", "raw_audio_sha256": sha_tone})
        assert s8["valid_phys_pct"] == 0.0 and s8["valid_audio_pct"] == 100.0 and not s8["abstained_full"]

        # 9. Phys-only fallback
        s9 = _run("09_phys_only", {"spo2_uri": "m/spo2_clean.csv", "spo2_sha256": sha_spo2})
        assert s9["valid_audio_pct"] == 0.0 and s9["valid_phys_pct"] == 100.0 and not s9["abstained_full"]

        # 10. 44.1 kHz causal clock-warp resampling (slope=1.0005, intercept=1.0 -> mapped_end_s=91.045s; P3-A preserves [90..91) audio)
        s10 = _run("10_resample44k", {"raw_audio_uri": "m/tone44k.wav", "raw_audio_sha256": sha_44k, "spo2_uri": "m/spo2_clean.csv", "spo2_sha256": sha_spo2}, slope=1.0005, intercept=1.0)
        assert s10["n_seconds_total"] == 91 and not s10["abstained_full"]

        # 11. Extreme out-of-range / non-finite CSV tokens safely masked
        s11 = _run("11_extreme_spo2", {"raw_audio_uri": "m/tone.wav", "raw_audio_sha256": sha_tone, "spo2_uri": "m/spo2_ext.csv", "spo2_sha256": sha_extreme})
        assert abs(s11["valid_phys_pct"] - (60.0 / 90.0) * 100.0) < 0.01

        # 12. Deterministic repeatability (same inputs -> 0.0 diff)
        s12a = _run("12a_rep", {"raw_audio_uri": "m/tone.wav", "raw_audio_sha256": sha_tone, "spo2_uri": "m/spo2_clean.csv", "spo2_sha256": sha_spo2})
        s12b = _run("12b_rep", {"raw_audio_uri": "m/tone.wav", "raw_audio_sha256": sha_tone, "spo2_uri": "m/spo2_clean.csv", "spo2_sha256": sha_spo2})
        with np.load(storage_root / "m/12a_rep.npz", allow_pickle=False) as za, np.load(storage_root / "m/12b_rep.npz", allow_pickle=False) as zb:
            assert np.array_equal(za["probs_abstain"], zb["probs_abstain"], equal_nan=True)
        assert s12a["predicted_events"] == s12b["predicted_events"]

        # 13. Operating regimes use consensus hysteresis thresholds
        r_params = {}
        for idx_r, reg in enumerate(("MAXF1", "FA_LE_10", "FA_LE_5", "FA_LE_5_CONSERVATIVE")):
            sr_i = _run(f"13_reg_{idx_r}", {"raw_audio_uri": "m/tone.wav", "raw_audio_sha256": sha_tone, "spo2_uri": "m/spo2_clean.csv", "spo2_sha256": sha_spo2}, regime=reg)
            r_params[reg] = sr_i["hysteresis_used"]["t_enter"]
        assert r_params["MAXF1"] <= r_params["FA_LE_10"] <= r_params["FA_LE_5"] <= r_params["FA_LE_5_CONSERVATIVE"]

        # 14. Security & DoS bounds: bundle SHA mismatch (409), asset tamper (500), traversal (400), huge CSV duration DoS (400)
        assert client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": str(uuid.uuid4()),
                "session_id": str(uuid.uuid4()),
                "patient_pseudonym": "ADV_SIM_0010",
                "cohort_origin": "SYNTHETIC_SIM",
                "assets": {"spo2_uri": "m/spo2_clean.csv", "spo2_sha256": sha_spo2},
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": "f" * 64,
                "output_npz_uri": "m/14_bad_bundle.npz",
            },
        ).status_code == 409
        assert client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": str(uuid.uuid4()),
                "session_id": str(uuid.uuid4()),
                "patient_pseudonym": "ADV_SIM_0010",
                "cohort_origin": "SYNTHETIC_SIM",
                "assets": {"spo2_uri": "m/spo2_clean.csv", "spo2_sha256": "0" * 64},
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": bundle_sha,
                "output_npz_uri": "m/14_tamper.npz",
            },
        ).status_code == 500
        assert client.post(
            "/internal/v1/timeline-slice",
            headers={"X-Internal-Service-Token": tok},
            json={"run_id": s1["run_id"], "npz_uri": "../escape.npz", "expected_npz_sha256": s1["output_npz_sha256"]},
        ).status_code == 400

        huge_csv_path = storage_root / "m/huge_ts.csv"
        huge_csv_path.write_text("t_rel_s,spo2_pct\n0,97.0\n1000000000,97.0\n", encoding="utf-8")
        huge_sha = compute_file_sha256(huge_csv_path)
        r_huge = client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": str(uuid.uuid4()),
                "session_id": str(uuid.uuid4()),
                "patient_pseudonym": "ADV_SIM_0010",
                "cohort_origin": "SYNTHETIC_SIM",
                "assets": {"spo2_uri": "m/huge_ts.csv", "spo2_sha256": huge_sha},
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": bundle_sha,
                "output_npz_uri": "m/14_huge.npz",
            },
        )
        assert r_huge.status_code == 400
        assert r_huge.json()["error_code"] == "INVALID_CSV_DURATION"

        # Fractional CSV causality: 0.6s maps strictly forward to index ceil(0.6)=1, never backward to t=0 or dropped
        frac_csv_path = storage_root / "m/frac.csv"
        frac_csv_path.write_text("t_rel_s,spo2_pct\n0.0,97.0\n0.6,86.0\n", encoding="utf-8")
        frac_sha = compute_file_sha256(frac_csv_path)
        r_frac = client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": str(uuid.uuid4()),
                "session_id": str(uuid.uuid4()),
                "patient_pseudonym": "ADV_SIM_0010",
                "cohort_origin": "SYNTHETIC_SIM",
                "assets": {"spo2_uri": "m/frac.csv", "spo2_sha256": frac_sha},
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": bundle_sha,
                "output_npz_uri": "m/14_frac.npz",
            },
        )
        assert r_frac.status_code == 200 and r_frac.json()["n_seconds_total"] == 2
        with np.load(storage_root / "m/14_frac.npz", allow_pickle=False) as zf:
            assert float(zf["spo2_1hz"][0]) == 97.0 and float(zf["spo2_1hz"][1]) == 86.0

        # 15. .npz schema verification (8 keys, allow_pickle=False, exact SHA-256)
        npz_path = storage_root / s1["output_npz_uri"]
        assert compute_file_sha256(npz_path) == s1["output_npz_sha256"]
        with np.load(npz_path, allow_pickle=False) as z1:
            assert set(z1.files) == {
                "t_rel_s",
                "spo2_1hz",
                "probs_abstain",
                "abstain_mask",
                "gate_phys",
                "gate_audio",
                "phys_mask_effective",
                "audio_mask_effective",
            }
            assert np.all(np.isfinite(z1["probs_abstain"][~z1["abstain_mask"]]))

        # C-02: MESA cohort hold must fail closed on direct internal inference requests
        r_mesa = client.post(
            "/internal/v1/infer",
            headers={"X-Internal-Service-Token": tok},
            json={
                "run_id": str(uuid.uuid4()),
                "session_id": str(uuid.uuid4()),
                "patient_pseudonym": "ADV_MESA_0001",
                "cohort_origin": "MESA",
                "assets": {"spo2_uri": "m/frac.csv", "spo2_sha256": frac_sha},
                "model_tag": "P6B_Hardened6B_DualPath_PlattCal_v1",
                "bundle_sha256": bundle_sha,
                "output_npz_uri": "m/16_mesa_hold.npz",
            },
        )
        assert r_mesa.status_code == 400
        assert r_mesa.json()["error_code"] == "COHORT_ON_HOLD"
