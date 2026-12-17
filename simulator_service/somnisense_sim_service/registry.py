"""Bounded volatile playback registry and source inspection helpers for port 8091 service."""

from __future__ import annotations

import base64
import hmac
import math
import threading
import time
import uuid
from dataclasses import dataclass, field
from typing import Callable, Optional

from somnisense_sim.clock import MonotonicClock, SystemMonotonicClock
from somnisense_sim.config import MAX_DURATION_S, PlaybackConfig, RecordingConfig
from somnisense_sim.csv_source import DEFAULT_MAX_WINDOW_ROWS, Spo2CsvSource
from somnisense_sim.errors import (
    ClockError,
    ConfigurationError,
    FinalizedRecordingError,
    InvalidLifecycleTransitionError,
    InvalidSyncContractError,
    PlaybackEndReachedError,
    ProhibitedSyncContractError,
    SeekOutOfRangeError,
    SimulatorError,
)
from somnisense_sim.integrity import (
    InvalidCsvError,
    InvalidWavError,
    SignalSourceError,
    SourceIntegrityError,
    UnavailableModalityError,
)
from somnisense_sim.playback import PlaybackEngine
from somnisense_sim.playback_adapter import PlaybackSignalAdapter
from somnisense_sim.provenance import SYNTHETIC_ID_PREFIX, SourceProvenance
from somnisense_sim.states import PlaybackState
from somnisense_sim.wav_source import DEFAULT_MAX_WINDOW_FRAMES, WavAudioSource
from somnisense_sim_service.config import SimulatorServiceSettings
from somnisense_sim_service.schemas import (
    AssetSpecDto,
    AudioWindowDto,
    ControlPlaybackRequest,
    CsvMetaDto,
    InitPlaybackRequest,
    InspectRequest,
    InspectResponse,
    PlaybackStateResponse,
    Spo2RowDto,
    Spo2WindowDto,
    WavMetaDto,
    WindowReadRequest,
    WindowReadResponse,
)
from somnisense_sim_service.security import SimHttpError, verify_snapshot_checksum


def map_simulator_error(exc: SimulatorError) -> SimHttpError:
    """Map typed M1-C1/C2 core exceptions to sanitized HTTP errors (zero path leaks)."""
    if isinstance(exc, ProhibitedSyncContractError):
        return SimHttpError(400, "PROHIBITED_SYNC_CONTRACT", str(exc))
    if isinstance(exc, InvalidSyncContractError):
        return SimHttpError(400, "INVALID_SYNC_CONTRACT", str(exc))
    if isinstance(exc, ConfigurationError):
        return SimHttpError(400, "INVALID_CONFIGURATION", str(exc))
    if isinstance(exc, InvalidWavError):
        return SimHttpError(400, "INVALID_WAV_FORMAT", str(exc))
    if isinstance(exc, InvalidCsvError):
        return SimHttpError(400, "INVALID_CSV_FORMAT", str(exc))
    if isinstance(exc, SeekOutOfRangeError):
        return SimHttpError(400, "SEEK_OUT_OF_RANGE", str(exc))
    if isinstance(exc, UnavailableModalityError):
        return SimHttpError(400, "UNAVAILABLE_MODALITY", str(exc))
    if isinstance(exc, SourceIntegrityError):
        if isinstance(exc.__cause__, FileNotFoundError):
            return SimHttpError(404, "SOURCE_ASSET_MISSING", "Requested source asset was not found.")
        msg = str(exc)
        low = msg.lower()
        if "does not exist" in low:
            return SimHttpError(404, "SOURCE_ASSET_MISSING", "Requested source asset was not found.")
        if "modified" in low or "changed" in low or "truncated" in low:
            return SimHttpError(409, "SOURCE_ASSET_CHANGED", "Source asset changed or was truncated after inspection.")
        return SimHttpError(400, "INVALID_STORAGE_KEY", "Source path failed containment or symlink checks.")
    if isinstance(exc, FinalizedRecordingError):
        return SimHttpError(409, "PLAYBACK_FINALIZED", str(exc))
    if isinstance(exc, PlaybackEndReachedError):
        return SimHttpError(409, "PLAYBACK_END_REACHED", str(exc))
    if isinstance(exc, InvalidLifecycleTransitionError):
        return SimHttpError(409, "INVALID_LIFECYCLE_TRANSITION", str(exc))
    if isinstance(exc, ClockError):
        return SimHttpError(500, "CLOCK_ERROR", str(exc))
    if isinstance(exc, SignalSourceError):
        return SimHttpError(400, "SIGNAL_SOURCE_ERROR", str(exc))
    return SimHttpError(400, "SIMULATOR_ERROR", str(exc))


