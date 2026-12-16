"""Unit tests for Phase 5C-D causal mel-CNN, coarse bag slicing, and complementarity metrics."""

from __future__ import annotations

import numpy as np
import pytest
import torch

from somnisense_advanced.data.readers.sciencedb19070 import CanonicalEvent
from somnisense_advanced.evaluation.postprocessing import HysteresisConfig
from somnisense_advanced.models.audio_baselines import (
    CausalAudioMelCNN1D,
    analyze_audio_phys_complementarity,
    build_coarse_horizon_bags,
    compute_calibration_ece_mce,
    select_validation_subset,
)


def test_causal_mel_cnn_strict_future_invariance_and_compactness() -> None:
    torch.manual_seed(0)
    model = CausalAudioMelCNN1D(n_mels=40, hidden_channels=32).eval()
    n_params = sum(p.numel() for p in model.parameters())
    assert 10_000 < n_params < 60_000

    x_a = torch.randn(2, 40, 400)  # 100 s at 4 Hz
    x_b = x_a.clone()
    x_b[:, :, 240:] = torch.randn(2, 40, 160) * 10.0  # mutate > 60.0 s

    with torch.no_grad():
        y_a = model(x_a)
        y_b = model(x_b)

    assert y_a.shape == (2, 100)
    assert torch.allclose(y_a[:, :60], y_b[:, :60], atol=1e-6)
    assert not torch.allclose(y_a[:, 60:], y_b[:, 60:])


def test_coarse_bags_and_inner_validation_isolation() -> None:
    pids = ["P1"] * 90 + ["P2"] * 90
    t = np.concatenate([np.arange(90.0), np.arange(90.0)])
    feats = np.random.default_rng(1).normal(size=(180, 4)).astype(np.float32)
    y = np.zeros(180, dtype=np.int8)
    y[30:55] = 1  # spans [30, 55) inside [30, 60) -> 25 pos seconds -> label 1
    y[60:80] = -1  # Central/IGNORE block -> dropped
    vm = np.ones(180, dtype=np.float32)

    bags = build_coarse_horizon_bags(
        patient_ids=pids,
        t_abs_1hz=t,
        features_1hz=feats,
        y_1hz=y,
        valid_mask_1hz=vm,
        horizon_s=30,
        min_pos_seconds=10,
    )
    assert bags["features"].shape[1] == 4
    p1_labels = bags["y_bag"][bags["patient_id"] == "P1"].tolist()
    # Block 0 ([0..29]): clean 0; Block 1 ([30..59]): 25 pos s -> 1; Block 2 ([60..89]): 20 ignore + 10 neg -> skipped
    assert p1_labels == [0, 1]

    fit, val = select_validation_subset(
        [f"P{i:02d}" for i in range(1, 21)],
        {f"P{i:02d}": 0.05 + 0.01 * i for i in range(1, 21)},
        val_frac=0.20,
    )
    assert set(fit).isdisjoint(set(val))
    assert len(fit) + len(val) == 20


def test_complementarity_analysis_detects_rescue_and_fp_separation() -> None:
    pids = ["P1"]
    n = 400
    t = {"P1": np.arange(float(n))}
    vm = {"P1": np.ones(n, dtype=bool)}
    gt = {
        "P1": [
            CanonicalEvent("Obstructive Apnea", "Obstructive Apnea", 50.0, 20.0, 70.0, "", "UNKNOWN", False),
            CanonicalEvent("Hypopnea", "HYPO", 150.0, 25.0, 175.0, "", "UNKNOWN", False),
        ]
    }
    yv = np.zeros(n, dtype=np.int8)
    yv[50:70] = 1
    yv[150:175] = 1

    # Physiology detects event 1 (50..70) + creates false alarm at (260..280), misses event 2 (150..175)
    pp = np.full(n, 0.1, dtype=np.float32)
    pp[50:70] = 0.85
    pp[260:280] = 0.80

    # Audio misses event 1 (50..70) or scores high on TP 50..70? Make audio hit 50..70 (TP agreement), rescue 150..175 (FN rescue), stay low on 260..280 (FP rejection)
    pa = np.full(n, 0.1, dtype=np.float32)
    pa[50:70] = 0.78
    pa[150:175] = 0.88
    pa[260:280] = 0.12

    cfg = HysteresisConfig(smooth_s=1, t_enter=0.50, t_exit=0.35, merge_gap_s=0, min_dur_s=10.0)
    res = analyze_audio_phys_complementarity(
        patient_ids=pids,
        t_by_pid=t,
        y_resp_by_pid={"P1": yv},
        vmask_by_pid=vm,
        gt_events_by_pid=gt,
        phys_probs_by_pid={"P1": pp},
        phys_cfg=cfg,
        audio_probs_by_pid={"P1": pa},
        audio_cfg=cfg,
    )
    assert res["phys_matched_tp_iou03"] == 1
    assert res["phys_missed_iou03"] == 1
    assert res["phys_missed_iou03_rescued_iou03"] == 1
    assert res["phys_tp_mean_audio_prob"] > res["phys_fp_mean_audio_prob"]
    assert res["audio_sep_phys_tp_vs_fp_auroc"] == pytest.approx(1.0)
    ece, mce = compute_calibration_ece_mce(np.array([0, 1]), np.array([0.1, 0.9]))
    assert ece == pytest.approx(0.1)
    assert mce == pytest.approx(0.1)
