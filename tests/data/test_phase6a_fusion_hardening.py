"""Phase 6A TDD safety, bounded gate, clipping cutoff, abstention, and causality verification tests."""

from __future__ import annotations

import json

import numpy as np
import pytest
import torch

from somnisense_advanced.data.readers.sciencedb19070 import AnnotationBundle, PhysiologicalSeries
from somnisense_advanced.features.audio_causal import CausalAudioConfig, extract_causal_audio_features
from somnisense_advanced.models.audio_baselines import CausalAudioMelCNN1D
from somnisense_advanced.models.causal_temporal import CausalCNN1D, build_standardized_channels
from somnisense_advanced.models.cross_cohort_audio import (
    apply_unsupervised_robust_scaler,
    compute_causal_trailing_robust_features,
    fit_unsupervised_robust_scaler,
)
from somnisense_advanced.models.multimodal_fusion import FUSION_QC_COLUMNS
from somnisense_advanced.models.multimodal_fusion_phase6a import (
    BoundedQualityGateFusion,
    FittedBoundedQualityGateFusion,
    FittedDualPathBoundaryFusion,
    apply_hard_safety_masks,
    build_causal_audio_edge_features,
    fit_bounded_quality_gate_fusion,
    fit_dual_path_boundary_fusion,
    load_phase6a_fusion_checkpoint,
    reconstruct_events_audio_priority_causal,
    save_phase6a_fusion_checkpoint,
)
from somnisense_advanced.preprocessing.causal_sequence import extract_causal_1hz_patient_sequence


def _make_clean_synthetic_gate(seed: int = 42) -> tuple[FittedBoundedQualityGateFusion, np.ndarray, np.ndarray, np.ndarray, np.ndarray]:
    rng = np.random.default_rng(seed)
    n = 3000
    y = rng.binomial(1, 0.25, size=n).astype(np.int64)
    p_phys = np.clip(0.15 + 0.60 * y + rng.normal(0.0, 0.14, size=n), 0.01, 0.99).astype(np.float32)
    p_aud = np.clip(0.15 + 0.65 * y + rng.normal(0.0, 0.12, size=n), 0.01, 0.99).astype(np.float32)
    qc = np.zeros((n, len(FUSION_QC_COLUMNS)), dtype=np.float32)
    qc[:, 4] = 1.0  # qc_valid_support_frac_30s
    qc[:, 5] = 15.0  # db_30s_iqr_proxy
    qc[:, 6] = 1.0  # spo2_causal_30s_valid_frac
    gate = fit_bounded_quality_gate_fusion(
        y_true=y,
        p_phys=p_phys,
        p_audio=p_aud,
        phys_mask=np.ones(n, dtype=np.float32),
        audio_mask=np.ones(n, dtype=np.float32),
        qc_matrix=qc,
        g_max=2.0,
        use_modality_dropout=True,
        epochs=20,
        seed=seed,
    )
    return gate, p_phys, p_aud, qc, y


def test_bounded_gate_stays_below_gmax_under_extreme_and_nonfinite_qc() -> None:
    gate, p_phys, p_aud, _, _ = _make_clean_synthetic_gate()

    # Adversarial finite + NaN + +-inf QC inputs
    n = 64
    qc_ext = np.zeros((n, len(FUSION_QC_COLUMNS)), dtype=np.float32)
    qc_ext[:, 0] = 0.005  # below 0.01 hard cutoff -> keeps audio alive to stress gate weights directly
    qc_ext[:16, 1:] = 1e12
    qc_ext[16:32, 1:] = -1e12
    qc_ext[32:48, 2:] = np.nan
    qc_ext[48:, 2:] = np.inf

    out = gate.predict_safe(
        p_phys=p_phys[:n],
        p_audio=p_aud[:n],
        phys_mask=np.ones(n),
        audio_mask=np.ones(n),
        qc_matrix=qc_ext,
    )
    assert np.all(np.isfinite(out.probs_abstain))
    assert np.all((out.gate_phys >= 0.0) & (out.gate_phys <= 2.0 + 1e-6))
    assert np.all((out.gate_audio >= 0.0) & (out.gate_audio <= 2.0 + 1e-6))

    # Direct module bound test for arbitrary extreme forward weights
    mod = BoundedQualityGateFusion(len(FUSION_QC_COLUMNS), g_max=2.0)
    with torch.no_grad():
        mod.aud_bias.fill_(100.0)
        mod.aud_gate.weight.fill_(100.0)
        gp, ga = mod.gates(torch.full((5, len(FUSION_QC_COLUMNS)), 1e6), torch.ones(5), torch.ones(5))
    assert torch.all((gp <= 2.0) & (ga <= 2.0))


