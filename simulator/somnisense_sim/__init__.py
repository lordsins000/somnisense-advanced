"""SOMNISENSE ADVANCED virtual simulator core and local signal sources (M1-C1/M1-C2).

Retrospective recording, bounded read-only PCM16 WAV / SpO2 CSV loading, and
deterministic playback only. Synchronization is restricted to CONTRACT_A_RETROSPECTIVE.
This package has no HTTP service, no background workers, no AI inference, and no signal transforms.
"""

from somnisense_sim.clock import ManualClock, MonotonicClock, SystemMonotonicClock
from somnisense_sim.config import (
    MAX_DURATION_S,
    MAX_PLAYBACK_SPEED,
    MIN_PLAYBACK_SPEED,
    PlaybackConfig,
    RecordingConfig,
    SyncContract,
)
from somnisense_sim.csv_source import (
    DEFAULT_MAX_WINDOW_ROWS,
    MISSING_CSV_TOKENS,
    CsvMetadata,
    Spo2CsvRow,
    Spo2CsvSource,
)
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
    DEFAULT_MAX_CSV_BYTES,
    DEFAULT_MAX_WAV_BYTES,
    InvalidCsvError,
    InvalidWavError,
    SignalSourceError,
    SourceIntegrityError,
    SourceSnapshot,
    UnavailableModalityError,
)
from somnisense_sim.playback import PlaybackEngine
from somnisense_sim.playback_adapter import (
    AudioWindowSlice,
    PlaybackSignalAdapter,
    PlaybackStepSlices,
    Spo2WindowSlice,
)
from somnisense_sim.provenance import (
    REAL_DISPLAY_LABEL,
    SYNTHETIC_DISPLAY_LABEL,
    SYNTHETIC_ID_PREFIX,
    SourceProvenance,
)
from somnisense_sim.states import PlaybackState
from somnisense_sim.wav_source import (
    DEFAULT_CHUNK_FRAMES,
    DEFAULT_MAX_WINDOW_FRAMES,
    MAX_SAMPLE_RATE_HZ,
    MIN_SAMPLE_RATE_HZ,
    WavAudioSource,
    WavMetadata,
    time_to_frame_index,
)

__all__ = [
    "AudioWindowSlice",
    "ClockError",
    "ConfigurationError",
    "CsvMetadata",
    "DEFAULT_CHUNK_FRAMES",
    "DEFAULT_MAX_CSV_BYTES",
    "DEFAULT_MAX_WAV_BYTES",
    "DEFAULT_MAX_WINDOW_FRAMES",
    "DEFAULT_MAX_WINDOW_ROWS",
    "FinalizedRecordingError",
    "InvalidCsvError",
    "InvalidLifecycleTransitionError",
    "InvalidSyncContractError",
    "InvalidWavError",
    "MAX_DURATION_S",
    "MAX_PLAYBACK_SPEED",
    "MAX_SAMPLE_RATE_HZ",
    "MIN_PLAYBACK_SPEED",
    "MIN_SAMPLE_RATE_HZ",
    "MISSING_CSV_TOKENS",
    "ManualClock",
    "MonotonicClock",
    "PlaybackConfig",
    "PlaybackEndReachedError",
    "PlaybackEngine",
    "PlaybackSignalAdapter",
    "PlaybackState",
    "PlaybackStepSlices",
    "ProhibitedSyncContractError",
    "REAL_DISPLAY_LABEL",
    "RecordingConfig",
    "SYNTHETIC_DISPLAY_LABEL",
    "SYNTHETIC_ID_PREFIX",
    "SeekOutOfRangeError",
    "SignalSourceError",
    "SimulatorError",
    "SourceIntegrityError",
    "SourceProvenance",
    "SourceSnapshot",
    "Spo2CsvRow",
    "Spo2CsvSource",
    "Spo2WindowSlice",
    "SyncContract",
    "SystemMonotonicClock",
    "UnavailableModalityError",
    "WavAudioSource",
    "WavMetadata",
    "time_to_frame_index",
]