def _validate_affine_sync(sync_slope: Optional[float], sync_intercept_s: Optional[float]) -> tuple[float, float]:
    slope = 1.0 if sync_slope is None else sync_slope
    intercept = 0.0 if sync_intercept_s is None else sync_intercept_s
    if isinstance(slope, bool) or not isinstance(slope, (int, float)) or not math.isfinite(slope) or slope < 0.1 or slope > 10.0:
        raise SimHttpError(400, "INVALID_SYNC_PARAMS", "sync_slope must be finite and within [0.1, 10.0].")
    if (
        isinstance(intercept, bool)
        or not isinstance(intercept, (int, float))
        or not math.isfinite(intercept)
        or abs(intercept) > MAX_DURATION_S
    ):
        raise SimHttpError(400, "INVALID_SYNC_PARAMS", "sync_intercept_s must be finite and within [-172800, 172800].")
    return float(slope), float(intercept)


def _open_and_verify_sources(
    *,
    settings: SimulatorServiceSettings,
    provenance: SourceProvenance,
    audio_spec: Optional[AssetSpecDto],
    spo2_spec: Optional[AssetSpecDto],
) -> tuple[Optional[WavAudioSource], Optional[Spo2CsvSource]]:
    wav_src: Optional[WavAudioSource] = None
    csv_src: Optional[Spo2CsvSource] = None
    try:
        if audio_spec is not None:
            wav_src = WavAudioSource.open(
                audio_spec.storage_key,
                provenance=provenance,
                root_dir=settings.storage_root,
                max_bytes=settings.max_wav_bytes,
            )
            verify_snapshot_checksum(wav_src.metadata.source, audio_spec.sha256_hex, label="RAW_AUDIO_WAV")
        if spo2_spec is not None:
            csv_src = Spo2CsvSource.open(
                spo2_spec.storage_key,
                provenance=provenance,
                root_dir=settings.storage_root,
                max_bytes=settings.max_csv_bytes,
            )
            verify_snapshot_checksum(csv_src.metadata.source, spo2_spec.sha256_hex, label="SPO2_1HZ_CSV")
    except SimulatorError as exc:
        raise map_simulator_error(exc) from exc
    return wav_src, csv_src


def _verify_timeline_alignment(
    *,
    duration_seconds: float,
    slope: float,
    intercept: float,
    wav_src: Optional[WavAudioSource],
    csv_src: Optional[Spo2CsvSource],
) -> None:
    if isinstance(duration_seconds, bool) or not isinstance(duration_seconds, (int, float)):
        raise SimHttpError(400, "INVALID_DURATION", "duration_seconds must be a finite number in (0, 172800].")
    if not math.isfinite(duration_seconds) or duration_seconds <= 0.0 or duration_seconds > MAX_DURATION_S:
        raise SimHttpError(400, "INVALID_DURATION", f"duration_seconds must be within (0, {MAX_DURATION_S:.0f}].")

    if csv_src is not None:
        cm = csv_src.metadata
        if cm.first_timestamp_s < 0.0 or cm.last_timestamp_s > duration_seconds:
            raise SimHttpError(
                400,
                "STREAM_ALIGNMENT_INVALID",
                "SpO2 CSV timestamps exceed session duration_seconds timeline [0, D].",
            )

    if wav_src is not None:
        wm = wav_src.metadata
        a0 = intercept
        a1 = intercept + slope * wm.duration_s
        if min(duration_seconds, a1) <= max(0.0, a0):
            raise SimHttpError(
                400,
                "STREAM_ALIGNMENT_INVALID",
                "Mapped WAV audio timeline has zero positive overlap with session [0, D].",
            )
        if csv_src is not None:
            cm = csv_src.metadata
            if cm.last_timestamp_s > cm.first_timestamp_s:
                if min(cm.last_timestamp_s, a1) <= max(cm.first_timestamp_s, a0):
                    raise SimHttpError(
                        400,
                        "STREAM_ALIGNMENT_INVALID",
                        "Mapped WAV audio and SpO2 CSV timelines have zero overlap.",
                    )
            else:
                if not (a0 <= cm.first_timestamp_s <= a1):
                    raise SimHttpError(
                        400,
                        "STREAM_ALIGNMENT_INVALID",
                        "Mapped WAV audio timeline does not cover single SpO2 CSV sample.",
                    )


