"""Runtime-only bounded-memory audio admission and chunked resampling wrappers.

Preserves exact numerical parity with frozen Phase 4A-6B research code while rejecting
excessive or sparse 48-hour audio workloads prior to model loading or array allocation.
"""

from __future__ import annotations

import math
import threading
from contextlib import contextmanager
from dataclasses import dataclass
from typing import Iterator

import numpy as np

from somnisense_advanced.data.readers.sciencedb19070 import WavHeaderInfo
from somnisense_inference.security import InternalSecurityError

CANONICAL_SR_HZ = 4000
MAX_RECORDING_SECONDS = 172_800
RESAMPLE_CHUNK_SECONDS = 300
LONG_TIMELINE_COVERAGE_THRESHOLD_S = 1800

DEFAULT_MAX_PROCESSED_AUDIO_SAMPLES = 144_000_000  # 10.0 h at 4,000 Hz
DEFAULT_MAX_AUDIO_MEMORY_BUDGET_MB = 6144  # 6 GiB ceiling on 16 GB RAM host
DEFAULT_MIN_AUDIO_COVERAGE_RATIO_LONG = 0.05  # >= 5% overlap when timeline > 30 min
DEFAULT_MIN_SPO2_DENSITY_LONG_AUDIO = 0.01  # >= 1% CSV density when timeline > 30 min & audio present

_LEASE_LOCK = threading.Lock()
_ACTIVE_AUDIO_MEMORY_BYTES = 0
_ACTIVE_AUDIO_JOBS = 0


@contextmanager
def acquire_audio_memory_budget(
    est_audio_mem_bytes: int,
    *,
    max_audio_memory_budget_mb: int = DEFAULT_MAX_AUDIO_MEMORY_BUDGET_MB,
) -> Iterator[None]:
    """Reserve process-wide audio memory budget across concurrent QC/infer requests."""
    global _ACTIVE_AUDIO_MEMORY_BYTES, _ACTIVE_AUDIO_JOBS
    budget_bytes = int(max_audio_memory_budget_mb) * 1024 * 1024
    need = max(0, int(est_audio_mem_bytes))
    with _LEASE_LOCK:
        if need > budget_bytes:
            raise InternalSecurityError(
                413,
                "AUDIO_WORKLOAD_EXCEEDS_BUDGET",
                f"Requested audio workload ({need / (1024 * 1024):.1f} MiB) exceeds budget ({max_audio_memory_budget_mb} MiB).",
            )
        if _ACTIVE_AUDIO_JOBS > 0 and (_ACTIVE_AUDIO_MEMORY_BYTES + need) > budget_bytes:
            raise InternalSecurityError(
                503,
                "AUDIO_CONCURRENCY_BUDGET_EXHAUSTED",
                (
                    f"Concurrent audio workload memory budget saturated "
                    f"(active_mb={_ACTIVE_AUDIO_MEMORY_BYTES / (1024 * 1024):.1f}, "
                    f"requested_mb={need / (1024 * 1024):.1f}, budget_mb={max_audio_memory_budget_mb})."
                ),
            )
        _ACTIVE_AUDIO_MEMORY_BYTES += need
        _ACTIVE_AUDIO_JOBS += 1
    try:
        yield
    finally:
        with _LEASE_LOCK:
            _ACTIVE_AUDIO_MEMORY_BYTES = max(0, _ACTIVE_AUDIO_MEMORY_BYTES - need)
            _ACTIVE_AUDIO_JOBS = max(0, _ACTIVE_AUDIO_JOBS - 1)


def get_audio_memory_snapshot() -> dict[str, int]:
    """Return read-only snapshot of active audio memory reservations."""
    with _LEASE_LOCK:
        return {
            "active_jobs": int(_ACTIVE_AUDIO_JOBS),
            "reserved_bytes": int(_ACTIVE_AUDIO_MEMORY_BYTES),
        }


@dataclass(frozen=True)
class AudioAdmissionEstimate:
    """Computed pre-allocation workload metrics for one audio-enabled request."""

    est_raw_4k_samples: int
    n_target_1hz: int
    processed_audio_samples: int
    est_audio_mem_bytes: int
    wav_duration_s: float
    overlap_s: float
    coverage_ratio: float
    spo2_density: float


def _validate_positive_finite_sync(sync_slope: float, sync_intercept_s: float) -> tuple[float, float]:
    slope = float(sync_slope)
    intercept = float(sync_intercept_s)
    if not (math.isfinite(slope) and math.isfinite(intercept)) or slope <= 0.0:
        raise InternalSecurityError(400, "INVALID_SYNC_PARAMS", "Affine sync parameters must be finite with slope > 0.")
    return slope, intercept


