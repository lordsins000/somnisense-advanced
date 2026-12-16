"""Coordinating adapter binding M1-C1 PlaybackEngine to read-only WAV/CSV sources."""

from __future__ import annotations

from dataclasses import dataclass

from somnisense_sim.config import MAX_DURATION_S
from somnisense_sim.csv_source import DEFAULT_MAX_WINDOW_ROWS, Spo2CsvRow, Spo2CsvSource
from somnisense_sim.errors import ConfigurationError
from somnisense_sim.integrity import SignalSourceError, UnavailableModalityError, parse_finite_real
from somnisense_sim.playback import PlaybackEngine
from somnisense_sim.provenance import SourceProvenance
from somnisense_sim.wav_source import DEFAULT_MAX_WINDOW_FRAMES, WavAudioSource


@dataclass(frozen=True)
class AudioWindowSlice:
    """Bounded PCM16 byte slice aligned to a virtual playback window `[start_s, end_s)`."""

    start_s: float
    end_s: float
    start_frame: int
    frame_count: int
    sample_rate_hz: int
    channels: int
    pcm_bytes: bytes
    source_sha256: str


@dataclass(frozen=True)
class Spo2WindowSlice:
    """Bounded physiological CSV rows aligned to `[start_s, end_s)` with gaps preserved."""

    start_s: float
    end_s: float
    rows: tuple[Spo2CsvRow, ...]
    source_sha256: str


@dataclass(frozen=True)
class PlaybackStepSlices:
    """Combined deterministic window read across whichever modalities are attached."""

    position_s: float
    audio: AudioWindowSlice | None
    spo2: Spo2WindowSlice | None


def _validate_positive_window(window_s: float) -> float:
    val = parse_finite_real(window_s, "window_s", SignalSourceError)
    if val <= 0.0 or val > MAX_DURATION_S:
        raise SignalSourceError(f"window_s must be finite and within (0, {MAX_DURATION_S}].")
    return val


def _validate_start_s(start_s: float, duration_s: float) -> float:
    val = parse_finite_real(start_s, "start_s", SignalSourceError)
    if val < 0.0 or val > duration_s:
        raise SignalSourceError(f"start_s ({val}) is outside recording range [0, {duration_s}].")
    return val


class PlaybackSignalAdapter:
    """Integrates virtual playback position with bounded read-only WAV and CSV sources.

    This adapter performs zero signal transformations, zero uploads, and zero AI inference.
    """

    def __init__(
        self,
        engine: PlaybackEngine,
        *,
        audio_source: WavAudioSource | None = None,
        spo2_source: Spo2CsvSource | None = None,
    ) -> None:
        if not isinstance(engine, PlaybackEngine):
            raise TypeError("engine must be a PlaybackEngine.")
        if audio_source is not None:
            if not isinstance(audio_source, WavAudioSource):
                raise TypeError("audio_source must be a WavAudioSource or None.")
            if audio_source.provenance is not engine.provenance:
                raise ConfigurationError(
                    f"audio_source provenance ({audio_source.provenance.value}) does not match "
                    f"engine provenance ({engine.provenance.value})."
                )
        if spo2_source is not None:
            if not isinstance(spo2_source, Spo2CsvSource):
                raise TypeError("spo2_source must be a Spo2CsvSource or None.")
            if spo2_source.provenance is not engine.provenance:
                raise ConfigurationError(
                    f"spo2_source provenance ({spo2_source.provenance.value}) does not match "
                    f"engine provenance ({engine.provenance.value})."
                )
        self._engine = engine
        self._audio = audio_source
        self._spo2 = spo2_source

    @property
    def engine(self) -> PlaybackEngine:
        return self._engine

    @property
    def provenance(self) -> SourceProvenance:
        return self._engine.provenance

    @property
    def has_audio(self) -> bool:
        return self._audio is not None

    @property
    def has_spo2(self) -> bool:
        return self._spo2 is not None

    def read_audio_window(
        self,
        window_s: float,
        *,
        start_s: float | None = None,
        max_frames: int = DEFAULT_MAX_WINDOW_FRAMES,
    ) -> AudioWindowSlice:
        """Read bounded PCM16 audio frames for `[cursor, min(cursor + window_s, duration))`."""
        if self._audio is None:
            raise UnavailableModalityError("Audio modality is unavailable for this playback session.")
        win = _validate_positive_window(window_s)
        t0 = (
            self._engine.position_s()
            if start_s is None
            else _validate_start_s(start_s, self._engine.duration_s)
        )
        t1 = min(t0 + win, self._engine.duration_s)
        meta = self._audio.metadata
        wav_t1 = min(t1, meta.duration_s)
        if t0 >= meta.duration_s or wav_t1 <= t0:
            start_frame = meta.frame_count
            pcm = b""
        else:
            start_frame, pcm = self._audio.read_window(t0, wav_t1, max_frames=max_frames)
        frame_count = len(pcm) // meta.block_align
        return AudioWindowSlice(
            start_s=t0,
            end_s=t1,
            start_frame=start_frame,
            frame_count=frame_count,
            sample_rate_hz=meta.sample_rate_hz,
            channels=meta.channels,
            pcm_bytes=pcm,
            source_sha256=meta.source.sha256,
        )

    def read_spo2_window(
        self,
        window_s: float,
        *,
        start_s: float | None = None,
        max_rows: int = DEFAULT_MAX_WINDOW_ROWS,
    ) -> Spo2WindowSlice:
        """Read bounded SpO2 CSV rows for `[cursor, min(cursor + window_s, duration))`."""
        if self._spo2 is None:
            raise UnavailableModalityError("SpO2 modality is unavailable for this playback session.")
        win = _validate_positive_window(window_s)
        t0 = (
            self._engine.position_s()
            if start_s is None
            else _validate_start_s(start_s, self._engine.duration_s)
        )
        t1 = min(t0 + win, self._engine.duration_s)
        rows = self._spo2.read_window(t0, t1, max_rows=max_rows)
        return Spo2WindowSlice(
            start_s=t0,
            end_s=t1,
            rows=rows,
            source_sha256=self._spo2.metadata.source.sha256,
        )

    def read_current_step(
        self,
        window_s: float,
        *,
        max_frames: int = DEFAULT_MAX_WINDOW_FRAMES,
        max_rows: int = DEFAULT_MAX_WINDOW_ROWS,
    ) -> PlaybackStepSlices:
        """Read the current virtual playback interval across all attached modalities."""
        win = _validate_positive_window(window_s)
        pos = self._engine.position_s()
        audio = (
            self.read_audio_window(win, start_s=pos, max_frames=max_frames)
            if self._audio is not None
            else None
        )
        spo2 = (
            self.read_spo2_window(win, start_s=pos, max_rows=max_rows)
            if self._spo2 is not None
            else None
        )
        return PlaybackStepSlices(position_s=pos, audio=audio, spo2=spo2)
