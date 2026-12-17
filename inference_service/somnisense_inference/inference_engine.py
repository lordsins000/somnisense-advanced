"""M1-B2 Full Runtime AI Inference Engine & Timeline Slicer (Strictly Causal, Zero Pickle)."""

from __future__ import annotations

import hashlib
import hmac
import json
import math
import os
import tempfile
import threading
from contextlib import nullcontext
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Optional

import numpy as np
import torch

from somnisense_advanced.evaluation.postprocessing import HysteresisConfig, reconstruct_events_from_1hz_probs
from somnisense_advanced.features.audio_causal import CausalAudioConfig, extract_causal_audio_features
from somnisense_advanced.features.audio_quality_phase6b import (
    evaluate_audio_quality_rule_mask,
    extract_causal_audio_quality_6b,
)
from somnisense_advanced.models.audio_baselines import CausalAudioMelCNN1D
from somnisense_advanced.models.calibration_phase6b import FittedCalibrator6B, load_phase6b_calibrator_json
from somnisense_advanced.models.causal_temporal import load_frozen_causal_artifact, predict_patient_sequence_causal
from somnisense_advanced.models.multimodal_fusion_phase6a import (
    FittedDualPathBoundaryFusion,
    load_phase6a_fusion_checkpoint,
)
from somnisense_advanced.preprocessing.causal_sequence import (
    CausalPatientSequence,
    _causal_trailing_valid_frac,
    _compute_segment_ids,
)
from somnisense_inference.audio_safety import (
    CANONICAL_SR_HZ,
    DEFAULT_MAX_AUDIO_MEMORY_BUDGET_MB,
    DEFAULT_MAX_PROCESSED_AUDIO_SAMPLES,
    DEFAULT_MIN_AUDIO_COVERAGE_RATIO_LONG,
    DEFAULT_MIN_SPO2_DENSITY_LONG_AUDIO,
    MAX_RECORDING_SECONDS,
    acquire_audio_memory_budget,
    bounded_resample_audio_onto_reference_1hz_timeline,
    validate_audio_resource_admission,
)
from somnisense_inference.bundle import load_verified_bundle_manifest
from somnisense_inference.gpu_admission import GpuFencingTracker, acquire_cuda_execution_slot
from somnisense_inference.quality_audit import (
    RULE_PROFILE_KWARGS,
    _read_and_validate_wav_header,
    _stream_summary_and_4khz_mono,
    build_1hz_causal_spo2_grid,
    read_spo2_csv_series,
)
from somnisense_inference.schemas import (
    HysteresisParamsDto,
    InferRequest,
    InferResponse,
    PredictedEventIntervalDto,
    TimelineSliceRequest,
    TimelineSliceResponse,
)
from somnisense_inference.security import (
    InternalSecurityError,
    compute_file_sha256,
    normalize_sha256,
    resolve_contained_path,
)

# Consensus HysteresisConfig per operating regime derived strictly from 4-fold inner-CV training evidence
# (never outer held-out APSAA test performance).
CONSENSUS_HYSTERESIS_BY_REGIME: dict[str, HysteresisConfig] = {
    "MAXF1": HysteresisConfig(smooth_s=1, t_enter=0.45, t_exit=0.30, merge_gap_s=5, min_dur_s=10.0),
    "FA_LE_10": HysteresisConfig(smooth_s=1, t_enter=0.50, t_exit=0.35, merge_gap_s=5, min_dur_s=10.0),
    "FA_LE_5": HysteresisConfig(smooth_s=1, t_enter=0.65, t_exit=0.50, merge_gap_s=5, min_dur_s=10.0),
    "FA_LE_5_CONSERVATIVE": HysteresisConfig(smooth_s=1, t_enter=0.70, t_exit=0.55, merge_gap_s=5, min_dur_s=10.0),
}

_FUSION_QC_AUDIO_COLS = (
    "qc6b_clip_frac_30s_rail",
    "qc6b_zero_frac_30s",
    "qc6b_silent_frac_30s",
    "qc6b_abrupt_jump_frac_30s",
    "qc6b_valid_support_frac_30s",
    "qc6b_db_iqr_30s",
)


@dataclass(frozen=True)
class _FoldLoadedArtifacts:
    fold: int
    test_apsaa_pids: frozenset[str]
    audio_model: CausalAudioMelCNN1D
    mel_mean: np.ndarray
    mel_std: np.ndarray
    audio_platt_slope: float
    audio_platt_intercept: float
    dual_fusion: FittedDualPathBoundaryFusion
    calibrator: FittedCalibrator6B
    calibrator_payload_sha256: str


@dataclass(frozen=True)
class _LoadedRuntimeBundle:
    bundle_sha256: str
    device: torch.device
    p4_model: Any
    p4_stats: dict[str, tuple[float, float]]
    folds: tuple[_FoldLoadedArtifacts, ...]
    apsaa_pid_to_fold: dict[str, int]
    excluded_apsaa_pids: frozenset[str]
    all_calibrators_commitment_sha256: str


