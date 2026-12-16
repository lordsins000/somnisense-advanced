"""Causal physiological feature extraction (SpO2, HR, and optional Flow_DR ablation)."""

from __future__ import annotations

from typing import Optional

import numpy as np

from somnisense_advanced.data.readers.sciencedb19070 import (
    AnnotationBundle,
    CanonicalSleepEpoch,
    PhysiologicalSeries,
    unwrap_psg_minus_record_start,
)
from somnisense_advanced.preprocessing.phys_pipeline import (
    SignalQualityReport,
    assign_window_target,
    merge_intervals,
    preprocess_physiological_series,
    window_dominant_sleep_stage,
)

SPO2_FEATURES: tuple[str, ...] = (
    "spo2_mean",
    "spo2_std",
    "spo2_min",
    "spo2_max",
    "spo2_range",
    "spo2_slope_bps",
    "spo2_baseline_mean",
    "spo2_baseline_p95",
    "spo2_drop_from_baseline",
    "spo2_drop_mean_diff",
    "spo2_ext_min",
    "spo2_ext_drop",
    "spo2_ext_slope",
    "spo2_time_below_90_frac",
    "spo2_raw_valid_frac",
    "spo2_valid_frac",
)

HR_FEATURES: tuple[str, ...] = (
    "hr_mean",
    "hr_std",
    "hr_min",
    "hr_max",
    "hr_range",
    "hr_slope_bps",
    "hr_baseline_mean",
    "hr_baseline_std",
    "hr_delta_from_baseline",
    "hr_surge_from_baseline",
    "hr_ext_std",
    "hr_ext_range",
    "hr_raw_valid_frac",
    "hr_valid_frac",
    "hr_available",
)

FLOW_FEATURES: tuple[str, ...] = (
    "flow_abs_mean",
    "flow_abs_std",
    "flow_rms",
    "flow_p90",
    "flow_p10_abs",
    "flow_baseline_rms",
    "flow_rms_ratio_to_baseline",
    "flow_reduction_frac",
    "flow_valid_frac",
)


def _linear_slope(values: np.ndarray, dt_s: float) -> float:
    valid = ~np.isnan(values)
    if int(np.sum(valid)) < 3:
        return np.nan
    x = np.nonzero(valid)[0].astype(np.float64) * dt_s
    y = values[valid]
    x_c = x - np.mean(x)
    denom = float(np.dot(x_c, x_c))
    if denom <= 1e-12:
        return 0.0
    return float(np.dot(x_c, y - np.mean(y)) / denom)


def _safe_nan_stat(arr: np.ndarray, fn: str) -> float:
    valid = arr[~np.isnan(arr)]
    if len(valid) == 0:
        return np.nan
    if fn == "mean":
        return float(np.mean(valid))
    if fn == "std":
        return float(np.std(valid))
    if fn == "min":
        return float(np.min(valid))
    if fn == "max":
        return float(np.max(valid))
    if fn == "p95":
        return float(np.percentile(valid, 95.0))
    if fn == "p90":
        return float(np.percentile(valid, 90.0))
    if fn == "p10":
        return float(np.percentile(valid, 10.0))
    if fn == "rms":
        return float(np.sqrt(np.mean(valid * valid)))
    raise ValueError(f"Unknown stat fn={fn}")


