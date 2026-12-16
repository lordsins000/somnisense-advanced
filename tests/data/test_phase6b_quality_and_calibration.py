"""Phase 6B unit tests: causal audio quality features, temporal support bounds, and DualPath calibration."""

from __future__ import annotations

import numpy as np
import pytest

from somnisense_advanced.features.audio_causal import CausalAudioConfig
from somnisense_advanced.features.audio_quality_phase6b import (
    PHASE6B_QC_TEMPORAL_SUPPORT_S,
    evaluate_audio_quality_rule_mask,
    extract_causal_audio_quality_6b,
)
from somnisense_advanced.models.calibration_phase6b import (
    compute_reliability_diagram_bins,
    fit_phase6b_calibrator,
    load_phase6b_calibrator_json,
    save_phase6b_calibrator_json,
)


def test_phase6b_quality_strict_zero_future_lookahead_and_finite_support() -> None:
    rng = np.random.default_rng(7)
    sr = 4000
    n_sec = 160
    split_s = 70

    pcm_a = rng.normal(0.0, 0.02, size=sr * n_sec).astype(np.float32)
    pcm_b = pcm_a.copy()
    # Future corruption: intense rail saturation + DC shift + NaN strictly > split_s
    pcm_b[split_s * sr : (split_s + 20) * sr] = 1.0
    pcm_b[(split_s + 20) * sr : (split_s + 25) * sr] = np.nan

    vm_a = np.ones(n_sec, dtype=np.float32)
    vm_b = vm_a.copy()
    vm_b[split_s:] = 0.0

    cfg = CausalAudioConfig(sample_rate_hz=sr)
    out_a = extract_causal_audio_quality_6b(pcm_a, vm_a, cfg=cfg)
    out_b = extract_causal_audio_quality_6b(pcm_b, vm_b, cfg=cfg)

    assert tuple(out_a.support_seconds) == tuple(PHASE6B_QC_TEMPORAL_SUPPORT_S[k] for k in out_a.feature_names)
    assert np.all(np.isfinite(out_a.features_1hz)) and np.all(np.isfinite(out_b.features_1hz))
    # Strict 0.0 s future lookahead across ALL 1s, 30s, 60s, and 120s features before split_s
    assert np.allclose(out_a.features_1hz[:split_s], out_b.features_1hz[:split_s], atol=1e-6)
    # NaN corruption zeroes valid_mask_1hz on affected seconds
    assert np.all(out_b.valid_mask_1hz[split_s + 20 : split_s + 25] == 0.0)

    # Verify exact finite support horizon of <=30s features after clipping ends at t=90s
    fidx = {n: i for i, n in enumerate(out_b.feature_names)}
    # Clipping runs [70, 90) -> 30s features remain affected during [90, 120), then clear strictly by t>=120s!
    assert out_b.features_1hz[85, fidx["qc6b_clip_frac_30s_rail"]] > 0.5
    assert out_b.features_1hz[125, fidx["qc6b_clip_frac_30s_rail"]] == 0.0
    assert out_b.features_1hz[85, fidx["qc6b_dc_offset_1s"]] > 0.9
    assert out_b.features_1hz[91, fidx["qc6b_dc_offset_1s"]] < 0.05


def test_phase6b_quality_detects_gain_clipping_silence_dc_and_partial_dropout() -> None:
    rng = np.random.default_rng(19)
    sr = 4000
    n_sec = 90
    cfg = CausalAudioConfig(sample_rate_hz=sr)

    # Quiet snore bursts amplified by 8x -> hits near85/half50 & longest clip run even with minimal 1.0 rail
    clean = rng.normal(0.0, 0.001, size=sr * n_sec).astype(np.float32)
    clean[40 * sr : 45 * sr] += 0.08 * np.sin(2.0 * np.pi * 180.0 * np.arange(5 * sr) / sr).astype(np.float32)
    amp8x = np.clip(clean * 8.0, -1.0, 1.0).astype(np.float32)

    q_clean = extract_causal_audio_quality_6b(clean, cfg=cfg)
    q_amp = extract_causal_audio_quality_6b(amp8x, cfg=cfg)
    fidx = {n: i for i, n in enumerate(q_clean.feature_names)}

    assert float(np.max(q_clean.features_1hz[:, fidx["qc6b_clip_frac_1s_half50"]])) == 0.0
    assert float(np.max(q_amp.features_1hz[:, fidx["qc6b_clip_frac_1s_half50"]])) > 0.15
    assert float(np.max(q_amp.features_1hz[:, fidx["qc6b_noise_floor_db_30s"]])) > float(
        np.max(q_clean.features_1hz[:, fidx["qc6b_noise_floor_db_30s"]])
    ) + 15.0

    # 60s support correctly lags recovery after [0, 45) dropout while 30s fills sooner
    vm = np.ones(n_sec, dtype=np.float32)
    vm[:45] = 0.0
    q_drop = extract_causal_audio_quality_6b(clean, vm, cfg=cfg)
    m30 = evaluate_audio_quality_rule_mask(q_drop.features_1hz, q_drop.feature_names, min_support_30s=0.70)
    m60 = evaluate_audio_quality_rule_mask(q_drop.features_1hz, q_drop.feature_names, min_support_60s=0.70)
    assert np.sum(m60) < np.sum(m30)

    # Empty array handled safely cleanly
    q_empty = extract_causal_audio_quality_6b(np.zeros(0, dtype=np.float32), cfg=cfg)
    assert q_empty.features_1hz.shape == (0, len(PHASE6B_QC_TEMPORAL_SUPPORT_S))


