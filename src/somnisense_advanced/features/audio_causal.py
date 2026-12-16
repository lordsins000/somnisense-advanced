"""Strictly causal audio preprocessing, spectral/mel transform, and quality-aware feature extraction.

Zero future-sample lookahead invariant:
At discrete evaluation timestamp ``t_k`` (1.0 Hz grid), every feature and log-mel frame
uses solely audio samples with timestamps ``<= t_k`` mapped through validated clock parameters.
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Optional

import numpy as np


@dataclass(frozen=True)
class CausalAudioConfig:
    """Configuration for strictly causal audio framing and multi-horizon aggregation."""

    sample_rate_hz: int = 4000
    subframe_s: float = 0.25  # 4 Hz strictly causal subframes ending <= t
    short_frame_s: float = 2.0
    primary_horizon_s: float = 30.0
    sensitivity_horizon_s: float = 10.0
    n_mels: int = 40
    n_mfcc: int = 8
    f_min_hz: float = 40.0
    f_max_hz: float = 1900.0  # Shared 4 kHz Nyquist-safe upper bound (4000/2 = 2000 Hz)
    silence_rms_norm: float = 1e-4


def _hz_to_mel(f_hz: np.ndarray | float) -> np.ndarray | float:
    return 2595.0 * np.log10(1.0 + np.asarray(f_hz, dtype=np.float64) / 700.0)


def _mel_to_hz(mel: np.ndarray) -> np.ndarray:
    return 700.0 * (10.0 ** (np.asarray(mel, dtype=np.float64) / 2595.0) - 1.0)


def build_mel_filterbank(
    *,
    sample_rate_hz: int,
    n_fft: int,
    n_mels: int = 40,
    f_min_hz: float = 40.0,
    f_max_hz: float = 1900.0,
) -> np.ndarray:
    """Construct area-normalized triangular Mel filterbank ``[n_mels, n_fft // 2 + 1]``."""
    nyq = sample_rate_hz / 2.0
    hi = min(float(f_max_hz), nyq * 0.98)
    lo = max(1.0, float(f_min_hz))
    mels = np.linspace(_hz_to_mel(lo), _hz_to_mel(hi), n_mels + 2)
    hz_pts = _mel_to_hz(mels)
    fft_freqs = np.fft.rfftfreq(n_fft, d=1.0 / sample_rate_hz)

    fb = np.zeros((n_mels, len(fft_freqs)), dtype=np.float64)
    for m in range(n_mels):
        f_l, f_c, f_r = hz_pts[m], hz_pts[m + 1], hz_pts[m + 2]
        if f_c > f_l:
            up = (fft_freqs - f_l) / (f_c - f_l)
            fb[m] = np.maximum(fb[m], np.where((fft_freqs >= f_l) & (fft_freqs <= f_c), up, 0.0))
        if f_r > f_c:
            down = (f_r - fft_freqs) / (f_r - f_c)
            dn_mask = (fft_freqs > f_c) & (fft_freqs <= f_r)
            fb[m, dn_mask] = down[dn_mask]
        enorm = 2.0 / max(f_r - f_l, 1e-6)
        fb[m] *= enorm
    return fb.astype(np.float32)


def _dct_type2_matrix(n_mfcc: int, n_mels: int) -> np.ndarray:
    """Orthonormal DCT-II matrix ``[n_mfcc, n_mels]``."""
    n = np.arange(n_mels, dtype=np.float64)[None, :]
    k = np.arange(n_mfcc, dtype=np.float64)[:, None]
    mat = np.cos(np.pi / n_mels * (n + 0.5) * k)
    mat[0, :] *= np.sqrt(1.0 / n_mels)
    if n_mfcc > 1:
        mat[1:, :] *= np.sqrt(2.0 / n_mels)
    return mat.astype(np.float32)


def _causal_trailing_mean(x: np.ndarray, win_len: int) -> np.ndarray:
    """Strictly causal trailing mean over ``[i - win_len + 1, i]`` along axis 0."""
    arr = np.asarray(x, dtype=np.float64)
    n = arr.shape[0]
    if n == 0:
        return arr.copy()
    pad_zero = np.zeros((1,) + arr.shape[1:], dtype=np.float64)
    csum = np.concatenate([pad_zero, np.cumsum(arr, axis=0)], axis=0)
    idx = np.arange(n, dtype=np.int64)
    starts = np.maximum(0, idx - win_len + 1)
    counts = (idx - starts + 1).astype(np.float64)
    while counts.ndim < arr.ndim:
        counts = counts[..., None]
    return (csum[idx + 1] - csum[starts]) / counts


def _causal_trailing_std(x: np.ndarray, win_len: int) -> np.ndarray:
    """Strictly causal trailing standard deviation along axis 0."""
    m1 = _causal_trailing_mean(x, win_len)
    m2 = _causal_trailing_mean(np.asarray(x, dtype=np.float64) ** 2, win_len)
    var = np.maximum(0.0, m2 - m1 * m1)
    return np.sqrt(var)


def _causal_trailing_quantiles_1d(x: np.ndarray, win_len: int, qs: tuple[float, ...]) -> np.ndarray:
    """Exact strictly causal trailing quantiles on 1D vector over ``[i - win_len + 1, i]``."""
    from numpy.lib.stride_tricks import sliding_window_view

    arr = np.asarray(x, dtype=np.float64)
    n = len(arr)
    out = np.empty((n, len(qs)), dtype=np.float64)
    if n == 0:
        return out
    edge = min(win_len - 1, n)
    for i in range(edge):
        out[i] = np.percentile(arr[: i + 1], qs)
    if n >= win_len:
        wins = sliding_window_view(arr, win_len)  # shape [n - win_len + 1, win_len]
        out[win_len - 1 :] = np.percentile(wins, qs, axis=1).T
    return out


def _causal_trailing_slope_1d(x: np.ndarray, win_len: int) -> np.ndarray:
    """Exact strictly causal trailing OLS slope over normalized step index."""
    arr = np.asarray(x, dtype=np.float64)
    n = len(arr)
    out = np.zeros(n, dtype=np.float64)
    if n < 2:
        return out
    from numpy.lib.stride_tricks import sliding_window_view

    for i in range(1, min(win_len - 1, n)):
        w = arr[: i + 1]
        t = np.arange(i + 1, dtype=np.float64)
        tc = t - np.mean(t)
        out[i] = float(np.dot(tc, w - np.mean(w)) / max(np.dot(tc, tc), 1e-12))
    if n >= win_len:
        wins = sliding_window_view(arr, win_len)
        t = np.arange(win_len, dtype=np.float64)
        tc = t - np.mean(t)
        denom = float(np.dot(tc, tc))
        wm = wins - np.mean(wins, axis=1, keepdims=True)
        out[win_len - 1 :] = (wm @ tc) / denom
    return out


def resample_audio_onto_reference_1hz_timeline(
    pcm16: np.ndarray,
    *,
    sample_rate_hz: int,
    n_target_1hz: int,
    slope: float = 1.0,
    intercept_s: float = 0.0,
) -> tuple[np.ndarray, np.ndarray]:
    """Map raw audio onto exact ``n_target_1hz * sample_rate_hz`` polygraph grid causally.

    For polygraph sample time ``t_poly``, source audio time is ``t_audio = (t_poly - intercept_s) / slope``.
    Samples outside ``[0, audio_dur)`` are marked invalid (``valid_1hz = 0.0``) instead of wrapped.
    """
    n_audio = len(pcm16)
    n_out = int(n_target_1hz) * int(sample_rate_hz)
    if abs(slope - 1.0) < 1e-11 and abs(intercept_s) < 1e-9:
        out = np.zeros(n_out, dtype=np.float32)
        copy_n = min(n_audio, n_out)
        out[:copy_n] = pcm16[:copy_n].astype(np.float32) / 32768.0
        n_full_sec = copy_n // sample_rate_hz
        valid_1hz = np.zeros(n_target_1hz, dtype=np.float32)
        valid_1hz[:n_full_sec] = 1.0
        return out, valid_1hz

    if n_audio < 2 or n_target_1hz == 0:
        return np.zeros(n_out, dtype=np.float32), np.zeros(n_target_1hz, dtype=np.float32)

    audio_f = pcm16.astype(np.float32) / 32768.0
    t_poly = np.arange(n_out, dtype=np.float64) / float(sample_rate_hz)
    t_audio_idx = ((t_poly - float(intercept_s)) / float(slope)) * float(sample_rate_hz)

    valid_sample = (t_audio_idx >= 0.0) & (t_audio_idx <= float(n_audio - 1))
    clipped_idx = np.clip(t_audio_idx, 0.0, float(n_audio - 1))
    i0 = np.floor(clipped_idx).astype(np.int64)
    i1 = np.minimum(n_audio - 1, i0 + 1)
    frac = (clipped_idx - i0).astype(np.float32)
    warped = np.where(valid_sample, (1.0 - frac) * audio_f[i0] + frac * audio_f[i1], 0.0).astype(np.float32)

    # Mark 1 Hz seconds valid only if all samples in the trailing second exist in source audio
    valid_per_sec = np.all(valid_sample.reshape(n_target_1hz, sample_rate_hz), axis=1).astype(np.float32)
    return warped, valid_per_sec


@dataclass(frozen=True)
class CausalAudioFeaturesOutput:
    """Causal 1 Hz handcrafted+QC feature matrix and compact causal log-mel patches."""

    feature_names: tuple[str, ...]
    features_1hz: np.ndarray  # float32 [T_1hz, F]
    mel_4hz: np.ndarray  # float16 [T_1hz * 4, n_mels] compact 4 Hz causal log-mel
    valid_mask_1hz: np.ndarray  # float32 [T_1hz]


def extract_causal_audio_features(
    audio_norm: np.ndarray,
    valid_mask_1hz: Optional[np.ndarray] = None,
    *,
    cfg: Optional[CausalAudioConfig] = None,
    horizon_s: Optional[float] = None,
) -> CausalAudioFeaturesOutput:
    """Extract strictly causal features & 4 Hz log-mel spectrograms ending at <= t_k.

    Subframe ``j`` on the 4 Hz grid (steps of 0.25 s; ``j = 4*k + 3`` aligns cleanly to
    integer second ``t_k = k.0 s``) consumes strictly ``N_sub = int(0.25 * fs)`` samples
    ending at ``j`` (no future samples beyond ``t_k``).
    """
    c = cfg or CausalAudioConfig()
    h_sec = float(horizon_s if horizon_s is not None else c.primary_horizon_s)
    sub_samples = int(round(c.subframe_s * c.sample_rate_hz))
    if sub_samples <= 0 or (c.sample_rate_hz % sub_samples) != 0:
        raise ValueError("sample_rate_hz must be cleanly divisible by 0.25 s subframe length")

    n_1hz = len(audio_norm) // c.sample_rate_hz
    if n_1hz == 0:
        return CausalAudioFeaturesOutput(
            feature_names=(),
            features_1hz=np.zeros((0, 0), dtype=np.float32),
            mel_4hz=np.zeros((0, c.n_mels), dtype=np.float16),
            valid_mask_1hz=np.zeros(0, dtype=np.float32),
        )

    vmask = (
        np.ones(n_1hz, dtype=np.float32)
        if valid_mask_1hz is None
        else np.asarray(valid_mask_1hz[:n_1hz], dtype=np.float32)
    )
    n_sub = n_1hz * 4  # 4 subframes per 1 s; index 4*k + 3 is right-aligned at [k, k+1) ending at t_k+1
    # Wait: define evaluation index t_k as integer second index k in [0, T_1hz - 1]
    # where window at index k covers samples [k*fs, (k+1)*fs - 1] (trailing 1.0 s bin ending at (k+1).0 s,
    # matching Phase 4B 1Hz label/signal grid where bucket k paints [k, k+1)).
    x = np.asarray(audio_norm[: n_1hz * c.sample_rate_hz], dtype=np.float32)
    frames = x.reshape(n_sub, sub_samples)

    # Time-domain QC per 0.25 s subframe
    clip_sub = np.mean(np.abs(frames) >= (32767.0 / 32768.0 - 1e-5), axis=1)
    zero_sub = np.mean(frames == 0.0, axis=1)
    rms_sub = np.sqrt(np.mean(frames * frames, axis=1, dtype=np.float64) + 1e-12)
    log_rms_sub = np.log(rms_sub + 1e-6)
    db_sub = 20.0 * np.log10(rms_sub + 1e-9)
    silent_sub = (rms_sub < c.silence_rms_norm).astype(np.float64)
    zcr_sub = np.mean((frames[:, 1:] * frames[:, :-1]) < 0.0, axis=1)

    # Spectral & Mel representation on padded power-of-two FFT (strictly within subframe, 0 future leakage)
    n_fft = 1024 if sub_samples <= 1024 else 2048
    hann = np.hanning(sub_samples).astype(np.float32)
    spec = np.fft.rfft(frames * hann[None, :], n=n_fft, axis=1)
    pow_spec = (np.abs(spec) ** 2).astype(np.float64) / float(np.sum(hann * hann))
    freqs = np.fft.rfftfreq(n_fft, d=1.0 / c.sample_rate_hz)

    band_mask = (freqs >= c.f_min_hz) & (freqs <= min(c.f_max_hz, c.sample_rate_hz * 0.49))
    f_band = freqs[band_mask]
    p_band = pow_spec[:, band_mask] + 1e-18
    p_tot = np.sum(p_band, axis=1)
    p_prob = p_band / p_tot[:, None]

    spec_centroid = np.sum(p_prob * f_band[None, :], axis=1)
    spec_bw = np.sqrt(np.maximum(0.0, np.sum(p_prob * ((f_band[None, :] - spec_centroid[:, None]) ** 2), axis=1)))
    cum_p = np.cumsum(p_prob, axis=1)
    rolloff_idx = np.argmax(cum_p >= 0.85, axis=1)
    spec_rolloff = f_band[rolloff_idx]
    spec_flatness = np.exp(np.mean(np.log(p_band), axis=1)) / np.mean(p_band, axis=1)
    spec_entropy = -np.sum(p_prob * np.log(p_prob + 1e-18), axis=1) / np.log(float(len(f_band)))

    p_prob_prev = np.vstack([p_prob[:1], p_prob[:-1]])
    spec_flux = np.sqrt(np.sum((p_prob - p_prob_prev) ** 2, axis=1))

    # Fixed physiological acoustic frequency bands inside Nyquist
    def _band_frac(f_lo: float, f_hi: float) -> np.ndarray:
        m = (f_band >= f_lo) & (f_band < f_hi)
        return np.sum(p_band[:, m], axis=1) / p_tot if np.any(m) else np.zeros(n_sub, dtype=np.float64)

    b_40_150 = _band_frac(40.0, 150.0)
    b_150_450 = _band_frac(150.0, 450.0)
    b_450_1000 = _band_frac(450.0, 1000.0)
    b_1000_1900 = _band_frac(1000.0, 1900.01)

    fb = build_mel_filterbank(
        sample_rate_hz=c.sample_rate_hz,
        n_fft=n_fft,
        n_mels=c.n_mels,
        f_min_hz=c.f_min_hz,
        f_max_hz=c.f_max_hz,
    )
    mel_energy = np.maximum(pow_spec @ fb.T, 1e-10)
    log_mel_4hz = np.log(mel_energy).astype(np.float32)

    dct_mat = _dct_type2_matrix(c.n_mfcc, c.n_mels)
    mfcc_4hz = log_mel_4hz @ dct_mat.T  # [n_sub, n_mfcc]

    # Causal modulation features along 4 Hz log-RMS stream
    w_short = max(2, int(round(c.short_frame_s / c.subframe_s)))  # e.g. 8 subframes = 2 s
    w_long = max(8, int(round(h_sec / c.subframe_s)))  # e.g. 120 subframes = 30 s
    w_1hz = 4  # 1.0 s bin end index

    # Causal abrupt amplitude jump > 12 dB between adjacent subframes
    db_jump = np.concatenate([[0.0], (np.abs(np.diff(db_sub)) > 12.0).astype(np.float64)])

    # Causal snore-like acoustic burst detector: local energy > trailing 30s median + 6 dB AND spectral centroid <= 650 Hz
    db_q = _causal_trailing_quantiles_1d(db_sub, w_long, (10.0, 50.0, 90.0))
    db_p10, db_p50, db_p90 = db_q[:, 0], db_q[:, 1], db_q[:, 2]
    snore_burst_4hz = ((db_sub > (db_p50 + 6.0)) & (spec_centroid <= 650.0) & (silent_sub < 0.5)).astype(np.float64)

    # Burst onset count & mean burst duration causally within trailing w_long subframes
    snore_onset_4hz = np.concatenate([[snore_burst_4hz[0]], np.maximum(0.0, np.diff(snore_burst_4hz))])

    # Causal breathing-cadence vs apnea-cycle amplitude modulation energy (strictly trailing causal bandpass filter)
    # 0.15-0.45 Hz breathing modulation at 4 Hz via causal moving-average difference: (0.5 s MA) - (2.0 s MA)
    env_demean = log_rms_sub - _causal_trailing_mean(log_rms_sub, w_long)
    mod_breath = _causal_trailing_mean(env_demean, 2) - _causal_trailing_mean(env_demean, 8)
    mod_apnea = _causal_trailing_mean(env_demean, 16) - _causal_trailing_mean(env_demean, w_long)
    mod_breath_pow = _causal_trailing_mean(mod_breath ** 2, w_long)
    mod_apnea_pow = _causal_trailing_mean(mod_apnea ** 2, w_long)

    # Downsample strictly causally at right edge of every 1.0 s bucket: index idx_end = 3, 7, 11, ... (k*4 + 3)
    end_idx = np.arange(n_1hz, dtype=np.int64) * w_1hz + (w_1hz - 1)

    # Aggregate valid audio support causally on 1 Hz mask
    support_30s = _causal_trailing_mean(vmask, max(1, int(round(h_sec))))

    cols: list[tuple[str, np.ndarray]] = []
    # Short causal frame (2 s trailing)
    for name, arr_4hz in (
        ("log_rms_short", log_rms_sub),
        ("zcr_short", zcr_sub),
        ("spec_centroid_short", spec_centroid),
        ("spec_bw_short", spec_bw),
        ("spec_rolloff_short", spec_rolloff),
        ("spec_flatness_short", spec_flatness),
        ("spec_entropy_short", spec_entropy),
        ("spec_flux_short", spec_flux),
        ("band_40_150_short", b_40_150),
        ("band_150_450_short", b_150_450),
        ("band_450_1000_short", b_450_1000),
        ("band_1000_1900_short", b_1000_1900),
    ):
        cols.append((name, _causal_trailing_mean(arr_4hz, w_short)[end_idx]))

    # Horizon causal aggregations (30 s primary or 10 s sensitivity)
    cols.append(("log_rms_h_mean", _causal_trailing_mean(log_rms_sub, w_long)[end_idx]))
    cols.append(("log_rms_h_std", _causal_trailing_std(log_rms_sub, w_long)[end_idx]))
    cols.append(("db_h_p10", db_p10[end_idx]))
    cols.append(("db_h_p50", db_p50[end_idx]))
    cols.append(("db_h_p90", db_p90[end_idx]))
    cols.append(("db_h_iqr_proxy", (db_p90 - db_p10)[end_idx]))
    cols.append(("short_minus_h_log_rms", (_causal_trailing_mean(log_rms_sub, w_short) - _causal_trailing_mean(log_rms_sub, w_long))[end_idx]))
    cols.append(("log_rms_h_slope", _causal_trailing_slope_1d(log_rms_sub, w_long)[end_idx]))

    cols.append(("zcr_h_mean", _causal_trailing_mean(zcr_sub, w_long)[end_idx]))
    cols.append(("zcr_h_std", _causal_trailing_std(zcr_sub, w_long)[end_idx]))
    cols.append(("spec_centroid_h_mean", _causal_trailing_mean(spec_centroid, w_long)[end_idx]))
    cols.append(("spec_centroid_h_std", _causal_trailing_std(spec_centroid, w_long)[end_idx]))
    cols.append(("spec_bw_h_mean", _causal_trailing_mean(spec_bw, w_long)[end_idx]))
    cols.append(("spec_rolloff_h_mean", _causal_trailing_mean(spec_rolloff, w_long)[end_idx]))
    cols.append(("spec_flatness_h_mean", _causal_trailing_mean(spec_flatness, w_long)[end_idx]))
    cols.append(("spec_entropy_h_mean", _causal_trailing_mean(spec_entropy, w_long)[end_idx]))
    cols.append(("spec_flux_h_mean", _causal_trailing_mean(spec_flux, w_long)[end_idx]))
    cols.append(("spec_flux_h_std", _causal_trailing_std(spec_flux, w_long)[end_idx]))

    cols.append(("band_40_150_h_mean", _causal_trailing_mean(b_40_150, w_long)[end_idx]))
    cols.append(("band_150_450_h_mean", _causal_trailing_mean(b_150_450, w_long)[end_idx]))
    cols.append(("band_450_1000_h_mean", _causal_trailing_mean(b_450_1000, w_long)[end_idx]))
    cols.append(("band_1000_1900_h_mean", _causal_trailing_mean(b_1000_1900, w_long)[end_idx]))

    cols.append(("mod_breath_pow_h", mod_breath_pow[end_idx]))
    cols.append(("mod_apnea_pow_h", mod_apnea_pow[end_idx]))
    cols.append(("mod_ratio_apnea_breath", (mod_apnea_pow[end_idx] + 1e-9) / (mod_breath_pow[end_idx] + 1e-6)))

    snore_frac_h = _causal_trailing_mean(snore_burst_4hz, w_long)[end_idx]
    snore_onsets_h = _causal_trailing_mean(snore_onset_4hz, w_long)[end_idx] * float(w_long)
    snore_mean_dur = (snore_frac_h * h_sec) / np.maximum(snore_onsets_h, 0.5)
    cols.append(("snore_burst_frac_h", snore_frac_h))
    cols.append(("snore_burst_onsets_h", snore_onsets_h))
    cols.append(("snore_burst_mean_dur_s", np.where(snore_onsets_h >= 0.5, snore_mean_dur, 0.0)))

    # MFCC 1..n_mfcc (skip c0 redundancy via full 0..n_mfcc-1 short & h_mean)
    mfcc_short = _causal_trailing_mean(mfcc_4hz, w_short)[end_idx]
    mfcc_h_mean = _causal_trailing_mean(mfcc_4hz, w_long)[end_idx]
    for m_i in range(c.n_mfcc):
        cols.append((f"mfcc_{m_i}_short", mfcc_short[:, m_i]))
        cols.append((f"mfcc_{m_i}_h_mean", mfcc_h_mean[:, m_i]))

    # Signal-quality indicators
    cols.append(("qc_clip_frac_h", _causal_trailing_mean(clip_sub, w_long)[end_idx]))
    cols.append(("qc_zero_frac_h", _causal_trailing_mean(zero_sub, w_long)[end_idx]))
    cols.append(("qc_silent_frac_h", _causal_trailing_mean(silent_sub, w_long)[end_idx]))
    cols.append(("qc_abrupt_jump_frac_h", _causal_trailing_mean(db_jump, w_long)[end_idx]))
    cols.append(("qc_valid_support_frac_h", support_30s))

    feat_names = tuple(name for name, _ in cols)
    feat_mat = np.column_stack([np.asarray(arr, dtype=np.float32) for _, arr in cols])
    return CausalAudioFeaturesOutput(
        feature_names=feat_names,
        features_1hz=feat_mat,
        mel_4hz=log_mel_4hz.astype(np.float16),
        valid_mask_1hz=vmask.astype(np.float32),
    )
