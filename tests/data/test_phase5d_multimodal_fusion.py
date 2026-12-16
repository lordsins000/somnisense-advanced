"""Unit and end-to-end causality tests for Phase 5D nested multimodal fusion."""

from __future__ import annotations

import numpy as np
import pytest
import torch

from somnisense_advanced.data.readers.sciencedb19070 import (
    AnnotationBundle,
    PhysiologicalSeries,
)
from somnisense_advanced.features.audio_causal import CausalAudioConfig, extract_causal_audio_features
from somnisense_advanced.models.audio_baselines import CausalAudioMelCNN1D
from somnisense_advanced.models.causal_temporal import CausalCNN1D, build_standardized_channels
from somnisense_advanced.models.multimodal_fusion import (
    FUSION_QC_COLUMNS,
    build_fusion_tabular_features,
    fit_quality_aware_gated_fusion,
    safe_masked_logits,
    summarize_probs_logit_shift_check,
    verify_nested_folds_disjoint,
)
from somnisense_advanced.preprocessing.causal_sequence import extract_causal_1hz_patient_sequence


def test_nested_fold_disjointness_catches_leakage_and_passes_valid() -> None:
    pids = [f"ADV_APSAA_{i:04d}" for i in range(1, 17)]
    outer = [
        (pids[4:], pids[:4]),
        (pids[:4] + pids[8:], pids[4:8]),
        (pids[:8] + pids[12:], pids[8:12]),
        (pids[:12], pids[12:]),
    ]
    inner = [
        [([p for j, p in enumerate(tr) if j % 3 != k], [p for j, p in enumerate(tr) if j % 3 == k]) for k in range(3)]
        for tr, _ in outer
    ]
    verify_nested_folds_disjoint(pids, outer, inner)

    # Inject outer-test leakage into inner fit
    bad_inner = [list(inner[0])] + inner[1:]
    bad_inner[0][0] = (list(bad_inner[0][0][0]) + [pids[0]], bad_inner[0][0][1])
    with pytest.raises(RuntimeError, match="exposes outer test"):
        verify_nested_folds_disjoint(pids, outer, bad_inner)


def test_fusion_input_validation_and_missing_modality_neutrality() -> None:
    # Missing modality entries (mask=0) must produce exact 0.0 logit even if raw prob is NaN or extreme
    p = np.array([0.8, np.nan, 0.2, 0.9999], dtype=np.float32)
    m = np.array([1.0, 0.0, 1.0, 0.0], dtype=np.float32)
    z = safe_masked_logits(p, m)
    assert np.all(np.isfinite(z))
    assert z[1] == 0.0 and z[3] == 0.0
    assert z[0] > 1.0 and z[2] < -1.0

    with pytest.raises(ValueError, match="finite"):
        safe_masked_logits(np.array([0.5, np.nan]), np.array([1.0, 1.0]))

    # -1 IGNORE targets must fail explicitly if not masked before fusion training
    with pytest.raises(ValueError, match="binary"):
        fit_quality_aware_gated_fusion(
            y_true=np.array([0, -1, 1, 0]),
            p_phys=np.array([0.2, 0.3, 0.8, 0.1]),
            p_audio=np.array([0.2, 0.4, 0.7, 0.2]),
            phys_mask=np.ones(4),
            audio_mask=np.ones(4),
            qc_matrix=np.zeros((4, len(FUSION_QC_COLUMNS)), dtype=np.float32),
        )


