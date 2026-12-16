"""Unit tests for Phase 5B-02 grouped calibration, operating-point selection, and FA attainment."""

from __future__ import annotations

import numpy as np
import pytest

from somnisense_advanced.data.readers.sciencedb19070 import CanonicalEvent
from somnisense_advanced.evaluation.calibration import (
    apply_platt_calibrator,
    build_patient_folds,
    compute_per_patient_event_metrics,
    fit_isotonic_calibrator,
    fit_platt_calibrator,
    select_1hz_f1_threshold,
    select_calibration_hysteresis,
)
from somnisense_advanced.evaluation.postprocessing import HysteresisConfig


def test_platt_and_isotonic_calibrators_shift_overconfident_probs() -> None:
    rng = np.random.default_rng(42)
    z = rng.normal(0.0, 1.5, size=2000)
    # True probability shifted down by -0.8 logits relative to raw score
    p_raw = 1.0 / (1.0 + np.exp(-z))
    p_true = 1.0 / (1.0 + np.exp(-(z - 0.8)))
    y = rng.binomial(1, p_true)

    slope, intercept = fit_platt_calibrator(y, p_raw)
    assert slope > 0.7
    assert intercept < -0.4
    p_cal = apply_platt_calibrator(p_raw, slope, intercept)
    assert np.all((p_cal > 0.0) & (p_cal < 1.0))
    assert float(np.mean(p_cal)) < float(np.mean(p_raw))

    iso = fit_isotonic_calibrator(y, p_raw)
    p_iso = iso.predict(p_raw)
    assert np.all((p_iso >= 1e-6) & (p_iso <= 1.0 - 1e-6))
    assert float(np.mean(p_iso)) == pytest.approx(float(np.mean(y)), abs=0.02)

    thr = select_1hz_f1_threshold(y, p_cal)
    assert 0.10 <= thr <= 0.85


def test_calibration_input_validation_and_low_threshold_grid() -> None:
    y_ok = np.array([0, 0, 1, 1], dtype=np.int64)
    p_ok = np.array([0.1, 0.2, 0.8, 0.9], dtype=np.float64)

    # -1 (IGNORE) labels must be rejected instead of silently fitting a 3-class model
    with pytest.raises(ValueError, match="binary"):
        fit_platt_calibrator(np.array([0, -1, 1, 1]), p_ok)
    with pytest.raises(ValueError, match="binary"):
        fit_isotonic_calibrator(np.array([0, -1, 1, 1]), p_ok)
    with pytest.raises(ValueError, match="binary"):
        select_1hz_f1_threshold(np.array([0, -1, 1, 1]), p_ok)

    # NaN / Inf probabilities must be rejected
    with pytest.raises(ValueError, match="finite"):
        fit_platt_calibrator(y_ok, np.array([0.1, np.nan, 0.8, 0.9]))
    with pytest.raises(ValueError, match="finite"):
        apply_platt_calibrator(np.array([0.1, np.inf]), 1.0, 0.0)

    # Single-class targets must raise in calibrator fitting
    with pytest.raises(ValueError, match="both negative"):
        fit_platt_calibrator(np.zeros(4, dtype=np.int64), p_ok)

    # Lower grid reaches 0.10..0.175 without clamping at 0.20
    y_low = np.array([0, 0, 0, 1, 1], dtype=np.int64)
    p_low = np.array([0.05, 0.08, 0.09, 0.14, 0.16], dtype=np.float64)
    assert select_1hz_f1_threshold(y_low, p_low) < 0.20


def test_select_calibration_hysteresis_fallback_avoids_empty_zero_event_config() -> None:
    # Two patients over 300s with an unavoidable false alarm at 0.36 alongside a true event at 0.42.
    # Thresholds >= 0.45 produce 0 predicted events (FA=0.0 <= 1.0), whereas <= 0.40 predict >= 1 event with FA=12/hr > 1.0.
    # Verify feasible excludes pred_events==0 and fallback selects non-empty lowest-FA config.
    pids = ["P1"]
    t_abs = {"P1": np.arange(300.0, dtype=np.float64)}
    vm = {"P1": np.ones(300, dtype=bool)}
    hrs = {"P1": 300.0 / 3600.0}
    gt = {"P1": [CanonicalEvent("Obstructive Apnea", "Obstructive Apnea", 50.0, 20.0, 70.0, "", "UNKNOWN", False)]}
    arr = np.full(300, 0.10, dtype=np.float32)
    arr[50:70] = 0.42
    arr[180:200] = 0.36
    cfg, m = select_calibration_hysteresis(
        patient_ids=pids,
        t_abs_by_patient=t_abs,
        probs_by_patient={"P1": arr},
        valid_mask_by_patient=vm,
        gt_events_by_patient=gt,
        patient_hours=hrs,
        max_fa_hr=1.0,
    )
    assert int(m["pred_events"]) > 0
    assert cfg.t_enter <= 0.40


def test_patient_folds_disjoint_and_complete() -> None:
    pids = [f"ADV_APSAA_{i:04d}" for i in range(1, 33)]
    rates = {p: (0.05 + 0.01 * i) for i, p in enumerate(pids)}
    folds = build_patient_folds(pids, rates, n_splits=4)
    assert len(folds) == 4
    seen_test: list[str] = []
    for cal, te in folds:
        assert len(cal) >= 22 and len(te) >= 7
        assert set(cal).isdisjoint(set(te))
        assert set(cal) | set(te) == set(pids)
        seen_test.extend(te)
    assert sorted(seen_test) == sorted(pids)


def test_select_calibration_hysteresis_and_per_patient_eval() -> None:
    pids = ["P1", "P2", "P3"]
    t_abs = {p: np.arange(300.0, dtype=np.float64) for p in pids}
    vm = {p: np.ones(300, dtype=bool) for p in pids}
    hrs = {p: 300.0 / 3600.0 for p in pids}
    gt = {p: [CanonicalEvent("Obstructive Apnea", "Obstructive Apnea", 100.0, 25.0, 125.0, "", "UNKNOWN", False)] for p in pids}
    probs = {}
    for p in pids:
        arr = np.full(300, 0.15, dtype=np.float32)
        arr[102:127] = 0.85
        arr[210:225] = 0.48  # false alarm trigger only at low thresholds <= 0.45
        probs[p] = arr

    cfg, m = select_calibration_hysteresis(
        patient_ids=pids,
        t_abs_by_patient=t_abs,
        probs_by_patient=probs,
        valid_mask_by_patient=vm,
        gt_events_by_patient=gt,
        patient_hours=hrs,
        max_fa_hr=5.0,
    )
    assert cfg.t_enter >= 0.50
    assert float(m["false_alarms_per_hour"]) <= 5.0

    rows = compute_per_patient_event_metrics(
        patient_ids=pids,
        t_abs_by_patient=t_abs,
        probs_by_patient=probs,
        valid_mask_by_patient=vm,
        gt_events_by_patient=gt,
        patient_hours=hrs,
        cfg_by_patient={p: cfg for p in pids},
    )
    assert len(rows) == 3 and all(r["event_f1_03"] == pytest.approx(1.0) for r in rows)
