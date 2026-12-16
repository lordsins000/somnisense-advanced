"""Deterministic virtual playback engine.

Position model
--------------
While PLAYING, the cursor is the stored position plus the clock time elapsed
since the current segment started, multiplied by the playback speed. Every
state-changing operation and every query first calls ``_sync()``, which:

1. folds the running segment into the stored position (clamped to
   ``[0, duration_s]``), and
2. if the cursor has reached ``duration_s`` while PLAYING, moves to PAUSED
   (end-of-recording hold).

Because the fold happens at each observation point and the clock is injected,
results are exact and independent of how often the cursor is queried.

Semantics
---------
* play:     READY/STOPPED -> PLAYING from the current cursor (STOPPED starts at 0).
* pause:    PLAYING -> PAUSED; cursor frozen.
* resume:   PAUSED -> PLAYING; continues from the frozen cursor.
* seek:     moves the virtual cursor to an explicit target in [0, duration_s].
            Source timestamps are never modified. Lifecycle state is unchanged.
* set_speed: changes the multiplier. Elapsed time before the change is folded
            at the old speed, so the cursor remains continuous.
* stop:     halts playback and rewinds the cursor to 0.0 -> STOPPED. The
            recording is not finalized and may be played again.
* finalize: freezes the recording at its current cursor -> FINALIZED (terminal).
            Nothing may progress, seek, change speed, or change configuration.
"""

from __future__ import annotations

import math
from typing import Callable

from somnisense_sim.clock import MonotonicClock
from somnisense_sim.config import RecordingConfig, validate_playback_speed
from somnisense_sim.errors import (
    ClockError,
    FinalizedRecordingError,
    InvalidLifecycleTransitionError,
    PlaybackEndReachedError,
    SeekOutOfRangeError,
)
from somnisense_sim.provenance import SourceProvenance
from somnisense_sim.states import Operation, PlaybackState, next_state