def test_hard_clip_mask_zeroes_audio_contribution_and_traces_onset_recovery() -> None:
    gate, p_phys, _, qc, _ = _make_clean_synthetic_gate()
    n = 120
    qc_sub = qc[:n].copy()
    # Clipping below threshold (<0.01) -> audio remains active
    qc_sub[:30, 0] = 0.009
    # Severe clipping burst [30..60) and gradual trailing decay [60..90) above 0.01, then recovery [90..120)
    qc_sub[30:90, 0] = np.linspace(0.01, 0.25, 60)
    qc_sub[90:, 0] = 0.002

    out_high_aud = gate.predict_safe(
        p_phys=p_phys[:n],
        p_audio=np.full(n, 0.99, dtype=np.float32),
        phys_mask=np.ones(n),
        audio_mask=np.ones(n),
        qc_matrix=qc_sub,
    )
    out_low_aud = gate.predict_safe(
        p_phys=p_phys[:n],
        p_audio=np.full(n, 0.01, dtype=np.float32),
        phys_mask=np.ones(n),
        audio_mask=np.ones(n),
        qc_matrix=qc_sub,
    )

    assert np.all(out_high_aud.audio_mask_effective[:30] == 1.0)
    assert np.all(out_high_aud.audio_mask_effective[30:90] == 0.0)
    assert np.all(out_high_aud.gate_audio[30:90] == 0.0)
    # Clipped interval predictions are identically invariant to arbitrary corrupted p_audio!
    assert np.allclose(out_high_aud.probs_abstain[30:90], out_low_aud.probs_abstain[30:90], atol=1e-7)
    # Recovery at t >= 90 restores active audio gate
    assert np.all(out_high_aud.audio_mask_effective[90:] == 1.0)
    assert np.all(out_high_aud.gate_audio[90:] > 0.0)

    # Non-finite qc_clip_frac_30s also forces audio_mask_effective = 0.0
    mp_nan, ma_nan, qc_clean = apply_hard_safety_masks(
        phys_mask=np.ones(4),
        audio_mask=np.ones(4),
        qc_matrix=np.array([[np.nan, 0, 0, 0, 1, 10, 1], [0.005, 0, 0, 0, 1, 10, 1], [0.01, 0, 0, 0, 1, 10, 1], [np.inf, 0, 0, 0, 1, 10, 1]], dtype=np.float32),
    )
    assert np.array_equal(ma_nan, np.array([0.0, 1.0, 0.0, 0.0], dtype=np.float32))
    assert np.all(np.isfinite(qc_clean))