def test_phase6b_calibration_methods_and_reliability_bins() -> None:
    rng = np.random.default_rng(42)
    z = rng.normal(0.0, 1.5, size=3000)
    p_true = 1.0 / (1.0 + np.exp(-z))
    # Simulate positive-shifted DualPath probabilities (+0.7 logit bias)
    p_raw = 1.0 / (1.0 + np.exp(-(z + 0.7)))
    y = rng.binomial(1, p_true).astype(np.int64)

    raw_rel = compute_reliability_diagram_bins(y, p_raw, n_bins=10)
    assert raw_rel["ece"] > 0.10

    for kind in ("temperature_only", "platt", "isotonic", "cubic_logit"):
        cal = fit_phase6b_calibrator(kind, y[:1500], p_raw[:1500])
        p_cal = cal.transform(p_raw[1500:])
        assert np.all(np.isfinite(p_cal)) and np.all((p_cal > 0.0) & (p_cal < 1.0))
        rel = compute_reliability_diagram_bins(y[1500:], p_cal, n_bins=10)
        if kind == "platt":
            assert abs(cal.intercept + 0.7) < 0.25
            assert rel["ece"] < 0.03
        elif kind != "temperature_only":
            assert rel["ece"] < raw_rel["ece"] * 0.5

    with pytest.raises(ValueError, match="binary"):
        fit_phase6b_calibrator("platt", np.array([0, -1, 1]), np.array([0.2, 0.3, 0.8]))


def test_phase6b_calibrator_json_sha256_roundtrip_and_tamper_rejection(tmp_path, monkeypatch) -> None:
    rng = np.random.default_rng(77)
    z = rng.normal(0.0, 1.0, size=500)
    p = 1.0 / (1.0 + np.exp(-z))
    y = rng.binomial(1, p).astype(np.int64)
    for kind in ("temperature_only", "platt", "isotonic", "cubic_logit"):
        cal = fit_phase6b_calibrator(kind, y, p)
        f = tmp_path / f"cal_{kind}.json"
        save_phase6b_calibrator_json(f, cal, fold=0)
        cal_rt = load_phase6b_calibrator_json(f)
        assert np.allclose(cal.transform(p), cal_rt.transform(p), atol=1e-6)

    # Tamper payload -> SHA-256 rejection
    f_tamper = tmp_path / "cal_platt.json"
    txt = f_tamper.read_text(encoding="utf-8").replace('"fold": 0', '"fold": 1')
    f_tamper.write_text(txt, encoding="utf-8")
    with pytest.raises(RuntimeError, match="SHA-256 mismatch"):
        load_phase6b_calibrator_json(f_tamper)

    # Unsupported schema kind rejection
    f_bad = tmp_path / "bad_kind.json"
    f_bad.write_text('{"payload": {"kind": "unknown_kind"}, "payload_sha256": "00"}', encoding="utf-8")
    with pytest.raises(ValueError, match="schema or unsupported kind"):
        load_phase6b_calibrator_json(f_bad)

    # Symlink rejection (prior to .resolve())
    from pathlib import Path
    f_sym = tmp_path / "cal_temperature_only.json"
    orig_is_symlink = Path.is_symlink
    monkeypatch.setattr(Path, "is_symlink", lambda self: True if self == f_sym else orig_is_symlink(self))
    with pytest.raises(RuntimeError, match="Refusing symlink"):
        load_phase6b_calibrator_json(f_sym)


def test_phase6b_quality_nonfinite_rule_mask_and_length_guards() -> None:
    cfg = CausalAudioConfig(sample_rate_hz=4000)
    with pytest.raises(ValueError, match="valid_mask_1hz must be 1D"):
        extract_causal_audio_quality_6b(np.zeros(4000 * 5, dtype=np.float32), np.ones(3, dtype=np.float32), cfg=cfg)

    fnames = tuple(PHASE6B_QC_TEMPORAL_SUPPORT_S.keys())
    q_mat = np.zeros((3, len(fnames)), dtype=np.float32)
    q_mat[:, fnames.index("qc6b_valid_support_frac_30s")] = 1.0
    q_mat[:, fnames.index("qc6b_valid_support_frac_60s")] = 1.0
    # -inf and NaN in upper-bounded / lower-bounded QC cols must fail closed (False)
    q_mat[1, fnames.index("qc6b_spec_flatness_30s")] = -np.inf
    q_mat[2, fnames.index("qc6b_valid_support_frac_60s")] = np.nan
    mask = evaluate_audio_quality_rule_mask(
        q_mat,
        fnames,
        clip_rail_30s_max=0.01,
        spec_flatness_30s_max=0.45,
        min_support_60s=0.70,
    )
    assert mask.tolist() == [True, False, False]