def resolve_canonical_target_1hz(
    wav_duration_s: float | None,
    *,
    n_spo2: int,
    sync_slope: float,
    sync_intercept_s: float,
) -> int:
    """Resolve canonical 1 Hz timeline length without silently truncating mapped audio past SpO2."""
    slope, intercept = _validate_positive_finite_sync(sync_slope, sync_intercept_s)
    audio_end_1hz = 0
    if wav_duration_s is not None:
        dur = float(wav_duration_s)
        if not math.isfinite(dur) or dur < 0.0:
            raise InternalSecurityError(400, "INVALID_AUDIO_DURATION", "WAV duration must be finite and non-negative.")
        mapped_end_s = intercept + slope * dur
        if not math.isfinite(mapped_end_s):
            raise InternalSecurityError(400, "INVALID_SYNC_PARAMS", "Non-finite mapped audio timeline bounds.")
        if mapped_end_s > 0.0:
            audio_end_1hz = max(1, int(math.floor(mapped_end_s + 1e-12)))
    if int(n_spo2) > 0:
        return max(int(n_spo2), audio_end_1hz)
    return max(1, audio_end_1hz)


def resolve_audio_only_target_1hz(
    wav_duration_s: float,
    sync_slope: float,
    sync_intercept_s: float,
) -> int:
    """Compute canonical 1 Hz timeline length for audio-only sessions under affine sync."""
    return resolve_canonical_target_1hz(
        wav_duration_s,
        n_spo2=0,
        sync_slope=sync_slope,
        sync_intercept_s=sync_intercept_s,
    )


def validate_audio_resource_admission(
    hdr: WavHeaderInfo,
    *,
    n_spo2: int,
    n_csv_rows: int,
    sync_slope: float,
    sync_intercept_s: float,
    max_processed_audio_samples: int = DEFAULT_MAX_PROCESSED_AUDIO_SAMPLES,
    max_audio_memory_budget_mb: int = DEFAULT_MAX_AUDIO_MEMORY_BUDGET_MB,
    min_audio_coverage_ratio_for_long_timeline: float = DEFAULT_MIN_AUDIO_COVERAGE_RATIO_LONG,
    min_spo2_density_for_long_audio: float = DEFAULT_MIN_SPO2_DENSITY_LONG_AUDIO,
) -> AudioAdmissionEstimate:
    """Enforce memory, sample, and timeline-coverage bounds from lightweight headers alone."""
    if hdr.sample_rate_hz is None or hdr.channels is None or hdr.byte_rate is None or hdr.byte_rate <= 0:
        raise InternalSecurityError(400, "INVALID_WAV_FORMAT", "Unsupported or malformed WAV header metadata.")

    bytes_per_frame = int(hdr.channels) * 2
    frame_count = int(hdr.data_bytes) // bytes_per_frame
    est_raw_4k_samples = (frame_count * CANONICAL_SR_HZ + int(hdr.sample_rate_hz) - 1) // int(hdr.sample_rate_hz)
    wav_duration_s = float(hdr.data_bytes) / float(hdr.byte_rate)
    n_target_1hz = resolve_canonical_target_1hz(
        wav_duration_s,
        n_spo2=n_spo2,
        sync_slope=sync_slope,
        sync_intercept_s=sync_intercept_s,
    )

    if n_target_1hz > MAX_RECORDING_SECONDS:
        raise InternalSecurityError(
            400,
            "INVALID_AUDIO_DURATION",
            f"Audio timeline ({n_target_1hz}s) exceeds {MAX_RECORDING_SECONDS}s maximum limit.",
        )

    processed_audio_samples = n_target_1hz * CANONICAL_SR_HZ
    # With chunked resampling (16 KB/s output + 76 MiB scratch) and frozen 1 Hz feature extraction
    # (~141.1 KB/s peak + ~16 KB/s retained = ~160 KB/s + 256 MiB FFT/Torch headroom):
    est_audio_mem_bytes = max(
        est_raw_4k_samples * 2 + processed_audio_samples * 4 + 76 * 1024 * 1024,
        n_target_1hz * 160_000 + 256 * 1024 * 1024,
    )
    budget_bytes = int(max_audio_memory_budget_mb) * 1024 * 1024

    if (
        est_raw_4k_samples > max_processed_audio_samples
        or processed_audio_samples > max_processed_audio_samples
        or est_audio_mem_bytes > budget_bytes
    ):
        raise InternalSecurityError(
            413,
            "AUDIO_WORKLOAD_EXCEEDS_BUDGET",
            (
                f"Audio workload rejected pre-allocation: target_samples={processed_audio_samples} "
                f"(raw_4k={est_raw_4k_samples}, cap={max_processed_audio_samples}), "
                f"est_mem_mb={est_audio_mem_bytes / (1024 * 1024):.1f} (budget_mb={max_audio_memory_budget_mb})."
            ),
        )

    a0 = float(sync_intercept_s)
    a1 = float(sync_intercept_s) + float(sync_slope) * wav_duration_s
    if not (math.isfinite(a0) and math.isfinite(a1)):
        raise InternalSecurityError(400, "INVALID_SYNC_PARAMS", "Non-finite mapped audio timeline bounds.")
    overlap_s = max(0.0, min(float(n_target_1hz), a1) - max(0.0, a0))
    spo2_overlap_s = max(0.0, min(float(n_spo2), a1) - max(0.0, a0)) if n_spo2 > 0 else overlap_s
    coverage_ratio = overlap_s / float(n_target_1hz) if n_target_1hz > 0 else 0.0
    spo2_density = float(n_csv_rows) / float(n_spo2) if n_spo2 > 0 else 1.0

    if overlap_s <= 0.0 or spo2_overlap_s <= 0.0:
        raise InternalSecurityError(
            422,
            "AUDIO_TIMELINE_SPARSE_OR_DISJOINT",
            "Mapped audio interval has zero positive overlap with target 1 Hz timeline.",
        )

    if n_target_1hz > LONG_TIMELINE_COVERAGE_THRESHOLD_S:
        if coverage_ratio < float(min_audio_coverage_ratio_for_long_timeline):
            raise InternalSecurityError(
                422,
                "AUDIO_TIMELINE_SPARSE_OR_DISJOINT",
                (
                    f"Audio coverage ratio {coverage_ratio:.4f} over {n_target_1hz}s timeline is below "
                    f"minimum threshold {min_audio_coverage_ratio_for_long_timeline:.4f}."
                ),
            )
        if n_spo2 > LONG_TIMELINE_COVERAGE_THRESHOLD_S and spo2_density < float(min_spo2_density_for_long_audio):
            raise InternalSecurityError(
                422,
                "AUDIO_TIMELINE_SPARSE_OR_DISJOINT",
                (
                    f"SpO2 CSV density {spo2_density:.4f} over {n_spo2}s timeline is too sparse for audio pairing "
                    f"(minimum {min_spo2_density_for_long_audio:.4f})."
                ),
            )

    return AudioAdmissionEstimate(
        est_raw_4k_samples=est_raw_4k_samples,
        n_target_1hz=n_target_1hz,
        processed_audio_samples=processed_audio_samples,
        est_audio_mem_bytes=est_audio_mem_bytes,
        wav_duration_s=wav_duration_s,
        overlap_s=overlap_s,
        coverage_ratio=coverage_ratio,
        spo2_density=spo2_density,
    )


