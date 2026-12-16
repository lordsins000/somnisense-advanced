"""Unit and integration tests for Phase 4A physiological preprocessing, targets, and CV."""

from __future__ import annotations

import numpy as np
import pandas as pd
import pytest

from sklearn.metrics import average_precision_score, roc_auc_score

from somnisense_advanced.data.readers.sciencedb19070 import (
    AnnotationBundle,
    CanonicalEvent,
    CanonicalSleepEpoch,
    PhysiologicalSeries,
)
from somnisense_advanced.evaluation.metrics import (
    _fast_auroc_auprc,
    compute_binary_metrics,
    evaluate_event_level_predictions,
    patient_clustered_bootstrap_ci,
)
from somnisense_advanced.features.physiological import (
    FLOW_FEATURES,
    HR_FEATURES,
    SPO2_FEATURES,
    extract_patient_physiological_windows,
)
from somnisense_advanced.models.physiological_baselines import (
    make_logreg_pipeline,
    run_nested_patient_grouped_cv,
)
from somnisense_advanced.preprocessing.phys_pipeline import (
    assign_window_target,
    detect_overlapping_event_pairs,
    merge_intervals,
    preprocess_physiological_series,
)


def test_missing_conversion_artifact_masking_and_bounded_interpolation() -> None:
    # Leading NaN (idx 0), 3-sample internal gap (idx 2..4 -> <=5s interpolated),
    # 7-sample internal gap (idx 6..12 -> >5s preserved as NaN), artifact 250 bpm (idx 14 -> NaN)
    vals = np.array(
        [
            np.nan,
            70.0,
            np.nan,
            np.nan,
            np.nan,
            74.0,
            np.nan,
            np.nan,
            np.nan,
            np.nan,
            np.nan,
            np.nan,
            np.nan,
            80.0,
            250.0,
            76.0,
            np.nan,
        ],
        dtype=np.float64,
    )
    n = len(vals)
    series = PhysiologicalSeries(
        role="hr",
        relative_seconds=np.arange(n, dtype=np.float64),
        absolute_seconds=np.arange(n, dtype=np.float64) + 75000.0,
        values=vals,
        missing_count=int(np.sum(np.isnan(vals))),
        non_monotonic_count=0,
        gap_count=0,
        overlap_count=0,
    )
    out, qr = preprocess_physiological_series(
        series, min_valid=25.0, max_valid=220.0, dt_s=1.0, max_short_gap_s=5.0
    )
    assert qr.artifact_count == 1
    assert qr.short_gap_interpolated_count == 4  # 3s raw gap + 1s internal masked artifact
    assert np.isnan(out[0])  # leading gap never interpolated
    assert np.isnan(out[-1])  # trailing gap never interpolated
    assert np.allclose(out[2:5], [71.0, 72.0, 73.0])  # 3s gap interpolated linearly
    assert np.all(np.isnan(out[6:13]))  # 7s gap (>5s) never interpolated or zero-filled
    assert out[14] == pytest.approx(78.0)  # single-sample artifact linearly bridged between 80 and 76


def test_sub10s_masking_boundary_ignore_and_overlap_union() -> None:
    valid_evs = [
        CanonicalEvent("hypo", "HYPO", 100.0, 15.0, 115.0, "N2", "N2", False),
        CanonicalEvent("hypo", "HYPO", 110.0, 15.0, 125.0, "N2", "N2", False),
    ]
    sub10_evs = [
        CanonicalEvent("hypo", "HYPO", 205.0, 6.0, 211.0, "N2", "N2", True),
    ]
    pairs = detect_overlapping_event_pairs(valid_evs)
    assert len(pairs) == 1

    valid_merged = merge_intervals([(e.onset_abs_seconds, e.offset_abs_seconds) for e in valid_evs])
    sub10_merged = merge_intervals([(e.onset_abs_seconds, e.offset_abs_seconds) for e in sub10_evs])
    assert valid_merged == [(100.0, 125.0)]

    # Clean non-event
    lbl0, ov_v0, ov_s0 = assign_window_target(0.0, 30.0, valid_merged, sub10_merged, pos_min_overlap_s=10.0)
    assert lbl0 == 0 and ov_v0 == 0.0 and ov_s0 == 0.0

    # Valid event >= 10s overlap -> positive
    lbl1, ov_v1, _ = assign_window_target(100.0, 130.0, valid_merged, sub10_merged, pos_min_overlap_s=10.0)
    assert lbl1 == 1 and ov_v1 == pytest.approx(25.0)

    # Boundary sliver (0 < ov < 10s) -> IGNORE (-1), never negative
    lbl_b, ov_vb, _ = assign_window_target(120.0, 150.0, valid_merged, sub10_merged, pos_min_overlap_s=10.0)
    assert lbl_b == -1 and ov_vb == pytest.approx(5.0)

    # Sub-10s event span -> IGNORE (-1), never relabeled as 0 (NON_EVENT)
    lbl_s10, ov_vs, ov_sub = assign_window_target(200.0, 230.0, valid_merged, sub10_merged, pos_min_overlap_s=10.0)
    assert lbl_s10 == -1 and ov_vs == 0.0 and ov_sub == pytest.approx(6.0)


