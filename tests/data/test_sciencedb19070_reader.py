"""Focused unit tests for the independent ScienceDB 19070 streaming reader."""

from __future__ import annotations

import json
import struct
import zipfile
from pathlib import Path

import numpy as np
import pytest

from somnisense_advanced.data.readers.sciencedb19070 import (
    AffineClockModel,
    ScienceDB19070Reader,
    assess_recorder_continuity,
    classify_phase3e_alignment,
    compute_temporal_coverage,
    detect_timestamp_gaps_and_overlaps,
    extract_recorder_segment_index,
    normalize_sleep_stage,
    parse_annotation_json_bytes,
    parse_hms_to_seconds,
    parse_physiological_csv_bytes,
    parse_sleep_stage_csv_bytes,
    parse_wav_header_bytes,
    unwrap_clock_seconds,
    unwrap_psg_minus_record_start,
)


def _make_wav_bytes(sample_rate: int = 8000, channels: int = 1, n_samples: int = 8000, with_list: bool = False) -> bytes:
    bits = 16
    byte_rate = sample_rate * channels * (bits // 8)
    block_align = channels * (bits // 8)
    pcm = np.zeros(n_samples * channels, dtype="<i2").tobytes()
    fmt_chunk = b"fmt " + struct.pack("<IHHIIHH", 16, 1, channels, sample_rate, byte_rate, block_align, bits)
    extra = b"LIST" + struct.pack("<I", 4) + b"INFO" if with_list else b""
    data_chunk = b"data" + struct.pack("<I", len(pcm)) + pcm
    body = b"WAVE" + fmt_chunk + extra + data_chunk
    return b"RIFF" + struct.pack("<I", len(body)) + body


def test_json_parsing_and_evnet_start_typo() -> None:
    payload = {
        "record_start": 77696.0,
        "awake_intervals": [[81899.0, 82359.0]],
        "events": [
            {"event_type": "hypo", "evnet_start": 82359.0, "event_duration": 22.0, "sleep_stage": "R"},
            {"event_type": "osa", "event_start": 82500.0, "event_duration": 8.5, "sleep_stage": "N2"},
            {"event_type": "osa"},  # malformed: missing start/duration
        ],
    }
    bundle = parse_annotation_json_bytes(json.dumps(payload).encode("utf-8"))
    assert bundle.record_start_abs_seconds == 77696.0
    assert bundle.used_evnet_start_typo == 1
    assert bundle.malformed_events == 1
    assert len(bundle.events) == 2
    assert bundle.events[0].canonical_sleep_stage == "REM"
    assert bundle.events[0].raw_sleep_stage == "R"
    assert bundle.events[0].is_sub_10s is False
    assert bundle.events[1].is_sub_10s is True
    assert bundle.events[1].offset_abs_seconds == pytest.approx(82508.5)


def test_csv_timestamp_parsing_and_missing_hyphen_preserved_as_nan() -> None:
    csv_text = (
        'relative position (hh:mm:ss.ms),absolute position (hh:mm:ss.ms),Heart Rate ("bpm")\n'
        "00:00:00.000,23:59:59.000,72\n"
        "00:00:01.000,00:00:00.000,-\n"
        "00:00:03.000,00:00:02.000,75\n"
    )
    series = parse_physiological_csv_bytes(csv_text.encode("utf-8"), role="hr", expected_dt_s=1.0)
    assert len(series.values) == 3
    assert series.missing_count == 1
    assert np.isnan(series.values[1])
    assert series.values[0] == 72.0
    assert series.values[2] == 75.0
    assert series.absolute_seconds[1] == pytest.approx(86400.0)
    assert series.gap_count == 1


def test_sleep_stage_normalization_and_csv() -> None:
    assert normalize_sleep_stage("R") == "REM"
    assert normalize_sleep_stage("") == "UNKNOWN"
    assert normalize_sleep_stage("N2") == "N2"

    stage_csv = (
        'position (epoch),absolute position (hh:mm:ss.ms),Default Staging Set ("stage")\n'
        "1,23:59:30.000,W\n"
        "2,00:00:00.000,R\n"
        "3,00:00:30.000,\n"
    )
    epochs = parse_sleep_stage_csv_bytes(stage_csv.encode("utf-8"))
    assert [e.canonical_stage for e in epochs] == ["W", "REM", "UNKNOWN"]
    assert [e.raw_stage for e in epochs] == ["W", "R", ""]
    assert epochs[1].abs_seconds == pytest.approx(86400.0)


def test_wav_header_parsing_and_empty_trailing_segment() -> None:
    wav_ok = _make_wav_bytes(sample_rate=8000, channels=1, n_samples=16000, with_list=True)
    hdr = parse_wav_header_bytes(wav_ok[:65536], "Data/p1/p1_phone.wav", len(wav_ok))
    assert hdr.valid_wav is True
    assert hdr.sample_rate_hz == 8000
    assert hdr.channels == 1
    assert hdr.bits_per_sample == 16
    assert hdr.duration_seconds == pytest.approx(2.0)
    assert hdr.is_empty_audio is False

    wav_empty = _make_wav_bytes(sample_rate=8000, channels=1, n_samples=0)
    hdr_empty = parse_wav_header_bytes(wav_empty, "Data/p1/p1_recorder_2.wav", len(wav_empty), segment_index=2)
    assert hdr_empty.valid_wav is True
    assert hdr_empty.is_empty_audio is True
    assert hdr_empty.duration_seconds == 0.0


def test_recorder_segment_ordering_and_continuity() -> None:
    assert extract_recorder_segment_index("Data/p1/p1_recorder.wav") == 1
    assert extract_recorder_segment_index("Data/p1/p1_recorder_3.wav") == 3

    w1 = parse_wav_header_bytes(_make_wav_bytes(n_samples=80000), "p1_recorder_1.wav", 160044, segment_index=1)
    w3 = parse_wav_header_bytes(_make_wav_bytes(n_samples=16000), "p1_recorder_3.wav", 32044, segment_index=3)
    report_gap = assess_recorder_continuity([w3, w1], short_trailing_threshold_s=5.0)
    assert [s.segment_index for s in report_gap.segments] == [1, 3]
    assert report_gap.has_complete_segment_indices is False
    assert report_gap.temporal_continuity_status == "INCOMPLETE_OR_EMPTY_SEGMENTS"
    assert report_gap.missing_indices == [2]
    assert "Short segment" in report_gap.notes[0]

    # Sequential indices do not claim temporal continuity without signal verification
    w2 = parse_wav_header_bytes(_make_wav_bytes(n_samples=80000), "p1_recorder_2.wav", 160044, segment_index=2)
    report_seq = assess_recorder_continuity([w1, w2])
    assert report_seq.has_complete_segment_indices is True
    assert report_seq.temporal_continuity_status == "FILENAME_ORDERED_TEMPORAL_UNVERIFIED"


def test_timestamp_conversion_and_gap_overlap_detection() -> None:
    assert parse_hms_to_seconds("01:02:03.500") == pytest.approx(3723.5)
    unwrapped = unwrap_clock_seconds([86399.0, 0.0, 1.0])
    assert list(unwrapped) == [86399.0, 86400.0, 86401.0]

    non_mono, gaps, overlaps = detect_timestamp_gaps_and_overlaps(
        np.array([0.0, 1.0, 4.0, 3.5]), expected_dt_s=1.0
    )
    assert non_mono == 1
    assert gaps == 1
    assert overlaps == 1


def test_reader_missing_modalities_and_chunk_streaming(tmp_path: Path) -> None:
    zpath = tmp_path / "mock_19070.zip"
    wav_bytes = _make_wav_bytes(sample_rate=8000, channels=1, n_samples=16000)
    with zipfile.ZipFile(zpath, "w") as zf:
        zf.writestr("Data/p_nophone/p_nophone_recorder_1.wav", wav_bytes)
        zf.writestr(
            "Data/p_nophone/p_nophone_SpO2.csv",
            'relative position (hh:mm:ss.ms),absolute position (hh:mm:ss.ms),OSat ("%")\n00:00:00.000,22:00:00.000,97\n',
        )
        zf.writestr(
            "Data/p_nophone/p_nophone_annotation.json",
            json.dumps({"record_start": 79000.0, "awake_intervals": [], "events": []}),
        )

    reader = ScienceDB19070Reader(zpath)
    summary = reader.summarize_patient("p_nophone", "ADV_TEST_01")
    assert summary.phone_wav is None
    assert summary.airflow_present is False
    assert summary.spo2_present is True
    assert summary.recorder_continuity is not None
    assert summary.recorder_continuity.has_complete_segment_indices is True
    assert summary.recorder_continuity.temporal_continuity_status == "SINGLE_SEGMENT"

    chunks = list(reader.iter_wav_chunks("Data/p_nophone/p_nophone_recorder_1.wav", chunk_seconds=1.0))
    assert len(chunks) == 2
    assert sum(len(c) for c in chunks) == 16000


def test_clock_anchor_synthetic_offset_and_drift() -> None:
    # Synthetic affine clock: t_ref = 100.0 + 1.0005 * t_audio (positive offset + 500 ppm drift)
    model = AffineClockModel(offset_seconds=100.0, rate=1.0005, r_squared=0.999)
    cov = compute_temporal_coverage(
        psg_start_s=80000.0,
        psg_end_s=110000.0,
        audio_start_s=79000.0,
        audio_duration_s=20000.0,
        clock_model=model,
    )
    assert cov.audio_start_s == pytest.approx(79000.0 * 1.0005 + 100.0)
    assert cov.overlap_start_s == pytest.approx(80000.0)
    assert cov.is_partial_coverage is True
    assert cov.uncovered_psg_duration_s > 0.0


def test_partial_coverage_and_audio_unavailable_masking() -> None:
    # Audio absent -> zero overlap, full PSG uncovered, no zero-padding
    cov_none = compute_temporal_coverage(
        psg_start_s=80000.0,
        psg_end_s=90000.0,
        audio_start_s=None,
        audio_duration_s=0.0,
    )
    assert cov_none.overlap_duration_s == 0.0
    assert cov_none.uncovered_psg_duration_s == 10000.0
    assert cov_none.is_partial_coverage is True

    # Full coverage when audio spans entire PSG
    cov_full = compute_temporal_coverage(
        psg_start_s=80000.0,
        psg_end_s=90000.0,
        audio_start_s=79000.0,
        audio_duration_s=12000.0,
    )
    assert cov_full.overlap_duration_s == 10000.0
    assert cov_full.uncovered_psg_duration_s == 0.0
    assert cov_full.is_partial_coverage is False


def test_missing_sensor_measurements_all_tokens() -> None:
    csv_text = (
        'relative position (hh:mm:ss.ms),absolute position (hh:mm:ss.ms),OSat ("%")\n'
        "00:00:00.000,22:00:00.000,-\n"
        "00:00:01.000,22:00:01.000,\n"
        "00:00:02.000,22:00:02.000,NaN\n"
        "00:00:03.000,22:00:03.000,96\n"
    )
    series = parse_physiological_csv_bytes(csv_text.encode("utf-8"), role="spo2", expected_dt_s=1.0)
    assert series.missing_count == 3
    assert np.sum(np.isnan(series.values)) == 3
    assert series.values[3] == 96.0


def test_unwrap_psg_minus_record_start_midnight_rollover() -> None:
    delta_wrap, wrapped = unwrap_psg_minus_record_start(psg_start_abs_s=1200.0, record_start_abs_s=79530.0)
    assert wrapped is True
    assert delta_wrap == pytest.approx(8070.0)

    delta_same, same_wrapped = unwrap_psg_minus_record_start(psg_start_abs_s=80000.0, record_start_abs_s=77000.0)
    assert same_wrapped is False
    assert delta_same == pytest.approx(3000.0)


def test_classify_phase3e_alignment_distinguishes_relative_and_absolute() -> None:
    # Strong dual-audio relative sync without sample-zero or strong Flow_DR is NOT absolute-verified
    assert (
        classify_phase3e_alignment(
            has_phone=True,
            has_recorder=True,
            combined_coverage_ratio=1.0,
            dual_audio_evaluable=True,
            dual_audio_mean_r=0.80,
            dual_audio_lag_spread_s=3.0,
            flow_mean_r=0.27,
            flow_lag_spread_s=0.0,
        )
        == "METADATA_ANCHORED_WITH_QUANTIFIED_UNCERTAINTY"
    )
    assert (
        classify_phase3e_alignment(
            has_phone=True,
            has_recorder=True,
            combined_coverage_ratio=1.0,
            dual_audio_evaluable=True,
            dual_audio_mean_r=0.75,
            dual_audio_lag_spread_s=14.0,
        )
        == "RELATIVE_AUDIO_ALIGNMENT_ONLY"
    )
    assert (
        classify_phase3e_alignment(
            has_phone=True,
            has_recorder=True,
            combined_coverage_ratio=1.0,
            dual_audio_evaluable=True,
            dual_audio_mean_r=0.21,
            dual_audio_lag_spread_s=110.0,
        )
        == "ALIGNMENT_AMBIGUOUS"
    )
    assert (
        classify_phase3e_alignment(
            has_phone=False,
            has_recorder=True,
            combined_coverage_ratio=1.0,
            dual_audio_evaluable=False,
            dual_audio_mean_r=None,
            dual_audio_lag_spread_s=None,
        )
        == "PARTIAL_AUDIO_COVERAGE"
    )
    assert (
        classify_phase3e_alignment(
            has_phone=True,
            has_recorder=True,
            combined_coverage_ratio=1.0,
            dual_audio_evaluable=True,
            dual_audio_mean_r=0.80,
            dual_audio_lag_spread_s=3.0,
            has_verified_sample_zero_timestamp=True,
        )
        == "ABSOLUTE_AUDIO_PSG_ALIGNMENT_VERIFIED"
    )
