"""Phase 6A strictly causal cross-cohort acoustic normalization and isolated target adaptation helpers."""

from __future__ import annotations

import math
from dataclasses import dataclass
from typing import Sequence

import numpy as np


@dataclass(frozen=True)
class RobustScaleStats:
    """Unsupervised median/IQR statistics fit without any target respiratory labels."""

    center: np.ndarray  # float32 [F]
    scale: np.ndarray  # float32 [F], strictly >= min_scale
    n_patients: int
    n_samples: int


def compute_causal_trailing_robust_features(
    X_seq: np.ndarray,
    *,
    patient_ids: Sequence[str],
    window_steps: int = 20,
    min_scale: float = 1e-2,
    clip_z: float = 6.0,
) -> np.ndarray:
    """Transform contiguous per-patient sequence features via strictly causal `[<= t]` scaling.

    For each recording independently and each timestep ``t`` along that recording, uses
    only samples ``[max(0, t - window_steps + 1), t]`` (zero future samples ``> t`` and
    zero cross-patient contamination). First 2 steps emit neutral ``0.0`` safely.
    """
    X = np.asarray(X_seq, dtype=np.float64)
    if X.ndim != 2:
        raise ValueError(f"X_seq must be 2D; got {X.ndim}D.")
    n, d = X.shape
    pids = np.asarray(patient_ids)
    if len(pids) != n:
        raise ValueError("patient_ids length must match X_seq rows.")
    if window_steps < 2:
        raise ValueError("window_steps must be >= 2.")

    out = np.zeros((n, d), dtype=np.float32)
    X_clean = np.nan_to_num(X, nan=0.0, posinf=0.0, neginf=0.0)

    start = 0
    while start < n:
        pid = pids[start]
        end = start
        while end < n and pids[end] == pid:
            end += 1
        seg = X_clean[start:end]
        L = end - start
        # Trailing window median & IQR strictly within [max(0, i - W + 1), i]
        for i in range(L):
            w0 = max(0, i - window_steps + 1)
            win = seg[w0 : i + 1]
            if win.shape[0] < 3:
                out[start + i] = np.zeros(d, dtype=np.float32)
                continue
            med = np.median(win, axis=0)
            q75, q25 = np.percentile(win, [75.0, 25.0], axis=0)
            # Scale floor preserves sensitivity on low-variance ambient segments
            sc = np.maximum((q75 - q25) / 1.349, float(min_scale))
            out[start + i] = np.clip((seg[i] - med) / sc, -clip_z, clip_z).astype(np.float32)
        start = end
    return out


def fit_unsupervised_robust_scaler(
    X_unlabeled: np.ndarray,
    patient_ids: Sequence[str],
    *,
    min_scale: float = 1e-3,
) -> RobustScaleStats:
    """Fit label-free median/IQR normalization solely on unlabeled non-test patient arrays."""
    if not math.isfinite(min_scale) or min_scale <= 0.0:
        raise ValueError(f"min_scale must be finite and positive; got {min_scale}.")
    X_raw = np.asarray(X_unlabeled, dtype=np.float64)
    if X_raw.ndim != 2 or X_raw.shape[0] == 0 or X_raw.shape[1] == 0:
        raise ValueError("X_unlabeled must be a non-empty 2D matrix with >= 1 feature.")
    pids = list(patient_ids)
    if len(pids) != X_raw.shape[0]:
        raise ValueError("patient_ids length must match X_unlabeled rows.")
    X = np.nan_to_num(X_raw, nan=0.0, posinf=0.0, neginf=0.0)
    med = np.median(X, axis=0).astype(np.float32)
    q75, q25 = np.percentile(X, [75.0, 25.0], axis=0)
    sc = np.maximum((q75 - q25) / 1.349, float(min_scale)).astype(np.float32)
    if not (np.all(np.isfinite(med)) and np.all(np.isfinite(sc)) and np.all(sc > 0.0)):
        raise ValueError("Computed invalid non-finite or non-positive robust scale statistics.")
    return RobustScaleStats(
        center=med,
        scale=sc,
        n_patients=len(set(str(p) for p in pids)),
        n_samples=int(X.shape[0]),
    )


def apply_unsupervised_robust_scaler(
    X: np.ndarray,
    stats: RobustScaleStats,
    *,
    clip_z: float = 8.0,
) -> np.ndarray:
    """Apply pre-fitted unsupervised median/IQR scaling."""
    arr = np.nan_to_num(np.asarray(X, dtype=np.float32), nan=0.0, posinf=0.0, neginf=0.0)
    if arr.ndim != 2 or arr.shape[1] != stats.center.shape[0]:
        raise ValueError("Feature dimension mismatch in apply_unsupervised_robust_scaler.")
    return np.clip((arr - stats.center[None, :]) / stats.scale[None, :], -clip_z, clip_z).astype(np.float32)