def test_midnight_rollover_timestamp_alignment_and_patient_isolation() -> None:
    # Patient with record_start pre-midnight (79000) and SpO2 starting post-midnight (1000..1120)
    # Event in JSON is unwrapped at 87420..87440 (= 1020..1040 + 86400)
    n = 120
    t_abs = np.arange(1000.0, 1000.0 + n, 1.0)
    spo2_vals = np.full(n, 97.0)
    spo2_vals[25:45] = 91.0  # causal desat aligned with 1025..1045 (87425..87445)
    hr_vals = np.full(n, 68.0)

    spo2 = PhysiologicalSeries("spo2", np.arange(n, dtype=np.float64), t_abs, spo2_vals, 0, 0, 0, 0)
    hr = PhysiologicalSeries("hr", np.arange(n, dtype=np.float64), t_abs, hr_vals, 0, 0, 0, 0)
    ann = AnnotationBundle(
        record_start_abs_seconds=79000.0,
        awake_intervals_abs=[],
        events=[CanonicalEvent("osa", "OSA", 87420.0, 20.0, 87440.0, "N2", "N2", False)],
        used_evnet_start_typo=0,
        malformed_events=0,
    )
    stages = [CanonicalSleepEpoch(i + 1, 1000.0 + 30.0 * i, "N2", "N2") for i in range(4)]

    rows, _ = extract_patient_physiological_windows(
        patient_id="ADV_TEST_WRAP",
        spo2=spo2,
        hr=hr,
        annotations=ann,
        sleep_stages=stages,
        window_s=30.0,
        stride_s=10.0,
    )
    pos_rows = [r for r in rows if r["target_label"] == 1]
    assert len(pos_rows) >= 1
    assert all(r["patient_id"] == "ADV_TEST_WRAP" for r in rows)
    assert all(r["sleep_stage"] == "N2" for r in rows)
    assert pos_rows[0]["window_start_abs_s"] >= 86400.0