class _BundleCache:
    """Thread-safe model cache keyed by (bundle_dir, verified bundle_sha256, device)."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._entries: dict[tuple[str, str, str], _LoadedRuntimeBundle] = {}

    def get_or_load(
        self,
        bundle_dir: Path,
        bundle_sha256: str,
        manifest: dict[str, Any],
        device: torch.device,
    ) -> _LoadedRuntimeBundle:
        key = (str(bundle_dir.resolve()), bundle_sha256.lower(), str(device))
        with self._lock:
            cached = self._entries.get(key)
            if cached is not None:
                return cached

            phys_in = manifest["physiological_input"]
            phys_meta_path = resolve_contained_path(
                bundle_dir, str(phys_in["manifest_path"]), must_exist=True, forbid_staging=True
            )
            phys_w_path = resolve_contained_path(
                bundle_dir, str(phys_in["weights_path"]), must_exist=True, forbid_staging=True
            )
            if phys_meta_path.parent != phys_w_path.parent:
                raise InternalSecurityError(500, "BUNDLE_PAIRING_MISMATCH", "P4B-02 manifest/weights directories diverge.")
            p4_model, p4_stats, _, _ = load_frozen_causal_artifact(phys_meta_path.parent, device=device)

            folds_list: list[_FoldLoadedArtifacts] = []
            pid_map: dict[str, int] = {}
            cal_hashes: list[str] = []

            for fcfg in manifest["fold_pipelines"]:
                k = int(fcfg["fold"])
                aud_norm_path = resolve_contained_path(
                    bundle_dir, str(fcfg["audio_norm_and_cal_path"]), must_exist=True, forbid_staging=True
                )
                aud_w_path = resolve_contained_path(
                    bundle_dir, str(fcfg["audio_weights_path"]), must_exist=True, forbid_staging=True
                )
                fus_meta_path = resolve_contained_path(
                    bundle_dir, str(fcfg["fusion_meta_path"]), must_exist=True, forbid_staging=True
                )
                gate_w_path = resolve_contained_path(
                    bundle_dir, str(fcfg["bounded_gate_weights_path"]), must_exist=True, forbid_staging=True
                )
                dual_w_path = resolve_contained_path(
                    bundle_dir, str(fcfg["dual_path_weights_path"]), must_exist=True, forbid_staging=True
                )
                cal_path = resolve_contained_path(
                    bundle_dir, str(fcfg["calibrator_path"]), must_exist=True, forbid_staging=True
                )
                if not (fus_meta_path.parent == gate_w_path.parent == dual_w_path.parent):
                    raise InternalSecurityError(500, "BUNDLE_PAIRING_MISMATCH", f"Fusion path mismatch on fold {k}.")

                norm_meta = json.loads(aud_norm_path.read_text(encoding="utf-8"))
                aud_net = CausalAudioMelCNN1D().to(device)
                aud_state = torch.load(aud_w_path, map_location=device, weights_only=True)
                aud_net.load_state_dict(aud_state)
                aud_net.eval()

                _, dual = load_phase6a_fusion_checkpoint(fus_meta_path.parent)
                cal = load_phase6b_calibrator_json(cal_path)
                c_sha = str(fcfg["calibrator_payload_sha256"]).lower()
                cal_hashes.append(c_sha)
                test_pids = frozenset(str(p) for p in fcfg.get("test_apsaa_pids", []))
                for pid in test_pids:
                    pid_map[pid] = k

                folds_list.append(
                    _FoldLoadedArtifacts(
                        fold=k,
                        test_apsaa_pids=test_pids,
                        audio_model=aud_net,
                        mel_mean=np.asarray(norm_meta["mel_mean"], dtype=np.float32),
                        mel_std=np.asarray(norm_meta["mel_std"], dtype=np.float32),
                        audio_platt_slope=float(norm_meta["platt_slope"]),
                        audio_platt_intercept=float(norm_meta["platt_intercept"]),
                        dual_fusion=dual,
                        calibrator=cal,
                        calibrator_payload_sha256=c_sha,
                    )
                )

            excl = frozenset(
                str(p)
                for p in manifest.get("source_models", {}).get("multimodal_fusion", {}).get("excluded_patients", [])
            )
            all_cal_sha = hashlib.sha256(
                json.dumps(cal_hashes, separators=(",", ":"), allow_nan=False).encode("utf-8")
            ).hexdigest()

            loaded = _LoadedRuntimeBundle(
                bundle_sha256=bundle_sha256.lower(),
                device=device,
                p4_model=p4_model,
                p4_stats=p4_stats,
                folds=tuple(folds_list),
                apsaa_pid_to_fold=pid_map,
                excluded_apsaa_pids=excl,
                all_calibrators_commitment_sha256=all_cal_sha,
            )
            self._entries[key] = loaded
            return loaded


_BUNDLE_CACHE = _BundleCache()


def _build_1hz_spo2_arrays(
    t_csv: np.ndarray, s_csv: np.ndarray
) -> tuple[np.ndarray, np.ndarray, np.ndarray, np.ndarray]:
    """Map strictly monotonic CSV timestamps causally onto bounded canonical 1 Hz [0..T-1] grid."""
    t_abs, spo2_raw, spo2_mask = build_1hz_causal_spo2_grid(t_csv, s_csv)
    spo2_cov30 = _causal_trailing_valid_frac(spo2_mask, window_len=30)
    return t_abs, spo2_raw, spo2_mask, spo2_cov30


def _build_dummy_seq_for_p4b02(patient_id: str, t_abs: np.ndarray, spo2_raw: np.ndarray, spo2_mask: np.ndarray, spo2_cov30: np.ndarray) -> CausalPatientSequence:
    n = len(spo2_raw)
    return CausalPatientSequence(
        patient_id=patient_id,
        t_abs_1hz=t_abs,
        spo2_raw=spo2_raw,
        spo2_mask=spo2_mask,
        hr_raw=np.full(n, np.nan, dtype=np.float32),
        hr_mask=np.zeros(n, dtype=np.float32),
        flow_mean_raw=None,
        flow_rms_raw=None,
        flow_mask=None,
        y_1hz=np.zeros(n, dtype=np.int8),
        stage_code_1hz=np.full(n, 5, dtype=np.int8),
        segment_id_1hz=_compute_segment_ids(spo2_mask, max_gap_s=60),
        spo2_causal_30s_valid_frac=spo2_cov30,
        midnight_wrapped=False,
    )


def _save_npz_atomic(storage_root: Path, output_npz_uri: str, arrays: dict[str, np.ndarray]) -> tuple[Path, str]:
    target = resolve_contained_path(storage_root, output_npz_uri, must_exist=False, forbid_staging=True)
    if not target.name.lower().endswith(".npz"):
        raise InternalSecurityError(400, "INVALID_NPZ_EXTENSION", "output_npz_uri must end with .npz.")
    target.parent.mkdir(parents=True, exist_ok=True)
    staging_dir = storage_root / ".staging"
    staging_dir.mkdir(parents=True, exist_ok=True)

    fd, tmp_name = tempfile.mkstemp(prefix="infer_", suffix=".npz.tmp", dir=str(staging_dir))
    os.close(fd)
    tmp_path = Path(tmp_name)
    try:
        with open(tmp_path, "wb") as fh:
            np.savez(fh, **arrays)
        expected_n = len(arrays["t_rel_s"])
        with np.load(tmp_path, allow_pickle=False) as loaded:
            if len(loaded["t_rel_s"]) != expected_n or len(loaded["probs_abstain"]) != expected_n:
                raise InternalSecurityError(500, "NPZ_VERIFICATION_FAILED", "Saved .npz length mismatch.")
        os.replace(tmp_path, target)
    finally:
        if tmp_path.exists():
            tmp_path.unlink(missing_ok=True)

    digest = compute_file_sha256(target)
    return target, digest


def run_runtime_inference(
    req: InferRequest,
    *,
    storage_root: Path,
    bundles_root: Path,
    active_bundle_id: str,
    max_wav_bytes: int,
    max_csv_bytes: int,
    max_processed_audio_samples: int = DEFAULT_MAX_PROCESSED_AUDIO_SAMPLES,
    max_audio_memory_budget_mb: int = DEFAULT_MAX_AUDIO_MEMORY_BUDGET_MB,
    min_audio_coverage_ratio_for_long_timeline: float = DEFAULT_MIN_AUDIO_COVERAGE_RATIO_LONG,
    min_spo2_density_for_long_audio: float = DEFAULT_MIN_SPO2_DENSITY_LONG_AUDIO,
    gpu_lease_token: Optional[str] = None,
    gpu_fencing_generation: Optional[int] = None,
    fencing_tracker: Optional[GpuFencingTracker] = None,
) -> InferResponse:
    """Execute full causal Phase 6B inference, calibration, consensus hysteresis, and .npz persistence."""
    if req.cohort_origin == "MESA":
        raise InternalSecurityError(
            400,
            "COHORT_ON_HOLD",
            "Cohort MESA is currently on hold under the active research dataset policy and cannot execute runtime inference.",
        )

    if req.sync_contract != "CONTRACT_A_RETROSPECTIVE":
        raise InternalSecurityError(
            400,
            "UNAPPROVED_SYNC_CONTRACT",
            f"Sync contract {req.sync_contract} is not approved for calibrated runtime inference.",
        )

    if req.assets.raw_audio_uri is None and req.assets.spo2_uri is None:
        raise InternalSecurityError(
            400, "NO_SENSOR_ASSETS", "At least one of raw_audio_uri or spo2_uri must be supplied."
        )

    summary, bundle_dir, manifest = load_verified_bundle_manifest(bundles_root, active_bundle_id)
    if not summary.runtime_inference_enabled:
        raise InternalSecurityError(
            501,
            "RUNTIME_BUNDLE_INACTIVE",
            "Runtime bundle inference is disabled until all M1-B2 qualification gates pass.",
        )
    if req.model_tag != summary.bundle_id:
        raise InternalSecurityError(
            400, "UNKNOWN_MODEL_TAG", f"Requested model_tag {req.model_tag!r} does not match active bundle {summary.bundle_id!r}."
        )
    req_bundle_sha = normalize_sha256(req.bundle_sha256, label="bundle_sha256")
    if not hmac.compare_digest(req_bundle_sha, summary.bundle_sha256.lower()):
        raise InternalSecurityError(
            409, "BUNDLE_SHA256_MISMATCH", "Request bundle_sha256 does not match verified runtime bundle commitment."
        )

    # Validate patient exclusion, APSAA cohort fold routing, and calibrator digest from manifest BEFORE
    # resolving files, computing resource admission, or loading PyTorch model checkpoints.
    excluded_apsaa_pids = frozenset(
        str(p) for p in manifest.get("source_models", {}).get("multimodal_fusion", {}).get("excluded_patients", [])
    )
    if req.patient_pseudonym in excluded_apsaa_pids:
        raise InternalSecurityError(
            400,
            "EXCLUDED_COHORT_SUBJECT",
            f"Subject {req.patient_pseudonym} was excluded during APSAA cohort quality gating.",
        )

    apsaa_pid_to_fold: dict[str, int] = {}
    fold_cal_shas: dict[int, str] = {}
    cal_hashes: list[str] = []
    for fcfg in manifest["fold_pipelines"]:
        fk = int(fcfg["fold"])
        c_sha = str(fcfg["calibrator_payload_sha256"]).lower()
        fold_cal_shas[fk] = c_sha
        cal_hashes.append(c_sha)
        for pid in fcfg.get("test_apsaa_pids", []):
            apsaa_pid_to_fold[str(pid)] = fk
    all_cal_sha = hashlib.sha256(
        json.dumps(cal_hashes, separators=(",", ":"), allow_nan=False).encode("utf-8")
    ).hexdigest()

    is_apsaa_enrolled = req.patient_pseudonym in apsaa_pid_to_fold
    if is_apsaa_enrolled:
        if req.cohort_origin != "APSAA_V2":
            raise InternalSecurityError(
                400, "COHORT_ROUTING_MISMATCH", "Enrolled APSAA pseudonym requires cohort_origin=APSAA_V2."
            )
        aggregation_policy = "strict_outer_fold_oof_routing_only"
        expected_cal_sha = fold_cal_shas[apsaa_pid_to_fold[req.patient_pseudonym]]
    else:
        aggregation_policy = "paired_4fold_calibrated_prob_mean"
        expected_cal_sha = all_cal_sha

    if req.calibrator_sha256 is not None:
        req_cal_sha = normalize_sha256(req.calibrator_sha256, label="calibrator_sha256")
        if is_apsaa_enrolled:
            allowed = (expected_cal_sha, all_cal_sha)
            if not any(hmac.compare_digest(req_cal_sha, d) for d in allowed):
                raise InternalSecurityError(409, "CALIBRATOR_SHA256_MISMATCH", "Calibrator SHA-256 mismatch for enrolled fold.")
        else:
            valid_digests = {all_cal_sha, *fold_cal_shas.values()}
            if not any(hmac.compare_digest(req_cal_sha, d) for d in valid_digests):
                raise InternalSecurityError(409, "CALIBRATOR_SHA256_MISMATCH", "Calibrator SHA-256 mismatch.")

    # Resolve & verify physical sensor files and lightweight headers BEFORE loading models or large PCM buffers
    t_csv = np.zeros(0, dtype=np.float64)
    s_csv = np.zeros(0, dtype=np.float32)
    n_spo2 = 0
    if req.assets.spo2_uri is not None:
        csv_path = resolve_contained_path(
            storage_root,
            req.assets.spo2_uri,
            must_exist=True,
            forbid_staging=True,
            expected_sha256=req.assets.spo2_sha256,
        )
        t_csv, s_csv, _ = read_spo2_csv_series(csv_path, max_bytes=max_csv_bytes)
        if len(t_csv) > 0:
            n_spo2 = max(1, int(math.ceil(float(t_csv[-1]))) + 1)
            if n_spo2 > MAX_RECORDING_SECONDS:
                raise InternalSecurityError(
                    400, "INVALID_CSV_DURATION", f"SpO2 1 Hz timeline exceeds {MAX_RECORDING_SECONDS}s maximum limit."
                )

    wav_path: Optional[Path] = None
    wav_hdr = None
    audio_est = None
    if req.assets.raw_audio_uri is not None:
        wav_path = resolve_contained_path(
            storage_root,
            req.assets.raw_audio_uri,
            must_exist=True,
            forbid_staging=True,
            expected_sha256=req.assets.raw_audio_sha256,
        )
        wav_hdr = _read_and_validate_wav_header(wav_path, req.assets.raw_audio_uri, max_wav_bytes)
        audio_est = validate_audio_resource_admission(
            wav_hdr,
            n_spo2=n_spo2,
            n_csv_rows=int(len(t_csv)),
            sync_slope=float(req.sync_slope),
            sync_intercept_s=float(req.sync_intercept_s),
            max_processed_audio_samples=max_processed_audio_samples,
            max_audio_memory_budget_mb=max_audio_memory_budget_mb,
            min_audio_coverage_ratio_for_long_timeline=min_audio_coverage_ratio_for_long_timeline,
            min_spo2_density_for_long_audio=min_spo2_density_for_long_audio,
        )

    lease_ctx = (
        acquire_audio_memory_budget(
            audio_est.est_audio_mem_bytes,
            max_audio_memory_budget_mb=max_audio_memory_budget_mb,
        )
        if audio_est is not None
        else nullcontext()
    )
    cuda_slot_ctx = acquire_cuda_execution_slot(
        run_id=str(req.run_id),
        gpu_lease_token=gpu_lease_token,
        gpu_fencing_generation=gpu_fencing_generation,
        fencing_tracker=fencing_tracker,
    )
    with cuda_slot_ctx:
        with lease_ctx:
            device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
            loaded = _BUNDLE_CACHE.get_or_load(bundle_dir, summary.bundle_sha256, manifest, device)
            folds_to_run = (loaded.folds[loaded.apsaa_pid_to_fold[req.patient_pseudonym]],) if is_apsaa_enrolled else loaded.folds

            pcm16_4k = np.zeros(0, dtype=np.int16)
            if wav_path is not None and wav_hdr is not None:
                _, pcm16_4k = _stream_summary_and_4khz_mono(wav_path, wav_hdr)

            # Determine canonical 1 Hz timeline [0..T-1] without silently truncating available audio
            audio_target_1hz = int(audio_est.n_target_1hz) if audio_est is not None else 0
            if len(t_csv) > 0:
                t_abs_spo2, spo2_raw_spo2, spo2_mask_spo2, spo2_cov30_spo2 = _build_1hz_spo2_arrays(t_csv, s_csv)
                n_spo2_1hz = len(t_abs_spo2)
                n_1hz = max(n_spo2_1hz, audio_target_1hz)
                if n_1hz > MAX_RECORDING_SECONDS:
                    raise InternalSecurityError(
                        400, "INVALID_AUDIO_DURATION", f"Timeline duration exceeds {MAX_RECORDING_SECONDS}s maximum limit."
                    )
                if n_1hz > n_spo2_1hz:
                    t_abs = np.arange(n_1hz, dtype=np.float64)
                    spo2_raw = np.full(n_1hz, np.nan, dtype=np.float32)
                    spo2_raw[:n_spo2_1hz] = spo2_raw_spo2
                    spo2_mask = np.zeros(n_1hz, dtype=np.float32)
                    spo2_mask[:n_spo2_1hz] = spo2_mask_spo2
                    spo2_cov30 = _causal_trailing_valid_frac(spo2_mask, window_len=30)
                else:
                    t_abs = t_abs_spo2
                    spo2_raw = spo2_raw_spo2
                    spo2_mask = spo2_mask_spo2
                    spo2_cov30 = spo2_cov30_spo2
                seq = _build_dummy_seq_for_p4b02(req.patient_pseudonym, t_abs, spo2_raw, spo2_mask, spo2_cov30)
                p_phys = predict_patient_sequence_causal(loaded.p4_model, seq, loaded.p4_stats, modality_mode="spo2_only", device=device)
            else:
                n_1hz = audio_target_1hz if audio_est is not None else max(1, int(len(pcm16_4k) // CANONICAL_SR_HZ))
                if n_1hz > MAX_RECORDING_SECONDS:
                    raise InternalSecurityError(
                        400, "INVALID_AUDIO_DURATION", f"Audio duration exceeds {MAX_RECORDING_SECONDS}s maximum limit."
                    )
                t_abs = np.arange(n_1hz, dtype=np.float64)
                spo2_raw = np.full(n_1hz, np.nan, dtype=np.float32)
                spo2_mask = np.zeros(n_1hz, dtype=np.float32)
                spo2_cov30 = np.zeros(n_1hz, dtype=np.float32)
                p_phys = np.full(n_1hz, 0.5, dtype=np.float32)

            # Causal audio preprocessing + Phase 6B quality assessment
            cfg_aud = CausalAudioConfig(sample_rate_hz=CANONICAL_SR_HZ, short_frame_s=2.0, primary_horizon_s=30.0)
            masked_reasons: list[str] = []
            n_valid_spo2 = int(np.sum(spo2_mask > 0.5))
            if n_valid_spo2 == 0:
                masked_reasons.append("spo2_unavailable_or_all_missing")
            elif n_valid_spo2 < n_1hz:
                masked_reasons.append("spo2_partial_coverage")
            if wav_path is not None and len(pcm16_4k) > 0:
                audio_4khz, avm_raw = bounded_resample_audio_onto_reference_1hz_timeline(
                    pcm16_4k,
                    sample_rate_hz=CANONICAL_SR_HZ,
                    n_target_1hz=n_1hz,
                    slope=float(req.sync_slope),
                    intercept_s=float(req.sync_intercept_s),
                )
                del pcm16_4k
                feat_5c = extract_causal_audio_features(audio_4khz, avm_raw, cfg=cfg_aud)
                mel_4hz = feat_5c.mel_4hz.astype(np.float32)
                del feat_5c
                q_6b = extract_causal_audio_quality_6b(audio_4khz, avm_raw, cfg=cfg_aud, include_mel_4hz=False)
                del audio_4khz
                fn_q = list(q_6b.feature_names)
                qc_audio = np.column_stack([q_6b.features_1hz[:, fn_q.index(c)] for c in _FUSION_QC_AUDIO_COLS]).astype(np.float32)
                rule_kw = RULE_PROFILE_KWARGS[req.qc_rule_profile]
                rule_ok = evaluate_audio_quality_rule_mask(
                    q_6b.features_1hz,
                    q_6b.feature_names,
                    **rule_kw,
                )
                raw_aud_bool = avm_raw > 0.5
                if req.apply_quality_safety_rules:
                    aud_mask_for_fusion = (avm_raw * rule_ok.astype(np.float32)).astype(np.float32)
                    if np.any(raw_aud_bool & (~rule_ok)):
                        for rk, rv in rule_kw.items():
                            if rv is None:
                                continue
                            sub_ok = evaluate_audio_quality_rule_mask(q_6b.features_1hz, q_6b.feature_names, **{rk: rv})
                            if np.any(raw_aud_bool & (~sub_ok)):
                                masked_reasons.append(f"{req.qc_rule_profile}:{rk}")
                else:
                    aud_mask_for_fusion = avm_raw.astype(np.float32)
                n_raw_aud = int(np.sum(raw_aud_bool))
                rule_masked_pct = (
                    100.0 * float(np.sum(raw_aud_bool & (~rule_ok))) / float(n_raw_aud)
                    if (n_raw_aud > 0 and req.apply_quality_safety_rules)
                    else 0.0
                )
            else:
                avm_raw = np.zeros(n_1hz, dtype=np.float32)
                aud_mask_for_fusion = np.zeros(n_1hz, dtype=np.float32)
                mel_4hz = None
                qc_audio = np.zeros((n_1hz, 6), dtype=np.float32)
                rule_masked_pct = 0.0
                masked_reasons.append("audio_stream_absent")

            qc_matrix = np.hstack([qc_audio, spo2_cov30[:, None]]).astype(np.float32)

            # Execute per-fold independent pipelines up to calibrated probability
            fold_probs_cal: list[np.ndarray] = []
            fold_abstain: list[np.ndarray] = []
            fold_gate_p: list[np.ndarray] = []
            fold_gate_a: list[np.ndarray] = []
            fold_phys_eff: list[np.ndarray] = []
            fold_aud_eff: list[np.ndarray] = []
            folds_executed: list[int] = []

            for f_art in folds_to_run:
                folds_executed.append(f_art.fold)
                if mel_4hz is not None:
                    nm = ((mel_4hz - f_art.mel_mean[None, :]) / f_art.mel_std[None, :]).T[None, :, :]
                    with torch.no_grad():
                        logits = f_art.audio_model(torch.from_numpy(nm).to(device)).squeeze(0).cpu().numpy().astype(np.float32)
                    z_aud = f_art.audio_platt_slope * logits + f_art.audio_platt_intercept
                    p_audio = (1.0 / (1.0 + np.exp(-np.clip(z_aud, -30.0, 30.0)))).astype(np.float32)
                else:
                    p_audio = np.full(n_1hz, 0.5, dtype=np.float32)

                dual_out = f_art.dual_fusion.predict_safe(
                    p_phys=p_phys,
                    p_audio=p_audio,
                    phys_mask=spo2_mask,
                    audio_mask=aud_mask_for_fusion,
                    qc_matrix=qc_matrix,
                )
                if req.calibration_mode == "CALIBRATED_TRAIN_ONLY":
                    p_cal = f_art.calibrator.transform(dual_out.probs_filled).astype(np.float32)
                else:
                    p_cal = dual_out.probs_filled.astype(np.float32)
                p_cal = np.where(dual_out.abstain_mask, np.nan, p_cal).astype(np.float32)

                fold_probs_cal.append(p_cal)
                fold_abstain.append(dual_out.abstain_mask.astype(bool))
                fold_gate_p.append(dual_out.gate_phys.astype(np.float32))
                fold_gate_a.append(dual_out.gate_audio.astype(np.float32))
                fold_phys_eff.append(dual_out.phys_mask_effective.astype(bool))
                fold_aud_eff.append(dual_out.audio_mask_effective.astype(bool))

            abstain_mask = np.logical_or.reduce(fold_abstain)
            phys_eff = np.logical_and.reduce(fold_phys_eff)
            aud_eff = np.logical_and.reduce(fold_aud_eff)
            gate_phys = np.mean(np.stack(fold_gate_p, axis=0), axis=0).astype(np.float32)
            gate_audio = np.mean(np.stack(fold_gate_a, axis=0), axis=0).astype(np.float32)

            valid_pred = ~abstain_mask
            probs_abstain = np.full(n_1hz, np.nan, dtype=np.float32)
            if np.any(valid_pred):
                mean_cal = np.mean(np.stack([p[valid_pred] for p in fold_probs_cal], axis=0), axis=0)
                probs_abstain[valid_pred] = np.clip(mean_cal, 1e-6, 1.0 - 1e-6).astype(np.float32)

            # Event reconstruction strictly ignoring abstained frames
            hyst_cfg = CONSENSUS_HYSTERESIS_BY_REGIME[req.operating_regime]
            probs_for_ev = np.where(valid_pred, probs_abstain, 0.0).astype(np.float32)
            intervals = reconstruct_events_from_1hz_probs(
                t_abs_1hz=t_abs,
                probs=probs_for_ev,
                cfg=hyst_cfg,
                valid_eval_mask=valid_pred,
            )

            ev_dtos: list[PredictedEventIntervalDto] = []
            for onset_s, offset_s in intervals:
                i0 = max(0, int(math.floor(onset_s)))
                i1 = min(n_1hz, max(i0 + 1, int(math.ceil(offset_s))))
                seg_valid = valid_pred[i0:i1]
                seg_probs = probs_abstain[i0:i1][seg_valid]
                if seg_probs.size == 0 or not np.all(np.isfinite(seg_probs)):
                    continue
                has_p = bool(np.any(phys_eff[i0:i1]))
                has_a = bool(np.any(aud_eff[i0:i1]))
                if has_p and has_a:
                    mode = "MULTIMODAL"
                elif has_p:
                    mode = "PHYS_ONLY"
                elif has_a:
                    mode = "AUDIO_ONLY"
                else:
                    mode = "ABSTAIN"
                ev_dtos.append(
                    PredictedEventIntervalDto(
                        onset_rel_s=round(float(onset_s), 3),
                        offset_rel_s=round(float(offset_s), 3),
                        duration_s=round(float(offset_s - onset_s), 3),
                        peak_prob=round(float(np.max(seg_probs)), 6),
                        mean_prob=round(float(np.mean(seg_probs)), 6),
                        modality_mode=mode,
                    )
                )

            # Persist output .npz atomically without pickle while reservation remains active
            npz_arrays = {
                "t_rel_s": t_abs.astype(np.float64),
                "spo2_1hz": spo2_raw.astype(np.float32),
                "probs_abstain": probs_abstain.astype(np.float32),
                "abstain_mask": abstain_mask.astype(bool),
                "gate_phys": gate_phys.astype(np.float32),
                "gate_audio": gate_audio.astype(np.float32),
                "phys_mask_effective": phys_eff.astype(bool),
                "audio_mask_effective": aud_eff.astype(bool),
            }
            _, npz_sha = _save_npz_atomic(storage_root, req.output_npz_uri, npz_arrays)

    n_abst = int(np.sum(abstain_mask))
    n_valid_sec = max(0, n_1hz - n_abst)
    ev_rate_hr = (float(len(ev_dtos)) / (float(n_valid_sec) / 3600.0)) if n_valid_sec > 0 else 0.0
    mean_gp = float(np.mean(gate_phys[valid_pred])) if np.any(valid_pred) else 0.0
    mean_ga = float(np.mean(gate_audio[valid_pred])) if np.any(valid_pred) else 0.0
    raw_max_ga = float(np.max(gate_audio)) if gate_audio.size > 0 else 0.0
    max_ga = raw_max_ga if math.isfinite(raw_max_ga) else 0.0
    return InferResponse(
        run_id=req.run_id,
        session_id=req.session_id,
        patient_pseudonym=req.patient_pseudonym,
        cohort_origin=req.cohort_origin,
        model_tag=req.model_tag,
        bundle_id=summary.bundle_id,
        bundle_sha256=summary.bundle_sha256,
        calibrator_sha256=expected_cal_sha if req.calibration_mode == "CALIBRATED_TRAIN_ONLY" else None,
        aggregation_policy=aggregation_policy,
        folds_executed=folds_executed,
        operating_regime=req.operating_regime,
        hysteresis_used=HysteresisParamsDto(
            smooth_s=hyst_cfg.smooth_s,
            t_enter=hyst_cfg.t_enter,
            t_exit=hyst_cfg.t_exit,
            merge_gap_s=hyst_cfg.merge_gap_s,
            min_dur_s=hyst_cfg.min_dur_s,
        ),
        calibration_mode=req.calibration_mode,
        qc_rule_profile=req.qc_rule_profile,
        apply_quality_safety_rules=req.apply_quality_safety_rules,
        sync_contract_used=req.sync_contract,
        output_npz_uri=req.output_npz_uri,
        output_npz_sha256=npz_sha,
        n_seconds_total=n_1hz,
        n_seconds_abstained=n_abst,
        abstained_full=(n_abst == n_1hz),
        abstain_pct=round(100.0 * float(n_abst) / float(n_1hz), 4),
        valid_phys_pct=round(100.0 * float(np.mean(spo2_mask > 0.5)), 4),
        valid_audio_pct=round(100.0 * float(np.mean(avm_raw > 0.5)), 4),
        effective_audio_pct=round(100.0 * float(np.mean(aud_eff)), 4),
        rule_masked_pct=round(float(rule_masked_pct), 4),
        mean_gate_phys=round(mean_gp, 6),
        mean_gate_audio=round(mean_ga, 6),
        max_gate_audio_observed=round(max_ga, 6),
        event_rate_per_valid_hour=round(ev_rate_hr, 4),
        hard_quality_masked_reasons=masked_reasons,
        predicted_events=ev_dtos,
    )


def slice_inference_npz(req: TimelineSliceRequest, *, storage_root: Path) -> TimelineSliceResponse:
    """Read contained SHA-256 verified inference .npz without pickle and map NaN/abstain cleanly to None (JSON null)."""
    npz_path = resolve_contained_path(
        storage_root,
        req.npz_uri,
        must_exist=True,
        forbid_staging=True,
        expected_sha256=req.expected_npz_sha256,
    )
    with np.load(npz_path, allow_pickle=False) as z:
        t_rel = z["t_rel_s"]
        spo2 = z["spo2_1hz"]
        probs = z["probs_abstain"]
        abst = z["abstain_mask"]
        gp = z["gate_phys"]
        ga = z["gate_audio"]
        peff = z["phys_mask_effective"]
        aeff = z["audio_mask_effective"]

        if len(t_rel) == 0:
            raise InternalSecurityError(400, "EMPTY_TIMELINE_NPZ", "Inference .npz contains 0 samples.")

        end_s = float(req.end_s) if req.end_s is not None else float(t_rel[-1]) + 1.0
        if end_s <= req.start_s:
            raise InternalSecurityError(400, "INVALID_TIME_RANGE", "end_s must be strictly greater than start_s.")

        sel = (t_rel >= req.start_s) & (t_rel < end_s)
        idx = np.flatnonzero(sel)[:: req.downsample_factor]

        t_slice = [round(float(t_rel[i]), 3) for i in idx]
        spo2_slice = [None if (not np.isfinite(spo2[i])) else round(float(spo2[i]), 4) for i in idx]
        prob_slice = [
            None if (bool(abst[i]) or not np.isfinite(probs[i])) else round(float(probs[i]), 6)
            for i in idx
        ]
        abst_slice = [bool(abst[i]) for i in idx]
        gp_slice = [round(float(gp[i]), 6) if np.isfinite(gp[i]) else 0.0 for i in idx]
        ga_slice = [round(float(ga[i]), 6) if np.isfinite(ga[i]) else 0.0 for i in idx]
        peff_slice = [bool(peff[i]) for i in idx]
        aeff_slice = [bool(aeff[i]) for i in idx]

    return TimelineSliceResponse(
        run_id=req.run_id,
        npz_uri=req.npz_uri,
        n_points=len(t_slice),
        start_s=float(req.start_s),
        end_s=float(end_s),
        downsample_factor=int(req.downsample_factor),
        t_rel_s=t_slice,
        spo2_1hz=spo2_slice,
        prob_1hz=prob_slice,
        abstain_mask=abst_slice,
        gate_phys=gp_slice,
        gate_audio=ga_slice,
        phys_mask_effective=peff_slice,
        audio_mask_effective=aeff_slice,
    )