def test_abstention_empty_arrays_invalid_dims_and_bad_stats() -> None:
    gate, p_phys, p_aud, qc, _ = _make_clean_synthetic_gate()

    # Both modalities missing -> explicit NaN + abstain_mask == True (never fake 0.5)
    out_ab = gate.predict_safe(
        p_phys=p_phys[:10],
        p_audio=p_aud[:10],
        phys_mask=np.zeros(10),
        audio_mask=np.zeros(10),
        qc_matrix=qc[:10],
    )
    assert np.all(out_ab.abstain_mask)
    assert not np.any(out_ab.valid_pred_mask)
    assert np.all(np.isnan(out_ab.probs_abstain))
    assert np.all(out_ab.gate_phys == 0.0) and np.all(out_ab.gate_audio == 0.0)

    # SpO2 missing + audio masked by clipping -> also triggers explicit abstention
    qc_clip = qc[:10].copy()
    qc_clip[:, 0] = 0.05
    out_clip_miss = gate.predict_safe(
        p_phys=p_phys[:10],
        p_audio=p_aud[:10],
        phys_mask=np.zeros(10),
        audio_mask=np.ones(10),
        qc_matrix=qc_clip,
    )
    assert np.all(out_clip_miss.abstain_mask)
    assert np.all(np.isnan(out_clip_miss.probs_abstain))

    # Empty input arrays handled gracefully at inference
    out_empty = gate.predict_safe(
        p_phys=np.zeros(0, dtype=np.float32),
        p_audio=np.zeros(0, dtype=np.float32),
        phys_mask=np.zeros(0, dtype=np.float32),
        audio_mask=np.zeros(0, dtype=np.float32),
        qc_matrix=np.zeros((0, len(FUSION_QC_COLUMNS)), dtype=np.float32),
    )
    assert len(out_empty.probs_abstain) == 0 and len(out_empty.abstain_mask) == 0

    # Bad tensor rank / bad normalization stats rejected cleanly
    with pytest.raises(ValueError, match="shape"):
        gate.predict_safe(
            p_phys=p_phys[:5],
            p_audio=p_aud[:5],
            phys_mask=np.ones(5),
            audio_mask=np.ones(5),
            qc_matrix=np.zeros((5, 3), dtype=np.float32),
        )
    with pytest.raises(ValueError, match="strictly positive"):
        FittedBoundedQualityGateFusion(
            model_state=gate.model_state,
            n_qc=gate.n_qc,
            qc_mean=np.zeros(gate.n_qc, dtype=np.float32),
            qc_std=np.zeros(gate.n_qc, dtype=np.float32),
        )


def test_boundary_refinement_and_end_to_end_causal_future_invariance() -> None:
    """Mutating future samples (> t=60s) leaves bounded gate, edge features, DualPath & AudioPriority unchanged <=60s."""
    rng = np.random.default_rng(11)
    sr = 4000
    n_sec = 120
    split_s = 60

    pcm_a = rng.normal(0.0, 0.03, size=sr * n_sec).astype(np.float32)
    pcm_b = pcm_a.copy()
    pcm_b[split_s * sr :] = np.clip(rng.normal(0.0, 2.0, size=(n_sec - split_s) * sr), -1.0, 1.0).astype(np.float32)

    spo2_a = (95.0 + rng.normal(0.0, 1.5, size=n_sec)).clip(60.0, 100.0)
    spo2_b = spo2_a.copy()
    spo2_b[split_s:] = 70.0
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

    gate, p_phys_tr, p_aud_tr, qc_tr, y_tr = _make_clean_synthetic_gate(seed=7)
    dual = fit_dual_path_boundary_fusion(
        base_gate=gate,
        y_by_pid={"P0": y_tr[:1200], "P1": y_tr[1200:2400]},
        p_phys_by_pid={"P0": p_phys_tr[:1200], "P1": p_phys_tr[1200:2400]},
        p_aud_by_pid={"P0": p_aud_tr[:1200], "P1": p_aud_tr[1200:2400]},
        m_phys_by_pid={"P0": np.ones(1200), "P1": np.ones(1200)},
        m_aud_by_pid={"P0": np.ones(1200), "P1": np.ones(1200)},
        qc_by_pid={"P0": qc_tr[:1200], "P1": qc_tr[1200:2400]},
        epochs=4,
    )

    torch.manual_seed(0)
    phys_net = CausalCNN1D(in_channels=2, hidden_channels=32).eval()
    aud_net = CausalAudioMelCNN1D(n_mels=40, hidden_channels=32).eval()

    def _run_dual(pcm: np.ndarray, seq) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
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
        out = dual.predict_safe(
            p_phys=pp,
            p_audio=pa,
            phys_mask=seq.spo2_mask,
            audio_mask=a_out.valid_mask_1hz,
            qc_matrix=qc_cols,
        )
        return out.probs_abstain, pa, out.audio_mask_effective

    pa_dual, pa_aud, ma_a = _run_dual(pcm_a, seq_a)
    pb_dual, pb_aud, ma_b = _run_dual(pcm_b, seq_b)

    assert np.allclose(pa_dual[:split_s], pb_dual[:split_s], atol=1e-6)
    # Future clipped segment (>60s) triggers hard audio masking!
    assert np.any(ma_b[split_s:] == 0.0)

    # Also test causal AudioPriority rule terminates cleanly at active recovery without lookahead
    t_arr = np.arange(100.0)
    pc = np.full(100, 0.1)
    pc[20:45] = 0.65
    pa_r = np.full(100, 0.1)
    pa_r[20:32] = 0.85  # audio stops early at t=32 while lingering pc keeps high until t=45
    evs = reconstruct_events_audio_priority_causal(
        t_abs_1hz=t_arr,
        p_conf=pc,
        p_audio=pa_r,
        audio_mask=np.ones(100),
        valid_eval_mask=np.ones(100, dtype=bool),
        t_enter=0.50,
        t_exit=0.35,
        t_aud_exit=0.25,
    )
    assert len(evs) == 1 and evs[0][0] == 20.0 and evs[0][1] < 40.0

    # Verify causal edge features match when future mutated
    e1 = build_causal_audio_edge_features(pa_aud, ma_a)
    e2 = build_causal_audio_edge_features(pb_aud, ma_b)
    assert np.allclose(e1[:split_s], e2[:split_s], atol=1e-6)