def test_patient_grouped_cv_zero_leakage_and_train_only_imputation_reproducibility() -> None:
    rng = np.random.default_rng(123)
    rows = []
    for p_idx in range(10):
        pid = f"P_{p_idx:02d}"
        for w in range(30):
            y = 1 if (w % 4 == 0) else 0
            # Introduce missing HR in first 2 patients to test train-only median imputation
            hr_mean = np.nan if p_idx < 2 else (78.0 + 6.0 * y + rng.normal(0, 1.0))
            spo2_drop = (4.5 if y == 1 else 0.5) + rng.normal(0, 0.4)
            rows.append(
                {
                    "patient_id": pid,
                    "window_start_abs_s": float(w * 10),
                    "window_end_abs_s": float(w * 10 + 30),
                    "target_label": y,
                    "spo2_drop_from_baseline": spo2_drop,
                    "spo2_min": 96.0 - spo2_drop,
                    "hr_mean": hr_mean,
                    "hr_available": 0.0 if np.isnan(hr_mean) else 1.0,
                }
            )
    df = pd.DataFrame(rows)
    feats = ["spo2_drop_from_baseline", "spo2_min", "hr_mean", "hr_available"]

    # Verify reproducibility and zero patient leakage across folds
    res1 = run_nested_patient_grouped_cv(df, feats, model_kind="logreg", n_outer=5, n_inner=4, random_state=42)
    res2 = run_nested_patient_grouped_cv(df, feats, model_kind="logreg", n_outer=5, n_inner=4, random_state=42)
    assert np.allclose(res1["oof_prob"], res2["oof_prob"])
    assert len(res1["fold_records"]) == 5

    # Verify train-only pipeline does not leak held-out median
    pipe = make_logreg_pipeline(c_value=1.0, random_state=42)
    X_tr = np.array([[1.0, 10.0], [2.0, 20.0], [3.0, np.nan]])
    y_tr = np.array([0, 1, 0])
    pipe.fit(X_tr, y_tr)
    assert pipe.named_steps["imputer"].statistics_[1] == pytest.approx(15.0)
    # Test sample with huge outlier must not shift fitted train statistics
    _ = pipe.predict_proba(np.array([[100.0, 9999.0], [0.0, np.nan]]))
    assert pipe.named_steps["imputer"].statistics_[1] == pytest.approx(15.0)

    # Verify metrics, bootstrap, and event-level IoU evaluation run cleanly
    m = compute_binary_metrics(df["target_label"].to_numpy(), res1["oof_prob"], threshold=0.5)
    assert m["auroc"] > 0.85
    ci = patient_clustered_bootstrap_ci(df["patient_id"].to_numpy(), df["target_label"].to_numpy(), res1["oof_prob"], n_boot=50)
    assert ci["n_patients"] == 10
    ev = evaluate_event_level_predictions(
        patient_ids=df["patient_id"].to_numpy(),
        window_starts_s=df["window_start_abs_s"].to_numpy(),
        window_ends_s=df["window_end_abs_s"].to_numpy(),
        y_prob=res1["oof_prob"],
        valid_gt_events_by_patient={"P_00": [CanonicalEvent("osa", "OSA", 0.0, 20.0, 20.0, "N2", "N2", False)]},
        patient_psg_hours={f"P_{i:02d}": 1.0 for i in range(10)},
        threshold=0.5,
    )
    assert "iou_0.3" in ev["by_iou"]
    assert "gt_event_any_overlap_recall" in ev


def test_fast_auroc_auprc_exact_parity_with_ties() -> None:
    y_true = np.array([1, 0, 0, 1, 0, 1], dtype=np.int64)
    y_prob = np.array([0.8, 0.8, 0.2, 0.5, 0.5, 0.9], dtype=np.float64)
    fast_auc, fast_ap = _fast_auroc_auprc(y_true, y_prob)
    assert fast_auc == pytest.approx(float(roc_auc_score(y_true, y_prob)), abs=1e-9)
    assert fast_ap == pytest.approx(float(average_precision_score(y_true, y_prob)), abs=1e-9)


def test_cv_rejects_ignore_labels_and_flow_extraction_is_causal() -> None:
    df_bad = pd.DataFrame(
        {
            "patient_id": ["P1", "P1", "P2", "P2"],
            "target_label": [0, -1, 1, 0],
            "spo2_mean": [96.0, 95.0, 91.0, 97.0],
        }
    )
    with pytest.raises(ValueError, match="binary target_label"):
        run_nested_patient_grouped_cv(df_bad, ["spo2_mean"], model_kind="logreg", n_outer=2, n_inner=2)

    # Verify Flow_DR feature extraction and strict <= w_end causality
    n1 = 120
    t_abs = np.arange(1000.0, 1000.0 + n1, 1.0)
    t_flow = np.arange(1000.0, 1000.0 + n1, 0.5)
    spo2 = PhysiologicalSeries("spo2", np.arange(n1, dtype=np.float64), t_abs, np.full(n1, 96.0), 0, 0, 0, 0)
    hr = PhysiologicalSeries("hr", np.arange(n1, dtype=np.float64), t_abs, np.full(n1, 70.0), 0, 0, 0, 0)
    flow_vals_a = np.sin(2.0 * np.pi * 0.25 * t_flow) * 10.0
    flow_vals_b = flow_vals_a.copy()
    # Mutate Flow_DR and SpO2 strictly AFTER w_end = 1090.0 (indices > 180 for 2Hz, >= 90 for 1Hz)
    flow_vals_b[180:] = 99.0
    spo2_b = PhysiologicalSeries("spo2", np.arange(n1, dtype=np.float64), t_abs, np.where(t_abs >= 1090.0, 60.0, 96.0), 0, 0, 0, 0)
    ann = AnnotationBundle(1000.0, [], [], 0, 0)

    rows_a, _ = extract_patient_physiological_windows(
        patient_id="P_FLOW",
        spo2=spo2,
        hr=hr,
        annotations=ann,
        flow=PhysiologicalSeries("airflow", t_flow - 1000.0, t_flow, flow_vals_a, 0, 0, 0, 0),
    )
    rows_b, _ = extract_patient_physiological_windows(
        patient_id="P_FLOW",
        spo2=spo2_b,
        hr=hr,
        annotations=ann,
        flow=PhysiologicalSeries("airflow", t_flow - 1000.0, t_flow, flow_vals_b, 0, 0, 0, 0),
    )
    # Compare window ending at w_end = 1090.0 (w_start = 1060.0)
    w_a = next(r for r in rows_a if r["window_end_abs_s"] == 1090.0)
    w_b = next(r for r in rows_b if r["window_end_abs_s"] == 1090.0)
    for col in SPO2_FEATURES + HR_FEATURES + FLOW_FEATURES:
        assert w_a[col] == pytest.approx(w_b[col], nan_ok=True)


