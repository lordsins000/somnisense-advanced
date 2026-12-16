"""Phase 6B-02: Strictly causal audio quality intelligence with explicit temporal support bounds."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Optional

import numpy as np
import torch

from somnisense_advanced.features.audio_causal import CausalAudioConfig, _causal_trailing_mean, build_mel_filterbank


def _causal_trailing_p10_p90_1hz(db_sub: np.ndarray, w_long: int, end_idx: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
    """Exact strictly causal trailing 10th/90th percentiles evaluated solely at 1 Hz ``end_idx`` rows."""
    from numpy.lib.stride_tricks import sliding_window_view

    n_1hz = len(end_idx)
    p10 = np.empty(n_1hz, dtype=np.float64)
    p90 = np.empty(n_1hz, dtype=np.float64)
    if n_1hz == 0:
        return p10, p90
    sub_min = w_long - 1
    first_full = int(np.searchsorted(end_idx, sub_min, side="left"))
    for k in range(first_full):
        q10, q90 = np.percentile(db_sub[: end_idx[k] + 1], (10.0, 90.0))
        p10[k], p90[k] = q10, q90
    if first_full < n_1hz:
        wins = sliding_window_view(db_sub, w_long)[end_idx[first_full:] - sub_min]
        # Exact linear interpolation at q=0.10 and q=0.90 for window size N via O(N) partition
        pos10 = 0.10 * (w_long - 1)
        lo10, hi10 = int(np.floor(pos10)), int(np.ceil(pos10))
        f10 = pos10 - lo10
        pos90 = 0.90 * (w_long - 1)
        lo90, hi90 = int(np.floor(pos90)), int(np.ceil(pos90))
        f90 = pos90 - lo90
        part = np.partition(wins, (lo10, hi10, lo90, hi90), axis=1)
        p10[first_full:] = (1.0 - f10) * part[:, lo10] + f10 * part[:, hi10]
        p90[first_full:] = (1.0 - f90) * part[:, lo90] + f90 * part[:, hi90]
    return p10, p90


def _causal_trailing_max_1d(x: np.ndarray, win_len: int) -> np.ndarray:
    """Strictly causal trailing maximum over ``[max(0, i - win_len + 1), i]``."""
    from numpy.lib.stride_tricks import sliding_window_view

    arr = np.asarray(x, dtype=np.float64)
    n = len(arr)
    if n == 0:
        return arr.copy()
    if win_len <= 1:
        return arr.copy()
    out = np.empty(n, dtype=np.float64)
    edge = min(win_len - 1, n)
    out[:edge] = np.maximum.accumulate(arr[:edge])
    if n >= win_len:
        wins = sliding_window_view(arr, win_len)
        out[win_len - 1 :] = np.max(wins, axis=1)
    return out


def _max_consecutive_run_length(mask_2d: np.ndarray) -> np.ndarray:
    """Compute maximum consecutive True run length along axis 1 for each row."""
    m = np.asarray(mask_2d, dtype=bool)
    n_rows, n_cols = m.shape
    out = np.zeros(n_rows, dtype=np.int32)
    if n_rows == 0 or n_cols == 0:
        return out
    has_any = np.any(m, axis=1)
    all_true = np.all(m, axis=1)
    out[all_true] = n_cols
    todo = np.flatnonzero(has_any & (~all_true))
    for r in todo:
        padded = np.concatenate([[False], m[r], [False]])
        diff = np.diff(padded.astype(np.int8))
        starts = np.flatnonzero(diff == 1)
        ends = np.flatnonzero(diff == -1)
        out[r] = int(np.max(ends - starts))
    return out


# Exact documented inclusive causal support (seconds) for every Phase 6B candidate quality feature
PHASE6B_QC_TEMPORAL_SUPPORT_S: dict[str, float] = {
    "qc6b_clip_frac_1s_rail": 1.0,
    "qc6b_clip_frac_1s_near85": 1.0,
    "qc6b_clip_frac_1s_half50": 1.0,
    "qc6b_longest_clip_run_1s_samples": 1.0,
    "qc6b_longest_zero_run_1s_samples": 1.0,
    "qc6b_dc_offset_1s": 1.0,
    "qc6b_crest_factor_1s": 1.0,
    "qc6b_spec_flatness_1s": 1.0,
    "qc6b_clip_frac_30s_rail": 30.0,
    "qc6b_clip_frac_30s_near85": 30.0,
    "qc6b_clip_frac_30s_half50": 30.0,
    "qc6b_longest_clip_run_30s_samples": 30.0,
    "qc6b_longest_zero_run_30s_samples": 30.0,
    "qc6b_dc_offset_30s": 30.0,
    "qc6b_crest_factor_30s": 30.0,
    "qc6b_spec_flatness_30s": 30.0,
    "qc6b_silent_frac_30s": 30.0,
    "qc6b_zero_frac_30s": 30.0,
    "qc6b_db_iqr_30s": 30.0,
    "qc6b_noise_floor_db_30s": 30.0,
    "qc6b_abrupt_jump_frac_30s": 30.0,
    "qc6b_valid_support_frac_30s": 30.0,
    "qc6b_valid_support_frac_60s": 60.0,
    "qc6b_noise_floor_jump_30s_vs_120s": 120.0,
}


@dataclass(frozen=True)
class CausalAudioQuality6BOutput:
    """Phase 6B strictly causal waveform & spectral quality features (0.0 s future lookahead)."""

    feature_names: tuple[str, ...]
    features_1hz: np.ndarray  # float32 [T_1hz, F]
    support_seconds: tuple[float, ...]
    valid_mask_1hz: np.ndarray  # float32 [T_1hz]
    mel_4hz: Optional[np.ndarray] = None  # float16 [T_1hz * 4, n_mels] when requested


def extract_causal_audio_quality_6b(
    audio_norm: np.ndarray,
    valid_mask_1hz: Optional[np.ndarray] = None,
    *,
    cfg: Optional[CausalAudioConfig] = None,
    include_mel_4hz: bool = False,
) -> CausalAudioQuality6BOutput:
    """Extract strictly causal quality-intelligence indicators at 1.0 Hz ending <= t_k.

    Safely sanitizes non-finite input samples by zeroing while flagging invalid mask rows
    or malformed amplitudes cleanly, preserving zero future lookahead across every horizon.
    """
    c = cfg or CausalAudioConfig()
    sub_samples = int(round(c.subframe_s * c.sample_rate_hz))
    sub_per_sec = c.sample_rate_hz // sub_samples if sub_samples > 0 else 0
    if sub_samples <= 0 or (c.sample_rate_hz % sub_samples) != 0 or sub_per_sec <= 0:
        raise ValueError("sample_rate_hz must divide cleanly by subframe_s.")

    raw_audio = np.asarray(audio_norm, dtype=np.float32)
    if raw_audio.ndim != 1:
        raise ValueError(f"audio_norm must be 1D; got {raw_audio.ndim}D.")
    n_1hz = len(raw_audio) // c.sample_rate_hz
    fnames = tuple(PHASE6B_QC_TEMPORAL_SUPPORT_S.keys())
    supp = tuple(PHASE6B_QC_TEMPORAL_SUPPORT_S[k] for k in fnames)
    if valid_mask_1hz is not None:
        vm_raw = np.asarray(valid_mask_1hz, dtype=np.float32)
        if vm_raw.ndim != 1 or len(vm_raw) < n_1hz:
            raise ValueError(f"valid_mask_1hz must be 1D with length >= {n_1hz}; got shape {vm_raw.shape}.")
    if n_1hz == 0:
        return CausalAudioQuality6BOutput(
            feature_names=fnames,
            features_1hz=np.zeros((0, len(fnames)), dtype=np.float32),
            support_seconds=supp,
            valid_mask_1hz=np.zeros(0, dtype=np.float32),
        )

    vmask = (
        np.ones(n_1hz, dtype=np.float32)
        if valid_mask_1hz is None
        else (np.isfinite(vm_raw[:n_1hz]) & (vm_raw[:n_1hz] > 0.5)).astype(np.float32)
    )
    x_raw = raw_audio[: n_1hz * c.sample_rate_hz]
    sec_finite = np.all(np.isfinite(x_raw.reshape(n_1hz, c.sample_rate_hz)), axis=1)
    vmask = (vmask * sec_finite.astype(np.float32)).astype(np.float32)

    x = np.nan_to_num(x_raw, nan=0.0, posinf=1.0, neginf=-1.0).astype(np.float32)
    n_sub = n_1hz * sub_per_sec
    frames_4hz = x.reshape(n_sub, sub_samples)
    frames_1hz = x.reshape(n_1hz, c.sample_rate_hz)
    abs_4hz = np.abs(frames_4hz)
    abs_1hz = np.abs(frames_1hz)

    # 1.0 s window features (exact finite support = 1.0 s)
    rail_thr = 32767.0 / 32768.0 - 1e-5
    clip_1s_rail = np.mean(abs_1hz >= rail_thr, axis=1, dtype=np.float64)
    clip_1s_near85 = np.mean(abs_1hz >= 0.85, axis=1, dtype=np.float64)
    clip_1s_half50 = np.mean(abs_1hz >= 0.50, axis=1, dtype=np.float64)
    longest_clip_1s = _max_consecutive_run_length(abs_1hz >= 0.85).astype(np.float64)
    longest_zero_1s = _max_consecutive_run_length(abs_1hz <= 1e-6).astype(np.float64)
    dc_1s = np.abs(np.mean(frames_1hz, axis=1, dtype=np.float64))
    rms_1s = np.sqrt(np.mean(frames_1hz * frames_1hz, axis=1, dtype=np.float64) + 1e-12)
    peak_1s = np.max(abs_1hz, axis=1).astype(np.float64)
    crest_1s = np.where(rms_1s > 1e-5, peak_1s / np.maximum(rms_1s, 1e-6), 0.0)

    # Subframe 0.25 s features -> aggregated causally over 4 (1s) and 120 (30s) subframes
    clip_sub_rail = np.mean(abs_4hz >= rail_thr, axis=1, dtype=np.float64)
    clip_sub_near85 = np.mean(abs_4hz >= 0.85, axis=1, dtype=np.float64)
    clip_sub_half50 = np.mean(abs_4hz >= 0.50, axis=1, dtype=np.float64)
    longest_clip_sub = _max_consecutive_run_length(abs_4hz >= 0.85).astype(np.float64)
    longest_zero_sub = _max_consecutive_run_length(abs_4hz <= 1e-6).astype(np.float64)
    dc_sub = np.abs(np.mean(frames_4hz, axis=1, dtype=np.float64))
    zero_sub = np.mean(frames_4hz == 0.0, axis=1, dtype=np.float64)
    rms_sub = np.sqrt(np.mean(frames_4hz * frames_4hz, axis=1, dtype=np.float64) + 1e-12)
    peak_sub = np.max(abs_4hz, axis=1).astype(np.float64)
    crest_sub = np.where(rms_sub > 1e-5, peak_sub / np.maximum(rms_sub, 1e-6), 0.0)
    db_sub = 20.0 * np.log10(rms_sub + 1e-9)
    silent_sub = (rms_sub < c.silence_rms_norm).astype(np.float64)
    db_jump_sub = np.concatenate([[0.0], (np.abs(np.diff(db_sub)) > 12.0).astype(np.float64)])

    # Spectral flatness strictly within subframe (0 future leakage; vectorized float32 Torch FFT)
    n_fft = 1024 if sub_samples <= 1024 else 2048
    hann = np.hanning(sub_samples).astype(np.float32)
    with torch.no_grad():
        spec_t = torch.fft.rfft(torch.from_numpy(frames_4hz * hann[None, :]), n=n_fft, dim=1)
        pow_spec = (spec_t.abs().square() / float(np.sum(hann * hann))).numpy().astype(np.float64)
    freqs = np.fft.rfftfreq(n_fft, d=1.0 / c.sample_rate_hz)
    band_mask = (freqs >= c.f_min_hz) & (freqs <= min(c.f_max_hz, c.sample_rate_hz * 0.49))
    p_band = pow_spec[:, band_mask] + 1e-18
    spec_flat_sub = np.exp(np.mean(np.log(p_band), axis=1)) / np.mean(p_band, axis=1)

    mel_4hz_out: Optional[np.ndarray] = None
    if include_mel_4hz:
        fb = build_mel_filterbank(sample_rate_hz=c.sample_rate_hz, n_fft=n_fft, n_mels=c.n_mels, f_min_hz=c.f_min_hz, f_max_hz=c.f_max_hz)
        mel_energy = np.maximum(pow_spec @ fb.T, 1e-10)
        mel_4hz_out = np.log(mel_energy).astype(np.float16)

    end_idx = np.arange(n_1hz, dtype=np.int64) * sub_per_sec + (sub_per_sec - 1)
    w_long = int(round(30.0 * sub_per_sec))  # 30.0 s at subframe rate
    w_short = sub_per_sec  # 1.0 s at subframe rate
    noise_floor_30s, p90_30s = _causal_trailing_p10_p90_1hz(db_sub, w_long, end_idx)
    db_iqr_30s = p90_30s - noise_floor_30s

    # 30s vs prior [t-120s, t-30s] causal baseline noise floor shift (total support = 120 s)
    nf_prior_90s = _causal_trailing_mean(
        np.concatenate([noise_floor_30s[:1].repeat(30), noise_floor_30s[:-30]]) if n_1hz > 30 else noise_floor_30s[:1].repeat(n_1hz),
        90,
    )
    if n_1hz <= 30:
        nf_jump = np.zeros(n_1hz, dtype=np.float64)
    else:
        nf_jump = noise_floor_30s - nf_prior_90s
        nf_jump[:30] = 0.0

    sup_30s = _causal_trailing_mean(vmask, 30)
    sup_60s = _causal_trailing_mean(vmask, 60)

    cols = [
        clip_1s_rail,
        clip_1s_near85,
        clip_1s_half50,
        longest_clip_1s,
        longest_zero_1s,
        dc_1s,
        crest_1s,
        _causal_trailing_mean(spec_flat_sub, w_short)[end_idx],
        _causal_trailing_mean(clip_sub_rail, w_long)[end_idx],
        _causal_trailing_mean(clip_sub_near85, w_long)[end_idx],
        _causal_trailing_mean(clip_sub_half50, w_long)[end_idx],
        _causal_trailing_max_1d(longest_clip_sub, w_long)[end_idx],
        _causal_trailing_max_1d(longest_zero_sub, w_long)[end_idx],
        _causal_trailing_mean(dc_sub, w_long)[end_idx],
        _causal_trailing_mean(crest_sub, w_long)[end_idx],
        _causal_trailing_mean(spec_flat_sub, w_long)[end_idx],
        _causal_trailing_mean(silent_sub, w_long)[end_idx],
        _causal_trailing_mean(zero_sub, w_long)[end_idx],
        db_iqr_30s,
        noise_floor_30s,
        _causal_trailing_mean(db_jump_sub, w_long)[end_idx],
        sup_30s,
        sup_60s,
        nf_jump,
    ]
    mat = np.column_stack([np.asarray(a, dtype=np.float32) for a in cols])
    mat = np.nan_to_num(mat, nan=0.0, posinf=0.0, neginf=0.0).astype(np.float32)
    return CausalAudioQuality6BOutput(
        feature_names=fnames,
        features_1hz=mat,
        support_seconds=supp,
        valid_mask_1hz=vmask,
        mel_4hz=mel_4hz_out,
    )


def evaluate_audio_quality_rule_mask(
    q_mat: np.ndarray,
    feature_names: tuple[str, ...],
    *,
    clip_rail_30s_max: float = 0.01,
    clip_near85_30s_max: Optional[float] = None,
    clip_half50_30s_max: Optional[float] = None,
    longest_clip_run_samples_max: Optional[float] = None,
    dc_offset_30s_max: Optional[float] = None,
    spec_flatness_30s_max: Optional[float] = None,
    min_support_30s: Optional[float] = None,
    min_support_60s: Optional[float] = None,
    noise_floor_jump_max_db: Optional[float] = None,
) -> np.ndarray:
    """Return boolean valid mask ``True`` where audio passes all enabled causal quality checks."""
    fidx = {n: i for i, n in enumerate(feature_names)}
    def _lt(col_name: str, thr: float) -> np.ndarray:
        v = q_mat[:, fidx[col_name]]
        return np.isfinite(v) & (v < float(thr))

    def _ge(col_name: str, thr: float) -> np.ndarray:
        v = q_mat[:, fidx[col_name]]
        return np.isfinite(v) & (v >= float(thr))

    n = q_mat.shape[0]
    ok = np.ones(n, dtype=bool)
    ok &= _lt("qc6b_clip_frac_30s_rail", clip_rail_30s_max)
    if clip_near85_30s_max is not None:
        ok &= _lt("qc6b_clip_frac_30s_near85", clip_near85_30s_max)
    if clip_half50_30s_max is not None:
        ok &= _lt("qc6b_clip_frac_30s_half50", clip_half50_30s_max)
    if longest_clip_run_samples_max is not None:
        ok &= _lt("qc6b_longest_clip_run_30s_samples", longest_clip_run_samples_max)
    if dc_offset_30s_max is not None:
        ok &= _lt("qc6b_dc_offset_30s", dc_offset_30s_max)
    if spec_flatness_30s_max is not None:
        ok &= _lt("qc6b_spec_flatness_30s", spec_flatness_30s_max)
    if min_support_30s is not None:
        ok &= _ge("qc6b_valid_support_frac_30s", min_support_30s)
    if min_support_60s is not None:
        ok &= _ge("qc6b_valid_support_frac_60s", min_support_60s)
    if noise_floor_jump_max_db is not None:
        ok &= _lt("qc6b_noise_floor_jump_30s_vs_120s", noise_floor_jump_max_db)
    return ok