def test_cross_cohort_causal_trailing_normalization_and_unlabeled_scaler() -> None:
    rng = np.random.default_rng(123)
    x_a = np.vstack([rng.normal(0.0, 1.0, size=(30, 4)), rng.normal(5.0, 2.0, size=(20, 4))])
    x_b = x_a.copy()
    x_b[18:, :] = 100.0  # Future mutation across recording boundary & inside P1
    pids = ["P1"] * 30 + ["P2"] * 20

    z_a = compute_causal_trailing_robust_features(x_a, patient_ids=pids, window_steps=10)
    z_b = compute_causal_trailing_robust_features(x_b, patient_ids=pids, window_steps=10)
    # Prefix t < 18 in P1 is strictly invariant to future steps >= 18 and to P2
    assert np.allclose(z_a[:18], z_b[:18], atol=1e-6)
    assert np.all(np.isfinite(z_a))

    st = fit_unsupervised_robust_scaler(x_a[:30], pids[:30])
    assert st.n_patients == 1 and st.n_samples == 30
    zs = apply_unsupervised_robust_scaler(x_a[30:], st)
    assert zs.shape == (20, 4) and np.all(np.isfinite(zs))


def test_reproducibility_and_safe_checkpoint_roundtrip(tmp_path) -> None:
    gate1, p_phys, p_aud, qc, y = _make_clean_synthetic_gate(seed=99)
    gate2, _, _, _, _ = _make_clean_synthetic_gate(seed=99)
    out1 = gate1.predict_safe(p_phys=p_phys[:50], p_audio=p_aud[:50], phys_mask=np.ones(50), audio_mask=np.ones(50), qc_matrix=qc[:50])
    out2 = gate2.predict_safe(p_phys=p_phys[:50], p_audio=p_aud[:50], phys_mask=np.ones(50), audio_mask=np.ones(50), qc_matrix=qc[:50])
    assert np.allclose(out1.probs_abstain, out2.probs_abstain, atol=1e-7)

    dual1 = fit_dual_path_boundary_fusion(
        base_gate=gate1,
        y_by_pid={"P0": y[:500]},
        p_phys_by_pid={"P0": p_phys[:500]},
        p_aud_by_pid={"P0": p_aud[:500]},
        m_phys_by_pid={"P0": np.ones(500)},
        m_aud_by_pid={"P0": np.ones(500)},
        qc_by_pid={"P0": qc[:500]},
        epochs=2,
    )
    ckpt_dir = tmp_path / "phase6a_ckpt"
    hashes = save_phase6a_fusion_checkpoint(ckpt_dir, gate=gate1, dual=dual1)
    assert "bounded_gate_sha256" in hashes and "dual_path_sha256" in hashes
    gate_rt, dual_rt = load_phase6a_fusion_checkpoint(ckpt_dir)
    assert dual_rt is not None
    out_d1 = dual1.predict_safe(p_phys=p_phys[:50], p_audio=p_aud[:50], phys_mask=np.ones(50), audio_mask=np.ones(50), qc_matrix=qc[:50])
    out_d2 = dual_rt.predict_safe(p_phys=p_phys[:50], p_audio=p_aud[:50], phys_mask=np.ones(50), audio_mask=np.ones(50), qc_matrix=qc[:50])
    assert np.allclose(out_d1.probs_abstain, out_d2.probs_abstain, atol=1e-7)