def extract_patient_physiological_windows(
    *,
    patient_id: str,
    spo2: PhysiologicalSeries,
    hr: PhysiologicalSeries,
    annotations: AnnotationBundle,
    sleep_stages: Optional[list[CanonicalSleepEpoch]] = None,
    flow: Optional[PhysiologicalSeries] = None,
    window_s: float = 30.0,
    stride_s: float = 10.0,
    pos_min_overlap_s: float = 10.0,
    max_short_gap_s: float = 5.0,
    strict_causal: bool = False,
) -> tuple[list[dict], dict[str, SignalQualityReport]]:
    """Extract patient-isolated causal sliding-window features without cross-patient leakage.

    When ``strict_causal=True``, any ``<= max_short_gap_s`` interpolated sample whose
    right-hand valid bracket lies at or after ``w_end`` is reverted to ``NaN`` for that
    window, guaranteeing zero dependency on samples ``>= w_end`` (0.0 s latency).
    """
    spo2_vals, spo2_qr = preprocess_physiological_series(
        spo2, min_valid=50.0, max_valid=100.0, dt_s=1.0, max_short_gap_s=max_short_gap_s
    )
    hr_vals, hr_qr = preprocess_physiological_series(
        hr, min_valid=25.0, max_valid=220.0, dt_s=1.0, max_short_gap_s=max_short_gap_s
    )

    spo2_raw_nan = np.isnan(spo2.values)
    hr_raw_nan = np.isnan(hr.values)

    quality_reports: dict[str, SignalQualityReport] = {"spo2": spo2_qr, "hr": hr_qr}
    flow_vals: Optional[np.ndarray] = None
    if flow is not None:
        flow_vals, flow_qr = preprocess_physiological_series(
            flow, min_valid=-1000.0, max_valid=1000.0, dt_s=0.5, max_short_gap_s=max_short_gap_s
        )
        quality_reports["flow"] = flow_qr

    # Guard empty SpO2 series and unwrap each modality independently against record_start
    if len(spo2_vals) == 0 or len(spo2.absolute_seconds) == 0:
        return [], quality_reports

    _, spo2_wrapped = unwrap_psg_minus_record_start(
        float(spo2.absolute_seconds[0]), annotations.record_start_abs_seconds
    )
    spo2_shift_s = 86400.0 if spo2_wrapped else 0.0
    t0_abs = float(spo2.absolute_seconds[0]) + spo2_shift_s
    n_1hz = len(spo2_vals)
    t_end_abs = t0_abs + float(n_1hz)

    hr_aligned = np.full(n_1hz, np.nan, dtype=np.float64)
    hr_raw_aligned_nan = np.ones(n_1hz, dtype=bool)
    if len(hr_vals) > 0 and len(hr.absolute_seconds) > 0:
        _, hr_wrapped = unwrap_psg_minus_record_start(
            float(hr.absolute_seconds[0]), annotations.record_start_abs_seconds
        )
        hr_shift_s = 86400.0 if hr_wrapped else 0.0
        hr_idx = np.rint((hr.absolute_seconds + hr_shift_s) - t0_abs).astype(np.int64)
        mask = (hr_idx >= 0) & (hr_idx < n_1hz)
        hr_aligned[hr_idx[mask]] = hr_vals[mask]
        hr_raw_aligned_nan[hr_idx[mask]] = hr_raw_nan[mask]

    flow_aligned: Optional[np.ndarray] = None
    if flow_vals is not None and flow is not None and len(flow_vals) > 0 and len(flow.absolute_seconds) > 0:
        _, flow_wrapped = unwrap_psg_minus_record_start(
            float(flow.absolute_seconds[0]), annotations.record_start_abs_seconds
        )
        flow_shift_s = 86400.0 if flow_wrapped else 0.0
        flow_aligned = np.full(n_1hz * 2, np.nan, dtype=np.float64)
        fl_idx = np.rint(((flow.absolute_seconds + flow_shift_s) - t0_abs) * 2.0).astype(np.int64)
        fmask = (fl_idx >= 0) & (fl_idx < n_1hz * 2)
        flow_aligned[fl_idx[fmask]] = flow_vals[fmask]

    # Precompute causal right-bracket indices for interpolated samples if strict_causal=True
    def _right_brackets(raw_arr: np.ndarray, dt_s: float) -> np.ndarray:
        n_a = len(raw_arr)
        rb = np.arange(n_a, dtype=np.int64)
        if n_a == 0:
            return rb
        # Walk backwards from end to record index of next valid sample at or after k
        next_valid = n_a
        for k in range(n_a - 1, -1, -1):
            if not np.isnan(raw_arr[k]):
                next_valid = k
            rb[k] = next_valid
        return rb

    spo2_rb = _right_brackets(spo2.values, 1.0) if strict_causal else None
    hr_rb = _right_brackets(hr_aligned, 1.0) if strict_causal else None
    flow_rb = _right_brackets(flow_aligned, 0.5) if (strict_causal and flow_aligned is not None) else None
    stage_shift_s = 0.0
    if sleep_stages:
        _, stage_wrapped = unwrap_psg_minus_record_start(
            float(sleep_stages[0].abs_seconds), annotations.record_start_abs_seconds
        )
        stage_shift_s = 86400.0 if stage_wrapped else 0.0

    valid_merged = merge_intervals(
        [(e.onset_abs_seconds, e.offset_abs_seconds) for e in annotations.events if not e.is_sub_10s]
    )
    sub10_merged = merge_intervals(
        [(e.onset_abs_seconds, e.offset_abs_seconds) for e in annotations.events if e.is_sub_10s]
    )

    w_len = int(round(window_s))
    step = int(round(stride_s))
    rows: list[dict] = []

    for i0 in range(0, max(0, n_1hz - w_len + 1), step):
        i1 = i0 + w_len
        w_start = t0_abs + float(i0)
        w_end = t0_abs + float(i1)
        if w_end > t_end_abs + 1e-6:
            break

        target_label, valid_ov_s, sub10_ov_s = assign_window_target(
            w_start, w_end, valid_merged, sub10_merged, pos_min_overlap_s=pos_min_overlap_s
        )
        # Match sleep stage on original CSV clock when stage_shift_s unwrapped
        stage_query_start = w_start - stage_shift_s
        stage_query_end = w_end - stage_shift_s
        stage = (
            window_dominant_sleep_stage(stage_query_start, stage_query_end, sleep_stages)
            if sleep_stages
            else "UNKNOWN"
        )

        b0 = max(0, i0 - 60)
        e0 = max(0, i0 - 30)

        # SpO2 slices (revert any interpolated sample bracketed >= i1 when strict_causal=True)
        if strict_causal and spo2_rb is not None:
            s_win = np.where(spo2_rb[i0:i1] < i1, spo2_vals[i0:i1], np.nan)
            s_base = np.where(spo2_rb[b0:i0] < i1, spo2_vals[b0:i0], np.nan)
            s_ext = np.where(spo2_rb[e0:i1] < i1, spo2_vals[e0:i1], np.nan)
        else:
            s_win = spo2_vals[i0:i1]
            s_base = spo2_vals[b0:i0]
            s_ext = spo2_vals[e0:i1]
        s_raw_valid = 1.0 - float(np.mean(spo2_raw_nan[i0:i1]))
        s_valid_frac = 1.0 - float(np.mean(np.isnan(s_win)))

        s_mean = _safe_nan_stat(s_win, "mean")
        s_std = _safe_nan_stat(s_win, "std")
        s_min = _safe_nan_stat(s_win, "min")
        s_max = _safe_nan_stat(s_win, "max")
        s_range = (s_max - s_min) if not (np.isnan(s_max) or np.isnan(s_min)) else np.nan
        s_slope = _linear_slope(s_win, 1.0)
        s_base_mean = _safe_nan_stat(s_base, "mean")
        s_base_p95 = _safe_nan_stat(s_base, "p95")
        s_drop_p95 = (s_base_p95 - s_min) if not (np.isnan(s_base_p95) or np.isnan(s_min)) else np.nan
        s_drop_mean = (s_base_mean - s_mean) if not (np.isnan(s_base_mean) or np.isnan(s_mean)) else np.nan
        s_ext_min = _safe_nan_stat(s_ext, "min")
        s_ext_drop = (s_base_p95 - s_ext_min) if not (np.isnan(s_base_p95) or np.isnan(s_ext_min)) else np.nan
        s_ext_slope = _linear_slope(s_ext, 1.0)
        s_valid_vals = s_win[~np.isnan(s_win)]
        s_lt90 = float(np.mean(s_valid_vals < 90.0)) if len(s_valid_vals) > 0 else np.nan

        # HR slices
        if strict_causal and hr_rb is not None:
            h_win = np.where(hr_rb[i0:i1] < i1, hr_aligned[i0:i1], np.nan)
            h_base = np.where(hr_rb[b0:i0] < i1, hr_aligned[b0:i0], np.nan)
            h_ext = np.where(hr_rb[e0:i1] < i1, hr_aligned[e0:i1], np.nan)
        else:
            h_win = hr_aligned[i0:i1]
            h_base = hr_aligned[b0:i0]
            h_ext = hr_aligned[e0:i1]
        h_raw_valid = 1.0 - float(np.mean(hr_raw_aligned_nan[i0:i1]))
        h_valid_frac = 1.0 - float(np.mean(np.isnan(h_win)))

        h_mean = _safe_nan_stat(h_win, "mean")
        h_std = _safe_nan_stat(h_win, "std")
        h_min = _safe_nan_stat(h_win, "min")
        h_max = _safe_nan_stat(h_win, "max")
        h_range = (h_max - h_min) if not (np.isnan(h_max) or np.isnan(h_min)) else np.nan
        h_slope = _linear_slope(h_win, 1.0)
        h_base_mean = _safe_nan_stat(h_base, "mean")
        h_base_std = _safe_nan_stat(h_base, "std")
        h_delta = (h_mean - h_base_mean) if not (np.isnan(h_mean) or np.isnan(h_base_mean)) else np.nan
        h_surge = (h_max - h_base_mean) if not (np.isnan(h_max) or np.isnan(h_base_mean)) else np.nan
        h_ext_std = _safe_nan_stat(h_ext, "std")
        h_ext_min = _safe_nan_stat(h_ext, "min")
        h_ext_max = _safe_nan_stat(h_ext, "max")
        h_ext_range = (h_ext_max - h_ext_min) if not (np.isnan(h_ext_max) or np.isnan(h_ext_min)) else np.nan

        row: dict = {
            "patient_id": patient_id,
            "window_start_abs_s": w_start,
            "window_end_abs_s": w_end,
            "target_label": target_label,
            "valid_event_overlap_s": round(valid_ov_s, 3),
            "sub10_overlap_s": round(sub10_ov_s, 3),
            "sleep_stage": stage,
            "spo2_mean": s_mean,
            "spo2_std": s_std,
            "spo2_min": s_min,
            "spo2_max": s_max,
            "spo2_range": s_range,
            "spo2_slope_bps": s_slope,
            "spo2_baseline_mean": s_base_mean,
            "spo2_baseline_p95": s_base_p95,
            "spo2_drop_from_baseline": s_drop_p95,
            "spo2_drop_mean_diff": s_drop_mean,
            "spo2_ext_min": s_ext_min,
            "spo2_ext_drop": s_ext_drop,
            "spo2_ext_slope": s_ext_slope,
            "spo2_time_below_90_frac": s_lt90,
            "spo2_raw_valid_frac": s_raw_valid,
            "spo2_valid_frac": s_valid_frac,
            "hr_mean": h_mean,
            "hr_std": h_std,
            "hr_min": h_min,
            "hr_max": h_max,
            "hr_range": h_range,
            "hr_slope_bps": h_slope,
            "hr_baseline_mean": h_base_mean,
            "hr_baseline_std": h_base_std,
            "hr_delta_from_baseline": h_delta,
            "hr_surge_from_baseline": h_surge,
            "hr_ext_std": h_ext_std,
            "hr_ext_range": h_ext_range,
            "hr_raw_valid_frac": h_raw_valid,
            "hr_valid_frac": h_valid_frac,
            "hr_available": 1.0 if h_valid_frac >= 0.70 else 0.0,
        }

        if flow_aligned is not None:
            fi0 = i0 * 2
            fi1 = i1 * 2
            fb0 = b0 * 2
            if strict_causal and flow_rb is not None:
                f_win_raw = np.where(flow_rb[fi0:fi1] < fi1, flow_aligned[fi0:fi1], np.nan)
                f_base_raw = np.where(flow_rb[fb0:fi0] < fi1, flow_aligned[fb0:fi0], np.nan)
            else:
                f_win_raw = flow_aligned[fi0:fi1]
                f_base_raw = flow_aligned[fb0:fi0]
            f_win = np.abs(f_win_raw)
            f_base = np.abs(f_base_raw)
            f_valid_frac = 1.0 - float(np.mean(np.isnan(f_win)))
            f_abs_mean = _safe_nan_stat(f_win, "mean")
            f_abs_std = _safe_nan_stat(f_win, "std")
            f_rms = _safe_nan_stat(f_win_raw, "rms")
            f_p90 = _safe_nan_stat(f_win, "p90")
            f_p10 = _safe_nan_stat(f_win, "p10")
            f_base_rms = _safe_nan_stat(f_base_raw, "rms")
            f_ratio = (
                (f_rms + 1e-6) / (f_base_rms + 1e-6)
                if not (np.isnan(f_rms) or np.isnan(f_base_rms))
                else np.nan
            )
            f_valid_arr = f_win[~np.isnan(f_win)]
            if len(f_valid_arr) > 0 and not np.isnan(f_base_rms):
                f_red = float(np.mean(f_valid_arr < 0.5 * f_base_rms))
            else:
                f_red = np.nan
            row.update(
                {
                    "flow_abs_mean": f_abs_mean,
                    "flow_abs_std": f_abs_std,
                    "flow_rms": f_rms,
                    "flow_p90": f_p90,
                    "flow_p10_abs": f_p10,
                    "flow_baseline_rms": f_base_rms,
                    "flow_rms_ratio_to_baseline": f_ratio,
                    "flow_reduction_frac": f_red,
                    "flow_valid_frac": f_valid_frac,
                }
            )
        else:
            for col in FLOW_FEATURES:
                row[col] = np.nan

        rows.append(row)

    return rows, quality_reports