def bounded_resample_audio_onto_reference_1hz_timeline(
    pcm16: np.ndarray,
    *,
    sample_rate_hz: int,
    n_target_1hz: int,
    slope: float = 1.0,
    intercept_s: float = 0.0,
    chunk_seconds: int = RESAMPLE_CHUNK_SECONDS,
) -> tuple[np.ndarray, np.ndarray]:
    """Chunked pointwise-exact equivalent of ``resample_audio_onto_reference_1hz_timeline``.

    Eliminates multi-gigabyte ``float64``/``int64`` intermediate allocations across the full
    recording while preserving exact bit-for-bit numerical output for both identity and
    affine clock synchronization parameters.
    """
    n_audio = int(len(pcm16))
    sr = int(sample_rate_hz)
    n_target = int(n_target_1hz)
    n_out = n_target * sr
    chunk_s = max(1, int(chunk_seconds))

    out = np.zeros(n_out, dtype=np.float32)
    valid_1hz = np.zeros(n_target, dtype=np.float32)

    if abs(slope - 1.0) < 1e-11 and abs(intercept_s) < 1e-9:
        copy_n = min(n_audio, n_out)
        step = chunk_s * sr
        for pos in range(0, copy_n, step):
            end = min(copy_n, pos + step)
            out[pos:end] = pcm16[pos:end].astype(np.float32) / 32768.0
        n_full_sec = copy_n // sr
        valid_1hz[:n_full_sec] = 1.0
        return out, valid_1hz

    if n_audio < 2 or n_target == 0:
        return out, valid_1hz

    inv_slope = float(slope)
    intercept_f = float(intercept_s)
    sr_f = float(sr)
    max_idx = float(n_audio - 1)

    for s0 in range(0, n_target, chunk_s):
        s1 = min(n_target, s0 + chunk_s)
        k0 = s0 * sr
        k1 = s1 * sr
        t_poly = np.arange(k0, k1, dtype=np.float64) / sr_f
        t_audio_idx = ((t_poly - intercept_f) / inv_slope) * sr_f

        valid_sample = (t_audio_idx >= 0.0) & (t_audio_idx <= max_idx)
        clipped_idx = np.clip(t_audio_idx, 0.0, max_idx)
        i0 = np.floor(clipped_idx).astype(np.int64)
        i1 = np.minimum(n_audio - 1, i0 + 1)
        frac = (clipped_idx - i0).astype(np.float32)

        lo_bound = int(i0.min())
        hi_bound = int(i1.max()) + 1
        pcm_slice_f = pcm16[lo_bound:hi_bound].astype(np.float32) / 32768.0
        a0 = pcm_slice_f[i0 - lo_bound]
        a1 = pcm_slice_f[i1 - lo_bound]
        out[k0:k1] = np.where(valid_sample, (1.0 - frac) * a0 + frac * a1, 0.0).astype(np.float32)
        valid_1hz[s0:s1] = np.all(valid_sample.reshape(s1 - s0, sr), axis=1).astype(np.float32)

    return out, valid_1hz