def test_checkpoint_sha256_integrity_and_malformed_metadata_rejection(tmp_path) -> None:
    gate, p_phys, p_aud, qc, y = _make_clean_synthetic_gate(seed=101)
    dual = fit_dual_path_boundary_fusion(
        base_gate=gate,
        y_by_pid={"P0": y[:400]},
        p_phys_by_pid={"P0": p_phys[:400]},
        p_aud_by_pid={"P0": p_aud[:400]},
        m_phys_by_pid={"P0": np.ones(400)},
        m_aud_by_pid={"P0": np.ones(400)},
        qc_by_pid={"P0": qc[:400]},
        epochs=2,
    )

    # 1. Modified bounded gate weight file rejected before load
    d_mod_gate = tmp_path / "mod_gate"
    save_phase6a_fusion_checkpoint(d_mod_gate, gate=gate, dual=dual)
    g_bytes = bytearray((d_mod_gate / "bounded_gate_weights.pt").read_bytes())
    g_bytes[-1] ^= 0xFF
    (d_mod_gate / "bounded_gate_weights.pt").write_bytes(bytes(g_bytes))
    with pytest.raises(RuntimeError, match="SHA-256 integrity mismatch"):
        load_phase6a_fusion_checkpoint(d_mod_gate)

    # 2. Modified dual-path weight file rejected before load
    d_mod_dual = tmp_path / "mod_dual"
    save_phase6a_fusion_checkpoint(d_mod_dual, gate=gate, dual=dual)
    d_bytes = bytearray((d_mod_dual / "dual_path_boundary_weights.pt").read_bytes())
    d_bytes[-1] ^= 0xFF
    (d_mod_dual / "dual_path_boundary_weights.pt").write_bytes(bytes(d_bytes))
    with pytest.raises(RuntimeError, match="SHA-256 integrity mismatch"):
        load_phase6a_fusion_checkpoint(d_mod_dual)

    # 3. Missing checksums / missing dual_path_sha256 rejected
    d_no_ck = tmp_path / "no_ck"
    save_phase6a_fusion_checkpoint(d_no_ck, gate=gate, dual=dual)
    meta = json.loads((d_no_ck / "fusion_checkpoint_meta.json").read_text(encoding="utf-8"))
    meta_no_dual_ck = dict(meta, checksums={"bounded_gate_sha256": meta["checksums"]["bounded_gate_sha256"]})
    (d_no_ck / "fusion_checkpoint_meta.json").write_text(json.dumps(meta_no_dual_ck), encoding="utf-8")
    with pytest.raises(ValueError, match="dual_path_sha256"):
        load_phase6a_fusion_checkpoint(d_no_ck)

    meta_no_ck = dict(meta)
    meta_no_ck.pop("checksums")
    (d_no_ck / "fusion_checkpoint_meta.json").write_text(json.dumps(meta_no_ck), encoding="utf-8")
    with pytest.raises(ValueError, match="bounded_gate_sha256"):
        load_phase6a_fusion_checkpoint(d_no_ck)

    # 4. Malformed JSON, non-hex checksum, and missing metadata key rejected
    d_bad_meta = tmp_path / "bad_meta"
    save_phase6a_fusion_checkpoint(d_bad_meta, gate=gate, dual=None)
    meta_bad_hex = json.loads((d_bad_meta / "fusion_checkpoint_meta.json").read_text(encoding="utf-8"))
    meta_bad_hex["checksums"]["bounded_gate_sha256"] = "z" * 64
    (d_bad_meta / "fusion_checkpoint_meta.json").write_text(json.dumps(meta_bad_hex), encoding="utf-8")
    with pytest.raises(ValueError, match="Non-hex SHA-256"):
        load_phase6a_fusion_checkpoint(d_bad_meta)

    (d_bad_meta / "fusion_checkpoint_meta.json").write_text("{not_json", encoding="utf-8")
    with pytest.raises(json.JSONDecodeError):
        load_phase6a_fusion_checkpoint(d_bad_meta)


