"""Phase 6B strictly causal signal-quality audit wrapping actual research functions."""

from __future__ import annotations

import csv
import math
from pathlib import Path
from typing import Iterator, Optional

import numpy as np
from scipy import signal

from somnisense_advanced.data.audio_sync import StreamingAudioQualitySummary, summarize_pcm16_stream
from somnisense_advanced.data.readers.sciencedb19070 import WavHeaderInfo, parse_wav_header_bytes
from somnisense_advanced.features.audio_causal import CausalAudioConfig
from somnisense_advanced.features.audio_quality_phase6b import (
    PHASE6B_QC_TEMPORAL_SUPPORT_S,
    evaluate_audio_quality_rule_mask,
    extract_causal_audio_quality_6b,
)
from somnisense_inference.audio_safety import (
    CANONICAL_SR_HZ,
    DEFAULT_MAX_AUDIO_MEMORY_BUDGET_MB,
    DEFAULT_MAX_PROCESSED_AUDIO_SAMPLES,
    DEFAULT_MIN_AUDIO_COVERAGE_RATIO_LONG,
    DEFAULT_MIN_SPO2_DENSITY_LONG_AUDIO,
    MAX_RECORDING_SECONDS,
    acquire_audio_memory_budget,
    bounded_resample_audio_onto_reference_1hz_timeline,
    validate_audio_resource_admission,
)
from somnisense_inference.gpu_admission import acquire_quality_audit_slot
from somnisense_inference.schemas import QualityAuditRequest, QualityAuditResponse, QuantileSummaryDto
from somnisense_inference.security import InternalSecurityError, resolve_contained_path

MAX_CSV_ROWS = 500_000
_MISSING_CSV_TOKENS = frozenset({"", "nan", "-", "na", "null", "none"})

RULE_PROFILE_KWARGS: dict[str, dict[str, Optional[float]]] = {
    "R0_Phase6A_Rail01": {
        "clip_rail_30s_max": 0.01,
    },
    "R6_Composite_Hardened6B": {
        "clip_rail_30s_max": 0.01,
        "clip_near85_30s_max": 0.005,
        "clip_half50_30s_max": 0.05,
        "spec_flatness_30s_max": 0.45,
        "min_support_60s": 0.70,
    },
    "R7_Composite_Plus_FloorJump120s": {
        "clip_rail_30s_max": 0.01,
        "clip_near85_30s_max": 0.005,
        "clip_half50_30s_max": 0.05,
        "spec_flatness_30s_max": 0.45,
        "min_support_60s": 0.70,
        "noise_floor_jump_max_db": 12.0,
    },
}


def _read_and_validate_wav_header(wav_path: Path, logical_name: str, max_bytes: int) -> WavHeaderInfo:
    size = wav_path.stat().st_size
    if size <= 0 or size > max_bytes:
        raise InternalSecurityError(400, "INVALID_WAV_SIZE", "WAV file size outside allowed bounds.")
    with open(wav_path, "rb") as fh:
        head = fh.read(65536)
    hdr = parse_wav_header_bytes(head, logical_name, size)
    if (
        not hdr.valid_wav
        or hdr.audio_format_code != 1
        or hdr.bits_per_sample != 16
        or hdr.channels not in (1, 2)
        or hdr.sample_rate_hz is None
        or not (4000 <= hdr.sample_rate_hz <= 48000)
        or hdr.data_offset_bytes < 36
        or hdr.data_bytes < hdr.channels * 2
        or hdr.is_empty_audio
    ):
        raise InternalSecurityError(400, "INVALID_WAV_FORMAT", f"Unsupported WAV stream: {hdr.error or 'missing/invalid PCM16 data'}")
    expected_byte_rate = hdr.sample_rate_hz * hdr.channels * 2
    if hdr.byte_rate != expected_byte_rate:
        raise InternalSecurityError(400, "INVALID_WAV_FORMAT", "Inconsistent WAV byte_rate header.")
    block_align = hdr.channels * 2
    if (hdr.data_bytes % block_align) != 0:
        raise InternalSecurityError(400, "INVALID_WAV_FORMAT", "WAV data chunk size is not frame-aligned.")
    if hdr.data_offset_bytes + hdr.data_bytes > size:
        raise InternalSecurityError(400, "INVALID_WAV_FORMAT", "Truncated WAV data chunk.")
    return hdr


