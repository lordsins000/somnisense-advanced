"""Bounded-memory, read-only RIFF/WAVE PCM16 audio source reader."""

from __future__ import annotations

import math
import struct
from dataclasses import dataclass
from pathlib import Path
from typing import BinaryIO, Iterator

from somnisense_sim.config import MAX_DURATION_S
from somnisense_sim.integrity import (
    DEFAULT_MAX_WAV_BYTES,
    InvalidWavError,
    SourceIntegrityError,
    SourceSnapshot,
    capture_source_snapshot,
    open_verified_binary,
    parse_finite_real,
    validate_max_bytes,
    validate_safe_source_path,
)
from somnisense_sim.provenance import SourceProvenance

MIN_SAMPLE_RATE_HZ = 4_000
MAX_SAMPLE_RATE_HZ = 48_000
PCM_FORMAT_CODE = 1
REQUIRED_BITS_PER_SAMPLE = 16
SUPPORTED_CHANNELS = (1, 2)
DEFAULT_CHUNK_FRAMES = 65_536
DEFAULT_MAX_WINDOW_FRAMES = 48_000 * 60  # 60s stereo PCM16 (~11.5 MiB) bounded window cap
MAX_CHUNKS_TO_SCAN = 4_096


@dataclass(frozen=True)
class WavMetadata:
    """Validated PCM16 RIFF/WAVE metadata."""

    sample_rate_hz: int
    channels: int
    bits_per_sample: int
    audio_format: int
    byte_rate: int
    block_align: int
    data_offset_bytes: int
    data_bytes: int
    frame_count: int
    duration_s: float
    source: SourceSnapshot


def time_to_frame_index(time_s: float, sample_rate_hz: int, frame_count: int) -> int:
    """Deterministic half-open floor mapping from seconds to PCM frame index.

    Rounding policy:
    - Exact end-of-recording (`time_s == frame_count / sample_rate_hz`) maps to `frame_count`
      to prevent IEEE-754 division drift from dropping the final frame.
    - Otherwise uses `math.floor(time_s * sample_rate_hz)` clamped to `[0, frame_count]`,
      so adjacent half-open windows `[t0, t1)` and `[t1, t2)` tile without gaps or duplicates.
    """
    if isinstance(sample_rate_hz, bool) or not isinstance(sample_rate_hz, int) or sample_rate_hz <= 0:
        raise InvalidWavError("sample_rate_hz must be a positive integer.")
    if isinstance(frame_count, bool) or not isinstance(frame_count, int) or frame_count < 0:
        raise InvalidWavError("frame_count must be a non-negative integer.")
    t = parse_finite_real(time_s, "time_s", InvalidWavError)
    duration_s = frame_count / sample_rate_hz
    if math.isclose(t, duration_s, rel_tol=0.0, abs_tol=0.0):
        return frame_count
    idx = math.floor(t * sample_rate_hz)
    return min(frame_count, max(0, idx))


def _read_exact(fh: BinaryIO, n_bytes: int, context: str) -> bytes:
    buf = fh.read(n_bytes)
    if len(buf) != n_bytes:
        raise InvalidWavError(f"Unexpected EOF while reading {context}.")
    return buf


