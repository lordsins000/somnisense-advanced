"""Strict finite-float Pydantic schemas for FastAPI /internal/v1 endpoints."""

from __future__ import annotations

import math
from typing import Any, Literal, Optional
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator

RESEARCH_DISCLAIMER = "NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY"


def _require_finite(v: float) -> float:
    if not math.isfinite(v):
        raise ValueError("Value must be finite (NaN/Infinity prohibited).")
    return float(v)


class StrictBaseModel(BaseModel):
    model_config = ConfigDict(extra="forbid", allow_inf_nan=False)


class BundleStatusDto(StrictBaseModel):
    bundle_id: str
    bundle_version: str
    bundle_sha256: Optional[str] = None
    qualification_status: str
    active_for_research: bool
    runtime_inference_enabled: bool
    artifact_count: int
    manifest_verified: bool
    verification_error: Optional[str] = None


class HealthResponse(StrictBaseModel):
    status: Literal["UP", "DEGRADED"]
    service: str = "somnisense-inference-service"
    milestone_stage: str = "M1-B2"
    python_version: str
    torch_version: str
    torch_device: str
    allow_pickle: bool = False
    inference_enabled: bool = False
    research_disclaimer: str = RESEARCH_DISCLAIMER
    runtime_bundle: BundleStatusDto


class QualityAuditRequest(StrictBaseModel):
    session_id: UUID
    audio_uri: Optional[str] = None
    audio_expected_sha256: Optional[str] = None
    spo2_uri: Optional[str] = None
    spo2_expected_sha256: Optional[str] = None
    sync_slope: float = Field(default=1.0, ge=0.1, le=10.0)
    sync_intercept_s: float = Field(default=0.0, ge=-172_800.0, le=172_800.0)
    qc_rule_profile: Literal[
        "R6_Composite_Hardened6B",
        "R7_Composite_Plus_FloorJump120s",
        "R0_Phase6A_Rail01",
    ] = "R6_Composite_Hardened6B"

    @field_validator("sync_slope", "sync_intercept_s")
    @classmethod
    def _validate_finite_sync(cls, v: float) -> float:
        return _require_finite(v)


class QuantileSummaryDto(StrictBaseModel):
    support_s: float
    p0: float
    p50: float
    p95: float
    p99: float
    p100: float

    @field_validator("support_s", "p0", "p50", "p95", "p99", "p100")
    @classmethod
    def _check_finite(cls, v: float) -> float:
        return _require_finite(v)


class QualityAuditResponse(StrictBaseModel):
    session_id: UUID
    qc_schema_version: str = "phase6b_qc_24_v1"
    qc_rule_profile: str
    audio_present: bool
    spo2_present: bool
    sample_rate_hz_input: Optional[int] = None
    sample_rate_hz_canonical: int = 4000
    n_seconds_audio: int
    n_seconds_spo2: int
    n_seconds_evaluated: int
    valid_audio_pct: float
    effective_audio_pct: float
    valid_spo2_pct: float
    clipped_masked_pct: float
    rule_masked_pct: float
    zero_pct: float
    silence_pct: float
    spectral_flatness_mean: float
    stream_quality_flag: str = "OK"
    sync_slope_used: float
    sync_intercept_s_used: float
    feature_quantiles: dict[str, QuantileSummaryDto]
    research_disclaimer: str = RESEARCH_DISCLAIMER


class InferAssetsDto(StrictBaseModel):
    raw_audio_uri: Optional[str] = None
    raw_audio_sha256: Optional[str] = None
    spo2_uri: Optional[str] = None
    spo2_sha256: Optional[str] = None

    @model_validator(mode="after")
    def _require_sha_when_uri_present(self) -> "InferAssetsDto":
        if self.raw_audio_uri is not None and (not self.raw_audio_sha256 or not self.raw_audio_sha256.strip()):
            raise ValueError("raw_audio_sha256 is required whenever raw_audio_uri is supplied.")
        if self.spo2_uri is not None and (not self.spo2_sha256 or not self.spo2_sha256.strip()):
            raise ValueError("spo2_sha256 is required whenever spo2_uri is supplied.")
        return self


