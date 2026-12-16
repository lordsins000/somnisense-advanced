"""Phase 5C-A streaming audio quality audit and independent affine clock synchronization."""

from __future__ import annotations

from dataclasses import asdict, dataclass
from typing import Iterable, Optional

import numpy as np

from somnisense_advanced.data.readers.sciencedb19070 import WavHeaderInfo

ELIGIBILITY_CLASSES: tuple[str, ...] = (
    "SUPERVISED_RESPIRATORY_ELIGIBLE",
    "SUPERVISED_SNORE_ONLY",
    "LABEL_INDEPENDENT_ONLY",
    "ALIGNMENT_UNCERTAIN",
    "AUDIO_UNREADABLE",
)


@dataclass(frozen=True)
class StreamingAudioQualitySummary:
    """Bounded-memory quality metrics accumulated across streamed PCM16 chunks."""

    total_samples: int
    sample_rate_hz: int
    channels: int
    bits_per_sample: int
    duration_seconds: float
    clipping_count: int
    clipping_frac: float
    exact_zero_frac: float
    near_silent_1s_frac: float
    longest_silent_run_s: int
    abrupt_jump_1s_frac: float
    rms_norm_mean: float
    rms_norm_p50: float
    rms_norm_p95: float
    rms_dbfs_p05: float
    rms_dbfs_p50: float
    rms_dbfs_p95: float
    dynamic_range_db: float
    snr_proxy_db: float
    spectral_flatness_mean: float
    spectral_centroid_hz_mean: float
    quality_flag: str


@dataclass(frozen=True)
class ApsaaAffineSyncResult:
    """Independent WAV <-> Snore_EG affine synchronization and leave-one-segment-out residuals."""

    slope: float
    intercept_s: float
    ppm_skew: float
    raw_fullnight_peak_r: float
    raw_fullnight_lag_s: float
    raw_fullnight_lag0_r: float
    synced_fullnight_lag0_r: float
    synced_fullnight_peak_r: float
    synced_fullnight_residual_lag_s: float
    n_segments_total: int
    n_valid_segments: int
    segment_mean_r: float
    segment_peak_z_median: float
    loocv_rmse_s: Optional[float]
    loocv_max_abs_s: Optional[float]
    drift_span_fullnight_s: float
    eligibility_class: str
    eligibility_reason: str