def _to_wav_dto(wav_src: Optional[WavAudioSource]) -> Optional[WavMetaDto]:
    if wav_src is None:
        return None
    m = wav_src.metadata
    return WavMetaDto(
        sample_rate_hz=m.sample_rate_hz,
        channels=m.channels,
        bits_per_sample=m.bits_per_sample,
        frame_count=m.frame_count,
        duration_s=m.duration_s,
        sha256_hex=m.source.sha256,
    )


def _to_csv_dto(csv_src: Optional[Spo2CsvSource]) -> Optional[CsvMetaDto]:
    if csv_src is None:
        return None
    m = csv_src.metadata
    return CsvMetaDto(
        column_names=list(m.column_names),
        column_count=m.column_count,
        row_count=m.row_count,
        valid_spo2_count=m.valid_spo2_count,
        missing_spo2_count=m.missing_spo2_count,
        first_timestamp_s=m.first_timestamp_s,
        last_timestamp_s=m.last_timestamp_s,
        sha256_hex=m.source.sha256,
    )


def inspect_recording_sources(req: InspectRequest, settings: SimulatorServiceSettings) -> InspectResponse:
    """Validate sync contract, open assets safely under root, verify SHA-256, and check bounds."""
    provenance = SourceProvenance(req.provenance)
    rec_id = f"{SYNTHETIC_ID_PREFIX}{req.session_id}" if provenance is SourceProvenance.SYNTHETIC_FIXTURE else str(req.session_id)
    slope, intercept = _validate_affine_sync(req.sync_slope, req.sync_intercept_s)
    try:
        RecordingConfig(
            recording_id=rec_id,
            provenance=provenance,
            duration_s=req.duration_seconds,
            sync_contract=req.sync_contract,  # type: ignore[arg-type]
            source_metadata={"sync_slope": slope, "sync_intercept_s": intercept},
        )
    except SimulatorError as exc:
        raise map_simulator_error(exc) from exc

    wav_src, csv_src = _open_and_verify_sources(
        settings=settings,
        provenance=provenance,
        audio_spec=req.audio,
        spo2_spec=req.spo2,
    )
    _verify_timeline_alignment(
        duration_seconds=req.duration_seconds,
        slope=slope,
        intercept=intercept,
        wav_src=wav_src,
        csv_src=csv_src,
    )
    return InspectResponse(
        session_id=req.session_id,
        valid=True,
        wav=_to_wav_dto(wav_src),
        csv=_to_csv_dto(csv_src),
    )


@dataclass
class PlaybackSlot:
    playback_id: uuid.UUID
    session_id: uuid.UUID
    actor_subject: str
    engine: PlaybackEngine
    adapter: PlaybackSignalAdapter
    audio_source: Optional[WavAudioSource]
    spo2_source: Optional[Spo2CsvSource]
    last_accessed_m: float
    cached_state: PlaybackState = PlaybackState.READY
    lock: threading.Lock = field(default_factory=threading.Lock)

    def snapshot_dto(self) -> PlaybackStateResponse:
        cfg = self.engine.config
        pos = self.engine.position_s()
        state = self.engine.state
        self.cached_state = state
        return PlaybackStateResponse(
            playback_id=self.playback_id,
            session_id=self.session_id,
            provenance=cfg.provenance.value,
            provenance_label=cfg.provenance.display_label,
            sync_contract=cfg.sync_contract.value,
            state=state.value,  # type: ignore[arg-type]
            position_s=pos,
            duration_s=cfg.duration_s,
            speed=self.engine.speed,
            has_audio=self.adapter.has_audio,
            has_spo2=self.adapter.has_spo2,
            wav=_to_wav_dto(self.audio_source),
            csv=_to_csv_dto(self.spo2_source),
        )


