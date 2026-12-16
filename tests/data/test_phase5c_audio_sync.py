"""Unit tests for Phase 5C-A audio streaming, signal quality, and independent affine sync."""

from __future__ import annotations

import io
import struct
import zipfile
from pathlib import Path

import numpy as np
import pytest

from somnisense_advanced.data.audio_sync import (
    classify_sciencedb_audio_eligibility,
    estimate_apsaa_wav_to_polygraph_sync,
    summarize_pcm16_stream,
    unwarp_audio_time_from_polygraph,
)
from somnisense_advanced.data.readers.apsaa import ApsaaReader


def _make_pcm16_wav(samples: np.ndarray, sr: int = 4000) -> bytes:
    pcm = np.asarray(samples, dtype="<i2")
    data_bytes = pcm.nbytes
    buf = io.BytesIO()
    buf.write(b"RIFF")
    buf.write(struct.pack("<I", 36 + data_bytes))
    buf.write(b"WAVEfmt ")
    buf.write(struct.pack("<IHHIIHH", 16, 1, 1, sr, sr * 2, 2, 16))
    buf.write(b"data")
    buf.write(struct.pack("<I", data_bytes))
    buf.write(pcm.tobytes())
    return buf.getvalue()


def test_apsaa_iter_wav_chunks_and_quality_summary(tmp_path: Path) -> None:
    sr = 4000
    t = np.arange(sr * 12, dtype=np.float64) / sr
    # 12 s tone with 2 clipped samples and 2 s exact zero silence in [4..6)
    sig = (np.sin(2.0 * np.pi * 220.0 * t) * 4000.0).astype(np.int16)
    sig[4 * sr : 6 * sr] = 0
    sig[10] = 32767
    sig[11] = -32768

    zpath = tmp_path / "apsaa_test.zip"
    with zipfile.ZipFile(zpath, "w") as zf:
        zf.writestr("SUBJ01/SUBJ01.wav", _make_pcm16_wav(sig, sr=sr))

    reader = ApsaaReader(zpath)
    chunks = list(reader.iter_wav_chunks("SUBJ01", chunk_seconds=5.0))
    rebuilt = np.concatenate(chunks)
    assert np.array_equal(rebuilt, sig)

    q, env10 = summarize_pcm16_stream(chunks, sample_rate_hz=sr, collect_10hz_log_rms=True)
    assert q.total_samples == sr * 12
    assert q.duration_seconds == pytest.approx(12.0)
    assert q.clipping_count == 2
    assert q.longest_silent_run_s == 2
    assert env10 is not None and len(env10) == 120


def test_estimate_apsaa_affine_sync_recovers_offset_and_drift() -> None:
    rng = np.random.default_rng(7)
    n_sec = 7200  # 2-hour synthetic night at 10 Hz
    n_10hz = n_sec * 10
    t_poly = np.arange(n_10hz, dtype=np.float64) / 10.0

    # Sparse acoustic bursts along polygraph timeline
    poly_env = np.zeros(n_10hz, dtype=np.float64)
    burst_centers = np.linspace(30.0, n_sec - 30.0, 120)
    for bc in burst_centers:
        poly_env += np.exp(-0.5 * ((t_poly - bc) / 0.8) ** 2) * rng.uniform(0.5, 1.5)
    snore_eg = poly_env + 0.05 * rng.normal(size=n_10hz)

    # Known ground-truth clock relation: t_poly = intercept_true + slope_true * t_audio
    # Wait: slope_true = 1 + 50e-6 (so wav index precedes polygraph more later in night), intercept = +2.1 s
    slope_true = 1.000050
    intercept_true = 2.10
    t_audio_on_poly_grid = (t_poly - intercept_true) / slope_true
    # Evaluate WAV envelope at integer audio timestamps t_audio
    wav_env = np.log(
        np.interp(t_poly * slope_true + intercept_true, t_poly, np.maximum(poly_env, 1e-3), left=1e-3, right=1e-3) + 1e-3
    )

    q, _ = summarize_pcm16_stream(
        [rng.integers(-1000, 1000, size=4000 * 10, dtype=np.int16)],
        sample_rate_hz=4000,
    )
    # Build quality summary representing 7200s clean night
    from somnisense_advanced.data.audio_sync import StreamingAudioQualitySummary

    q_clean = StreamingAudioQualitySummary(
        total_samples=4000 * n_sec,
        sample_rate_hz=4000,
        channels=1,
        bits_per_sample=16,
        duration_seconds=float(n_sec),
        clipping_count=0,
        clipping_frac=0.0,
        exact_zero_frac=0.0,
        near_silent_1s_frac=0.0,
        longest_silent_run_s=0,
        abrupt_jump_1s_frac=0.0,
        rms_norm_mean=0.01,
        rms_norm_p50=0.01,
        rms_norm_p95=0.05,
        rms_dbfs_p05=-50.0,
        rms_dbfs_p50=-40.0,
        rms_dbfs_p95=-26.0,
        dynamic_range_db=24.0,
        snr_proxy_db=20.0,
        spectral_flatness_mean=0.2,
        spectral_centroid_hz_mean=450.0,
        quality_flag="OK",
    )

    sync, segs = estimate_apsaa_wav_to_polygraph_sync(
        wav_10hz_log_rms=wav_env,
        snore_eg_10hz=snore_eg,
        quality=q_clean,
        n_segments=12,
        max_lag_s=10.0,
    )
    assert len(segs) == 12
    assert sync.n_valid_segments >= 10
    assert sync.intercept_s == pytest.approx(intercept_true, abs=0.25)
    assert sync.ppm_skew == pytest.approx(50.0, abs=25.0)
    assert abs(sync.synced_fullnight_residual_lag_s) <= 0.1
    assert sync.synced_fullnight_lag0_r > sync.raw_fullnight_lag0_r
    assert sync.eligibility_class == "SUPERVISED_RESPIRATORY_ELIGIBLE"
    assert unwarp_audio_time_from_polygraph(np.array([intercept_true]), sync.slope, sync.intercept_s)[0] == pytest.approx(0.0, abs=0.25)


def test_classify_sciencedb_eligibility_blocks_unverified_supervision() -> None:
    from somnisense_advanced.data.audio_sync import StreamingAudioQualitySummary

    q_ok = StreamingAudioQualitySummary(
        1000, 8000, 1, 16, 100.0, 0, 0.0, 0.0, 0.0, 0, 0.0, 0.01, 0.01, 0.02, -50.0, -40.0, -30.0, 20.0, 15.0, 0.2, 500.0, "OK"
    )
    cls_amb, _ = classify_sciencedb_audio_eligibility(
        phase3e_alignment_class="ALIGNMENT_AMBIGUOUS",
        phone_summary=q_ok,
        recorder_summary=q_ok,
    )
    assert cls_amb == "ALIGNMENT_UNCERTAIN"

    cls_anc, _ = classify_sciencedb_audio_eligibility(
        phase3e_alignment_class="METADATA_ANCHORED_WITH_QUANTIFIED_UNCERTAINTY",
        phone_summary=q_ok,
        recorder_summary=q_ok,
    )
    assert cls_anc == "LABEL_INDEPENDENT_ONLY"

    cls_none, _ = classify_sciencedb_audio_eligibility(
        phase3e_alignment_class="PARTIAL_AUDIO_COVERAGE",
        phone_summary=None,
        recorder_summary=None,
    )
    assert cls_none == "AUDIO_UNREADABLE"
