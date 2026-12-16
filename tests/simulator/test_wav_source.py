"""Dedicated tests for bounded-memory PCM16 WAV validation, reading, and integrity."""

from __future__ import annotations

import hashlib
import io
import os
import struct
from pathlib import Path

import pytest

from somnisense_sim import (
    DEFAULT_MAX_WAV_BYTES,
    InvalidWavError,
    MAX_DURATION_S,
    MAX_SAMPLE_RATE_HZ,
    MIN_SAMPLE_RATE_HZ,
    SourceIntegrityError,
    SourceProvenance,
    WavAudioSource,
    time_to_frame_index,
)
from somnisense_sim.integrity import SourceSnapshot
from somnisense_sim.wav_source import _parse_wav_metadata


def _build_wav_bytes(
    *,
    sample_rate_hz: int = 4000,
    channels: int = 1,
    bits_per_sample: int = 16,
    audio_format: int = 1,
    pcm_payload: bytes | None = None,
    n_frames: int = 400,
    junk_chunk: bytes | None = None,
    override_byte_rate: int | None = None,
    override_block_align: int | None = None,
    override_riff_size: int | None = None,
    override_data_size: int | None = None,
) -> bytes:
    block_align = channels * (bits_per_sample // 8)
    byte_rate = sample_rate_hz * block_align
    if pcm_payload is None:
        samples = [((i * 137) % 1000) - 500 for i in range(n_frames * channels)]
        if bits_per_sample == 16:
            pcm_payload = struct.pack(f"<{len(samples)}h", *samples)
        else:
            pcm_payload = b"\x01" * (n_frames * max(1, block_align))

    fmt_payload = struct.pack(
        "<HHIIHH",
        audio_format,
        channels,
        sample_rate_hz,
        byte_rate if override_byte_rate is None else override_byte_rate,
        block_align if override_block_align is None else override_block_align,
        bits_per_sample,
    )
    chunks = bytearray()
    if junk_chunk is not None:
        chunks += b"JUNK" + struct.pack("<I", len(junk_chunk)) + junk_chunk
        if len(junk_chunk) & 1:
            chunks += b"\x00"
    chunks += b"fmt " + struct.pack("<I", len(fmt_payload)) + fmt_payload
    declared_data_len = len(pcm_payload) if override_data_size is None else override_data_size
    chunks += b"data" + struct.pack("<I", declared_data_len) + pcm_payload

    riff_size = (4 + len(chunks)) if override_riff_size is None else override_riff_size
    return b"RIFF" + struct.pack("<I", riff_size) + b"WAVE" + bytes(chunks)


def test_valid_mono_and_stereo_pcm16_with_junk_preserves_exact_bytes(tmp_path: Path) -> None:
    mono_payload = struct.pack("<8000h", *[(i % 200) - 100 for i in range(8000)])
    mono_path = tmp_path / "mono.wav"
    mono_bytes = _build_wav_bytes(
        sample_rate_hz=4000, channels=1, pcm_payload=mono_payload, junk_chunk=b"ABC"  # odd length triggers pad
    )
    mono_path.write_bytes(mono_bytes)

    mono_src = WavAudioSource.open(mono_path, provenance=SourceProvenance.SYNTHETIC_FIXTURE, root_dir=tmp_path)
    assert mono_src.metadata.sample_rate_hz == 4000
    assert mono_src.metadata.channels == 1
    assert mono_src.metadata.bits_per_sample == 16
    assert mono_src.metadata.frame_count == 8000
    assert mono_src.metadata.duration_s == pytest.approx(2.0)
    assert mono_src.metadata.source.sha256 == hashlib.sha256(mono_bytes).hexdigest()
    assert str(tmp_path) not in mono_src.metadata.source.source_label
    assert mono_src.metadata.source.source_label == "mono.wav"

    # Full chunked reconstruction must preserve exact PCM16 bytes without transform
    rebuilt = b"".join(chunk for _, chunk in mono_src.iter_chunks(chunk_frames=1200))
    assert rebuilt == mono_payload

    stereo_payload = struct.pack("<16000h", *[(i % 300) - 150 for i in range(16000)])
    stereo_path = tmp_path / "stereo.wav"
    stereo_path.write_bytes(_build_wav_bytes(sample_rate_hz=8000, channels=2, pcm_payload=stereo_payload))
    stereo_src = WavAudioSource.open(stereo_path, provenance=SourceProvenance.REAL_RECORDING)
    assert stereo_src.metadata.channels == 2
    assert stereo_src.metadata.block_align == 4
    assert stereo_src.metadata.frame_count == 8000
    assert stereo_src.metadata.duration_s == pytest.approx(1.0)
    _, win_bytes = stereo_src.read_window(0.25, 0.75)
    assert win_bytes == stereo_payload[2000 * 4 : 6000 * 4]


@pytest.mark.parametrize("sr", [MIN_SAMPLE_RATE_HZ, MAX_SAMPLE_RATE_HZ])
def test_sample_rate_boundaries_accepted(tmp_path: Path, sr: int) -> None:
    wav_path = tmp_path / f"sr_{sr}.wav"
    wav_path.write_bytes(_build_wav_bytes(sample_rate_hz=sr, n_frames=sr // 10))
    src = WavAudioSource.open(wav_path, provenance=SourceProvenance.SYNTHETIC_FIXTURE)
    assert src.metadata.sample_rate_hz == sr


@pytest.mark.parametrize(
    "bad_sr", [MIN_SAMPLE_RATE_HZ - 1, MAX_SAMPLE_RATE_HZ + 1, 0, -4000]
)
def test_out_of_range_sample_rates_rejected(tmp_path: Path, bad_sr: int) -> None:
    wav_path = tmp_path / "bad_sr.wav"
    # struct pack allows unsigned; negative packed cleanly via <i -> use <I equivalent
    raw = _build_wav_bytes(sample_rate_hz=4000)
    mutated = bytearray(raw)
    struct.pack_into("<i", mutated, 24, bad_sr)
    struct.pack_into("<i", mutated, 28, bad_sr * 2)
    wav_path.write_bytes(bytes(mutated))
    with pytest.raises(InvalidWavError):
        WavAudioSource.open(wav_path, provenance=SourceProvenance.SYNTHETIC_FIXTURE)


@pytest.mark.parametrize(
    "kwargs",
    [
        {"audio_format": 3},              # IEEE float compression
        {"audio_format": 0xFFFE},         # WAVE_FORMAT_EXTENSIBLE
        {"bits_per_sample": 8},           # 8-bit PCM
        {"bits_per_sample": 24},          # 24-bit PCM
        {"bits_per_sample": 32},          # 32-bit PCM
        {"channels": 0},                  # 0 channels
        {"channels": 3},                  # 3 channels
        {"pcm_payload": b""},             # empty audio frames
        {"pcm_payload": b"\x00\x01\x02"}, # unaligned 3 bytes for 2-byte PCM16 frame
        {"override_block_align": 4},      # inconsistent blockAlign
        {"override_byte_rate": 9999},     # inconsistent byteRate
        {"override_data_size": 99999},    # declared data exceeds file length
        {"override_riff_size": 36},       # RIFF container declares fewer bytes than chunks
    ],
)
def test_malformed_wav_headers_and_bounds_rejected(tmp_path: Path, kwargs: dict[str, object]) -> None:
    wav_path = tmp_path / "bad.wav"
    wav_path.write_bytes(_build_wav_bytes(**kwargs))  # type: ignore[arg-type]
    with pytest.raises(InvalidWavError):
        WavAudioSource.open(wav_path, provenance=SourceProvenance.SYNTHETIC_FIXTURE)


def test_truncated_and_non_riff_headers_rejected(tmp_path: Path) -> None:
    short = tmp_path / "short.wav"
    short.write_bytes(b"RIFF\x20\x00\x00\x00WAVEfmt ")
    with pytest.raises(InvalidWavError):
        WavAudioSource.open(short, provenance=SourceProvenance.SYNTHETIC_FIXTURE)

    not_riff = tmp_path / "not_riff.wav"
    not_riff.write_bytes(b"OggS" + b"\x00" * 100)
    with pytest.raises(InvalidWavError):
        WavAudioSource.open(not_riff, provenance=SourceProvenance.SYNTHETIC_FIXTURE)

    trunc_data = tmp_path / "trunc_data.wav"
    valid = _build_wav_bytes(sample_rate_hz=4000, n_frames=500)
    trunc_data.write_bytes(valid[:-10])
    with pytest.raises(InvalidWavError):
        WavAudioSource.open(trunc_data, provenance=SourceProvenance.SYNTHETIC_FIXTURE)


def test_oversized_wav_file_and_duration_limit_rejected(tmp_path: Path) -> None:
    wav_path = tmp_path / "oversize.wav"
    wav_path.write_bytes(_build_wav_bytes(sample_rate_hz=4000, n_frames=2000))
    with pytest.raises(InvalidWavError):
        WavAudioSource.open(
            wav_path,
            provenance=SourceProvenance.SYNTHETIC_FIXTURE,
            max_bytes=512,
        )
    with pytest.raises(ValueError):
        WavAudioSource.open(
            wav_path,
            provenance=SourceProvenance.SYNTHETIC_FIXTURE,
            max_bytes=DEFAULT_MAX_WAV_BYTES + 1,
        )

    # Verify > MAX_DURATION_S header duration check without materializing a >1.3 GB file
    over_frames = int((MAX_DURATION_S + 1.0) * 4000)
    data_bytes = over_frames * 2
    hdr = (
        b"RIFF"
        + struct.pack("<I", 36 + data_bytes)
        + b"WAVEfmt "
        + struct.pack("<IHHIIHH", 16, 1, 1, 4000, 8000, 2, 16)
        + b"data"
        + struct.pack("<I", data_bytes)
    )
    fake_snap = SourceSnapshot(
        source_label="synthetic_over_duration.wav",
        provenance=SourceProvenance.SYNTHETIC_FIXTURE,
        file_size_bytes=8 + 36 + data_bytes,
        mtime_ns=0,
        sha256="0" * 64,
        device_id=0,
        inode=0,
    )
    with pytest.raises(InvalidWavError):
        _parse_wav_metadata(io.BytesIO(hdr), 8 + 36 + data_bytes, fake_snap)


def test_bounded_chunk_reading_and_window_limits(tmp_path: Path) -> None:
    wav_path = tmp_path / "bounded.wav"
    wav_path.write_bytes(_build_wav_bytes(sample_rate_hz=4000, n_frames=4000))
    src = WavAudioSource.open(wav_path, provenance=SourceProvenance.SYNTHETIC_FIXTURE)

    with pytest.raises(InvalidWavError):
        src.read_window(0.0, 1.0, max_frames=500)

    chunks = list(src.iter_chunks(start_frame=100, end_frame=2100, chunk_frames=600))
    assert [(start, len(buf) // 2) for start, buf in chunks] == [
        (100, 600),
        (700, 600),
        (1300, 600),
        (1900, 200),
    ]


def test_time_to_frame_rounding_and_random_access(tmp_path: Path) -> None:
    # 7 frames at 44100 Hz tests IEEE-754 (7 / 44100) * 44100 precision at exact end boundary.
    assert time_to_frame_index(0.0, 44100, 7) == 0
    assert time_to_frame_index(7 / 44100, 44100, 7) == 7
    assert time_to_frame_index(0.999 / 4000, 4000, 4000) == 0
    assert time_to_frame_index(1.0 / 4000, 4000, 4000) == 1

    payload = struct.pack("<4000h", *range(-2000, 2000))
    wav_path = tmp_path / "seek_test.wav"
    wav_path.write_bytes(_build_wav_bytes(sample_rate_hz=4000, channels=1, pcm_payload=payload))
    src = WavAudioSource.open(wav_path, provenance=SourceProvenance.SYNTHETIC_FIXTURE)

    # Tiling intervals must concatenate to exact full recording
    f_a, buf_a = src.read_window(0.0, 0.375)
    f_b, buf_b = src.read_window(0.375, src.metadata.duration_s)
    assert f_a == 0 and f_b == 1500
    assert buf_a + buf_b == payload

    # Deterministic repeated random-access reads and frame cursor
    src.seek_frame(250)
    first_read = src.read_next_frames(100)
    assert src.frame_position == 350
    src.seek_frame(250)
    second_read = src.read_next_frames(100)
    assert first_read == second_read == payload[500:700]

    # Reject invalid parameters in time_to_frame_index directly
    with pytest.raises(InvalidWavError):
        time_to_frame_index(float("nan"), 4000, 100)
    with pytest.raises(InvalidWavError):
        time_to_frame_index(0.0, 0, 100)

    # Reject duplicate fmt/data chunks and support data-before-fmt + 18-byte fmt chunk
    fmt_18 = struct.pack("<HHIIHHH", 1, 1, 4000, 8000, 2, 16, 0)
    pcm_small = struct.pack("<20h", *range(20))
    data_first_body = (
        b"data" + struct.pack("<I", len(pcm_small)) + pcm_small
        + b"fmt " + struct.pack("<I", len(fmt_18)) + fmt_18
    )
    data_first_path = tmp_path / "data_first_fmt18.wav"
    data_first_path.write_bytes(b"RIFF" + struct.pack("<I", 4 + len(data_first_body)) + b"WAVE" + data_first_body)
    df_src = WavAudioSource.open(data_first_path, provenance=SourceProvenance.SYNTHETIC_FIXTURE)
    assert df_src.read_frames(0, 20) == pcm_small

    dup_fmt_body = (
        b"fmt " + struct.pack("<I", 16) + struct.pack("<HHIIHH", 1, 1, 4000, 8000, 2, 16)
        + b"fmt " + struct.pack("<I", 16) + struct.pack("<HHIIHH", 1, 1, 4000, 8000, 2, 16)
        + b"data" + struct.pack("<I", len(pcm_small)) + pcm_small
    )
    dup_fmt_path = tmp_path / "dup_fmt.wav"
    dup_fmt_path.write_bytes(b"RIFF" + struct.pack("<I", 4 + len(dup_fmt_body)) + b"WAVE" + dup_fmt_body)
    with pytest.raises(InvalidWavError):
        WavAudioSource.open(dup_fmt_path, provenance=SourceProvenance.SYNTHETIC_FIXTURE)

    with pytest.raises(InvalidWavError):
        src.seek_frame(4001)
    with pytest.raises(InvalidWavError):
        src.seek_frame(-1)


def test_path_safety_and_file_modification_detection(tmp_path: Path) -> None:
    with pytest.raises(SourceIntegrityError):
        WavAudioSource.open(tmp_path / "missing.wav", provenance=SourceProvenance.SYNTHETIC_FIXTURE)
    with pytest.raises(SourceIntegrityError):
        WavAudioSource.open(tmp_path, provenance=SourceProvenance.SYNTHETIC_FIXTURE)
    with pytest.raises(SourceIntegrityError):
        WavAudioSource.open("../escape.wav", provenance=SourceProvenance.SYNTHETIC_FIXTURE, root_dir=tmp_path)

    sub = tmp_path / "allowed"
    sub.mkdir()
    outside = tmp_path / "secret.wav"
    outside.write_bytes(_build_wav_bytes())
    with pytest.raises(SourceIntegrityError):
        WavAudioSource.open(outside, provenance=SourceProvenance.SYNTHETIC_FIXTURE, root_dir=sub)

    target = sub / "audio.wav"
    target.write_bytes(_build_wav_bytes(sample_rate_hz=4000, n_frames=1000))
    link_path = sub / "audio_link.wav"
    try:
        os.symlink(target, link_path)
    except OSError:
        pass
    else:
        with pytest.raises(SourceIntegrityError):
            WavAudioSource.open(link_path, provenance=SourceProvenance.SYNTHETIC_FIXTURE, root_dir=sub)

    # Relative Path with subdirectories must succeed cleanly and use normalized POSIX label
    nested_dir = sub / "nested" / "session1"
    nested_dir.mkdir(parents=True)
    nested_wav = nested_dir / "nested.wav"
    nested_wav.write_bytes(_build_wav_bytes(sample_rate_hz=4000, n_frames=500))
    nested_src = WavAudioSource.open(
        Path("nested/session1/nested.wav"),
        provenance=SourceProvenance.SYNTHETIC_FIXTURE,
        root_dir=sub,
    )
    assert nested_src.metadata.source.source_label == "nested/session1/nested.wav"

    # Relative Path pointing inside .staging or drive-relative paths must be rejected
    staging_dir = sub / "nested" / ".staging"
    staging_dir.mkdir()
    staging_file = staging_dir / "hidden.wav"
    staging_file.write_bytes(_build_wav_bytes(sample_rate_hz=4000, n_frames=500))
    with pytest.raises(SourceIntegrityError):
        WavAudioSource.open(
            Path("nested/.staging/hidden.wav"),
            provenance=SourceProvenance.SYNTHETIC_FIXTURE,
            root_dir=sub,
        )
    with pytest.raises(SourceIntegrityError):
        WavAudioSource.open(
            Path("C:relative_drive.wav"),
            provenance=SourceProvenance.SYNTHETIC_FIXTURE,
            root_dir=sub,
        )

    src = WavAudioSource.open("audio.wav", provenance=SourceProvenance.SYNTHETIC_FIXTURE, root_dir=sub)
    # Modify file in-place (size + mtime change) -> subsequent read must reject with SourceIntegrityError
    target.write_bytes(_build_wav_bytes(sample_rate_hz=4000, n_frames=800))
    with pytest.raises(SourceIntegrityError):
        src.read_frames(0, 100)