class InferRequest(StrictBaseModel):
    run_id: UUID
    session_id: UUID
    patient_pseudonym: str
    cohort_origin: Literal[
        "APSAA_V2", "SCIENCEDB_19070", "MESA", "UCDDB", "OSASUD", "SYNTHETIC_SIM"
    ]
    assets: InferAssetsDto
    sync_contract: Literal[
        "CONTRACT_A_RETROSPECTIVE",
        "CONTRACT_B_STREAMING",
        "CONTRACT_B_LIVE_UNVALIDATED",
        "UNSYNCHRONIZED",
    ] = "CONTRACT_A_RETROSPECTIVE"
    sync_slope: float = Field(default=1.0, ge=0.1, le=10.0)
    sync_intercept_s: float = Field(default=0.0, ge=-172_800.0, le=172_800.0)
    model_tag: str
    bundle_sha256: str
    calibrator_sha256: Optional[str] = None
    qc_rule_profile: Literal[
        "R6_Composite_Hardened6B",
        "R7_Composite_Plus_FloorJump120s",
        "R0_Phase6A_Rail01",
    ] = "R6_Composite_Hardened6B"
    apply_quality_safety_rules: bool = True
    operating_regime: Literal["MAXF1", "FA_LE_10", "FA_LE_5", "FA_LE_5_CONSERVATIVE"] = (
        "MAXF1"
    )
    calibration_mode: Literal["CALIBRATED_TRAIN_ONLY", "UNCALIBRATED_RAW"] = (
        "CALIBRATED_TRAIN_ONLY"
    )
    output_npz_uri: str

    @field_validator("sync_slope", "sync_intercept_s")
    @classmethod
    def _validate_finite_infer_sync(cls, v: float) -> float:
        return _require_finite(v)


class PredictedEventIntervalDto(StrictBaseModel):
    onset_rel_s: float
    offset_rel_s: float
    duration_s: float
    peak_prob: float
    mean_prob: float
    modality_mode: Literal["MULTIMODAL", "PHYS_ONLY", "AUDIO_ONLY", "ABSTAIN"]

    @field_validator("onset_rel_s", "offset_rel_s", "duration_s", "peak_prob", "mean_prob")
    @classmethod
    def _check_finite_ev(cls, v: float) -> float:
        return _require_finite(v)


class HysteresisParamsDto(StrictBaseModel):
    smooth_s: int
    t_enter: float
    t_exit: float
    merge_gap_s: int
    min_dur_s: float

    @field_validator("t_enter", "t_exit", "min_dur_s")
    @classmethod
    def _check_finite_h(cls, v: float) -> float:
        return _require_finite(v)


class InferResponse(StrictBaseModel):
    run_id: UUID
    session_id: UUID
    patient_pseudonym: str
    cohort_origin: str
    model_tag: str
    bundle_id: str
    bundle_sha256: str
    calibrator_sha256: Optional[str] = None
    aggregation_policy: Literal[
        "strict_outer_fold_oof_routing_only", "paired_4fold_calibrated_prob_mean"
    ]
    folds_executed: list[int]
    operating_regime: str
    hysteresis_used: HysteresisParamsDto
    calibration_mode: str
    qc_rule_profile: str
    apply_quality_safety_rules: bool
    sync_contract_used: str
    output_npz_uri: str
    output_npz_sha256: str
    n_seconds_total: int
    n_seconds_abstained: int
    abstained_full: bool
    abstain_pct: float
    valid_phys_pct: float
    valid_audio_pct: float
    effective_audio_pct: float
    rule_masked_pct: float
    mean_gate_phys: float
    mean_gate_audio: float
    max_gate_audio_observed: float
    event_rate_per_valid_hour: float
    hard_quality_masked_reasons: list[str]
    predicted_events: list[PredictedEventIntervalDto]
    research_disclaimer: str = RESEARCH_DISCLAIMER

    @field_validator(
        "abstain_pct",
        "valid_phys_pct",
        "valid_audio_pct",
        "effective_audio_pct",
        "rule_masked_pct",
        "mean_gate_phys",
        "mean_gate_audio",
        "max_gate_audio_observed",
        "event_rate_per_valid_hour",
    )
    @classmethod
    def _check_finite_pct(cls, v: float) -> float:
        return _require_finite(v)


class TimelineSliceRequest(StrictBaseModel):
    run_id: UUID
    npz_uri: str
    expected_npz_sha256: str
    start_s: float = Field(default=0.0, ge=0.0)
    end_s: Optional[float] = Field(default=None, gt=0.0)
    downsample_factor: int = Field(default=1, ge=1, le=60)

    @field_validator("start_s")
    @classmethod
    def _check_start_finite(cls, v: float) -> float:
        return _require_finite(v)

    @field_validator("end_s")
    @classmethod
    def _check_end_finite(cls, v: Optional[float]) -> Optional[float]:
        return _require_finite(v) if v is not None else None


class TimelineSliceResponse(StrictBaseModel):
    run_id: UUID
    npz_uri: str
    n_points: int
    start_s: float
    end_s: float
    downsample_factor: int
    t_rel_s: list[float]
    spo2_1hz: list[Optional[float]]
    prob_1hz: list[Optional[float]]
    abstain_mask: list[bool]
    gate_phys: list[float]
    gate_audio: list[float]
    phys_mask_effective: list[bool]
    audio_mask_effective: list[bool]
    research_disclaimer: str = RESEARCH_DISCLAIMER


class ErrorResponse(StrictBaseModel):
    error_code: str
    detail: str
    request_id: str
    research_disclaimer: str = RESEARCH_DISCLAIMER
