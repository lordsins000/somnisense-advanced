"""Strict causal 1 Hz physiological sequence preprocessing for Phase 4B."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Optional

import numpy as np

from somnisense_advanced.data.readers.sciencedb19070 import (
    AnnotationBundle,
    CanonicalSleepEpoch,
    PhysiologicalSeries,
    unwrap_psg_minus_record_start,
)
from somnisense_advanced.preprocessing.phys_pipeline import merge_intervals

STAGE_TO_CODE: dict[str, int] = {
    "W": 0,
    "N1": 1,
    "N2": 2,
    "N3": 3,
    "REM": 4,
    "UNKNOWN": 5,
}
CODE_TO_STAGE: dict[int, str] = {v: k for k, v in STAGE_TO_CODE.items()}


@dataclass(frozen=True)
class CausalPatientSequence:
    """Strict causal (0.0 s lookahead) 1 Hz per-patient sequence bundle."""

    patient_id: str
    t_abs_1hz: np.ndarray  # float64 [T]
    spo2_raw: np.ndarray  # float32 [T] (NaN where missing/artifact)
    spo2_mask: np.ndarray  # float32 [T] (1.0 valid, 0.0 missing)
    hr_raw: np.ndarray  # float32 [T]
    hr_mask: np.ndarray  # float32 [T]
    flow_mean_raw: Optional[np.ndarray]  # float32 [T] (causal 2-tap 1Hz)
    flow_rms_raw: Optional[np.ndarray]  # float32 [T] (causal 2-tap 1Hz RMS)
    flow_mask: Optional[np.ndarray]  # float32 [T]
    y_1hz: np.ndarray  # int8 [T]: 1=valid event, 0=clean non-event, -1=IGNORE
    stage_code_1hz: np.ndarray  # int8 [T]
    segment_id_1hz: np.ndarray  # int32 [T] (increments across SpO2 gaps > 60s)
    spo2_causal_30s_valid_frac: np.ndarray  # float32 [T]
    midnight_wrapped: bool


def _causal_trailing_valid_frac(mask: np.ndarray, window_len: int = 30) -> np.ndarray:
    """Compute strictly causal trailing fraction of valid samples in [t - window_len + 1, t]."""
    n = len(mask)
    if n == 0:
        return np.zeros(0, dtype=np.float32)
    csum = np.concatenate([[0.0], np.cumsum(mask.astype(np.float64))])
    idx = np.arange(n, dtype=np.int64)
    starts = np.maximum(0, idx - window_len + 1)
    counts = (idx - starts + 1).astype(np.float64)
    valid_sums = csum[idx + 1] - csum[starts]
    return (valid_sums / counts).astype(np.float32)


def _compute_segment_ids(spo2_mask: np.ndarray, max_gap_s: int = 60) -> np.ndarray:
    """Increment segment ID across prolonged (> max_gap_s) SpO2 gaps for state reset."""
    n = len(spo2_mask)
    seg_ids = np.zeros(n, dtype=np.int32)
    if n == 0:
        return seg_ids
    cur_seg = 0
    nan_run = 0
    seen_valid = False
    for i in range(n):
        if spo2_mask[i] > 0.5:
            if seen_valid and nan_run > max_gap_s:
                cur_seg += 1
            seen_valid = True
            nan_run = 0
        else:
            nan_run += 1
        seg_ids[i] = cur_seg
    return seg_ids


def _paint_intervals_1hz(
    t0_abs: float, n: int, merged_ivs: list[tuple[float, float]]
) -> np.ndarray:
    """Mark 1 Hz grid indices overlapping [iv_s, iv_e) intervals."""
    out = np.zeros(n, dtype=bool)
    for iv_s, iv_e in merged_ivs:
        i0 = max(0, int(np.floor(iv_s - t0_abs)))
        i1 = min(n, int(np.ceil(iv_e - t0_abs)))
        if i1 > i0:
            out[i0:i1] = True
    return out


def extract_causal_1hz_patient_sequence(
    *,
    patient_id: str,
    spo2: PhysiologicalSeries,
    hr: PhysiologicalSeries,
    annotations: AnnotationBundle,
    sleep_stages: Optional[list[CanonicalSleepEpoch]] = None,
    flow: Optional[PhysiologicalSeries] = None,
    min_spo2_30s_cov: float = 0.70,
    gap_reset_s: int = 60,
) -> CausalPatientSequence:
    """Build strictly causal 1 Hz arrays (zero future interpolation, zero zero-fill)."""
    n = len(spo2.values)
    if n == 0 or len(spo2.absolute_seconds) == 0:
        raise ValueError(f"Empty SpO2 series for patient {patient_id}")

    _, spo2_wrapped = unwrap_psg_minus_record_start(
        float(spo2.absolute_seconds[0]), annotations.record_start_abs_seconds
    )
    spo2_shift = 86400.0 if spo2_wrapped else 0.0
    t0_abs = float(spo2.absolute_seconds[0]) + spo2_shift
    t_abs = t0_abs + np.arange(n, dtype=np.float64)

    # Raw SpO2 with artifact masking -> NaN (never future-interpolated or zero-filled)
    s_raw = np.asarray(spo2.values, dtype=np.float64).copy()
    s_bad = np.isnan(s_raw) | (s_raw < 50.0) | (s_raw > 100.0)
    s_raw[s_bad] = np.nan
    s_mask = (~s_bad).astype(np.float32)

    # Raw HR aligned per-signal onto 1 Hz PSG clock with artifact masking
    h_raw = np.full(n, np.nan, dtype=np.float64)
    if len(hr.values) > 0 and len(hr.absolute_seconds) > 0:
        _, hr_wrapped = unwrap_psg_minus_record_start(
            float(hr.absolute_seconds[0]), annotations.record_start_abs_seconds
        )
        hr_shift = 86400.0 if hr_wrapped else 0.0
        h_vals = np.asarray(hr.values, dtype=np.float64).copy()
        h_vals[np.isnan(h_vals) | (h_vals < 25.0) | (h_vals > 220.0)] = np.nan
        h_idx = np.rint((hr.absolute_seconds + hr_shift) - t0_abs).astype(np.int64)
        valid_idx = (h_idx >= 0) & (h_idx < n)
        h_raw[h_idx[valid_idx]] = h_vals[valid_idx]
    h_mask = (~np.isnan(h_raw)).astype(np.float32)

    # Causal 2 Hz -> 1 Hz Flow_DR representation using ONLY [t-0.5, t] samples <= t
    flow_mean_raw: Optional[np.ndarray] = None
    flow_rms_raw: Optional[np.ndarray] = None
    flow_mask: Optional[np.ndarray] = None
    if flow is not None and len(flow.values) > 0 and len(flow.absolute_seconds) > 0:
        _, fl_wrapped = unwrap_psg_minus_record_start(
            float(flow.absolute_seconds[0]), annotations.record_start_abs_seconds
        )
        fl_shift = 86400.0 if fl_wrapped else 0.0
        f_vals = np.asarray(flow.values, dtype=np.float64).copy()
        f_vals[np.isnan(f_vals) | (f_vals < -1000.0) | (f_vals > 1000.0)] = np.nan
        grid_2hz = np.full(n * 2, np.nan, dtype=np.float64)
        fl_idx = np.rint(((flow.absolute_seconds + fl_shift) - t0_abs) * 2.0).astype(np.int64)
        f_valid = (fl_idx >= 0) & (fl_idx < n * 2)
        grid_2hz[fl_idx[f_valid]] = f_vals[f_valid]
        # Grid indices 2*k (at t) and 2*k-1 (at t-0.5): strictly <= t
        pairs = np.full((n, 2), np.nan, dtype=np.float64)
        pairs[:, 1] = grid_2hz[0 : 2 * n : 2]  # sample at t
        pairs[1:, 0] = grid_2hz[1 : 2 * n - 1 : 2]  # sample at t - 0.5
        both_ok = (~np.isnan(pairs[:, 0])) & (~np.isnan(pairs[:, 1]))
        flow_mean_raw = np.full(n, np.nan, dtype=np.float32)
        flow_rms_raw = np.full(n, np.nan, dtype=np.float32)
        valid_rows = np.where(both_ok)[0]
        if len(valid_rows) > 0:
            sub_p = pairs[valid_rows]
            flow_mean_raw[valid_rows] = np.mean(sub_p, axis=1).astype(np.float32)
            flow_rms_raw[valid_rows] = np.sqrt(np.mean(sub_p * sub_p, axis=1)).astype(np.float32)
        if np.isnan(flow_mean_raw[0]) and not np.isnan(pairs[0, 1]):
            flow_mean_raw[0] = np.float32(pairs[0, 1])
            flow_rms_raw[0] = np.float32(abs(pairs[0, 1]))
        flow_mask = (~np.isnan(flow_mean_raw)).astype(np.float32)

    # Targets: valid (>=10s) -> 1, sub-10s -> -1, coverage < threshold -> -1, clean -> 0
    valid_merged = merge_intervals(
        [(e.onset_abs_seconds, e.offset_abs_seconds) for e in annotations.events if not e.is_sub_10s]
    )
    sub10_merged = merge_intervals(
        [(e.onset_abs_seconds, e.offset_abs_seconds) for e in annotations.events if e.is_sub_10s]
    )
    pos_mask = _paint_intervals_1hz(t0_abs, n, valid_merged)
    sub10_mask = _paint_intervals_1hz(t0_abs, n, sub10_merged)
    spo2_30s_cov = _causal_trailing_valid_frac(s_mask, window_len=30)
    cov_ok = (spo2_30s_cov >= min_spo2_30s_cov) & (s_mask > 0.5)

    y_1hz = np.full(n, -1, dtype=np.int8)
    y_1hz[cov_ok & (~pos_mask) & (~sub10_mask)] = 0
    y_1hz[cov_ok & pos_mask] = 1

    # Sleep stage 1 Hz metadata strictly for post-hoc W/N1 false-alarm breakdown
    stage_code = np.full(n, STAGE_TO_CODE["UNKNOWN"], dtype=np.int8)
    if sleep_stages:
        _, st_wrapped = unwrap_psg_minus_record_start(
            float(sleep_stages[0].abs_seconds), annotations.record_start_abs_seconds
        )
        st_shift = 86400.0 if st_wrapped else 0.0
        for ep in sleep_stages:
            s_i = max(0, int(np.floor((ep.abs_seconds + st_shift) - t0_abs)))
            e_i = min(n, int(np.ceil((ep.abs_seconds + st_shift + 30.0) - t0_abs)))
            if e_i > s_i:
                code = STAGE_TO_CODE.get(ep.canonical_stage, STAGE_TO_CODE["UNKNOWN"])
                stage_code[s_i:e_i] = code

    seg_ids = _compute_segment_ids(s_mask, max_gap_s=gap_reset_s)

    return CausalPatientSequence(
        patient_id=patient_id,
        t_abs_1hz=t_abs,
        spo2_raw=s_raw.astype(np.float32),
        spo2_mask=s_mask,
        hr_raw=h_raw.astype(np.float32),
        hr_mask=h_mask,
        flow_mean_raw=flow_mean_raw,
        flow_rms_raw=flow_rms_raw,
        flow_mask=flow_mask,
        y_1hz=y_1hz,
        stage_code_1hz=stage_code,
        segment_id_1hz=seg_ids,
        spo2_causal_30s_valid_frac=spo2_30s_cov,
        midnight_wrapped=spo2_wrapped,
    )