def test_quality_gate_respects_modality_masks_and_dropout_fallback() -> None:
    rng = np.random.default_rng(42)
    n = 4000
    y = rng.binomial(1, 0.25, size=n).astype(np.int64)
    p_phys = np.clip(0.15 + 0.60 * y + rng.normal(0.0, 0.15, size=n), 0.01, 0.99).astype(np.float32)
    p_aud = np.clip(0.15 + 0.65 * y + rng.normal(0.0, 0.12, size=n), 0.01, 0.99).astype(np.float32)
    qc = np.zeros((n, len(FUSION_QC_COLUMNS)), dtype=np.float32)
    qc[:, 4] = 1.0  # audio support
    qc[:, 6] = 1.0  # spo2 support

    gate = fit_quality_aware_gated_fusion(
        y_true=y,
        p_phys=p_phys,
        p_audio=p_aud,
        phys_mask=np.ones(n, dtype=np.float32),
        audio_mask=np.ones(n, dtype=np.float32),
        qc_matrix=qc,
        use_modality_dropout=True,
        epochs=25,
        seed=42,
    )

    # Normal vs Audio-Missing: gp > 0, ga == 0 when audio_mask == 0
    pr_both, gp_both, ga_both = gate.predict_proba_and_gates(
        p_phys=p_phys[:100],
        p_audio=p_aud[:100],
        phys_mask=np.ones(100),
        audio_mask=np.ones(100),
        qc_matrix=qc[:100],
    )
    assert np.all(gp_both > 0.05) and np.all(ga_both > 0.05)

    pr_no_aud, gp_na, ga_na = gate.predict_proba_and_gates(
        p_phys=p_phys[:100],
        p_audio=np.full(100, 0.99, dtype=np.float32),  # adversarial missing prob ignored
        phys_mask=np.ones(100),
        audio_mask=np.zeros(100),
        qc_matrix=qc[:100],
    )
    assert np.all(ga_na == 0.0)
    assert np.all(gp_na > 0.05)
    # Changing missing modality score does not change fused output
    pr_no_aud2, _, _ = gate.predict_proba_and_gates(
        p_phys=p_phys[:100],
        p_audio=np.full(100, 0.01, dtype=np.float32),
        phys_mask=np.ones(100),
        audio_mask=np.zeros(100),
        qc_matrix=qc[:100],
    )
    assert np.allclose(pr_no_aud, pr_no_aud2, atol=1e-6)


def test_tabular_qc_sanitization_shape_guards_and_logit_corr() -> None:
    p_p = np.array([0.1, 0.4, 0.8, 0.9], dtype=np.float32)
    p_a = np.array([0.2, 0.5, 0.7, 0.95], dtype=np.float32)
    m = np.ones(4, dtype=np.float32)
    qc_bad = np.array(
        [
            [0.0, np.nan],
            [np.inf, -np.inf],
            [0.3, 0.4],
            [0.1, 0.2],
        ],
        dtype=np.float32,
    )
    feat = build_fusion_tabular_features(
        p_phys=p_p,
        p_audio=p_a,
        phys_mask=m,
        audio_mask=m,
        qc_matrix=qc_bad,
    )
    assert feat.shape == (4, 8)
    assert np.all(np.isfinite(feat))
    assert feat[0, 7] == 0.0 and feat[1, 6] == 0.0 and feat[1, 7] == 0.0

    with pytest.raises(ValueError, match="2D"):
        build_fusion_tabular_features(
            p_phys=p_p,
            p_audio=p_a,
            phys_mask=m,
            audio_mask=m,
            qc_matrix=np.ones(4, dtype=np.float32),
        )

    gate = fit_quality_aware_gated_fusion(
        y_true=np.array([0, 0, 1, 1]),
        p_phys=p_p,
        p_audio=p_a,
        phys_mask=m,
        audio_mask=m,
        qc_matrix=qc_bad,
        qc_names=("qc_a", "qc_b"),
        epochs=2,
    )
    probs, gp, ga = gate.predict_proba_and_gates(
        p_phys=p_p,
        p_audio=p_a,
        phys_mask=m,
        audio_mask=m,
        qc_matrix=qc_bad,
    )
    assert np.all(np.isfinite(probs)) and np.all(np.isfinite(gp)) and np.all(np.isfinite(ga))
    with pytest.raises(ValueError, match="expected 2 columns"):
        gate.predict_proba_and_gates(
            p_phys=p_p,
            p_audio=p_a,
            phys_mask=m,
            audio_mask=m,
            qc_matrix=np.zeros((4, 3), dtype=np.float32),
        )

    assert summarize_probs_logit_shift_check(p_p, p_a) > 0.9
    assert summarize_probs_logit_shift_check(np.full(4, 0.5), p_a) == 0.0


