"""Strict Pydantic schemas for the internal simulator HTTP boundary (port 8091)."""

from __future__ import annotations

from datetime import datetime
from typing import Literal, Optional
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator

from somnisense_sim_service.security import normalize_sha256

RESEARCH_DISCLAIMER = "NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY"


class _StrictBase(BaseModel):
    model_config = ConfigDict(extra="forbid")


class AssetSpecDto(_StrictBase):
    storage_key: str = Field(..., min_length=1, max_length=512)
    sha256_hex: str = Field(..., min_length=64, max_length=64)

    @field_validator("storage_key")
    @classmethod
    def _clean_key(cls, v: str) -> str:
        clean = v.strip()
        if not clean or clean != v:
            raise ValueError("storage_key must be non-empty without surrounding whitespace.")
        return clean

    @field_validator("sha256_hex")
    @classmethod
    def _clean_sha(cls, v: str) -> str:
        return normalize_sha256(v, label="asset")


class ErrorResponse(_StrictBase):
    error_code: str
    detail: str
    request_id: str
    research_disclaimer: str = RESEARCH_DISCLAIMER


class HealthResponse(_StrictBase):
    status: Literal["UP"] = "UP"
    service: str = "somnisense-simulator-service"
    milestone_stage: str = "M1-C3"
    contract_enforcement: str = "CONTRACT_A_RETROSPECTIVE"
    active_playback_slots: int
    max_playback_slots: int
    volatile_registry_notice: str = "IN_MEMORY_VOLATILE_RESET_ON_RESTART"
    research_disclaimer: str = RESEARCH_DISCLAIMER


class InspectRequest(_StrictBase):
    session_id: UUID
    provenance: Literal["REAL_RECORDING", "SYNTHETIC_FIXTURE"]
    sync_contract: str = Field(..., min_length=1, max_length=64)
    sync_slope: Optional[float] = Field(default=1.0)
    sync_intercept_s: Optional[float] = Field(default=0.0)
    duration_seconds: float
    audio: Optional[AssetSpecDto] = None
    spo2: Optional[AssetSpecDto] = None

    @model_validator(mode="after")
    def _check_has_sensor(self) -> "InspectRequest":
        if self.audio is None and self.spo2 is None:
            raise ValueError("At least one of audio or spo2 must be supplied.")
        return self


class WavMetaDto(_StrictBase):
    sample_rate_hz: int
    channels: int
    bits_per_sample: int
    frame_count: int
    duration_s: float
    sha256_hex: str


class CsvMetaDto(_StrictBase):
    column_names: list[str]
    column_count: int
    row_count: int
    valid_spo2_count: int
    missing_spo2_count: int
    first_timestamp_s: float
    last_timestamp_s: float
    sha256_hex: str


class InspectResponse(_StrictBase):
    session_id: UUID
    valid: bool = True
    wav: Optional[WavMetaDto] = None
    csv: Optional[CsvMetaDto] = None
    research_disclaimer: str = RESEARCH_DISCLAIMER


def _validate_actor_subject(value: str) -> str:
    clean = value.strip()
    if not clean:
        raise ValueError("actor_subject must not be blank.")
    if len(clean) > 255:
        raise ValueError("actor_subject must not exceed 255 characters.")
    return clean


class InitPlaybackRequest(_StrictBase):
    session_id: UUID
    finalized: bool
    finalized_at: datetime
    provenance: Literal["REAL_RECORDING", "SYNTHETIC_FIXTURE"]
    sync_contract: str = Field(..., min_length=1, max_length=64)
    sync_slope: Optional[float] = Field(default=1.0)
    sync_intercept_s: Optional[float] = Field(default=0.0)
    duration_seconds: float
    speed: float = Field(default=1.0)
    actor_subject: str = Field(..., min_length=1, max_length=255)
    audio: Optional[AssetSpecDto] = None
    spo2: Optional[AssetSpecDto] = None

    @field_validator("actor_subject")
    @classmethod
    def _clean_init_actor(cls, v: str) -> str:
        return _validate_actor_subject(v)

    @model_validator(mode="after")
    def _check_prereqs(self) -> "InitPlaybackRequest":
        if not self.finalized:
            raise ValueError("Recording session must be finalized before playback initialization.")
        if self.audio is None and self.spo2 is None:
            raise ValueError("At least one of audio or spo2 must be supplied.")
        return self


class PlaybackStateResponse(_StrictBase):
    playback_id: UUID
    session_id: UUID
    provenance: str
    provenance_label: str
    sync_contract: str
    state: Literal["READY", "PLAYING", "PAUSED", "STOPPED", "FINALIZED"]
    position_s: float
    duration_s: float
    speed: float
    has_audio: bool
    has_spo2: bool
    wav: Optional[WavMetaDto] = None
    csv: Optional[CsvMetaDto] = None
    volatile_instance_notice: str = "VOLATILE_IN_MEMORY_INSTANCE"
    research_disclaimer: str = RESEARCH_DISCLAIMER


class ControlPlaybackRequest(_StrictBase):
    session_id: UUID
    actor_subject: str = Field(..., min_length=1, max_length=255)
    action: Literal["play", "pause", "resume", "seek", "set_speed", "stop", "finalize"]
    target_s: Optional[float] = None
    speed: Optional[float] = None

    @field_validator("actor_subject")
    @classmethod
    def _clean_control_actor(cls, v: str) -> str:
        return _validate_actor_subject(v)

    @model_validator(mode="after")
    def _check_params(self) -> "ControlPlaybackRequest":
        if self.action == "seek" and self.target_s is None:
            raise ValueError("target_s is required for seek action.")
        if self.action != "seek" and self.target_s is not None:
            raise ValueError("target_s is only valid for seek action.")
        if self.action == "set_speed" and self.speed is None:
            raise ValueError("speed is required for set_speed action.")
        if self.action != "set_speed" and self.speed is not None:
            raise ValueError("speed is only valid for set_speed action.")
        return self


class WindowReadRequest(_StrictBase):
    session_id: UUID
    actor_subject: str = Field(..., min_length=1, max_length=255)
    window_s: float
    start_s: Optional[float] = None
    include_audio: bool = True
    include_spo2: bool = True
    max_frames: Optional[int] = Field(default=None, ge=1)
    max_rows: Optional[int] = Field(default=None, ge=1)

    @field_validator("actor_subject")
    @classmethod
    def _clean_window_actor(cls, v: str) -> str:
        return _validate_actor_subject(v)


class AudioWindowDto(_StrictBase):
    start_s: float
    end_s: float
    start_frame: int
    frame_count: int
    sample_rate_hz: int
    channels: int
    source_sha256: str
    pcm16_base64: str


class Spo2RowDto(_StrictBase):
    timestamp_s: float
    spo2: Optional[float] = None
    extra_values: list[Optional[float]] = Field(default_factory=list)


class Spo2WindowDto(_StrictBase):
    start_s: float
    end_s: float
    rows: list[Spo2RowDto]
    source_sha256: str


class WindowReadResponse(_StrictBase):
    playback_id: UUID
    session_id: UUID
    provenance_label: str
    position_s: float
    state: Literal["READY", "PLAYING", "PAUSED", "STOPPED", "FINALIZED"]
    audio: Optional[AudioWindowDto] = None
    spo2: Optional[Spo2WindowDto] = None
    research_disclaimer: str = RESEARCH_DISCLAIMER
