"""Immutable recording configuration and validation.

Only CONTRACT_A_RETROSPECTIVE is accepted. CONTRACT_B_STREAMING and
UNSYNCHRONIZED are recognised and rejected with ProhibitedSyncContractError.
"""

from __future__ import annotations

import math
import re
from collections.abc import Mapping, Sequence, Set as AbstractSet
from dataclasses import dataclass, field
from enum import Enum
from types import MappingProxyType
from typing import Any

from somnisense_sim.errors import (
    ConfigurationError,
    InvalidSyncContractError,
    ProhibitedSyncContractError,
)
from somnisense_sim.provenance import SYNTHETIC_ID_PREFIX, SourceProvenance


class SyncContract(str, Enum):
    CONTRACT_A_RETROSPECTIVE = "CONTRACT_A_RETROSPECTIVE"
    CONTRACT_B_STREAMING = "CONTRACT_B_STREAMING"
    UNSYNCHRONIZED = "UNSYNCHRONIZED"


_PROHIBITED_CONTRACTS = frozenset({SyncContract.CONTRACT_B_STREAMING, SyncContract.UNSYNCHRONIZED})

# Identifiers: 1-64 chars, letters/digits/underscore/hyphen, must not contain path separators.
_ID_PATTERN = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_\-]{0,63}$")
MAX_DURATION_S = 172_800.0  # matches the 48 h ceiling enforced by the existing FastAPI quality audit
MAX_PLAYBACK_SPEED = 16.0
MIN_PLAYBACK_SPEED = 0.125


def validate_recording_id(recording_id: str) -> str:
    if not isinstance(recording_id, str) or not _ID_PATTERN.fullmatch(recording_id):
        raise ConfigurationError(
            "recording_id must be 1-64 characters of letters, digits, '_' or '-', starting with a letter or digit."
        )
    return recording_id


def parse_sync_contract(value: Any) -> SyncContract:
    """Parse a contract value; reject unknown and prohibited contracts explicitly."""
    if isinstance(value, SyncContract):
        contract = value
    elif isinstance(value, str):
        try:
            contract = SyncContract(value)
        except ValueError as exc:
            raise InvalidSyncContractError(f"Unknown synchronization contract: {value!r}.") from exc
    else:
        raise InvalidSyncContractError(f"Unknown synchronization contract: {value!r}.")
    if contract in _PROHIBITED_CONTRACTS:
        raise ProhibitedSyncContractError(
            f"Synchronization contract {contract.value} is prohibited in M1-C; only CONTRACT_A_RETROSPECTIVE is permitted."
        )
    return contract


def validate_duration_s(duration_s: Any) -> float:
    if isinstance(duration_s, bool) or not isinstance(duration_s, (int, float)):
        raise ConfigurationError("duration_s must be a real number.")
    try:
        value = float(duration_s)
    except OverflowError as exc:
        raise ConfigurationError(f"duration_s must not exceed {MAX_DURATION_S:.0f} seconds.") from exc
    if not math.isfinite(value) or value <= 0.0:
        raise ConfigurationError("duration_s must be finite and strictly greater than 0.")
    if value > MAX_DURATION_S:
        raise ConfigurationError(f"duration_s must not exceed {MAX_DURATION_S:.0f} seconds.")
    return value


def validate_playback_speed(speed: Any) -> float:
    if isinstance(speed, bool) or not isinstance(speed, (int, float)):
        raise ConfigurationError("playback speed must be a real number.")
    try:
        value = float(speed)
    except OverflowError as exc:
        raise ConfigurationError(
            f"playback speed must be finite and within [{MIN_PLAYBACK_SPEED}, {MAX_PLAYBACK_SPEED}]."
        ) from exc
    if not math.isfinite(value) or not (MIN_PLAYBACK_SPEED <= value <= MAX_PLAYBACK_SPEED):
        raise ConfigurationError(
            f"playback speed must be finite and within [{MIN_PLAYBACK_SPEED}, {MAX_PLAYBACK_SPEED}]."
        )
    return value


@dataclass(frozen=True)
class PlaybackConfig:
    """Playback parameters. Speed is a pure multiplier on the virtual clock."""

    speed: float = 1.0

    def __post_init__(self) -> None:
        object.__setattr__(self, "speed", validate_playback_speed(self.speed))


@dataclass(frozen=True)
class RecordingConfig:
    """Immutable description of one simulated retrospective recording."""

    recording_id: str
    provenance: SourceProvenance
    duration_s: float
    sync_contract: SyncContract = SyncContract.CONTRACT_A_RETROSPECTIVE
    playback: PlaybackConfig = field(default_factory=PlaybackConfig)
    source_metadata: Mapping[Any, Any] = field(default_factory=dict)

    def __post_init__(self) -> None:
        recording_id = validate_recording_id(self.recording_id)
        object.__setattr__(self, "recording_id", recording_id)
        if not isinstance(self.provenance, SourceProvenance):
            raise ConfigurationError("provenance must be a SourceProvenance value.")
        if self.provenance is SourceProvenance.SYNTHETIC_FIXTURE:
            if not recording_id.startswith(SYNTHETIC_ID_PREFIX) or len(recording_id) <= len(SYNTHETIC_ID_PREFIX):
                raise ConfigurationError(
                    f"Synthetic fixtures must use an identifier starting with {SYNTHETIC_ID_PREFIX!r} followed by a suffix."
                )
        if self.provenance is SourceProvenance.REAL_RECORDING and recording_id.startswith(SYNTHETIC_ID_PREFIX):
            raise ConfigurationError("Real recordings must not use the synthetic identifier prefix.")
        object.__setattr__(self, "duration_s", validate_duration_s(self.duration_s))
        contract = parse_sync_contract(self.sync_contract)
        if contract is not self.sync_contract:
            object.__setattr__(self, "sync_contract", contract)
        if not isinstance(self.playback, PlaybackConfig):
            raise ConfigurationError("playback must be a PlaybackConfig.")
        if not isinstance(self.source_metadata, Mapping):
            raise ConfigurationError("source_metadata must be a mapping.")
        # Deep, read-only copy so callers cannot mutate metadata (including nested values)
        # after construction. Distinct keys are preserved verbatim without string coercion.
        object.__setattr__(self, "source_metadata", _freeze(self.source_metadata, set()))


def _freeze(value: Any, active_ids: set[int]) -> Any:
    if isinstance(value, (bytearray, memoryview)):
        return bytes(value)
    if isinstance(value, (str, bytes, int, float, bool)) or value is None:
        return value
    if isinstance(value, (Mapping, AbstractSet)) or isinstance(value, Sequence):
        obj_id = id(value)
        if obj_id in active_ids:
            raise ConfigurationError("Cyclic metadata containers are not allowed.")
        active_ids.add(obj_id)
        try:
            if isinstance(value, Mapping):
                frozen_dict: dict[Any, Any] = {}
                for key, item in value.items():
                    frozen_key = _freeze(key, active_ids)
                    try:
                        frozen_dict[frozen_key] = _freeze(item, active_ids)
                    except TypeError as exc:
                        raise ConfigurationError(f"Metadata key is unhashable: {key!r}.") from exc
                return MappingProxyType(frozen_dict)
            if isinstance(value, AbstractSet):
                try:
                    return frozenset(_freeze(item, active_ids) for item in value)
                except TypeError as exc:
                    raise ConfigurationError("Metadata set elements must be hashable.") from exc
            return tuple(_freeze(item, active_ids) for item in value)
        finally:
            active_ids.remove(obj_id)
    return value
