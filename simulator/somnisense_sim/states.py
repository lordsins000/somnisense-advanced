"""Playback lifecycle states and the explicit transition table.

Transition rules (state, operation) -> next state. Any pair not listed is invalid
and raises InvalidLifecycleTransitionError (or FinalizedRecordingError when the
current state is FINALIZED).

    READY     --play-->      PLAYING
    READY     --seek-->      READY       (cursor moves, state unchanged)
    READY     --speed-->     READY
    READY     --stop-->      STOPPED
    READY     --finalize-->  FINALIZED
    PLAYING   --pause-->     PAUSED
    PLAYING   --seek-->      PLAYING     (cursor rebased, state unchanged)
    PLAYING   --speed-->     PLAYING
    PLAYING   --stop-->      STOPPED
    PLAYING   --finalize-->  FINALIZED
    PAUSED    --resume-->    PLAYING
    PAUSED    --seek-->      PAUSED
    PAUSED    --speed-->     PAUSED
    PAUSED    --stop-->      STOPPED
    PAUSED    --finalize-->  FINALIZED
    STOPPED   --play-->      PLAYING
    STOPPED   --seek-->      STOPPED
    STOPPED   --speed-->     STOPPED
    STOPPED   --finalize-->  FINALIZED
    FINALIZED                (terminal; every operation is rejected)

Additionally, PLAYING moves automatically to PAUSED when the cursor reaches the
recording duration (end-of-recording hold). A seek back before the end is then
required before play/resume is accepted.
"""

from __future__ import annotations

from enum import Enum
from types import MappingProxyType
from typing import Mapping


class PlaybackState(str, Enum):
    READY = "READY"
    PLAYING = "PLAYING"
    PAUSED = "PAUSED"
    STOPPED = "STOPPED"
    FINALIZED = "FINALIZED"


class Operation(str, Enum):
    PLAY = "play"
    RESUME = "resume"
    PAUSE = "pause"
    SEEK = "seek"
    SET_SPEED = "set_speed"
    STOP = "stop"
    FINALIZE = "finalize"


_R, _P, _PA, _S, _F = (
    PlaybackState.READY,
    PlaybackState.PLAYING,
    PlaybackState.PAUSED,
    PlaybackState.STOPPED,
    PlaybackState.FINALIZED,
)

_TRANSITION_TABLE: dict[tuple[PlaybackState, Operation], PlaybackState] = {
    (_R, Operation.PLAY): _P,
    (_R, Operation.SEEK): _R,
    (_R, Operation.SET_SPEED): _R,
    (_R, Operation.STOP): _S,
    (_R, Operation.FINALIZE): _F,
    (_P, Operation.PAUSE): _PA,
    (_P, Operation.SEEK): _P,
    (_P, Operation.SET_SPEED): _P,
    (_P, Operation.STOP): _S,
    (_P, Operation.FINALIZE): _F,
    (_PA, Operation.RESUME): _P,
    (_PA, Operation.SEEK): _PA,
    (_PA, Operation.SET_SPEED): _PA,
    (_PA, Operation.STOP): _S,
    (_PA, Operation.FINALIZE): _F,
    (_S, Operation.PLAY): _P,
    (_S, Operation.SEEK): _S,
    (_S, Operation.SET_SPEED): _S,
    (_S, Operation.FINALIZE): _F,
}

TRANSITIONS: Mapping[tuple[PlaybackState, Operation], PlaybackState] = MappingProxyType(_TRANSITION_TABLE)


def next_state(state: PlaybackState, operation: Operation) -> PlaybackState | None:
    """Return the successor state for an operation, or None if the transition is invalid."""
    return TRANSITIONS.get((state, operation))