def _iter_mono_pcm16_file_chunks(
    wav_path: Path, hdr: WavHeaderInfo, chunk_seconds: float = 30.0
) -> Iterator[np.ndarray]:
    """Stream mono PCM16 chunks in O(chunk_seconds) memory (deterministic integer average if stereo)."""
    assert hdr.sample_rate_hz is not None and hdr.channels is not None
    bytes_per_frame = hdr.channels * 2
    chunk_bytes = max(bytes_per_frame, int(chunk_seconds * hdr.sample_rate_hz) * bytes_per_frame)
    with open(wav_path, "rb") as fh:
        fh.seek(hdr.data_offset_bytes)
        remaining = hdr.data_bytes
        while remaining > 0:
            raw = fh.read(min(chunk_bytes, remaining))
            if not raw:
                break
            usable = (len(raw) // bytes_per_frame) * bytes_per_frame
            if usable > 0:
                arr = np.frombuffer(raw[:usable], dtype="<i2")
                if hdr.channels > 1:
                    stereo = arr.reshape(-1, hdr.channels).astype(np.int32)
                    arr = (stereo[:, 0] + stereo[:, 1]) // 2
                    arr = arr.astype(np.int16)
                yield arr
            remaining -= len(raw)


def _stream_summary_and_4khz_mono(wav_path: Path, hdr: WavHeaderInfo) -> tuple[StreamingAudioQualitySummary, np.ndarray]:
    """Single-pass disk read computing streaming summary and strictly causal 4 kHz mono PCM16 array."""
    assert hdr.sample_rate_hz is not None
    src_sr_hz = hdr.sample_rate_hz
    pcm4k_chunks: list[np.ndarray] = []

    if src_sr_hz != CANONICAL_SR_HZ:
        # Causal Hamming FIR lowpass below 2 kHz Nyquist prior to backward sample hold (0.0 s future lookahead)
        n_taps = max(15, int(round(src_sr_hz / 400.0)) | 1)
        taps = signal.firwin(n_taps, cutoff=1900.0, window="hamming", fs=float(src_sr_hz)).astype(np.float32)
        taps /= np.sum(taps)
        zi = np.zeros(len(taps) - 1, dtype=np.float32)
    else:
        taps = None
        zi = None

    in_offset = 0
    next_k_out = 0

    def _chunk_tee() -> Iterator[np.ndarray]:
        nonlocal zi, in_offset, next_k_out
        for mono_chunk in _iter_mono_pcm16_file_chunks(wav_path, hdr):
            if src_sr_hz == CANONICAL_SR_HZ:
                pcm4k_chunks.append(mono_chunk)
            elif mono_chunk.size > 0:
                x_f = mono_chunk.astype(np.float32) / 32768.0
                if taps is not None and src_sr_hz > CANONICAL_SR_HZ:
                    x_f, zi = signal.lfilter(taps, [1.0], x_f, zi=zi)
                    x_f = x_f.astype(np.float32, copy=False)
                chunk_end = in_offset + int(mono_chunk.size)
                # Strict backward zero-order hold: floor(k * src_sr / 4000) <= chunk_end - 1 (0 future samples)
                max_k_plus1 = (chunk_end * CANONICAL_SR_HZ + src_sr_hz - 1) // src_sr_hz
                if max_k_plus1 > next_k_out:
                    ks = np.arange(next_k_out, max_k_plus1, dtype=np.int64)
                    src_idx = (ks * src_sr_hz) // CANONICAL_SR_HZ - in_offset
                    y_chunk = x_f[src_idx]
                    pcm4k_chunks.append(np.clip(np.round(y_chunk * 32768.0), -32768, 32767).astype(np.int16))
                    next_k_out = int(max_k_plus1)
                in_offset = chunk_end
            yield mono_chunk

    summary, _ = summarize_pcm16_stream(
        _chunk_tee(),
        sample_rate_hz=src_sr_hz,
        channels=1,
        bits_per_sample=16,
    )
    pcm16_4k = np.concatenate(pcm4k_chunks) if pcm4k_chunks else np.zeros(0, dtype=np.int16)
    return summary, pcm16_4k


def read_spo2_csv_series(csv_path: Path, max_bytes: int) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Stream-parse SpO2 CSV returning (t_rel_s, spo2_values, finite_valid_mask)."""
    size = csv_path.stat().st_size
    if size <= 0 or size > max_bytes:
        raise InternalSecurityError(400, "INVALID_CSV_SIZE", "SpO2 CSV size outside allowed bounds.")
    t_vals: list[float] = []
    s_vals: list[float] = []
    valid_flags: list[bool] = []
    prev_t = -math.inf
    try:
        with open(csv_path, "r", encoding="utf-8", newline="") as fh:
            reader = csv.reader(fh)
            header = next(reader, None)
            if header is None or len(header) < 2:
                raise InternalSecurityError(400, "INVALID_CSV_FORMAT", "SpO2 CSV missing required columns.")
            n_cols = len(header)
            for row in reader:
                if not row or all(not c.strip() for c in row):
                    continue
                if len(row) != n_cols:
                    raise InternalSecurityError(400, "INVALID_CSV_FORMAT", "SpO2 CSV column count mismatch.")
                try:
                    t_rel = float(row[0].strip())
                except ValueError as exc:
                    raise InternalSecurityError(400, "INVALID_CSV_FORMAT", "Invalid numeric SpO2 timestamp.") from exc
                if not math.isfinite(t_rel) or t_rel < 0.0 or t_rel <= prev_t:
                    raise InternalSecurityError(
                        400,
                        "INVALID_CSV_FORMAT",
                        "SpO2 CSV timestamps must be finite, non-negative, and strictly increasing.",
                    )
                if t_rel > float(MAX_RECORDING_SECONDS - 1):
                    raise InternalSecurityError(
                        400,
                        "INVALID_CSV_DURATION",
                        f"SpO2 CSV duration exceeds {MAX_RECORDING_SECONDS}s maximum limit.",
                    )
                prev_t = t_rel
                if len(t_vals) >= MAX_CSV_ROWS:
                    raise InternalSecurityError(
                        400,
                        "INVALID_CSV_FORMAT",
                        f"SpO2 CSV row count exceeds {MAX_CSV_ROWS} maximum limit.",
                    )
                t_vals.append(t_rel)

                tok = row[1].strip()
                if tok.lower() in _MISSING_CSV_TOKENS:
                    s_vals.append(float("nan"))
                    valid_flags.append(False)
                else:
                    try:
                        val = float(tok)
                    except ValueError as exc:
                        raise InternalSecurityError(400, "INVALID_CSV_FORMAT", "Invalid numeric SpO2 value.") from exc
                    if math.isinf(val):
                        raise InternalSecurityError(400, "INVALID_CSV_FORMAT", "Infinite values prohibited in SpO2 CSV.")
                    is_fin = math.isfinite(val)
                    s_vals.append(val if is_fin else float("nan"))
                    valid_flags.append(is_fin)
    except (UnicodeDecodeError, csv.Error) as exc:
        raise InternalSecurityError(400, "INVALID_CSV_FORMAT", "Malformed UTF-8/CSV content in SpO2 file.") from exc

    if not valid_flags:
        raise InternalSecurityError(400, "INVALID_CSV_FORMAT", "SpO2 CSV contains header only with zero data rows.")
    return (
        np.asarray(t_vals, dtype=np.float64),
        np.asarray(s_vals, dtype=np.float32),
        np.asarray(valid_flags, dtype=bool),
    )


def build_1hz_causal_spo2_grid(
    t_csv: np.ndarray, s_csv: np.ndarray
) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Map monotonic CSV timestamps strictly causally (ceil) onto bounded canonical 1 Hz [0..T-1] grid."""
    idx_arr = np.ceil(t_csv).astype(np.int64)
    n_1hz = max(1, int(idx_arr[-1]) + 1)
    if n_1hz > MAX_RECORDING_SECONDS:
        raise InternalSecurityError(
            400,
            "INVALID_CSV_DURATION",
            f"SpO2 1 Hz timeline exceeds {MAX_RECORDING_SECONDS}s maximum limit.",
        )
    spo2_raw = np.full(n_1hz, np.nan, dtype=np.float32)
    in_bounds = (idx_arr >= 0) & (idx_arr < n_1hz)
    vals_clean = np.where(
        np.isfinite(s_csv) & (s_csv >= 50.0) & (s_csv <= 100.0),
        s_csv,
        np.nan,
    ).astype(np.float32)
    for idx_val, sv in zip(idx_arr[in_bounds], vals_clean[in_bounds]):
        spo2_raw[int(idx_val)] = sv
    spo2_mask = (~np.isnan(spo2_raw)).astype(np.float32)
    t_abs = np.arange(n_1hz, dtype=np.float64)
    return t_abs, spo2_raw, spo2_mask


def run_phase6b_quality_audit(
    req: QualityAuditRequest,
    *,
    storage_root: Path,
    max_wav_bytes: int,
    max_csv_bytes: int,
    max_processed_audio_samples: int = DEFAULT_MAX_PROCESSED_AUDIO_SAMPLES,
    max_audio_memory_budget_mb: int = DEFAULT_MAX_AUDIO_MEMORY_BUDGET_MB,
    min_audio_coverage_ratio_for_long_timeline: float = DEFAULT_MIN_AUDIO_COVERAGE_RATIO_LONG,
    min_spo2_density_for_long_audio: float = DEFAULT_MIN_SPO2_DENSITY_LONG_AUDIO,
) -> QualityAuditResponse:
    """Execute actual Phase 6B causal quality audit on contained storage artifacts."""
    if req.audio_uri is None and req.spo2_uri is None:
        raise InternalSecurityError(
            400, "NO_STREAMS_PROVIDED", "At least one of audio_uri or spo2_uri must be supplied."
        )

    with acquire_quality_audit_slot():
        return _execute_phase6b_quality_audit(
            req,
            storage_root=storage_root,
            max_wav_bytes=max_wav_bytes,
            max_csv_bytes=max_csv_bytes,
            max_processed_audio_samples=max_processed_audio_samples,
            max_audio_memory_budget_mb=max_audio_memory_budget_mb,
            min_audio_coverage_ratio_for_long_timeline=min_audio_coverage_ratio_for_long_timeline,
            min_spo2_density_for_long_audio=min_spo2_density_for_long_audio,
        )


def _execute_phase6b_quality_audit(
    req: QualityAuditRequest,
    *,
    storage_root: Path,
    max_wav_bytes: int,
    max_csv_bytes: int,
    max_processed_audio_samples: int,
    max_audio_memory_budget_mb: int,
    min_audio_coverage_ratio_for_long_timeline: float,
    min_spo2_density_for_long_audio: float,
) -> QualityAuditResponse:
    n_csv_rows = 0
    spo2_valid_arr: Optional[np.ndarray] = None
    if req.spo2_uri is not None:
        csv_path = resolve_contained_path(
            storage_root,
            req.spo2_uri,
            must_exist=True,
            forbid_staging=True,
            expected_sha256=req.spo2_expected_sha256,
        )
        t_csv, s_csv, _ = read_spo2_csv_series(csv_path, max_bytes=max_csv_bytes)
        n_csv_rows = int(len(t_csv))
        _, _, spo2_mask_1hz = build_1hz_causal_spo2_grid(t_csv, s_csv)
        spo2_valid_arr = spo2_mask_1hz > 0.5

    n_spo2 = int(spo2_valid_arr.size) if spo2_valid_arr is not None else 0

    audio_sr_in: Optional[int] = None
    n_audio_1hz = 0
    valid_audio_pct = 0.0
    effective_audio_pct = 0.0
    valid_spo2_pct = 0.0
    clipped_masked_pct = 0.0
    rule_masked_pct = 0.0
    zero_pct = 0.0
    silence_pct = 0.0
    spec_flat_mean = 0.0
    stream_quality_flag = "NONE"
    quantiles: dict[str, QuantileSummaryDto] = {}

    if req.audio_uri is not None:
        wav_path = resolve_contained_path(
            storage_root,
            req.audio_uri,
            must_exist=True,
            forbid_staging=True,
            expected_sha256=req.audio_expected_sha256,
        )
        hdr = _read_and_validate_wav_header(wav_path, req.audio_uri, max_bytes=max_wav_bytes)
        audio_sr_in = hdr.sample_rate_hz
        assert audio_sr_in is not None

        est = validate_audio_resource_admission(
            hdr,
            n_spo2=n_spo2,
            n_csv_rows=n_csv_rows,
            sync_slope=float(req.sync_slope),
            sync_intercept_s=float(req.sync_intercept_s),
            max_processed_audio_samples=max_processed_audio_samples,
            max_audio_memory_budget_mb=max_audio_memory_budget_mb,
            min_audio_coverage_ratio_for_long_timeline=min_audio_coverage_ratio_for_long_timeline,
            min_spo2_density_for_long_audio=min_spo2_density_for_long_audio,
        )

        with acquire_audio_memory_budget(
            est.est_audio_mem_bytes,
            max_audio_memory_budget_mb=max_audio_memory_budget_mb,
        ):
            summary, pcm16_4k = _stream_summary_and_4khz_mono(wav_path, hdr)
            zero_pct = round(100.0 * float(summary.exact_zero_frac), 4)
            silence_pct = round(100.0 * float(summary.near_silent_1s_frac), 4)
            spec_flat_mean = round(float(summary.spectral_flatness_mean), 6)
            stream_quality_flag = str(summary.quality_flag)

            n_audio_1hz = int(pcm16_4k.size // CANONICAL_SR_HZ)
            n_target_1hz = int(est.n_target_1hz)
            if n_target_1hz > MAX_RECORDING_SECONDS:
                raise InternalSecurityError(
                    400, "INVALID_AUDIO_DURATION", f"Audio timeline exceeds {MAX_RECORDING_SECONDS}s maximum limit."
                )

            audio_norm, valid_mask_1hz = bounded_resample_audio_onto_reference_1hz_timeline(
                pcm16_4k,
                sample_rate_hz=CANONICAL_SR_HZ,
                n_target_1hz=n_target_1hz,
                slope=req.sync_slope,
                intercept_s=req.sync_intercept_s,
            )
            del pcm16_4k
            cfg = CausalAudioConfig(sample_rate_hz=CANONICAL_SR_HZ)
            qc_out = extract_causal_audio_quality_6b(
                audio_norm,
                valid_mask_1hz=valid_mask_1hz,
                cfg=cfg,
                include_mel_4hz=False,
            )
            del audio_norm
        if n_target_1hz > 0:
            rule_ok = evaluate_audio_quality_rule_mask(
                qc_out.features_1hz,
                qc_out.feature_names,
                **RULE_PROFILE_KWARGS[req.qc_rule_profile],
            )
            fidx = {n: i for i, n in enumerate(qc_out.feature_names)}
            valid_1hz = qc_out.valid_mask_1hz > 0.5
            clip_masked = valid_1hz & (qc_out.features_1hz[:, fidx["qc6b_clip_frac_30s_rail"]] >= 0.01)
            eff_1hz = valid_1hz & rule_ok

            valid_audio_pct = round(100.0 * float(np.mean(valid_1hz)), 4)
            clipped_masked_pct = round(100.0 * float(np.mean(clip_masked)), 4)
            rule_masked_pct = (
                round(100.0 * float(np.sum(valid_1hz & (~rule_ok))) / float(np.sum(valid_1hz)), 4)
                if np.any(valid_1hz)
                else 0.0
            )
            effective_audio_pct = round(100.0 * float(np.mean(eff_1hz)), 4)

            for col_idx, name in enumerate(qc_out.feature_names):
                col_vals = qc_out.features_1hz[:, col_idx].astype(np.float64)
                p0, p50, p95, p99, p100 = np.percentile(col_vals, (0.0, 50.0, 95.0, 99.0, 100.0))
                quantiles[name] = QuantileSummaryDto(
                    support_s=float(PHASE6B_QC_TEMPORAL_SUPPORT_S[name]),
                    p0=round(float(p0), 6),
                    p50=round(float(p50), 6),
                    p95=round(float(p95), 6),
                    p99=round(float(p99), 6),
                    p100=round(float(p100), 6),
                )
        else:
            n_target_1hz = 0
    else:
        n_target_1hz = n_spo2

    if spo2_valid_arr is not None and n_target_1hz > 0:
        valid_spo2_pct = round(100.0 * float(np.sum(spo2_valid_arr)) / float(n_target_1hz), 4)

    return QualityAuditResponse(
        session_id=req.session_id,
        qc_rule_profile=req.qc_rule_profile,
        audio_present=req.audio_uri is not None,
        spo2_present=req.spo2_uri is not None,
        sample_rate_hz_input=audio_sr_in,
        n_seconds_audio=n_audio_1hz,
        n_seconds_spo2=n_spo2,
        n_seconds_evaluated=n_target_1hz,
        valid_audio_pct=valid_audio_pct,
        effective_audio_pct=effective_audio_pct,
        valid_spo2_pct=valid_spo2_pct,
        clipped_masked_pct=clipped_masked_pct,
        rule_masked_pct=rule_masked_pct,
        zero_pct=zero_pct,
        silence_pct=silence_pct,
        spectral_flatness_mean=spec_flat_mean,
        stream_quality_flag=stream_quality_flag,
        sync_slope_used=req.sync_slope,
        sync_intercept_s_used=req.sync_intercept_s,
        feature_quantiles=quantiles,
    )