def test_minor_shape_stats_and_audio_priority_guards() -> None:
    gate, p_phys, p_aud, qc, y = _make_clean_synthetic_gate(seed=102)

    # Empty n==0 branch rejects mismatched masks
    with pytest.raises(ValueError, match="empty 1D"):
        gate.predict_safe(
            p_phys=np.zeros(0, dtype=np.float32),
            p_audio=np.zeros(0, dtype=np.float32),
            phys_mask=np.ones(3, dtype=np.float32),
            audio_mask=np.zeros(0, dtype=np.float32),
            qc_matrix=np.zeros((0, len(FUSION_QC_COLUMNS)), dtype=np.float32),
        )

    # FittedDualPathBoundaryFusion rejects non-positive edge_std and negative delta_max
    with pytest.raises(ValueError, match="strictly positive"):
        FittedDualPathBoundaryFusion(
            base_gate=gate,
            boundary_state={"proj.weight": torch.zeros(1, 1)},
            edge_mean=np.zeros(5, dtype=np.float32),
            edge_std=np.zeros(5, dtype=np.float32),
            delta_max=1.5,
        )
    with pytest.raises(ValueError, match="delta_max"):
        FittedDualPathBoundaryFusion(
            base_gate=gate,
            boundary_state={"proj.weight": torch.zeros(1, 1)},
            edge_mean=np.zeros(5, dtype=np.float32),
            edge_std=np.ones(5, dtype=np.float32),
            delta_max=-0.5,
        )

    # reconstruct_events_audio_priority_causal validates shapes, monotonicity, and NaN audio safely
    with pytest.raises(ValueError, match="identical length"):
        reconstruct_events_audio_priority_causal(
            t_abs_1hz=np.arange(10.0),
            p_conf=np.full(10, 0.5),
            p_audio=np.full(9, 0.5),
            audio_mask=np.ones(10),
            valid_eval_mask=np.ones(10, dtype=bool),
            t_enter=0.5,
            t_exit=0.35,
        )
    with pytest.raises(ValueError, match="monotonically"):
        reconstruct_events_audio_priority_causal(
            t_abs_1hz=np.array([0.0, 2.0, 1.0]),
            p_conf=np.full(3, 0.5),
            p_audio=np.full(3, 0.5),
            audio_mask=np.ones(3),
            valid_eval_mask=np.ones(3, dtype=bool),
            t_enter=0.5,
            t_exit=0.35,
        )
    assert reconstruct_events_audio_priority_causal(
        t_abs_1hz=np.zeros(0),
        p_conf=np.zeros(0),
        p_audio=np.zeros(0),
        audio_mask=np.zeros(0),
        valid_eval_mask=np.zeros(0, dtype=bool),
        t_enter=0.5,
        t_exit=0.35,
    ) == []

    # fit_unsupervised_robust_scaler validates patient_ids length and empty/zero-col arrays
    with pytest.raises(ValueError, match="patient_ids length"):
        fit_unsupervised_robust_scaler(np.ones((5, 3)), ["P1", "P2"])
    with pytest.raises(ValueError, match="non-empty"):
        fit_unsupervised_robust_scaler(np.ones((0, 3)), [])