def summarize_pcm16_stream(
    chunks: Iterable[np.ndarray],
    *,
    sample_rate_hz: int,
    channels: int = 1,
    bits_per_sample: int = 16,
    silent_rms_threshold: float = 1e-4,
    jump_db_threshold: float = 15.0,
    collect_10hz_log_rms: bool = False,
) -> tuple[StreamingAudioQualitySummary, Optional[np.ndarray]]:
    """Compute quality indicators and optional 10 Hz log-RMS envelope via O(T/fs) RAM."""
    if sample_rate_hz <= 0:
        raise ValueError(f"sample_rate_hz must be positive, got {sample_rate_hz}")

    sub_step = max(1, sample_rate_hz // 10)  # 0.1 s bin at exact divisor (400 @ 4kHz, 800 @ 8kHz)

    total_samples = 0
    clipping_count = 0
    zero_count = 0

    rms_1s_list: list[np.ndarray] = []
    env_10hz_list: list[np.ndarray] = []
    flatness_vals: list[float] = []
    centroid_vals: list[float] = []

    freqs_1s = np.fft.rfftfreq(sample_rate_hz, d=1.0 / sample_rate_hz)
    # Accumulate whole 1.0 s blocks from normalized float32 chunks
    sec_buf = np.zeros(0, dtype=np.float32)

    for raw_chunk in chunks:
        arr = np.asarray(raw_chunk)
        if arr.ndim > 1:
            arr = arr[:, 0]
        if arr.size == 0:
            continue
        total_samples += int(arr.size)
        abs_raw = np.abs(arr.astype(np.int32))
        clipping_count += int(np.sum(abs_raw >= 32767))
        zero_count += int(np.sum(arr == 0))

        norm = arr.astype(np.float32) / 32768.0
        sec_buf = np.concatenate([sec_buf, norm]) if sec_buf.size else norm

        n_full_sec = sec_buf.size // sample_rate_hz
        if n_full_sec > 0:
            used = n_full_sec * sample_rate_hz
            blocks = sec_buf[:used].reshape(n_full_sec, sample_rate_hz)
            rms_1s = np.sqrt(np.mean(blocks * blocks, axis=1, dtype=np.float64)).astype(np.float32)
            rms_1s_list.append(rms_1s)

            # Lightweight spectral quality metrics on strided 1 s blocks (up to every 10th sec)
            sample_blocks = blocks[::10]
            if sample_blocks.shape[0] > 0:
                win = np.hanning(sample_rate_hz).astype(np.float32)
                mag2 = np.abs(np.fft.rfft(sample_blocks * win, axis=1)) ** 2
                # Exclude DC bin 0 from flatness/centroid
                p_ac = mag2[:, 1:] + 1e-18
                f_ac = freqs_1s[1:]
                geo_mean = np.exp(np.mean(np.log(p_ac), axis=1))
                arith_mean = np.mean(p_ac, axis=1)
                valid_pow = arith_mean > 1e-12
                if np.any(valid_pow):
                    sf = geo_mean[valid_pow] / arith_mean[valid_pow]
                    sc = (p_ac[valid_pow] @ f_ac) / np.sum(p_ac[valid_pow], axis=1)
                    flatness_vals.extend(sf.tolist())
                    centroid_vals.extend(sc.tolist())

            if collect_10hz_log_rms:
                n_10 = n_full_sec * 10
                b10 = sec_buf[: n_10 * sub_step].reshape(n_10, sub_step)
                r10 = np.sqrt(np.mean(b10 * b10, axis=1, dtype=np.float64) + 1e-12)
                env_10hz_list.append(np.log(r10 + 1e-6).astype(np.float32))

            sec_buf = sec_buf[used:]

    # Handle final sub-1s tail for 10 Hz envelope cleanly if requested
    if collect_10hz_log_rms and sec_buf.size >= sub_step:
        n_tail_10 = sec_buf.size // sub_step
        bt = sec_buf[: n_tail_10 * sub_step].reshape(n_tail_10, sub_step)
        r10t = np.sqrt(np.mean(bt * bt, axis=1, dtype=np.float64) + 1e-12)
        env_10hz_list.append(np.log(r10t + 1e-6).astype(np.float32))

    if rms_1s_list:
        rms_all = np.concatenate(rms_1s_list).astype(np.float64)
    else:
        rms_all = np.zeros(0, dtype=np.float64)

    duration_s = float(total_samples / sample_rate_hz)
    clip_frac = float(clipping_count / total_samples) if total_samples > 0 else 1.0
    zero_frac = float(zero_count / total_samples) if total_samples > 0 else 1.0

    if rms_all.size > 0:
        silent_mask = rms_all < silent_rms_threshold
        near_silent_frac = float(np.mean(silent_mask))
        longest_silent = 0
        cur_run = 0
        for s in silent_mask:
            if s:
                cur_run += 1
                if cur_run > longest_silent:
                    longest_silent = cur_run
            else:
                cur_run = 0
        db_all = 20.0 * np.log10(rms_all + 1e-9)
        abrupt_frac = float(np.mean(np.abs(np.diff(db_all)) > jump_db_threshold)) if db_all.size > 1 else 0.0
        p05, p10, p50, p90, p95 = np.percentile(db_all, [5, 10, 50, 90, 95])
        rms_p50, rms_p95 = np.percentile(rms_all, [50, 95])
        rms_mean = float(np.mean(rms_all))
    else:
        near_silent_frac = 1.0
        longest_silent = int(duration_s)
        abrupt_frac = 0.0
        p05 = p10 = p50 = p90 = p95 = -180.0
        rms_p50 = rms_p95 = rms_mean = 0.0

    q_flags = []
    if total_samples == 0 or duration_s <= 0.0:
        q_flags.append("EMPTY")
    if clip_frac >= 0.01:
        q_flags.append("HIGH_CLIPPING")
    if zero_frac >= 0.10 or near_silent_frac >= 0.25:
        q_flags.append("HIGH_SILENCE")
    if p95 - p05 < 3.0:
        q_flags.append("LOW_DYNAMIC_RANGE")
    q_label = "OK" if not q_flags else "|".join(q_flags)

    summary = StreamingAudioQualitySummary(
        total_samples=int(total_samples),
        sample_rate_hz=int(sample_rate_hz),
        channels=int(channels),
        bits_per_sample=int(bits_per_sample),
        duration_seconds=round(duration_s, 3),
        clipping_count=int(clipping_count),
        clipping_frac=round(clip_frac, 6),
        exact_zero_frac=round(zero_frac, 6),
        near_silent_1s_frac=round(near_silent_frac, 6),
        longest_silent_run_s=int(longest_silent),
        abrupt_jump_1s_frac=round(abrupt_frac, 6),
        rms_norm_mean=round(rms_mean, 6),
        rms_norm_p50=round(float(rms_p50), 6),
        rms_norm_p95=round(float(rms_p95), 6),
        rms_dbfs_p05=round(float(p05), 3),
        rms_dbfs_p50=round(float(p50), 3),
        rms_dbfs_p95=round(float(p95), 3),
        dynamic_range_db=round(float(p95 - p05), 3),
        snr_proxy_db=round(float(p90 - p10), 3),
        spectral_flatness_mean=round(float(np.mean(flatness_vals)) if flatness_vals else 0.0, 5),
        spectral_centroid_hz_mean=round(float(np.mean(centroid_vals)) if centroid_vals else 0.0, 2),
        quality_flag=q_label,
    )
    env_10hz = np.concatenate(env_10hz_list) if env_10hz_list else (np.zeros(0, dtype=np.float32) if collect_10hz_log_rms else None)
    return summary, env_10hz


def _ncc_at_lags(x: np.ndarray, y: np.ndarray, lags: np.ndarray) -> np.ndarray:
    """Compute normalized Pearson cross-correlation ``corr(x[t + lag], y[t])``."""
    n = min(len(x), len(y))
    xc = x[:n] - np.mean(x[:n])
    yc = y[:n] - np.mean(y[:n])
    corrs = np.zeros(len(lags), dtype=np.float64)
    for idx, lag in enumerate(lags):
        if lag >= 0:
            a = xc[lag:]
            b = yc[: n - lag]
        else:
            a = xc[: n + lag]
            b = yc[-lag:]
        if len(a) < 50:
            continue
        denom = float(np.linalg.norm(a) * np.linalg.norm(b))
        if denom > 1e-12:
            corrs[idx] = float(np.dot(a, b) / denom)
    return corrs


def warp_polygraph_time_from_audio(t_audio: np.ndarray, slope: float, intercept_s: float) -> np.ndarray:
    """Map audio seconds ``t_audio`` into polygraph clock seconds: ``t_poly = intercept_s + slope * t_audio``."""
    return float(intercept_s) + float(slope) * np.asarray(t_audio, dtype=np.float64)


def unwarp_audio_time_from_polygraph(t_poly: np.ndarray, slope: float, intercept_s: float) -> np.ndarray:
    """Inverse affine mapping: ``t_audio = (t_poly - intercept_s) / slope``."""
    if abs(slope) < 1e-9:
        raise ValueError(f"Degenerate sync slope: {slope}")
    return (np.asarray(t_poly, dtype=np.float64) - float(intercept_s)) / float(slope)


def _fit_huber_offset_line(t_s: np.ndarray, offset_s: np.ndarray, delta: float = 0.5, n_iter: int = 12) -> tuple[float, float]:
    """Condition-safe weighted IRLS Huber regression for ``t_poly = slope * t_audio + intercept_s``."""
    t_mean = float(np.mean(t_s))
    x = (t_s - t_mean) / 3600.0  # centered hours for conditioning
    y = np.asarray(offset_s, dtype=np.float64)
    w = np.ones_like(y)
    beta0, beta1 = float(np.median(y)), 0.0
    var_x = float(np.sum(x * x))
    for _ in range(n_iter):
        w_sum = float(np.sum(w))
        if w_sum <= 1e-12:
            break
        x_bar = float(np.sum(w * x) / w_sum)
        y_bar = float(np.sum(w * y) / w_sum)
        dx = x - x_bar
        denom = float(np.sum(w * dx * dx))
        beta1 = float(np.sum(w * dx * (y - y_bar)) / denom) if (var_x > 1e-12 and denom > 1e-12) else 0.0
        beta0 = y_bar - beta1 * x_bar
        resid = np.abs(y - (beta0 + beta1 * x))
        w = np.where(resid <= delta, 1.0, delta / np.maximum(resid, 1e-12))
    delta_slope = beta1 / 3600.0
    slope = 1.0 + delta_slope
    intercept_s = beta0 - delta_slope * t_mean
    return float(slope), float(intercept_s)


def estimate_apsaa_wav_to_polygraph_sync(
    *,
    wav_10hz_log_rms: np.ndarray,
    snore_eg_10hz: np.ndarray,
    quality: StreamingAudioQualitySummary,
    n_segments: int = 12,
    max_lag_s: float = 10.0,
) -> tuple[ApsaaAffineSyncResult, list[dict]]:
    """Independently estimate affine clock mapping WAV -> Snore_EG (never using apnea/hypopnea labels).

    Convention: ``_ncc_at_lags(wav, snore_eg, lag)`` correlates ``wav[t + lag]`` with
    ``snore_eg[t]``. A peak at ``lag_k = -1.9 s`` means polygraph ``Snore_EG`` at ``t_poly``
    corresponds to audio at ``t_audio = t_poly + lag_k``, i.e., ``t_poly = t_audio - lag_k``.
    Therefore ``offset_k = -lag_k`` estimates ``t_poly(t_audio) - t_audio``.
    """
    n = min(len(wav_10hz_log_rms), len(snore_eg_10hz))
    wav = np.asarray(wav_10hz_log_rms[:n], dtype=np.float64)
    # Remove slow DC drift in nasal pressure/snore transducer envelope
    sneg_raw = np.asarray(snore_eg_10hz[:n], dtype=np.float64)
    med_sneg = float(np.nanmedian(sneg_raw)) if n > 0 else 0.0
    sneg = np.abs(np.nan_to_num(sneg_raw - med_sneg, nan=0.0))

    if n < 600 or quality.duration_seconds < 3600.0:
        return (
            ApsaaAffineSyncResult(
                slope=1.0,
                intercept_s=0.0,
                ppm_skew=0.0,
                raw_fullnight_peak_r=0.0,
                raw_fullnight_lag_s=0.0,
                raw_fullnight_lag0_r=0.0,
                synced_fullnight_lag0_r=0.0,
                synced_fullnight_peak_r=0.0,
                synced_fullnight_residual_lag_s=0.0,
                n_segments_total=0,
                n_valid_segments=0,
                segment_mean_r=0.0,
                segment_peak_z_median=0.0,
                loocv_rmse_s=None,
                loocv_max_abs_s=None,
                drift_span_fullnight_s=0.0,
                eligibility_class="AUDIO_UNREADABLE" if quality.total_samples == 0 else "ALIGNMENT_UNCERTAIN",
                eligibility_reason="Insufficient duration (< 3600 s) or empty stream.",
            ),
            [],
        )

    max_samples = int(round(max_lag_s * 10))
    lags = np.arange(-max_samples, max_samples + 1, dtype=np.int64)
    lag_s = lags.astype(np.float64) / 10.0
    zero_idx = int(np.where(lags == 0)[0][0])

    raw_corrs = _ncc_at_lags(wav, sneg, lags)
    raw_best_idx = int(np.argmax(raw_corrs))
    raw_peak_r = float(raw_corrs[raw_best_idx])
    raw_best_lag = float(lag_s[raw_best_idx])
    raw_lag0_r = float(raw_corrs[zero_idx])

    seg_bounds = np.linspace(0, n, n_segments + 1, dtype=int)
    seg_records: list[dict] = []
    valid_t_mid: list[float] = []
    valid_offset_s: list[float] = []
    valid_r: list[float] = []
    valid_z: list[float] = []

    for s_idx in range(n_segments):
        i0, i1 = int(seg_bounds[s_idx]), int(seg_bounds[s_idx + 1])
        w_seg = wav[i0:i1]
        sn_seg = sneg[i0:i1]
        t_mid = float((i0 + i1) * 0.5 / 10.0)
        if np.std(w_seg) < 1e-6 or np.std(sn_seg) < 1e-6:
            seg_records.append({"segment": s_idx, "t_mid_s": round(t_mid, 1), "valid": False, "peak_r": 0.0})
            continue
        sc = _ncc_at_lags(w_seg, sn_seg, lags)
        b_idx = int(np.argmax(sc))
        pk_r = float(sc[b_idx])
        pk_lag = float(lag_s[b_idx])
        bg = np.delete(sc, np.arange(max(0, b_idx - 5), min(len(sc), b_idx + 6)))
        if len(bg) == 0:
            bg = sc
        bg_med = float(np.median(bg))
        bg_mad = float(np.median(np.abs(bg - bg_med))) * 1.4826 + 1e-6
        z_pk = (pk_r - bg_med) / bg_mad
        is_valid = (pk_r >= 0.15) and (z_pk >= 3.0)
        seg_records.append(
            {
                "segment": s_idx,
                "t_mid_s": round(t_mid, 1),
                "peak_r": round(pk_r, 4),
                "lag_s": round(pk_lag, 2),
                "t_poly_minus_t_audio_s": round(-pk_lag, 2),
                "peak_z": round(float(z_pk), 2),
                "valid": bool(is_valid),
            }
        )
        if is_valid:
            valid_t_mid.append(t_mid)
            valid_offset_s.append(-pk_lag)  # t_poly - t_audio = -lag
            valid_r.append(pk_r)
            valid_z.append(float(z_pk))

    n_valid = len(valid_t_mid)
    slope = 1.0
    intercept_s = -raw_best_lag
    loocv_rmse: Optional[float] = None
    loocv_max: Optional[float] = None

    if n_valid >= 3:
        t_arr = np.asarray(valid_t_mid, dtype=np.float64)
        off_arr = np.asarray(valid_offset_s, dtype=np.float64)
        slope, intercept_s = _fit_huber_offset_line(t_arr, off_arr)

        # Leave-one-segment-out prediction residual uncertainty
        resids = []
        for k in range(n_valid):
            mask = np.ones(n_valid, dtype=bool)
            mask[k] = False
            sk, ik = _fit_huber_offset_line(t_arr[mask], off_arr[mask])
            pred_poly = sk * t_arr[k] + ik
            true_poly = t_arr[k] + off_arr[k]
            resids.append(abs(true_poly - pred_poly))
        loocv_rmse = float(np.sqrt(np.mean(np.square(resids))))
        loocv_max = float(np.max(resids))
    elif n_valid == 2:
        t_arr = np.asarray(valid_t_mid, dtype=np.float64)
        off_arr = np.asarray(valid_offset_s, dtype=np.float64)
        y_poly = t_arr + off_arr
        if abs(t_arr[1] - t_arr[0]) > 1.0:
            slope = float((y_poly[1] - y_poly[0]) / (t_arr[1] - t_arr[0]))
            intercept_s = float(y_poly[0] - slope * t_arr[0])

    # Evaluate post-sync alignment directly by resampling WAV log-RMS onto polygraph t_poly grid
    t_poly_grid = np.arange(n, dtype=np.float64) / 10.0
    t_audio_query = unwarp_audio_time_from_polygraph(t_poly_grid, slope, intercept_s)
    t_audio_orig = np.arange(n, dtype=np.float64) / 10.0
    wav_synced = np.interp(t_audio_query, t_audio_orig, wav, left=wav[0], right=wav[-1])

    synced_corrs = _ncc_at_lags(wav_synced, sneg, lags)
    s_best_idx = int(np.argmax(synced_corrs))
    s_peak_r = float(synced_corrs[s_best_idx])
    s_res_lag = float(lag_s[s_best_idx])
    s_lag0_r = float(synced_corrs[zero_idx])
    ppm_skew = (slope - 1.0) * 1e6
    drift_span_s = abs(slope - 1.0) * (n / 10.0)

    # Predeclared strict eligibility rules (locked prior to any OA/Hypopnea modeling)
    audio_qc_ok = quality.clipping_frac < 0.05 and quality.exact_zero_frac < 0.25 and quality.near_silent_1s_frac < 0.30
    if not audio_qc_ok:
        elig = "LABEL_INDEPENDENT_ONLY"
        reason = f"Audio quality gate failed ({quality.quality_flag})."
    elif (
        n_valid >= 4
        and s_lag0_r >= 0.15
        and abs(s_res_lag) <= 0.20
        and loocv_rmse is not None
        and loocv_rmse <= 1.50
        and loocv_max is not None
        and loocv_max <= 3.00
    ):
        elig = "SUPERVISED_RESPIRATORY_ELIGIBLE"
        reason = (
            f"Validated affine WAV<->Snore_EG sync across {n_valid}/{n_segments} segments; "
            f"post-sync r={s_lag0_r:.3f}, res_lag={s_res_lag:+.1f}s, LOOCV RMSE={loocv_rmse:.2f}s."
        )
    elif (
        n_valid >= 3
        and s_lag0_r >= 0.12
        and abs(s_res_lag) <= 0.50
        and loocv_rmse is not None
        and loocv_rmse <= 3.00
    ):
        elig = "SUPERVISED_SNORE_ONLY"
        reason = (
            f"Coarse snore-only affine alignment ({n_valid}/{n_segments} segments, "
            f"post-sync r={s_lag0_r:.3f}, LOOCV RMSE={loocv_rmse:.2f}s); excluded from OA/Hypopnea."
        )
    else:
        elig = "ALIGNMENT_UNCERTAIN"
        reason = (
            f"Weak or unstable WAV<->Snore_EG anchor (n_valid={n_valid}/{n_segments}, "
            f"post-sync r={s_lag0_r:.3f}, res_lag={s_res_lag:+.1f}s)."
        )

    res = ApsaaAffineSyncResult(
        slope=round(slope, 8),
        intercept_s=round(intercept_s, 3),
        ppm_skew=round(ppm_skew, 2),
        raw_fullnight_peak_r=round(raw_peak_r, 4),
        raw_fullnight_lag_s=round(raw_best_lag, 2),
        raw_fullnight_lag0_r=round(raw_lag0_r, 4),
        synced_fullnight_lag0_r=round(s_lag0_r, 4),
        synced_fullnight_peak_r=round(s_peak_r, 4),
        synced_fullnight_residual_lag_s=round(s_res_lag, 2),
        n_segments_total=n_segments,
        n_valid_segments=n_valid,
        segment_mean_r=round(float(np.mean(valid_r)) if valid_r else 0.0, 4),
        segment_peak_z_median=round(float(np.median(valid_z)) if valid_z else 0.0, 2),
        loocv_rmse_s=round(loocv_rmse, 3) if loocv_rmse is not None else None,
        loocv_max_abs_s=round(loocv_max, 3) if loocv_max is not None else None,
        drift_span_fullnight_s=round(float(drift_span_s), 3),
        eligibility_class=elig,
        eligibility_reason=reason,
    )
    return res, seg_records


def classify_sciencedb_audio_eligibility(
    *,
    phase3e_alignment_class: str,
    phone_summary: Optional[StreamingAudioQualitySummary],
    recorder_summary: Optional[StreamingAudioQualitySummary],
) -> tuple[str, str]:
    """Map ScienceDB 19070 patient audio + Phase 3E status onto strict Phase 5C eligibility."""
    has_readable_phone = phone_summary is not None and phone_summary.total_samples > 0
    has_readable_rec = recorder_summary is not None and recorder_summary.total_samples > 0
    if not has_readable_phone and not has_readable_rec:
        return "AUDIO_UNREADABLE", "Neither smartphone nor recorder audio is readable/non-empty."

    if phase3e_alignment_class == "ABSOLUTE_AUDIO_PSG_ALIGNMENT_VERIFIED":
        return "SUPERVISED_RESPIRATORY_ELIGIBLE", "Verified sample-zero audio-to-PSG timestamp."
    if phase3e_alignment_class == "ALIGNMENT_AMBIGUOUS":
        return "ALIGNMENT_UNCERTAIN", "Phase 3E ALIGNMENT_AMBIGUOUS (dual-audio relative sync failed)."
    if phase3e_alignment_class == "METADATA_ANCHORED_WITH_QUANTIFIED_UNCERTAINTY":
        return (
            "LABEL_INDEPENDENT_ONLY",
            "0/50 sub-second verified; coarse record_start anchor (+-few s uncertainty, exploratory coarse candidate only).",
        )
    return (
        "LABEL_INDEPENDENT_ONLY",
        f"Phase 3E {phase3e_alignment_class}: no verified absolute audio-to-PSG sample-zero mapping.",
    )


def quality_to_dict(q: StreamingAudioQualitySummary) -> dict:
    """Convert quality dataclass to JSON-safe dict."""
    return asdict(q)


def sync_to_dict(s: ApsaaAffineSyncResult) -> dict:
    """Convert sync dataclass to JSON-safe dict."""
    return asdict(s)