class PlaybackEngine:
    """Single-recording virtual playback controller. Not thread-safe by design."""

    def __init__(self, config: RecordingConfig, clock: MonotonicClock) -> None:
        if not isinstance(config, RecordingConfig):
            raise TypeError("config must be a RecordingConfig.")
        if clock is None or not callable(getattr(clock, "now", None)):
            raise ClockError("clock must provide a callable now() method.")
        self._config = config
        self._clock = clock
        self._state = PlaybackState.READY
        self._position_s = 0.0
        self._speed = config.playback.speed
        self._segment_start_clock: float | None = None
        self._last_clock_s: float | None = None

    # ---- read-only accessors -------------------------------------------------

    @property
    def config(self) -> RecordingConfig:
        return self._config

    @property
    def provenance(self) -> SourceProvenance:
        return self._config.provenance

    @property
    def duration_s(self) -> float:
        return self._config.duration_s

    @property
    def state(self) -> PlaybackState:
        self._sync()
        return self._state

    @property
    def speed(self) -> float:
        return self._speed

    def position_s(self) -> float:
        """Current virtual cursor in seconds, always within [0, duration_s]."""
        self._sync()
        return self._position_s

    # ---- lifecycle operations ----------------------------------------------

    def play(self) -> None:
        self._transition(Operation.PLAY, self._begin_segment)

    def resume(self) -> None:
        self._transition(Operation.RESUME, self._begin_segment)

    def pause(self) -> None:
        self._transition(Operation.PAUSE, self._clear_segment)

    def seek(self, target_s: float) -> None:
        self._reject_if_finalized("seek")
        if isinstance(target_s, bool) or not isinstance(target_s, (int, float)):
            raise SeekOutOfRangeError("Seek target must be a finite number of seconds.")
        try:
            target = float(target_s)
        except OverflowError as exc:
            raise SeekOutOfRangeError(
                f"Seek target is outside the recording range [0, {self.duration_s}]."
            ) from exc
        if not math.isfinite(target):
            raise SeekOutOfRangeError("Seek target must be a finite number of seconds.")
        if target < 0.0 or target > self.duration_s:
            raise SeekOutOfRangeError(
                f"Seek target {target} is outside the recording range [0, {self.duration_s}]."
            )
        if target == 0.0:
            target = 0.0
        self._transition(Operation.SEEK, lambda: self._rebase(target), sync_first=False)

    def set_speed(self, speed: float) -> None:
        self._reject_if_finalized("set_speed")
        validated = validate_playback_speed(speed)
        self._transition(Operation.SET_SPEED, lambda: self._change_speed(validated), sync_first=False)

    def stop(self) -> None:
        self._transition(Operation.STOP, self._rewind_to_start)

    def finalize(self) -> None:
        self._transition(Operation.FINALIZE, self._clear_segment)

    # ---- internals ----------------------------------------------------------

    def _transition(
        self, operation: Operation, action: Callable[[], None], *, sync_first: bool = True
    ) -> None:
        if sync_first:
            self._sync()
        if self._state is PlaybackState.FINALIZED:
            raise FinalizedRecordingError(f"Operation {operation.value!r} rejected: recording is finalized.")
        successor = next_state(self._state, operation)
        if successor is None:
            raise InvalidLifecycleTransitionError(
                f"Operation {operation.value!r} is not valid from state {self._state.value}."
            )
        if operation in (Operation.PLAY, Operation.RESUME) and self._position_s >= self.duration_s:
            raise PlaybackEndReachedError("Recording is at its end; seek to an earlier position before playing.")
        action()
        self._state = successor
        self._apply_end_of_recording_hold()

    def _reject_if_finalized(self, what: str) -> None:
        self._sync()
        if self._state is PlaybackState.FINALIZED:
            raise FinalizedRecordingError(f"Operation {what!r} rejected: recording is finalized.")

    def _now(self) -> float:
        now = self._clock.now()
        if isinstance(now, bool) or not isinstance(now, (int, float)):
            raise ClockError("Clock returned a non-finite value.")
        try:
            numeric = float(now)
        except OverflowError as exc:
            raise ClockError("Clock returned a non-finite value.") from exc
        if not math.isfinite(numeric):
            raise ClockError("Clock returned a non-finite value.")
        if self._last_clock_s is not None and numeric < self._last_clock_s:
            raise ClockError("Clock moved backwards during playback.")
        self._last_clock_s = numeric
        return numeric

    def _sync(self) -> None:
        """Fold the running segment and apply the end-of-recording pause."""
        if self._state is not PlaybackState.PLAYING or self._segment_start_clock is None:
            return
        now = self._now()
        elapsed = now - self._segment_start_clock
        self._position_s = self._clamp(self._position_s + elapsed * self._speed)
        self._segment_start_clock = now
        self._apply_end_of_recording_hold()

    def _apply_end_of_recording_hold(self) -> None:
        if self._state is PlaybackState.PLAYING and self._position_s >= self.duration_s:
            self._state = PlaybackState.PAUSED
            self._segment_start_clock = None

    def _begin_segment(self) -> None:
        self._segment_start_clock = self._now()

    def _clear_segment(self) -> None:
        self._segment_start_clock = None

    def _rebase(self, target_s: float) -> None:
        """Move the cursor. A running segment restarts from the new cursor."""
        self._position_s = self._clamp(target_s)
        if self._state is PlaybackState.PLAYING:
            self._segment_start_clock = self._last_clock_s

    def _change_speed(self, speed: float) -> None:
        # _sync() has already folded elapsed time at the old speed; the new speed applies afterwards.
        self._speed = speed

    def _rewind_to_start(self) -> None:
        self._segment_start_clock = None
        self._position_s = 0.0

    def _clamp(self, value: float) -> float:
        clamped = min(max(value, 0.0), self.duration_s)
        return 0.0 if clamped == 0.0 else clamped
