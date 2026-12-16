"""Patient-grouped target-domain calibration, threshold adaptation, and operating-point evaluation."""

from __future__ import annotations

from typing import Sequence

import numpy as np
from sklearn.isotonic import IsotonicRegression
from sklearn.linear_model import LogisticRegression
from sklearn.model_selection import StratifiedGroupKFold

from somnisense_advanced.data.readers.sciencedb19070 import CanonicalEvent
from somnisense_advanced.evaluation.postprocessing import (
    HysteresisConfig,
    evaluate_1hz_event_predictions,
)


def _validate_probs_1d(y_prob: np.ndarray) -> np.ndarray:
    yp = np.asarray(y_prob, dtype=np.float64)
    if yp.ndim != 1 or yp.size == 0:
        raise ValueError("y_prob must be a non-empty 1D array.")
    if not np.all(np.isfinite(yp)):
        raise ValueError("y_prob must contain only finite probabilities (no NaN/Inf).")
    return yp


def _validate_binary_calibration_inputs(
    y_true: np.ndarray,
    y_prob: np.ndarray,
    *,
    require_two_classes: bool = True,
) -> tuple[np.ndarray, np.ndarray]:
    yt = np.asarray(y_true)
    yp = _validate_probs_1d(y_prob)
    if yt.ndim != 1 or yt.shape[0] != yp.shape[0]:
        raise ValueError("y_true and y_prob must be non-empty 1D arrays of equal length.")
    if not np.all(np.isin(yt, (0, 1))):
        raise ValueError("y_true must contain strictly binary {0, 1} labels (mask IGNORE=-1 first).")
    yt_int = yt.astype(np.int64, copy=False)
    if require_two_classes and len(np.unique(yt_int)) < 2:
        raise ValueError("Calibration fitting requires both negative (0) and positive (1) classes.")
    return yt_int, yp


def _clip_probs(y_prob: np.ndarray, eps: float = 1e-6) -> np.ndarray:
    return np.clip(_validate_probs_1d(y_prob), eps, 1.0 - eps)


def probs_to_logits(y_prob: np.ndarray) -> np.ndarray:
    p = _clip_probs(y_prob)
    return np.log(p / (1.0 - p))


def fit_platt_calibrator(y_true: np.ndarray, y_prob: np.ndarray) -> tuple[float, float]:
    """Fit 1D logistic calibration on logit probabilities strictly on calibration-fold data."""
    yt, yp = _validate_binary_calibration_inputs(y_true, y_prob, require_two_classes=True)
    logits = probs_to_logits(yp).reshape(-1, 1)
    lr = LogisticRegression(C=1e6, solver="lbfgs", max_iter=500)
    lr.fit(logits, yt)
    return float(lr.coef_[0][0]), float(lr.intercept_[0])


def apply_platt_calibrator(y_prob: np.ndarray, slope: float, intercept: float) -> np.ndarray:
    """Apply fitted logistic recalibration ``sigmoid(slope * logit(p) + intercept)``."""
    z = slope * probs_to_logits(y_prob) + intercept
    z = np.clip(z, -30.0, 30.0)
    return (1.0 / (1.0 + np.exp(-z))).astype(np.float32)


def fit_isotonic_calibrator(y_true: np.ndarray, y_prob: np.ndarray) -> IsotonicRegression:
    """Fit monotone isotonic calibration strictly on calibration-fold data."""
    yt, yp = _validate_binary_calibration_inputs(y_true, y_prob, require_two_classes=True)
    iso = IsotonicRegression(y_min=1e-6, y_max=1.0 - 1e-6, out_of_bounds="clip")
    iso.fit(_clip_probs(yp), yt.astype(np.float64))
    return iso


def select_1hz_f1_threshold(y_true: np.ndarray, y_prob: np.ndarray) -> float:
    """Select 1 Hz probability threshold maximizing binary F1 inside calibration fold."""
    yt, yp = _validate_binary_calibration_inputs(y_true, y_prob, require_two_classes=False)
    best_thr = 0.50
    best_f1 = -1.0
    for thr in np.linspace(0.10, 0.85, 31):
        yh = (yp >= thr).astype(np.int64)
        tp = int(np.sum((yt == 1) & (yh == 1)))
        fp = int(np.sum((yt == 0) & (yh == 1)))
        fn = int(np.sum((yt == 1) & (yh == 0)))
        denom = 2 * tp + fp + fn
        f1 = (2.0 * tp / denom) if denom > 0 else 0.0
        if f1 > best_f1:
            best_f1 = f1
            best_thr = float(thr)
    return round(best_thr, 4)


