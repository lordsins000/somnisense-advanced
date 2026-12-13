"""Deterministic M1-B1 runtime bundle builder and checksum verifier.

Reads immutable research outputs on I:\\SOMNISENSE_ADVANCED_DATA\\experiment_outputs\\ (read-only),
copies approved files cleanly into I:\\SOMNISENSE_ADVANCED_DATA\\runtime_bundles\\<bundle_id>\\,
verifies every SHA-256 byte-for-byte, and writes bundle_manifest.json with active_for_research=false.
"""

from __future__ import annotations

import json
import shutil
import sys
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

import numpy as np
import scipy
import sklearn
import soundfile
import torch

from somnisense_advanced.features.audio_quality_phase6b import PHASE6B_QC_TEMPORAL_SUPPORT_S
from somnisense_advanced.models.multimodal_fusion import FUSION_QC_COLUMNS
from somnisense_inference.bundle import compute_bundle_commitment_sha256, verify_runtime_bundle
from somnisense_inference.quality_audit import RULE_PROFILE_KWARGS
from somnisense_inference.security import compute_file_sha256

BUNDLE_ID = "P6B_Hardened6B_DualPath_PlattCal_v1"


def build_bundle(
    *,
    experiment_root: Path = Path(r"I:\SOMNISENSE_ADVANCED_DATA\experiment_outputs"),
    manifests_root: Path = Path(r"I:\SOMNISENSE_ADVANCED_DATA\manifests"),
    bundles_root: Path = Path(r"I:\SOMNISENSE_ADVANCED_DATA\runtime_bundles"),
    bundle_id: str = BUNDLE_ID,
) -> Path:
    bundle_dir = bundles_root / bundle_id
    artifacts_dir = bundle_dir / "artifacts"
    artifacts_dir.mkdir(parents=True, exist_ok=True)

    splits = json.loads((manifests_root / "phase5d_nested_splits.json").read_text(encoding="utf-8"))
    cal_man = json.loads((manifests_root / "phase6b_calibration_manifest.json").read_text(encoding="utf-8"))
    p4b_meta = json.loads(
        (experiment_root / "phase5b01/frozen_source_models/P4B-02/frozen_model_manifest.json").read_text(
            encoding="utf-8"
        )
    )

    copy_specs: list[tuple[Path, str, str]] = [
        (
            experiment_root / "phase5b01/frozen_source_models/P4B-02/frozen_model_manifest.json",
            "artifacts/p4b02/frozen_model_manifest.json",
            "physiology_manifest",
        ),
        (
            experiment_root / "phase5b01/frozen_source_models/P4B-02/model_weights.pt",
            "artifacts/p4b02/model_weights.pt",
            "physiology_weights",
        ),
        (
            experiment_root / "phase6b/checkpoints/hyst_platt_maxf1.json",
            "artifacts/hyst_platt_maxf1.json",
            "apsaa_oof_hysteresis_reference",
        ),
    ]

    for k in range(4):
        copy_specs.extend(
            [
                (
                    experiment_root / f"phase6a/checkpoints/fold_{k}/audio_mel_cnn.pt",
                    f"artifacts/fold_{k}/audio_mel_cnn.pt",
                    f"fold_{k}_audio_weights",
                ),
                (
                    experiment_root / f"phase6a/checkpoints/fold_{k}/audio_norm_and_cal.json",
                    f"artifacts/fold_{k}/audio_norm_and_cal.json",
                    f"fold_{k}_audio_norm_and_cal",
                ),
                (
                    experiment_root / f"phase6a/checkpoints/fold_{k}/bounded_gate_weights.pt",
                    f"artifacts/fold_{k}/bounded_gate_weights.pt",
                    f"fold_{k}_bounded_gate_weights",
                ),
                (
                    experiment_root / f"phase6a/checkpoints/fold_{k}/dual_path_boundary_weights.pt",
                    f"artifacts/fold_{k}/dual_path_boundary_weights.pt",
                    f"fold_{k}_dual_path_weights",
                ),
                (
                    experiment_root / f"phase6a/checkpoints/fold_{k}/fusion_checkpoint_meta.json",
                    f"artifacts/fold_{k}/fusion_checkpoint_meta.json",
                    f"fold_{k}_fusion_meta",
                ),
                (
                    experiment_root / f"phase6b/checkpoints/fold_{k}/calibrator_platt.json",
                    f"artifacts/fold_{k}/calibrator_platt.json",
                    f"fold_{k}_calibrator_platt",
                ),
            ]
        )

    artifact_records: list[dict[str, Any]] = []
    for src, rel_dst, role in copy_specs:
        if not src.exists() or src.is_symlink():
            raise RuntimeError(f"Invalid or missing source artifact: {src}")
        src_sha = compute_file_sha256(src)
        dst = bundle_dir / rel_dst
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src, dst)
        dst_sha = compute_file_sha256(dst)
        if src_sha != dst_sha:
            raise RuntimeError(f"Checksum divergence after copying {src} -> {dst}")
        artifact_records.append(
            {
                "role": role,
                "relative_path": rel_dst,
                "byte_size": int(dst.stat().st_size),
                "sha256": dst_sha,
                "source_reference": str(src.relative_to(experiment_root)).replace("\\", "/"),
            }
        )

    fold_pipelines: list[dict[str, Any]] = []
    outer_folds = splits["outer_folds"]
    for k in range(4):
        cal_json = json.loads((bundle_dir / f"artifacts/fold_{k}/calibrator_platt.json").read_text(encoding="utf-8"))
        anc_json = json.loads((bundle_dir / f"artifacts/fold_{k}/audio_norm_and_cal.json").read_text(encoding="utf-8"))
        fmeta = json.loads((bundle_dir / f"artifacts/fold_{k}/fusion_checkpoint_meta.json").read_text(encoding="utf-8"))
        fold_pipelines.append(
            {
                "fold": k,
                "n_train_apsaa": len(outer_folds[k]["train_pids"]),
                "n_test_apsaa": len(outer_folds[k]["test_pids"]),
                "test_apsaa_pids": outer_folds[k]["test_pids"],
                "audio_weights_path": f"artifacts/fold_{k}/audio_mel_cnn.pt",
                "audio_norm_and_cal_path": f"artifacts/fold_{k}/audio_norm_and_cal.json",
                "audio_platt_slope": float(anc_json["platt_slope"]),
                "audio_platt_intercept": float(anc_json["platt_intercept"]),
                "bounded_gate_weights_path": f"artifacts/fold_{k}/bounded_gate_weights.pt",
                "dual_path_weights_path": f"artifacts/fold_{k}/dual_path_boundary_weights.pt",
                "fusion_meta_path": f"artifacts/fold_{k}/fusion_checkpoint_meta.json",
                "g_max": float(fmeta["g_max"]),
                "clip_threshold": float(fmeta["clip_threshold"]),
                "delta_max": float(fmeta["delta_max"]),
                "calibrator_path": f"artifacts/fold_{k}/calibrator_platt.json",
                "calibrator_kind": str(cal_json["payload"]["kind"]),
                "calibrator_slope": float(cal_json["payload"]["slope"]),
                "calibrator_intercept": float(cal_json["payload"]["intercept"]),
                "calibrator_payload_sha256": str(cal_json["payload_sha256"]),
            }
        )

    regimes_summary: dict[str, Any] = {}
    for rname, api_name in (
        ("maxf1", "MAXF1"),
        ("fa_le_10", "FA_LE_10"),
        ("fa_le_5", "FA_LE_5"),
        ("fa_le_5_conservative", "FA_LE_5_CONSERVATIVE"),
    ):
        rdata = cal_man["calibrated_evaluation"]["platt"]["regimes"][rname]
        ev30 = rdata["event_level"]["by_iou"]["iou_0.3"]
        regimes_summary[api_name] = {
            "apsaa_oof_event_f1_iou03": ev30["event_f1"],
            "apsaa_oof_fa_per_hour_iou03": ev30["false_alarms_per_hour"],
            "apsaa_oof_hysteresis_source": "artifacts/hyst_platt_maxf1.json" if api_name == "MAXF1" else "manifests/phase6b_calibration_manifest.json",
            "validated_for_unseen_runtime": False,
        }

    bundle_sha256 = compute_bundle_commitment_sha256(artifact_records)

    manifest: dict[str, Any] = {
        "schema_version": "1.0.0",
        "bundle_id": bundle_id,
        "bundle_version": "1.0.0",
        "created_at_utc": datetime.now(timezone.utc).isoformat(),
        "qualification_status": "M1B1_SPECIFIED_PENDING_M1B2_PARITY",
        "active_for_research": False,
        "runtime_inference_enabled": False,
        "architecture": "CausalCNN1D+CausalAudioMelCNN1D+BoundedQualityGateFusion+DualPathBoundaryFusion+FittedCalibrator6B(platt)",
        "source_models": {
            "physiology": {
                "model_id": "P4B-02",
                "source_cohort": p4b_meta["training_metadata"]["source_cohort"],
                "n_source_patients": p4b_meta["training_metadata"]["n_source_patients"],
                "arch": p4b_meta["arch"],
                "in_channels": p4b_meta["in_channels"],
                "hidden_channels": p4b_meta["hidden_channels"],
                "n_params": p4b_meta["n_params"],
            },
            "multimodal_fusion": {
                "cohort": "APSAA v2.0",
                "n_eligible_patients": splits["n_eligible_patients"],
                "excluded_patients": splits["excluded_patients"],
                "outer_folds": 4,
                "checkpoints_origin": "phase6a/checkpoints + phase6b/checkpoints",
            },
        },
        "preprocessing_version": "phase6b_causal_1hz_4hz_v1",
        "physiological_input": {
            "sample_rate_hz": 1.0,
            "channels": ["spo2_z", "spo2_valid_mask"],
            "scaler_stats": p4b_meta["scaler_stats"],
            "manifest_path": "artifacts/p4b02/frozen_model_manifest.json",
            "weights_path": "artifacts/p4b02/model_weights.pt",
        },
        "audio_input": {
            "format": "PCM16_LE_WAV",
            "channels": 1,
            "canonical_sample_rate_hz": 4000,
            "subframe_s": 0.25,
            "n_mels": 40,
            "f_min_hz": 40.0,
            "f_max_hz": 1900.0,
            "receptive_field_s": 60.25,
        },
        "fusion_qc_columns": list(FUSION_QC_COLUMNS),
        "fusion_qc_source_mapping": {
            "qc_clip_frac_30s": "qc6b_clip_frac_30s_rail",
            "qc_zero_frac_30s": "qc6b_zero_frac_30s",
            "qc_silent_frac_30s": "qc6b_silent_frac_30s",
            "qc_abrupt_jump_frac_30s": "qc6b_abrupt_jump_frac_30s",
            "qc_valid_support_frac_30s": "qc6b_valid_support_frac_30s",
            "db_30s_iqr_proxy": "qc6b_db_iqr_30s",
            "spo2_causal_30s_valid_frac": "spo2_causal_30s_valid_frac",
        },
        "qc_24_feature_temporal_supports_s": PHASE6B_QC_TEMPORAL_SUPPORT_S,
        "quality_rule_profiles": RULE_PROFILE_KWARGS,
        "calibration_policy": {
            "method": "platt",
            "kind": "platt",
            "pairing": "strict_per_fold_inner_oof_calibrator",
            "calibrator_format": "pure_json_sha256_zero_pickle",
        },
        "aggregation_policy": {
            "apsaa_enrolled_subjects": "strict_outer_fold_oof_routing_only",
            "unseen_external_or_synthetic_subjects": "paired_4fold_calibrated_prob_mean_pending_validation",
            "forbid_weight_averaging": True,
            "forbid_cross_fold_calibrator_mixing": True,
        },
        "operating_regimes": regimes_summary,
        "sync_contract": {
            "supported": ["CONTRACT_A_RETROSPECTIVE"],
            "experimental_unvalidated": ["CONTRACT_B_LIVE_UNVALIDATED"],
        },
        "artifacts": artifact_records,
        "fold_pipelines": fold_pipelines,
        "bundle_sha256": bundle_sha256,
        "environment": {
            "python": sys.version.split()[0],
            "torch": torch.__version__,
            "numpy": np.__version__,
            "scipy": scipy.__version__,
            "scikit_learn": sklearn.__version__,
            "soundfile": soundfile.__version__,
            "allow_pickle": False,
            "weights_only": True,
        },
        "non_clinical_disclaimer": "NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY",
    }

    manifest_path = bundle_dir / "bundle_manifest.json"
    tmp_path = bundle_dir / "bundle_manifest.json.tmp"
    tmp_path.write_text(json.dumps(manifest, indent=2, allow_nan=False), encoding="utf-8")
    tmp_path.replace(manifest_path)

    # Verify full bundle end-to-end immediately after writing
    verified = verify_runtime_bundle(bundles_root, bundle_id)
    print(f"BUNDLE_BUILT: {verified.bundle_id} artifacts={verified.artifact_count} bundle_sha256={verified.bundle_sha256}")
    return manifest_path


if __name__ == "__main__":
    build_bundle()
