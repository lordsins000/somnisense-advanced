"""Unit tests verifying 0.0 s causal audio invariance, mel shapes, QC flags, and affine mapping."""

from __future__ import annotations

import numpy as np
import pytest

from somnisense_advanced.features.audio_causal import (
    CausalAudioConfig,
    extract_causal_audio_features,
    resample_audio_onto_reference_1hz_timeline,
)


def test_causal_audio_features_strict_zero_future_lookahead_invariance() -> None:
    rng = np.random.default_rng(123)
    sr = 4000
    n_sec = 120
    pcm_a = (rng.normal(0.0, 0.05, size=sr * n_sec) * 32768.0).clip(-32767, 32767).astype(np.int16)
    pcm_b = pcm_a.copy()
    # Mutate all samples strictly after t = 60.0 s
    split_sec = 60
    pcm_b[split_sec * sr :] = rng.integers(-32767, 32767, size=(n_sec - split_sec) * sr, dtype=np.int16)

    cfg = CausalAudioConfig(sample_rate_hz=sr, short_frame_s=2.0, primary_horizon_s=30.0)
    out_a = extract_causal_audio_features(pcm_a.astype(np.float32) / 32768.0, cfg=cfg)
    out_b = extract_causal_audio_features(pcm_b.astype(np.float32) / 32768.0, cfg=cfg)

    assert out_a.features_1hz.shape == (n_sec, len(out_a.feature_names))
    assert len(out_a.feature_names) == 61
    assert out_a.mel_4hz.shape == (n_sec * 4, cfg.n_mels)

    # First 60 integer seconds [0..59] (and 240 4Hz mel frames) depend SOLELY on samples < 60.0 s
    assert np.array_equal(out_a.features_1hz[:split_sec], out_b.features_1hz[:split_sec])
    assert np.array_equal(out_a.mel_4hz[: split_sec * 4], out_b.mel_4hz[: split_sec * 4])
    # Seconds >= 60.0 s MUST differ after heavy mutation
    assert not np.allclose(out_a.features_1hz[split_sec:], out_b.features_1hz[split_sec:])


def test_affine_resample_boundary_masking_and_snore_qc_detection() -> None:
    sr = 4000
    n_sec = 90
    t = np.arange(sr * n_sec, dtype=np.float64) / sr
    # Quiet background noise with clipped snore burst at 40..50 s and dead zero at 60..70 s
    rng = np.random.default_rng(9)
    sig = rng.normal(0.0, 0.002, size=sr * n_sec)
    sig[40 * sr : 50 * sr] += 0.25 * np.sin(2.0 * np.pi * 240.0 * t[40 * sr : 50 * sr])
    sig[42 * sr : 43 * sr] = 1.0  # saturated clip
    sig[60 * sr : 70 * sr] = 0.0  # silence
    pcm = np.clip(sig * 32768.0, -32768, 32767).astype(np.int16)

    warped, vmask = resample_audio_onto_reference_1hz_timeline(
        pcm, sample_rate_hz=sr, n_target_1hz=n_sec, slope=1.0, intercept_s=2.0
    )
    # t_poly in [0, 2) maps to t_audio < 0 -> masked invalid (0.0)
    assert np.all(vmask[:2] == 0.0)
    assert np.all(vmask[2:-1] == 1.0)

    out30 = extract_causal_audio_features(warped, vmask, horizon_s=30.0)
    out10 = extract_causal_audio_features(warped, vmask, horizon_s=10.0)
    idx = {name: i for i, name in enumerate(out30.feature_names)}

    assert float(out30.features_1hz[46, idx["snore_burst_frac_h"]]) > 0.05
    assert float(out30.features_1hz[46, idx["qc_clip_frac_h"]]) > 0.01
    assert float(out10.features_1hz[70, idx["qc_silent_frac_h"]]) > 0.80
    assert float(out30.features_1hz[0, idx["qc_valid_support_frac_h"]]) == pytest.approx(0.0)
