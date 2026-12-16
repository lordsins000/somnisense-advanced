"""Unit and integration tests for Phase 4B causal temporal sequence pipeline."""

from __future__ import annotations

from pathlib import Path

import numpy as np
import pytest
import torch

from somnisense_advanced.data.readers.sciencedb19070 import (
    AnnotationBundle,
    CanonicalEvent,
    CanonicalSleepEpoch,
    PhysiologicalSeries,
)
from somnisense_advanced.evaluation.postprocessing import (
    HysteresisConfig,
    causal_moving_average_1hz,
    evaluate_1hz_event_predictions,
    reconstruct_events_from_1hz_probs,
)
from somnisense_advanced.models.causal_temporal import (
    build_temporal_model,
    count_trainable_parameters,
    fit_train_channel_stats,
    predict_patient_sequence_causal,
    save_oof_predictions_atomic,
    split_contiguous_segments,
)
from somnisense_advanced.preprocessing.causal_sequence import (
    extract_causal_1hz_patient_sequence,
)


def _make_synthetic_patient(
    pid: str = "P_SYN",
    n_sec: int = 300,
    gap_slice: slice | None = None,
    with_flow: bool = True,
) -> tuple[PhysiologicalSeries, PhysiologicalSeries, AnnotationBundle, list[CanonicalSleepEpoch], PhysiologicalSeries | None]:
    t0 = 80000.0
    t_abs = t0 + np.arange(n_sec, dtype=np.float64)
    spo2_vals = np.full(n_sec, 97.0, dtype=np.float64)
    spo2_vals[120:155] = 89.0
    hr_vals = np.full(n_sec, 68.0, dtype=np.float64)
    hr_vals[115:150] = 82.0
    if gap_slice is not None:
        spo2_vals[gap_slice] = np.nan

    spo2 = PhysiologicalSeries("spo2", np.arange(n_sec, dtype=np.float64), t_abs, spo2_vals, 0, 0, 0, 0)
    hr = PhysiologicalSeries("hr", np.arange(n_sec, dtype=np.float64), t_abs, hr_vals, 0, 0, 0, 0)
    ann = AnnotationBundle(
        record_start_abs_seconds=79000.0,
        awake_intervals_abs=[],
        events=[
            CanonicalEvent("osa", "OSA", t0 + 110.0, 25.0, t0 + 135.0, "N2", "N2", False),
            CanonicalEvent("hypo", "HYPO", t0 + 210.0, 6.0, t0 + 216.0, "N1", "N1", True),
        ],
        used_evnet_start_typo=0,
        malformed_events=0,
    )
    stages = [CanonicalSleepEpoch(i + 1, t0 + 30.0 * i, "N2", "N2") for i in range(n_sec // 30)]
    flow = None
    if with_flow:
        t_flow = t0 + np.arange(n_sec * 2, dtype=np.float64) * 0.5
        f_vals = np.sin(2.0 * np.pi * 0.25 * (t_flow - t0)) * 12.0
        f_vals[220:270] *= 0.1  # airflow reduction during event
        flow = PhysiologicalSeries("airflow", t_flow - t0, t_flow, f_vals, 0, 0, 0, 0)
    return spo2, hr, ann, stages, flow


def test_causal_1hz_extraction_masks_sub10s_and_computes_causal_flow() -> None:
    spo2, hr, ann, stages, flow = _make_synthetic_patient(gap_slice=slice(20, 90))  # 70s gap > 60s
    seq = extract_causal_1hz_patient_sequence(
        patient_id="P_SYN", spo2=spo2, hr=hr, annotations=ann, sleep_stages=stages, flow=flow
    )
    assert np.all(seq.y_1hz[110:135] == 1)
    assert np.all(seq.y_1hz[210:216] == -1)  # sub-10s event masked
    assert np.all(seq.y_1hz[20:90] == -1)  # missing SpO2 gap masked
    assert np.all(seq.y_1hz[150:190] == 0)
    assert seq.flow_mean_raw is not None and seq.flow_rms_raw is not None
    # Segment ID increments across >60s SpO2 gap
    segs = split_contiguous_segments(seq)
    assert len(segs) == 2


@pytest.mark.parametrize("arch", ["causal_cnn", "causal_tcn", "causal_gru"])
def test_strict_causality_across_all_models_zero_future_leakage(arch: str) -> None:
    torch.manual_seed(42)
    spo2_a, hr_a, ann, stages, flow_a = _make_synthetic_patient(n_sec=280)
    spo2_b, hr_b, _, _, flow_b = _make_synthetic_patient(n_sec=280)

    # Mutate all signals strictly AFTER t_cut = 140s (including t + 0.5s at idx 281 for 2 Hz Flow_DR)
    t_cut = 140
    spo2_b.values[t_cut + 1 :] = 55.0
    hr_b.values[t_cut + 1 :] = 195.0
    assert flow_b is not None
    flow_b.values[t_cut * 2 + 1 :] = 99.0

    seq_a = extract_causal_1hz_patient_sequence(
        patient_id="PA", spo2=spo2_a, hr=hr_a, annotations=ann, sleep_stages=stages, flow=flow_a
    )
    seq_b = extract_causal_1hz_patient_sequence(
        patient_id="PA", spo2=spo2_b, hr=hr_b, annotations=ann, sleep_stages=stages, flow=flow_b
    )

    stats = fit_train_channel_stats([seq_a], "spo2_hr_flow")
    model = build_temporal_model(arch, in_channels=7, hidden_channels=32)
    n_params = count_trainable_parameters(model)
    assert n_params < 200_000

    p_a = predict_patient_sequence_causal(model, seq_a, stats, "spo2_hr_flow", torch.device("cpu"))
    p_b = predict_patient_sequence_causal(model, seq_b, stats, "spo2_hr_flow", torch.device("cpu"))
    assert np.allclose(p_a[: t_cut + 1], p_b[: t_cut + 1], atol=1e-6)


def test_causal_postprocessing_hysteresis_and_oof_persistence(tmp_path: Path) -> None:
    t_abs = np.arange(1000.0, 1200.0, 1.0)
    probs = np.full(200, 0.1, dtype=np.float64)
    probs[25:48] = 0.80  # 23s active event (delay +5s relative to GT 20..45)
    probs[50:53] = 0.70  # 3s short spike separated by 2s gap -> merged if merge_gap_s=5
    probs[120:124] = 0.75  # 4s isolated spike -> filtered out by min_dur_s=10

    # Causal moving average at t=25 must not see probs[26:]
    p_alt = probs.copy()
    p_alt[26:] = 0.0
    assert causal_moving_average_1hz(probs, 5)[25] == pytest.approx(causal_moving_average_1hz(p_alt, 5)[25])

    cfg = HysteresisConfig(smooth_s=1, t_enter=0.5, t_exit=0.3, merge_gap_s=5, min_dur_s=10.0)
    preds = reconstruct_events_from_1hz_probs(t_abs, probs, cfg)
    assert len(preds) == 1
    assert preds[0] == pytest.approx((1025.0, 1053.0))

    ev_res = evaluate_1hz_event_predictions(
        patient_ids=["P1"],
        t_abs_by_patient={"P1": t_abs},
        probs_by_patient={"P1": probs},
        valid_mask_by_patient={"P1": np.ones(200, dtype=bool)},
        gt_events_by_patient={"P1": [CanonicalEvent("osa", "OSA", 1020.0, 25.0, 1045.0, "N2", "N2", False)]},
        patient_hours={"P1": 200.0 / 3600.0},
        cfg=cfg,
        stage_code_by_patient={"P1": np.full(200, 2, dtype=np.int8)},
        iou_thresholds=(0.3, 0.5),
    )
    assert ev_res["by_iou"]["iou_0.3"]["matched_tp"] == 1
    assert ev_res["by_iou"]["iou_0.3"]["median_detection_delay_s"] == pytest.approx(5.0)
    assert ev_res["fragmentation_ratio"] == pytest.approx(1.0)

    out_npz = tmp_path / "oof_predictions.npz"
    save_oof_predictions_atomic(
        out_npz,
        patient_pseudonyms=np.array(["P1"] * 200),
        timestamps_abs_s=t_abs,
        y_true=np.zeros(200, dtype=np.int8),
        y_prob=probs.astype(np.float32),
        outer_fold=np.zeros(200, dtype=np.int8),
        spo2_valid_mask=np.ones(200, dtype=np.uint8),
        hr_valid_mask=np.ones(200, dtype=np.uint8),
        experiment_id="P4B-01",
        model_id="CausalCNN1D",
    )
    assert out_npz.exists()


def test_paired_patient_clustered_bootstrap_runs() -> None:
    from somnisense_advanced.evaluation.metrics import paired_patient_clustered_bootstrap

    pids = np.array(["P1"] * 40 + ["P2"] * 40 + ["P3"] * 40 + ["P4"] * 40)
    y = np.tile(np.array([0, 0, 1, 1], dtype=np.int64), 40)
    pa = np.where(y == 1, 0.8, 0.2)
    pb = np.where(y == 1, 0.6, 0.4)
    res = paired_patient_clustered_bootstrap(pids, y, pa, pb, n_boot=50, seed=42)
    assert res["delta_auroc"]["mean"] == pytest.approx(0.0, abs=1e-6)
    assert res["delta_brier"]["mean"] < 0.0


def test_smoothing_resets_across_jumps_type_hints_and_oof_validation(tmp_path: Path) -> None:
    import typing
    from somnisense_advanced.models.causal_temporal import sample_causal_training_chunks

    # Verify type hints resolve cleanly (no missing Optional)
    hints = typing.get_type_hints(reconstruct_events_from_1hz_probs)
    assert "valid_eval_mask" in hints

    # Smoothing must reset across invalid mask and >1.5s jump (must not bleed 0.90 into next segment)
    t_abs = np.concatenate([np.arange(0.0, 20.0), np.arange(30.0, 50.0)])
    probs = np.full(40, 0.1)
    probs[:20] = 0.90
    vmask = np.ones(40, dtype=bool)
    preds = reconstruct_events_from_1hz_probs(
        t_abs, probs, HysteresisConfig(smooth_s=11, t_enter=0.5, t_exit=0.3, merge_gap_s=0, min_dur_s=10.0), valid_eval_mask=vmask
    )
    assert len(preds) == 1 and preds[0][1] <= 20.0

    # Verify sample_causal_training_chunks masks warmup and stays single-patient
    spo2, hr, ann, stages, flow = _make_synthetic_patient(n_sec=400)
    seq = extract_causal_1hz_patient_sequence(patient_id="P_CHK", spo2=spo2, hr=hr, annotations=ann, sleep_stages=stages, flow=flow)
    stats = fit_train_channel_stats([seq], "spo2_hr")
    X_chk, y_chk = sample_causal_training_chunks([seq], stats, "spo2_hr", chunk_len=360, warmup_len=120, stride=180)
    assert X_chk.shape[1:] == (4, 360)
    assert np.all(y_chk[:, :120] == -1)

    # Verify save_oof_predictions_atomic rejects mismatched lengths
    with pytest.raises(ValueError, match="length"):
        save_oof_predictions_atomic(
            tmp_path / "bad.npz",
            patient_pseudonyms=np.array(["P1"]),
            timestamps_abs_s=np.array([1.0, 2.0]),
            y_true=np.array([0], dtype=np.int8),
            y_prob=np.array([0.5], dtype=np.float32),
            outer_fold=np.array([0], dtype=np.int8),
            spo2_valid_mask=np.array([1], dtype=np.uint8),
            hr_valid_mask=np.array([1], dtype=np.uint8),
            experiment_id="X",
            model_id="M",
        )


def test_empirical_receptive_field_matches_documented_inclusive_lengths() -> None:
    for arch, expected_lag in (("causal_cnn", 120), ("causal_tcn", 186)):
        torch.manual_seed(0)
        m = build_temporal_model(arch, in_channels=4, hidden_channels=64).eval()
        x0 = torch.zeros(1, 4, 260)
        t_eval = 220
        with torch.no_grad():
            y0 = m(x0)[0, t_eval].item()
        max_lag = 0
        for lag in range(210):
            x1 = x0.clone()
            x1[0, 0, t_eval - lag] = 1.0
            with torch.no_grad():
                if abs(m(x1)[0, t_eval].item() - y0) > 1e-7:
                    max_lag = lag
        assert max_lag == expected_lag
        # Verify strict zero future dependency
        x_fut = x0.clone()
        x_fut[0, :, t_eval + 1 :] = 5.0
        with torch.no_grad():
            assert abs(m(x_fut)[0, t_eval].item() - y0) == 0.0
