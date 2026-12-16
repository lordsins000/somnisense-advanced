"""Injectable monotonic clocks.

The playback engine never reads wall-clock or sleeps directly. It asks an
injected clock for the current time in seconds. Tests use ManualClock so that
behaviour is fully deterministic and no test sleeps.
"""

from __future__ import annotations

import math
import time
from typing import Protocol

from somnisense_sim.errors import ClockError


class MonotonicClock(Protocol):
    """Anything exposing a non-decreasing ``now()`` in seconds."""

    def now(self) -> float: ...


class SystemMonotonicClock:
    """Production clock backed by ``time.monotonic()``."""

    def now(self) -> float:
        return time.monotonic()


def _validate_finite_real(value: object, message: str) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise ClockError(message)
    try:
        numeric = float(value)
    except OverflowError as exc:
        raise ClockError(message) from exc
    if not math.isfinite(numeric):
        raise ClockError(message)
    return numeric


class ManualClock:
    """Deterministic clock advanced explicitly by the caller."""

    def __init__(self, start_s: float = 0.0) -> None:
        self._now = _validate_finite_real(start_s, "ManualClock start must be finite.")

    def now(self) -> float:
        return self._now

    def advance(self, seconds: float) -> None:
        delta = _validate_finite_real(
            seconds,
            "ManualClock can only advance by a finite, non-negative amount.",
        )
        if delta < 0.0:
            raise ClockError("ManualClock can only advance by a finite, non-negative amount.")
        updated = self._now + delta
        if not math.isfinite(updated):
            raise ClockError("ManualClock overflowed past finite range.")
        self._now = updated
