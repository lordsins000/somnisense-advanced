"""Physiological-only preprocessing, artifact masking, short-gap handling, and target construction."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Sequence

import numpy as np

from somnisense_advanced.data.readers.sciencedb19070 import (
    CanonicalEvent,
    CanonicalSleepEpoch,
    PhysiologicalSeries,
)


@dataclass(frozen=True)
class SignalQualityReport:
    """Per-patient, per-signal missingness and artifact audit."""

    role: str
    n_samples: int
    raw_missing_count: int
    raw_valid_frac: float
    artifact_count: int
    short_gap_interpolated_count: int
    post_interp_valid_frac: float
    longest_raw_gap_s: float
    longest_post_gap_s: float


def _longest_nan_run_seconds(nan_mask: np.ndarray, dt_s: float) -> float:
    if len(nan_mask) == 0 or not np.any(nan_mask):
        return 0.0
    padded = np.concatenate([[False], nan_mask, [False]])
    diff = np.diff(padded.astype(np.int8))
    starts = np.where(diff == 1)[0]
    ends = np.where(diff == -1)[0]
    return float(np.max(ends - starts) * dt_s)


def preprocess_physiological_series(
    series: PhysiologicalSeries,
    *,
    min_valid: float,
    max_valid: float,
    dt_s: float,
    max_short_gap_s: float = 5.0,
) -> tuple[np.ndarray, SignalQualityReport]:
    """Mask out-of-range artifacts to NaN and linearly interpolate only bounded internal gaps.

    Leading/trailing unavailable segments and gaps exceeding ``max_short_gap_s``
    are never interpolated or zero-filled.
    """
    vals = np.asarray(series.values, dtype=np.float64).copy()
    n = len(vals)
    if n == 0:
        return vals, SignalQualityReport(
            role=series.role,
            n_samples=0,
            raw_missing_count=0,
            raw_valid_frac=0.0,
            artifact_count=0,
            short_gap_interpolated_count=0,
            post_interp_valid_frac=0.0,
            longest_raw_gap_s=0.0,
            longest_post_gap_s=0.0,
        )

    raw_nan = np.isnan(vals)
    raw_missing = int(np.sum(raw_nan))
    raw_valid_frac = 1.0 - (raw_missing / n)
    longest_raw_gap_s = _longest_nan_run_seconds(raw_nan, dt_s)

    artifact_mask = (~raw_nan) & ((vals < min_valid) | (vals > max_valid))
    artifact_count = int(np.sum(artifact_mask))
    if artifact_count > 0:
        vals[artifact_mask] = np.nan

    nan_mask = np.isnan(vals)
    max_gap_samples = int(round(max_short_gap_s / dt_s))
    interp_count = 0

    if max_gap_samples > 0 and np.any(nan_mask):
        padded = np.concatenate([[False], nan_mask, [False]])
        diff = np.diff(padded.astype(np.int8))
        starts = np.where(diff == 1)[0]
        ends = np.where(diff == -1)[0]
        for s_idx, e_idx in zip(starts, ends):
            run_len = int(e_idx - s_idx)
            # Only interpolate strictly internal gaps <= max_short_gap_s bounded by valid samples
            if s_idx > 0 and e_idx < n and run_len <= max_gap_samples:
                left_val = vals[s_idx - 1]
                right_val = vals[e_idx]
                step_vals = np.linspace(left_val, right_val, run_len + 2, dtype=np.float64)[1:-1]
                vals[s_idx:e_idx] = step_vals
                interp_count += run_len

    post_nan = np.isnan(vals)
    post_valid_frac = 1.0 - (int(np.sum(post_nan)) / n)
    longest_post_gap_s = _longest_nan_run_seconds(post_nan, dt_s)

    return vals, SignalQualityReport(
        role=series.role,
        n_samples=n,
        raw_missing_count=raw_missing,
        raw_valid_frac=round(raw_valid_frac, 6),
        artifact_count=artifact_count,
        short_gap_interpolated_count=interp_count,
        post_interp_valid_frac=round(post_valid_frac, 6),
        longest_raw_gap_s=round(longest_raw_gap_s, 3),
        longest_post_gap_s=round(longest_post_gap_s, 3),
    )


def merge_intervals(intervals: Sequence[tuple[float, float]]) -> list[tuple[float, float]]:
    """Return sorted, merged half-open intervals ``[start, end)``."""
    cleaned = [(float(s), float(e)) for s, e in intervals if float(e) > float(s)]
    if not cleaned:
        return []
    cleaned.sort(key=lambda pair: (pair[0], pair[1]))
    merged: list[tuple[float, float]] = [cleaned[0]]
    for s, e in cleaned[1:]:
        prev_s, prev_e = merged[-1]
        if s <= prev_e:
            merged[-1] = (prev_s, max(prev_e, e))
        else:
            merged.append((s, e))
    return merged


def interval_overlap_seconds(
    w_start: float,
    w_end: float,
    merged_intervals: Sequence[tuple[float, float]],
) -> float:
    """Compute exact overlap duration (seconds) between ``[w_start, w_end)`` and merged intervals."""
    if w_end <= w_start or not merged_intervals:
        return 0.0
    total = 0.0
    for iv_s, iv_e in merged_intervals:
        if iv_e <= w_start:
            continue
        if iv_s >= w_end:
            break
        ov = min(w_end, iv_e) - max(w_start, iv_s)
        if ov > 0.0:
            total += ov
    return float(total)


def detect_overlapping_event_pairs(
    events: Sequence[CanonicalEvent],
) -> list[tuple[CanonicalEvent, CanonicalEvent]]:
    """Return all chronologically overlapping event pairs within a recording."""
    ordered = sorted(events, key=lambda ev: (ev.onset_abs_seconds, ev.offset_abs_seconds))
    pairs: list[tuple[CanonicalEvent, CanonicalEvent]] = []
    for i in range(len(ordered)):
        for j in range(i + 1, len(ordered)):
            if ordered[j].onset_abs_seconds < ordered[i].offset_abs_seconds - 1e-6:
                pairs.append((ordered[i], ordered[j]))
            else:
                break
    return pairs


def assign_window_target(
    w_start: float,
    w_end: float,
    valid_merged: Sequence[tuple[float, float]],
    sub10_merged: Sequence[tuple[float, float]],
    pos_min_overlap_s: float = 10.0,
) -> tuple[int, float, float]:
    """Assign binary window target ``1`` (event), ``0`` (clean non-event), or ``-1`` (ignore).

    Sub-10s event spans are excluded from positive targets and masked out of negative
    normal-breathing targets (never relabeled as ``0``). Boundary slivers with
    ``0 < valid_overlap < pos_min_overlap_s`` are masked as ``-1`` (ignore).
    """
    valid_ov = interval_overlap_seconds(w_start, w_end, valid_merged)
    sub10_ov = interval_overlap_seconds(w_start, w_end, sub10_merged)

    if valid_ov >= pos_min_overlap_s - 1e-6:
        return 1, valid_ov, sub10_ov
    if valid_ov <= 1e-6 and sub10_ov <= 1e-6:
        return 0, valid_ov, sub10_ov
    return -1, valid_ov, sub10_ov


def window_dominant_sleep_stage(
    w_start: float,
    w_end: float,
    epochs: Sequence[CanonicalSleepEpoch],
) -> str:
    """Return dominant canonical sleep stage overlapping ``[w_start, w_end)``."""
    if not epochs:
        return "UNKNOWN"
    best_stage = "UNKNOWN"
    best_ov = 0.0
    for ep in epochs:
        ep_s = ep.abs_seconds
        ep_e = ep_s + 30.0
        if ep_e <= w_start:
            continue
        if ep_s >= w_end:
            break
        ov = min(w_end, ep_e) - max(w_start, ep_s)
        if ov > best_ov:
            best_ov = ov
            best_stage = ep.canonical_stage
    return best_stage