class VolatilePlaybackRegistry:
    """Thread-safe in-memory volatile registry for active M1-C3 playback instances.

    Restarts clear all entries intentionally; stale playback IDs fail closed with 404.
    """

    def __init__(self, *, clock_factory: Callable[[], MonotonicClock] = SystemMonotonicClock) -> None:
        self._lock = threading.Lock()
        self._slots: dict[tuple[uuid.UUID, uuid.UUID], PlaybackSlot] = {}
        self._clock_factory = clock_factory

    def active_count(self) -> int:
        with self._lock:
            return len(self._slots)

    def clear(self) -> None:
        with self._lock:
            self._slots.clear()

    @staticmethod
    def _refresh_idle_state_nonblocking(slot: PlaybackSlot) -> PlaybackState:
        if slot.lock.acquire(blocking=False):
            try:
                slot.cached_state = slot.engine.state
            except SimulatorError:
                pass
            finally:
                slot.lock.release()
        return slot.cached_state

    def _evict_expired_or_lru_locked(
        self,
        settings: SimulatorServiceSettings,
        now_m: float,
        actor_subject: str,
    ) -> None:
        ttl = float(settings.simulator_slot_ttl_seconds)
        expired_keys = [
            key
            for key, slot in self._slots.items()
            if (now_m - slot.last_accessed_m) > ttl
        ]
        for key in expired_keys:
            self._slots.pop(key, None)

        actor_slots = [
            (key, slot)
            for key, slot in self._slots.items()
            if slot.actor_subject == actor_subject
        ]
        while len(actor_slots) >= settings.simulator_max_slots_per_actor:
            non_playing_actor = [
                (slot.last_accessed_m, key)
                for key, slot in actor_slots
                if self._refresh_idle_state_nonblocking(slot) is not PlaybackState.PLAYING
            ]
            if not non_playing_actor:
                raise SimHttpError(
                    503,
                    "SIMULATOR_ACTOR_CAPACITY_REACHED",
                    "Actor has reached maximum active simulator playback slots; stop or close an existing session.",
                )
            non_playing_actor.sort()
            _, victim_key = non_playing_actor[0]
            self._slots.pop(victim_key, None)
            actor_slots = [(k, s) for k, s in actor_slots if k != victim_key]

        while len(self._slots) >= settings.simulator_max_slots:
            non_playing = [
                (slot.last_accessed_m, key)
                for key, slot in self._slots.items()
                if self._refresh_idle_state_nonblocking(slot) is not PlaybackState.PLAYING
            ]
            if not non_playing:
                raise SimHttpError(
                    503,
                    "SIMULATOR_CAPACITY_REACHED",
                    "Maximum active simulator playback slots reached; stop or close an existing session.",
                )
            non_playing.sort()
            _, victim_key = non_playing[0]
            self._slots.pop(victim_key, None)

    def create_playback(
        self, req: InitPlaybackRequest, settings: SimulatorServiceSettings
    ) -> PlaybackStateResponse:
        provenance = SourceProvenance(req.provenance)
        rec_id = (
            f"{SYNTHETIC_ID_PREFIX}{req.session_id}"
            if provenance is SourceProvenance.SYNTHETIC_FIXTURE
            else str(req.session_id)
        )
        slope, intercept = _validate_affine_sync(req.sync_slope, req.sync_intercept_s)
        try:
            pb_cfg = PlaybackConfig(speed=req.speed)
            rec_cfg = RecordingConfig(
                recording_id=rec_id,
                provenance=provenance,
                duration_s=req.duration_seconds,
                sync_contract=req.sync_contract,  # type: ignore[arg-type]
                playback=pb_cfg,
                source_metadata={
                    "sync_slope": slope,
                    "sync_intercept_s": intercept,
                    "finalized_at": req.finalized_at.isoformat(),
                },
            )
        except SimulatorError as exc:
            raise map_simulator_error(exc) from exc

        wav_src, csv_src = _open_and_verify_sources(
            settings=settings,
            provenance=provenance,
            audio_spec=req.audio,
            spo2_spec=req.spo2,
        )
        _verify_timeline_alignment(
            duration_seconds=req.duration_seconds,
            slope=slope,
            intercept=intercept,
            wav_src=wav_src,
            csv_src=csv_src,
        )

        try:
            engine = PlaybackEngine(rec_cfg, self._clock_factory())
            adapter = PlaybackSignalAdapter(engine, audio_source=wav_src, spo2_source=csv_src)
        except SimulatorError as exc:
            raise map_simulator_error(exc) from exc

        playback_id = uuid.uuid4()
        now_m = time.monotonic()
        slot = PlaybackSlot(
            playback_id=playback_id,
            session_id=req.session_id,
            actor_subject=req.actor_subject,
            engine=engine,
            adapter=adapter,
            audio_source=wav_src,
            spo2_source=csv_src,
            last_accessed_m=now_m,
        )
        with self._lock:
            self._evict_expired_or_lru_locked(settings, now_m, req.actor_subject)
            self._slots[(playback_id, req.session_id)] = slot
        with slot.lock:
            return slot.snapshot_dto()

    def _get_slot(
        self,
        playback_id: uuid.UUID,
        session_id: uuid.UUID,
        actor_subject: str,
        settings: SimulatorServiceSettings,
    ) -> PlaybackSlot:
        now_m = time.monotonic()
        with self._lock:
            slot = self._slots.get((playback_id, session_id))
            if slot is None:
                raise SimHttpError(
                    404,
                    "PLAYBACK_INSTANCE_NOT_FOUND",
                    "Volatile playback instance not found or expired; explicit reinitialization required.",
                )
            if (now_m - slot.last_accessed_m) > float(settings.simulator_slot_ttl_seconds):
                self._slots.pop((playback_id, session_id), None)
                raise SimHttpError(
                    404,
                    "PLAYBACK_INSTANCE_EXPIRED",
                    "Volatile playback instance expired; explicit reinitialization required.",
                )
            if not hmac.compare_digest(slot.actor_subject.encode("utf-8"), actor_subject.encode("utf-8")):
                raise SimHttpError(
                    403,
                    "PLAYBACK_OWNER_MISMATCH",
                    "Caller is not authorized to access this playback instance.",
                )
            slot.last_accessed_m = now_m
            return slot

    def get_state(
        self,
        playback_id: uuid.UUID,
        session_id: uuid.UUID,
        actor_subject: str,
        settings: SimulatorServiceSettings,
    ) -> PlaybackStateResponse:
        slot = self._get_slot(playback_id, session_id, actor_subject, settings)
        with slot.lock:
            try:
                return slot.snapshot_dto()
            except SimulatorError as exc:
                raise map_simulator_error(exc) from exc

    def control(
        self,
        playback_id: uuid.UUID,
        req: ControlPlaybackRequest,
        settings: SimulatorServiceSettings,
    ) -> PlaybackStateResponse:
        slot = self._get_slot(playback_id, req.session_id, req.actor_subject, settings)
        with slot.lock:
            try:
                if req.action == "play":
                    slot.engine.play()
                elif req.action == "pause":
                    slot.engine.pause()
                elif req.action == "resume":
                    slot.engine.resume()
                elif req.action == "seek":
                    assert req.target_s is not None
                    slot.engine.seek(req.target_s)
                elif req.action == "set_speed":
                    assert req.speed is not None
                    slot.engine.set_speed(req.speed)
                elif req.action == "stop":
                    slot.engine.stop()
                elif req.action == "finalize":
                    slot.engine.finalize()
                return slot.snapshot_dto()
            except SimulatorError as exc:
                raise map_simulator_error(exc) from exc

    def read_window(
        self,
        playback_id: uuid.UUID,
        req: WindowReadRequest,
        settings: SimulatorServiceSettings,
    ) -> WindowReadResponse:
        if not req.include_audio and not req.include_spo2:
            raise SimHttpError(400, "INVALID_WINDOW_REQUEST", "At least one of include_audio or include_spo2 must be true.")
        if (
            isinstance(req.window_s, bool)
            or not math.isfinite(req.window_s)
            or req.window_s <= 0.0
            or req.window_s > settings.simulator_max_window_seconds
        ):
            raise SimHttpError(
                400,
                "WINDOW_SIZE_OUT_OF_RANGE",
                f"window_s must be within (0, {settings.simulator_max_window_seconds}] seconds.",
            )

        slot = self._get_slot(playback_id, req.session_id, req.actor_subject, settings)
        max_frames = min(
            DEFAULT_MAX_WINDOW_FRAMES,
            req.max_frames if req.max_frames is not None else int(48_000 * settings.simulator_max_window_seconds),
        )
        max_rows = min(
            DEFAULT_MAX_WINDOW_ROWS,
            req.max_rows if req.max_rows is not None else DEFAULT_MAX_WINDOW_ROWS,
        )

        with slot.lock:
            try:
                if req.include_audio and not req.include_spo2 and not slot.adapter.has_audio:
                    slot.adapter.read_audio_window(req.window_s, start_s=req.start_s, max_frames=max_frames)
                if req.include_spo2 and not req.include_audio and not slot.adapter.has_spo2:
                    slot.adapter.read_spo2_window(req.window_s, start_s=req.start_s, max_rows=max_rows)

                pos = slot.engine.position_s()
                state = slot.engine.state
                slot.cached_state = state
                t0 = pos if req.start_s is None else req.start_s

                audio_dto: Optional[AudioWindowDto] = None
                if req.include_audio and slot.adapter.has_audio:
                    audio_slice = slot.adapter.read_audio_window(req.window_s, start_s=t0, max_frames=max_frames)
                    audio_dto = AudioWindowDto(
                        start_s=audio_slice.start_s,
                        end_s=audio_slice.end_s,
                        start_frame=audio_slice.start_frame,
                        frame_count=audio_slice.frame_count,
                        sample_rate_hz=audio_slice.sample_rate_hz,
                        channels=audio_slice.channels,
                        source_sha256=audio_slice.source_sha256,
                        pcm16_base64=base64.b64encode(audio_slice.pcm_bytes).decode("ascii"),
                    )

                spo2_dto: Optional[Spo2WindowDto] = None
                if req.include_spo2 and slot.adapter.has_spo2:
                    spo2_slice = slot.adapter.read_spo2_window(req.window_s, start_s=t0, max_rows=max_rows)
                    spo2_dto = Spo2WindowDto(
                        start_s=spo2_slice.start_s,
                        end_s=spo2_slice.end_s,
                        rows=[
                            Spo2RowDto(
                                timestamp_s=r.timestamp_s,
                                spo2=r.spo2,
                                extra_values=list(r.extra_values),
                            )
                            for r in spo2_slice.rows
                        ],
                        source_sha256=spo2_slice.source_sha256,
                    )

                return WindowReadResponse(
                    playback_id=slot.playback_id,
                    session_id=slot.session_id,
                    provenance_label=slot.engine.provenance.display_label,
                    position_s=pos,
                    state=state.value,  # type: ignore[arg-type]
                    audio=audio_dto,
                    spo2=spo2_dto,
                )
            except SimulatorError as exc:
                mapped = map_simulator_error(exc)
                if mapped.error_code in {"SOURCE_ASSET_MISSING", "SOURCE_ASSET_CHANGED"}:
                    key = (playback_id, req.session_id)
                    with self._lock:
                        if self._slots.get(key) is slot:
                            self._slots.pop(key, None)
                raise mapped from exc

    def delete_playback(self, playback_id: uuid.UUID, session_id: uuid.UUID, actor_subject: str) -> None:
        with self._lock:
            existing = self._slots.get((playback_id, session_id))
            if existing is None:
                raise SimHttpError(
                    404,
                    "PLAYBACK_INSTANCE_NOT_FOUND",
                    "Volatile playback instance not found.",
                )
            if not hmac.compare_digest(existing.actor_subject.encode("utf-8"), actor_subject.encode("utf-8")):
                raise SimHttpError(
                    403,
                    "PLAYBACK_OWNER_MISMATCH",
                    "Caller is not authorized to close this playback instance.",
                )
            self._slots.pop((playback_id, session_id), None)