def _parse_wav_metadata(fh: BinaryIO, file_size: int, snapshot: SourceSnapshot) -> WavMetadata:
    if file_size < 44:
        raise InvalidWavError("WAV file shorter than minimum 44-byte RIFF header.")

    riff_header = _read_exact(fh, 12, "RIFF header")
    if riff_header[0:4] != b"RIFF" or riff_header[8:12] != b"WAVE":
        raise InvalidWavError("Invalid WAV container: expected RIFF/WAVE signature.")

    (riff_declared_size,) = struct.unpack("<I", riff_header[4:8])
    if riff_declared_size < 36:
        raise InvalidWavError("Malformed RIFF chunk size (< 36 bytes).")
    riff_end = 8 + riff_declared_size
    if riff_end > file_size:
        raise InvalidWavError(
            f"Truncated RIFF container: header declares {riff_end} bytes but file is {file_size} bytes."
        )

    found_fmt = False
    found_data = False
    audio_format = -1
    channels = -1
    sample_rate_hz = -1
    byte_rate = -1
    block_align = -1
    bits_per_sample = -1
    data_offset = -1
    data_bytes = 0

    pos = 12
    chunks_seen = 0
    while pos < riff_end and not (found_fmt and found_data):
        chunks_seen += 1
        if chunks_seen > MAX_CHUNKS_TO_SCAN:
            raise InvalidWavError("WAV chunk count exceeded scan limit.")
        if pos + 8 > riff_end:
            raise InvalidWavError("Truncated WAV subchunk header.")
        fh.seek(pos)
        chunk_hdr = _read_exact(fh, 8, "WAV chunk header")
        chunk_id = chunk_hdr[0:4]
        (chunk_size,) = struct.unpack("<I", chunk_hdr[4:8])
        payload_pos = pos + 8
        payload_end = payload_pos + chunk_size
        if payload_end > riff_end or payload_end > file_size:
            raise InvalidWavError(f"Truncated WAV chunk {chunk_id!r}: declared payload exceeds container bounds.")

        if chunk_id == b"fmt ":
            if found_fmt:
                raise InvalidWavError("Duplicate WAV 'fmt ' chunk.")
            if chunk_size < 16:
                raise InvalidWavError("Malformed WAV 'fmt ' chunk (< 16 bytes).")
            fmt_bytes = _read_exact(fh, 16, "WAV fmt chunk")
            audio_format, channels, sample_rate_hz, byte_rate, block_align, bits_per_sample = struct.unpack(
                "<HHIIHH", fmt_bytes
            )
            found_fmt = True
        elif chunk_id == b"data":
            if found_data:
                raise InvalidWavError("Duplicate WAV 'data' chunk.")
            data_offset = payload_pos
            data_bytes = chunk_size
            found_data = True

        next_pos = payload_end + (chunk_size & 1)
        if next_pos <= pos:
            raise InvalidWavError("Malformed WAV chunk offset progression.")
        pos = next_pos

    if not found_fmt or not found_data:
        raise InvalidWavError("WAV missing required 'fmt ' or 'data' chunks.")
    if audio_format != PCM_FORMAT_CODE:
        raise InvalidWavError(f"Unsupported WAV compression format {audio_format}; only uncompressed PCM (1) is allowed.")
    if bits_per_sample != REQUIRED_BITS_PER_SAMPLE:
        raise InvalidWavError(f"Unsupported WAV sample width {bits_per_sample}; only 16-bit PCM is allowed.")
    if channels not in SUPPORTED_CHANNELS:
        raise InvalidWavError(f"Unsupported WAV channel count {channels}; only 1 or 2 channels are allowed.")
    if not (MIN_SAMPLE_RATE_HZ <= sample_rate_hz <= MAX_SAMPLE_RATE_HZ):
        raise InvalidWavError(
            f"WAV sample rate {sample_rate_hz} Hz is outside supported range [{MIN_SAMPLE_RATE_HZ}, {MAX_SAMPLE_RATE_HZ}]."
        )

    expected_block_align = channels * (bits_per_sample // 8)
    expected_byte_rate = sample_rate_hz * expected_block_align
    if block_align != expected_block_align or byte_rate != expected_byte_rate:
        raise InvalidWavError("WAV fmt blockAlign/byteRate inconsistent with PCM16 parameters.")
    if data_bytes <= 0:
        raise InvalidWavError("WAV audio data chunk is empty.")
    if data_bytes % block_align != 0:
        raise InvalidWavError("WAV data chunk length is not aligned to whole PCM16 frames.")

    frame_count = data_bytes // block_align
    duration_s = frame_count / sample_rate_hz
    if not math.isfinite(duration_s) or duration_s <= 0.0 or duration_s > MAX_DURATION_S:
        raise InvalidWavError(f"WAV duration {duration_s}s exceeds allowed bounds (0, {MAX_DURATION_S}].")

    return WavMetadata(
        sample_rate_hz=sample_rate_hz,
        channels=channels,
        bits_per_sample=bits_per_sample,
        audio_format=audio_format,
        byte_rate=byte_rate,
        block_align=block_align,
        data_offset_bytes=data_offset,
        data_bytes=data_bytes,
        frame_count=frame_count,
        duration_s=duration_s,
        source=snapshot,
    )


class WavAudioSource:
    """Bounded-memory, read-only accessor for validated PCM16 WAV files."""

    def __init__(
        self,
        resolved_path: Path,
        metadata: WavMetadata,
        *,
        root_dir: Path | None = None,
    ) -> None:
        self._path = resolved_path
        self._root_dir = root_dir
        self._metadata = metadata
        self._cursor_frame = 0

    @classmethod
    def open(
        cls,
        path: str | Path,
        *,
        provenance: SourceProvenance,
        root_dir: Path | None = None,
        max_bytes: int = DEFAULT_MAX_WAV_BYTES,
    ) -> WavAudioSource:
        """Validate path safety, inspect WAV metadata, and capture source integrity snapshot."""
        allowed_max = validate_max_bytes(max_bytes, DEFAULT_MAX_WAV_BYTES)
        resolved, safe_label = validate_safe_source_path(path, root_dir=root_dir)
        snapshot = capture_source_snapshot(
            resolved,
            safe_label=safe_label,
            provenance=provenance,
            max_bytes=allowed_max,
            oversize_exc_type=InvalidWavError,
        )
        with open_verified_binary(resolved, snapshot, root_dir=root_dir) as fh:
            metadata = _parse_wav_metadata(fh, snapshot.file_size_bytes, snapshot)
        return cls(resolved, metadata, root_dir=root_dir)

    @property
    def metadata(self) -> WavMetadata:
        return self._metadata

    @property
    def provenance(self) -> SourceProvenance:
        return self._metadata.source.provenance

    @property
    def frame_position(self) -> int:
        return self._cursor_frame

    def seek_frame(self, frame_index: int) -> None:
        """Move the virtual read cursor to a validated frame index in [0, frame_count]."""
        if isinstance(frame_index, bool) or not isinstance(frame_index, int):
            raise InvalidWavError("frame_index must be an integer.")
        if frame_index < 0 or frame_index > self._metadata.frame_count:
            raise InvalidWavError(
                f"frame_index {frame_index} is outside [0, {self._metadata.frame_count}]."
            )
        self._cursor_frame = frame_index

    def read_next_frames(
        self, n_frames: int, *, max_frames: int = DEFAULT_MAX_WINDOW_FRAMES
    ) -> bytes:
        """Read up to ``n_frames`` raw PCM16 bytes from ``frame_position`` and advance it."""
        if isinstance(n_frames, bool) or not isinstance(n_frames, int) or n_frames < 0:
            raise InvalidWavError("n_frames must be a non-negative integer.")
        if isinstance(max_frames, bool) or not isinstance(max_frames, int) or max_frames <= 0:
            raise ValueError("max_frames must be a positive integer.")
        available = self._metadata.frame_count - self._cursor_frame
        to_read = min(n_frames, available)
        if to_read > max_frames:
            raise InvalidWavError(
                f"Requested read ({to_read} frames) exceeds bounded-memory limit ({max_frames} frames); use iter_chunks()."
            )
        raw = self.read_frames(self._cursor_frame, to_read, max_frames=max_frames)
        self._cursor_frame += to_read
        return raw

    def read_frames(
        self, start_frame: int, frame_count: int, *, max_frames: int = DEFAULT_MAX_WINDOW_FRAMES
    ) -> bytes:
        """Read raw PCM16 bytes for ``[start_frame, start_frame + frame_count)`` in bounded RAM."""
        if isinstance(start_frame, bool) or not isinstance(start_frame, int):
            raise InvalidWavError("start_frame must be an integer.")
        if isinstance(frame_count, bool) or not isinstance(frame_count, int) or frame_count < 0:
            raise InvalidWavError("frame_count must be a non-negative integer.")
        if isinstance(max_frames, bool) or not isinstance(max_frames, int) or max_frames <= 0:
            raise ValueError("max_frames must be a positive integer.")
        if start_frame < 0 or start_frame > self._metadata.frame_count:
            raise InvalidWavError(f"start_frame {start_frame} is outside [0, {self._metadata.frame_count}].")
        if start_frame + frame_count > self._metadata.frame_count:
            raise InvalidWavError("Requested frame span extends beyond recording end.")
        if frame_count > max_frames:
            raise InvalidWavError(
                f"Requested read ({frame_count} frames) exceeds bounded-memory limit ({max_frames} frames); use iter_chunks()."
            )
        if frame_count == 0:
            return b""

        byte_offset = self._metadata.data_offset_bytes + start_frame * self._metadata.block_align
        byte_count = frame_count * self._metadata.block_align
        with open_verified_binary(self._path, self._metadata.source, root_dir=self._root_dir) as fh:
            fh.seek(byte_offset)
            raw = fh.read(byte_count)
            if len(raw) != byte_count:
                raise SourceIntegrityError(
                    f"WAV data truncated during read: expected {byte_count} bytes, got {len(raw)}."
                )
            return raw

    def read_window(
        self, start_s: float, end_s: float, *, max_frames: int = DEFAULT_MAX_WINDOW_FRAMES
    ) -> tuple[int, bytes]:
        """Read raw PCM16 bytes for ``[start_s, end_s)``; returns ``(start_frame, pcm_bytes)``."""
        start_f, end_f = self.window_frame_bounds(start_s, end_s)
        return start_f, self.read_frames(start_f, end_f - start_f, max_frames=max_frames)

    def window_frame_bounds(self, start_s: float, end_s: float) -> tuple[int, int]:
        """Convert validated `[start_s, end_s)` in `[0, duration_s]` to `[start_frame, end_frame)`."""
        s0 = parse_finite_real(start_s, "start_s", InvalidWavError)
        s1 = parse_finite_real(end_s, "end_s", InvalidWavError)
        if s0 < 0.0 or s1 < s0 or s1 > self._metadata.duration_s:
            raise InvalidWavError(
                f"Time window [{s0}, {s1}) is outside [0, {self._metadata.duration_s}]."
            )
        f0 = time_to_frame_index(s0, self._metadata.sample_rate_hz, self._metadata.frame_count)
        f1 = time_to_frame_index(s1, self._metadata.sample_rate_hz, self._metadata.frame_count)
        if f1 < f0:
            f1 = f0
        return f0, f1

    def iter_chunks(
        self,
        *,
        start_frame: int = 0,
        end_frame: int | None = None,
        chunk_frames: int = DEFAULT_CHUNK_FRAMES,
    ) -> Iterator[tuple[int, bytes]]:
        """Stream bounded PCM16 byte chunks across `[start_frame, end_frame)` without loading the file."""
        if isinstance(start_frame, bool) or not isinstance(start_frame, int):
            raise InvalidWavError("start_frame must be an integer.")
        if end_frame is None:
            stop_frame = self._metadata.frame_count
        elif isinstance(end_frame, bool) or not isinstance(end_frame, int):
            raise InvalidWavError("end_frame must be an integer or None.")
        else:
            stop_frame = end_frame
        if isinstance(chunk_frames, bool) or not isinstance(chunk_frames, int) or chunk_frames <= 0:
            raise ValueError("chunk_frames must be a positive integer.")
        if start_frame < 0 or stop_frame < start_frame or stop_frame > self._metadata.frame_count:
            raise InvalidWavError(
                f"Frame range [{start_frame}, {stop_frame}) is outside [0, {self._metadata.frame_count}]."
            )
        if start_frame == stop_frame:
            return

        with open_verified_binary(self._path, self._metadata.source, root_dir=self._root_dir) as fh:
            cur = start_frame
            fh.seek(self._metadata.data_offset_bytes + cur * self._metadata.block_align)
            while cur < stop_frame:
                n = min(chunk_frames, stop_frame - cur)
                expected_bytes = n * self._metadata.block_align
                raw = fh.read(expected_bytes)
                if len(raw) != expected_bytes:
                    raise SourceIntegrityError(
                        f"WAV data truncated during streaming read at frame {cur}: "
                        f"expected {expected_bytes} bytes, got {len(raw)}."
                    )
                yield cur, raw
                cur += n