def test_end_to_end_multimodal_future_sample_causality_invariance() -> None:
    """Mutating BOTH raw audio and raw SpO2 after t=60s must leave fused outputs <=60s untouched."""
    rng = np.random.default_rng(7)
    sr = 4000
    n_sec = 120
    split_s = 60

    pcm_a = (rng.normal(0.0, 0.03, size=sr * n_sec)).astype(np.float32)
    pcm_b = pcm_a.copy()
    pcm_b[split_s * sr :] = rng.normal(0.0, 0.5, size=(n_sec - split_s) * sr).astype(np.float32)

    spo2_a = (95.0 + rng.normal(0.0, 1.5, size=n_sec)).clip(60.0, 100.0)
    spo2_b = spo2_a.copy()
    spo2_b[split_s:] = 72.0

    hr_a = np.full(n_sec, 68.0)
    ann = AnnotationBundle(record_start_abs_seconds=0.0, awake_intervals_abs=[], events=[], used_evnet_start_typo=0, malformed_events=0)
    seq_a = extract_causal_1hz_patient_sequence(
        patient_id="P_CAUSAL",
        spo2=PhysiologicalSeries("spo2", np.arange(float(n_sec)), np.arange(float(n_sec)), spo2_a, 0, 0, 0, 0),
        hr=PhysiologicalSeries("hr", np.arange(float(n_sec)), np.arange(float(n_sec)), hr_a, 0, 0, 0, 0),
        annotations=ann,
    )
    seq_b = extract_causal_1hz_patient_sequence(
        patient_id="P_CAUSAL",
        spo2=PhysiologicalSeries("spo2", np.arange(float(n_sec)), np.arange(float(n_sec)), spo2_b, 0, 0, 0, 0),
        hr=PhysiologicalSeries("hr", np.arange(float(n_sec)), np.arange(float(n_sec)), hr_a, 0, 0, 0, 0),
        annotations=ann,
    )

    torch.manual_seed(0)
    phys_net = CausalCNN1D(in_channels=2, hidden_channels=32).eval()
    aud_net = CausalAudioMelCNN1D(n_mels=40, hidden_channels=32).eval()
    gate = fit_quality_aware_gated_fusion(
        y_true=rng.binomial(1, 0.3, size=200),
        p_phys=rng.uniform(0.1, 0.9, size=200),
        p_audio=rng.uniform(0.1, 0.9, size=200),
        phys_mask=np.ones(200),
        audio_mask=np.ones(200),
        qc_matrix=np.zeros((200, len(FUSION_QC_COLUMNS)), dtype=np.float32),
        epochs=5,
    )

    def _run_pipeline(pcm: np.ndarray, seq) -> np.ndarray:
        a_out = extract_causal_audio_features(pcm, cfg=CausalAudioConfig(sample_rate_hz=sr))
        f_idx = {n: i for i, n in enumerate(a_out.feature_names)}
        qc_cols = np.column_stack(
            [
                a_out.features_1hz[:, f_idx["qc_clip_frac_h"]],
                a_out.features_1hz[:, f_idx["qc_zero_frac_h"]],
                a_out.features_1hz[:, f_idx["qc_silent_frac_h"]],
                a_out.features_1hz[:, f_idx["qc_abrupt_jump_frac_h"]],
                a_out.features_1hz[:, f_idx["qc_valid_support_frac_h"]],
                a_out.features_1hz[:, f_idx["db_h_iqr_proxy"]],
                seq.spo2_causal_30s_valid_frac,
            ]
        ).astype(np.float32)
        with torch.no_grad():
            xp = build_standardized_channels(seq, {"spo2": (93.0, 4.0)}, "spo2_only")
            pp = torch.sigmoid(phys_net(torch.from_numpy(xp[None, :, :]))).squeeze(0).numpy()
            xm = a_out.mel_4hz.astype(np.float32).T[None, :, :]
            pa = torch.sigmoid(aud_net(torch.from_numpy(xm))).squeeze(0).numpy()
        pf, _, _ = gate.predict_proba_and_gates(
            p_phys=pp,
            p_audio=pa,
            phys_mask=seq.spo2_mask,
            audio_mask=a_out.valid_mask_1hz,
            qc_matrix=qc_cols,
        )
        return pf

    fused_a = _run_pipeline(pcm_a, seq_a)
    fused_b = _run_pipeline(pcm_b, seq_b)

    assert np.allclose(fused_a[:split_s], fused_b[:split_s], atol=1e-6)
    assert not np.allclose(fused_a[split_s:], fused_b[split_s:])