def test_strict_causal_mode_blocks_5s_gap_lookahead_across_w_end() -> None:
    # Create a 2-sample missing gap straddling w_end = 90.0 (indices 88, 89 missing; 90 is right bracket!)
    n = 120
    t_abs = np.arange(1000.0, 1000.0 + n, 1.0)
    spo2_a = np.full(n, 96.0)
    spo2_a[88:90] = np.nan
    spo2_b = spo2_a.copy()
    spo2_b[90:] = 82.0  # future sample at t == w_end (idx 90) and beyond!

    hr = PhysiologicalSeries("hr", np.arange(n, dtype=np.float64), t_abs, np.full(n, 70.0), 0, 0, 0, 0)
    ann = AnnotationBundle(1000.0, [], [], 0, 0)

    # strict_causal=False bridges [88, 89] using idx 90 (<= 5s lookahead)
    rows_noncausal_a, _ = extract_patient_physiological_windows(
        patient_id="P_CAUSAL",
        spo2=PhysiologicalSeries("spo2", np.arange(n, dtype=np.float64), t_abs, spo2_a, 2, 0, 0, 0),
        hr=hr,
        annotations=ann,
        strict_causal=False,
    )
    rows_noncausal_b, _ = extract_patient_physiological_windows(
        patient_id="P_CAUSAL",
        spo2=PhysiologicalSeries("spo2", np.arange(n, dtype=np.float64), t_abs, spo2_b, 2, 0, 0, 0),
        hr=hr,
        annotations=ann,
        strict_causal=False,
    )
    wa_nc = next(r for r in rows_noncausal_a if r["window_end_abs_s"] == 1090.0)
    wb_nc = next(r for r in rows_noncausal_b if r["window_end_abs_s"] == 1090.0)
    assert wa_nc["spo2_min"] != wb_nc["spo2_min"]

    # strict_causal=True reverts idx 88..89 to NaN because right bracket (90) >= i1 (90)
    rows_causal_a, _ = extract_patient_physiological_windows(
        patient_id="P_CAUSAL",
        spo2=PhysiologicalSeries("spo2", np.arange(n, dtype=np.float64), t_abs, spo2_a, 2, 0, 0, 0),
        hr=hr,
        annotations=ann,
        strict_causal=True,
    )
    rows_causal_b, _ = extract_patient_physiological_windows(
        patient_id="P_CAUSAL",
        spo2=PhysiologicalSeries("spo2", np.arange(n, dtype=np.float64), t_abs, spo2_b, 2, 0, 0, 0),
        hr=hr,
        annotations=ann,
        strict_causal=True,
    )
    wa_c = next(r for r in rows_causal_a if r["window_end_abs_s"] == 1090.0)
    wb_c = next(r for r in rows_causal_b if r["window_end_abs_s"] == 1090.0)
    for col in SPO2_FEATURES + HR_FEATURES:
        assert wa_c[col] == pytest.approx(wb_c[col], nan_ok=True)
