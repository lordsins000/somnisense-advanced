"""Typed exception hierarchy for the SOMNISENSE ADVANCED simulator core."""

from __future__ import annotations


class SimulatorError(Exception):
    """Base class for all simulator core errors."""


class ConfigurationError(SimulatorError):
    """Invalid recording or playback configuration supplied at construction time."""


class InvalidSyncContractError(ConfigurationError):
    """Synchronization contract value is unknown or malformed."""


class ProhibitedSyncContractError(ConfigurationError):
    """Synchronization contract is recognised but not permitted in M1-C (e.g. CONTRACT_B_STREAMING)."""


class InvalidLifecycleTransitionError(SimulatorError):
    """Requested playback operation is not valid from the current lifecycle state."""


class FinalizedRecordingError(InvalidLifecycleTransitionError):
    """Any mutation or playback operation was attempted on a finalized recording."""


class SeekOutOfRangeError(SimulatorError):
    """Seek target is non-finite or outside [0, duration]."""


class PlaybackEndReachedError(InvalidLifecycleTransitionError):
    """Play/resume attempted while the virtual cursor sits at the recording end; seek first."""


class ClockError(SimulatorError):
    """Injected clock violated its contract (non-finite or regressing time)."""