def select_calibration_hysteresis(
    *,
    patient_ids: Sequence[str],
    t_abs_by_patient: dict[str, np.ndarray],
    probs_by_patient: dict[str, np.ndarray],
    valid_mask_by_patient: dict[str, np.ndarray],
    gt_events_by_patient: dict[str, list[CanonicalEvent]],
    patient_hours: dict[str, float],
    max_fa_hr: float | None = None,
) -> tuple[HysteresisConfig, dict]:
    """Select hysteresis operating point strictly inside calibration patients."""
    candidates: list[tuple[HysteresisConfig, dict]] = []
    for smooth_s in (1, 5, 11):
        for t_enter in (0.35, 0.40, 0.45, 0.50, 0.55, 0.60, 0.65, 0.70, 0.75, 0.80):
            t_exit = round(max(0.15, t_enter - 0.15), 2)
            for merge_gap_s in (0, 5):
                cfg = HysteresisConfig(
                    smooth_s=smooth_s,
                    t_enter=t_enter,
                    t_exit=t_exit,
                    merge_gap_s=merge_gap_s,
                    min_dur_s=10.0,
                )
                res = evaluate_1hz_event_predictions(
                    patient_ids=patient_ids,
                    t_abs_by_patient=t_abs_by_patient,
                    probs_by_patient=probs_by_patient,
                    valid_mask_by_patient=valid_mask_by_patient,
                    gt_events_by_patient=gt_events_by_patient,
                    patient_hours=patient_hours,
                    cfg=cfg,
                    iou_thresholds=(0.3,),
                )
                candidates.append((cfg, res["by_iou"]["iou_0.3"]))

    if max_fa_hr is not None:
        feasible = [
            (c, m)
            for c, m in candidates
            if float(m["false_alarms_per_hour"]) <= max_fa_hr and int(m["pred_events"]) > 0
        ]
        if feasible:
            best_cfg, best_m = max(
                feasible, key=lambda cm: (float(cm[1]["event_f1"]), -float(cm[1]["false_alarms_per_hour"]))
            )
            return best_cfg, best_m
        # If constraint cannot be met inside calibration fold, fall back to lowest FA/hr with non-zero sensitivity
        non_empty = [(c, m) for c, m in candidates if int(m["pred_events"]) > 0]
        pool = non_empty if non_empty else candidates
        best_cfg, best_m = min(pool, key=lambda cm: (float(cm[1]["false_alarms_per_hour"]), -float(cm[1]["event_f1"])))
        return best_cfg, best_m

    best_cfg, best_m = max(
        candidates, key=lambda cm: (float(cm[1]["event_f1"]), -float(cm[1]["false_alarms_per_hour"]))
    )
    return best_cfg, best_m


def build_patient_folds(
    patient_ids: Sequence[str],
    pos_rates: dict[str, float],
    n_splits: int = 4,
) -> list[tuple[list[str], list[str]]]:
    """Deterministic patient-grouped stratified CV folds (never splits a patient across folds)."""
    pids = sorted(set(patient_ids))
    if len(pids) < n_splits:
        raise ValueError(f"Need at least {n_splits} distinct patients for {n_splits}-fold CV, got {len(pids)}.")
    rates = np.asarray([pos_rates[p] for p in pids], dtype=np.float64)
    qs = np.quantile(rates, [0.25, 0.50, 0.75])
    strata = np.searchsorted(qs, rates)
    sgkf = StratifiedGroupKFold(n_splits=n_splits)
    folds: list[tuple[list[str], list[str]]] = []
    for tr_idx, te_idx in sgkf.split(np.zeros(len(pids)), strata, pids):
        tr_pids = [pids[i] for i in tr_idx]
        te_pids = [pids[i] for i in te_idx]
        if not set(tr_pids).isdisjoint(set(te_pids)):
            raise RuntimeError("Patient overlap detected between calibration and held-out folds.")
        folds.append((tr_pids, te_pids))
    return folds


def compute_per_patient_event_metrics(
    *,
    patient_ids: Sequence[str],
    t_abs_by_patient: dict[str, np.ndarray],
    probs_by_patient: dict[str, np.ndarray],
    valid_mask_by_patient: dict[str, np.ndarray],
    gt_events_by_patient: dict[str, list[CanonicalEvent]],
    patient_hours: dict[str, float],
    cfg_by_patient: dict[str, HysteresisConfig],
) -> list[dict]:
    """Evaluate per-patient event metrics using each patient's held-out fold config."""
    rows: list[dict] = []
    for pid in sorted(set(patient_ids)):
        res = evaluate_1hz_event_predictions(
            patient_ids=[pid],
            t_abs_by_patient={pid: t_abs_by_patient[pid]},
            probs_by_patient={pid: probs_by_patient[pid]},
            valid_mask_by_patient={pid: valid_mask_by_patient[pid]},
            gt_events_by_patient={pid: gt_events_by_patient[pid]},
            patient_hours={pid: patient_hours[pid]},
            cfg=cfg_by_patient[pid],
            iou_thresholds=(0.3, 0.5),
        )
        e3 = res["by_iou"]["iou_0.3"]
        e5 = res["by_iou"]["iou_0.5"]
        rows.append({
            "patient_id": pid,
            "hours": round(float(patient_hours[pid]), 3),
            "event_sens_03": e3["event_sensitivity"],
            "event_prec_03": e3["event_precision"],
            "event_f1_03": e3["event_f1"],
            "event_f1_05": e5["event_f1"],
            "fa_hr_03": e3["false_alarms_per_hour"],
            "median_delay_s": e3["median_detection_delay_s"],
            "fragmentation": res["fragmentation_ratio"],
            "any_overlap_recall": res["gt_event_any_overlap_recall"],
        })
    return rows
