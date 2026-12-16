"""Tests for the deterministic playback lifecycle state machine and clock."""

from __future__ import annotations

import math

import pytest

from somnisense_sim import (
    ClockError,
    ConfigurationError,
    FinalizedRecordingError,
    InvalidLifecycleTransitionError,
    ManualClock,
    PlaybackConfig,
    PlaybackEndReachedError,
    PlaybackEngine,
    PlaybackState,
    RecordingConfig,
    SeekOutOfRangeError,
    SourceProvenance,
    SystemMonotonicClock,
)


class _MutableClock:
    def __init__(self, initial: object = 0.0) -> None:
        self.value: object = initial

    def now(self) -> object:
        return self.value


def _make_engine(duration_s: float = 60.0, speed: float = 1.0, start_s: float = 0.0) -> tuple[PlaybackEngine, ManualClock]:
    cfg = RecordingConfig(
        recording_id="SYNTH-PB-001",
        provenance=SourceProvenance.SYNTHETIC_FIXTURE,
        duration_s=duration_s,
        playback=PlaybackConfig(speed=speed),
        source_metadata={"timestamps": [0.0, 1.0, 2.0]},
    )
    clock = ManualClock(start_s=start_s)
    return PlaybackEngine(cfg, clock), clock


def test_constructor_validation_and_initial_state() -> None:
    with pytest.raises(TypeError):
        PlaybackEngine("not-a-config", ManualClock())  # type: ignore[arg-type]

    cfg = RecordingConfig(
        recording_id="SYNTH-INIT",
        provenance=SourceProvenance.SYNTHETIC_FIXTURE,
        duration_s=25.0,
        playback=PlaybackConfig(speed=1.5),
    )
    with pytest.raises(ClockError):
        PlaybackEngine(cfg, None)  # type: ignore[arg-type]
    with pytest.raises(ClockError):
        PlaybackEngine(cfg, object())  # type: ignore[arg-type]

    engine = PlaybackEngine(cfg, ManualClock(start_s=100.0))
    assert engine.state is PlaybackState.READY
    assert engine.position_s() == 0.0
    assert engine.duration_s == 25.0
    assert engine.speed == 1.5


def test_valid_playback_transitions_and_time_progression() -> None:
    engine, clock = _make_engine(duration_s=60.0, start_s=10.0)

    # Even if clock advances in READY, cursor must remain at 0.0.
    clock.advance(5.0)
    assert engine.state is PlaybackState.READY
    assert engine.position_s() == 0.0

    engine.play()
    assert engine.state is PlaybackState.PLAYING
    clock.advance(12.5)
    assert engine.position_s() == pytest.approx(12.5)
    assert engine.state is PlaybackState.PLAYING

    engine.pause()
    assert engine.state is PlaybackState.PAUSED
    assert engine.position_s() == pytest.approx(12.5)

    # Clock advancing while paused must not move playback cursor.
    clock.advance(20.0)
    assert engine.position_s() == pytest.approx(12.5)
    assert engine.state is PlaybackState.PAUSED

    engine.resume()
    assert engine.state is PlaybackState.PLAYING
    clock.advance(7.5)
    assert engine.position_s() == pytest.approx(20.0)

    engine.stop()
    assert engine.state is PlaybackState.STOPPED
    assert engine.position_s() == 0.0

    # Can play again cleanly from STOPPED.
    engine.play()
    assert engine.state is PlaybackState.PLAYING
    clock.advance(4.0)
    assert engine.position_s() == pytest.approx(4.0)


@pytest.mark.parametrize(
    ("setup_ops", "bad_op"),
    [
        ([], "pause"),
        ([], "resume"),
        (["play"], "play"),
        (["play"], "resume"),
        (["play", "pause"], "play"),
        (["play", "pause"], "pause"),
        (["stop"], "resume"),
        (["stop"], "pause"),
        (["stop"], "stop"),
    ],
)
def test_invalid_lifecycle_transitions_rejected(setup_ops: list[str], bad_op: str) -> None:
    engine, clock = _make_engine(duration_s=30.0)
    for op in setup_ops:
        getattr(engine, op)()
        clock.advance(1.0)
    prior_state = engine.state
    prior_pos = engine.position_s()

    with pytest.raises(InvalidLifecycleTransitionError):
        getattr(engine, bad_op)()

    assert engine.state is prior_state
    assert engine.position_s() == pytest.approx(prior_pos)


def test_seek_boundaries_and_source_timestamps_unchanged() -> None:
    engine, clock = _make_engine(duration_s=30.0)
    original_timestamps = engine.config.source_metadata["timestamps"]

    # Seek in READY
    engine.seek(30.0)
    assert engine.state is PlaybackState.READY
    assert engine.position_s() == 30.0

    # Seek with -0.0 normalizes cleanly to +0.0
    engine.seek(-0.0)
    pos_zero = engine.position_s()
    assert pos_zero == 0.0
    assert math.copysign(1.0, pos_zero) == 1.0

    # Seek while PLAYING rebases cursor without leaving PLAYING (unless hitting end)
    engine.play()
    clock.advance(5.0)
    assert engine.position_s() == pytest.approx(5.0)
    engine.seek(20.0)
    assert engine.state is PlaybackState.PLAYING
    assert engine.position_s() == pytest.approx(20.0)
    clock.advance(4.0)
    assert engine.position_s() == pytest.approx(24.0)

    # Seeking directly to duration while PLAYING triggers end-of-recording hold immediately
    engine.seek(30.0)
    assert engine.state is PlaybackState.PAUSED
    assert engine.position_s() == 30.0

    # Source metadata timestamps remain untouched throughout seeking
    assert engine.config.source_metadata["timestamps"] == (0.0, 1.0, 2.0)
    assert engine.config.source_metadata["timestamps"] == original_timestamps


@pytest.mark.parametrize(
    "bad_target",
    [-0.001, 30.001, 10**400, float("nan"), float("inf"), float("-inf"), True, False, "10", None],
)
def test_out_of_range_and_non_finite_seeks_rejected(bad_target: object) -> None:
    engine, clock = _make_engine(duration_s=30.0)
    engine.play()
    clock.advance(3.0)
    with pytest.raises(SeekOutOfRangeError):
        engine.seek(bad_target)  # type: ignore[arg-type]
    assert engine.state is PlaybackState.PLAYING
    assert engine.position_s() == pytest.approx(3.0)


def test_stop_rewinds_and_stopped_seek_resumes_from_target() -> None:
    engine, clock = _make_engine(duration_s=40.0)
    engine.play()
    clock.advance(15.0)
    assert engine.position_s() == pytest.approx(15.0)

    engine.stop()
    assert engine.state is PlaybackState.STOPPED
    assert engine.position_s() == 0.0

    # Clock advancing while STOPPED does not advance position
    clock.advance(50.0)
    assert engine.position_s() == 0.0

    # Explicit seek while STOPPED sets start point for next play()
    engine.seek(10.0)
    assert engine.state is PlaybackState.STOPPED
    assert engine.position_s() == pytest.approx(10.0)

    engine.play()
    assert engine.state is PlaybackState.PLAYING
    clock.advance(5.0)
    assert engine.position_s() == pytest.approx(15.0)


@pytest.mark.parametrize("pre_ops", [[], ["play"], ["play", "pause"], ["stop"]])
def test_finalization_freezes_cursor_and_rejects_all_operations(pre_ops: list[str]) -> None:
    engine, clock = _make_engine(duration_s=40.0)
    for op in pre_ops:
        getattr(engine, op)()
        clock.advance(4.0)

    expected_pos = engine.position_s()
    engine.finalize()
    assert engine.state is PlaybackState.FINALIZED
    assert engine.position_s() == pytest.approx(expected_pos)

    clock.advance(100.0)
    assert engine.state is PlaybackState.FINALIZED
    assert engine.position_s() == pytest.approx(expected_pos)

    for call in (
        engine.play,
        engine.resume,
        engine.pause,
        engine.stop,
        engine.finalize,
        lambda: engine.seek(0.0),
        lambda: engine.seek(999.0),
        lambda: engine.seek(10**400),
        lambda: engine.seek(float("nan")),
        lambda: engine.set_speed(2.0),
        lambda: engine.set_speed(999.0),
        lambda: engine.set_speed(10**400),
    ):
        with pytest.raises(FinalizedRecordingError):
            call()


def test_playback_speed_changes_preserve_continuity() -> None:
    engine, clock = _make_engine(duration_s=100.0, speed=1.0)
    engine.set_speed(2.0)  # READY
    assert engine.speed == 2.0

    engine.play()
    clock.advance(10.0)
    assert engine.position_s() == pytest.approx(20.0)

    engine.set_speed(0.5)  # fold 20.0 first, future advances at 0.5x
    assert engine.state is PlaybackState.PLAYING
    assert engine.speed == 0.5
    clock.advance(10.0)
    assert engine.position_s() == pytest.approx(25.0)

    engine.pause()
    engine.set_speed(4.0)  # PAUSED
    assert engine.speed == 4.0
    engine.resume()
    clock.advance(5.0)
    assert engine.position_s() == pytest.approx(45.0)

    engine.stop()
    engine.set_speed(1.0)  # STOPPED
    assert engine.speed == 1.0

    with pytest.raises(ConfigurationError):
        engine.set_speed(-1.0)
    with pytest.raises(ConfigurationError):
        engine.set_speed(10**400)
    assert engine.speed == 1.0


def test_end_of_recording_behaviour_and_recovery() -> None:
    engine, clock = _make_engine(duration_s=20.0, speed=2.0)

    # Seeking to end while READY or STOPPED also prevents play() until rewound.
    engine.seek(20.0)
    with pytest.raises(PlaybackEndReachedError):
        engine.play()
    engine.stop()
    engine.seek(20.0)
    with pytest.raises(PlaybackEndReachedError):
        engine.play()
    engine.seek(0.0)

    engine.play()
    # Huge overshoot must clamp strictly to [0, duration_s] and transition to PAUSED.
    clock.advance(100.0)
    assert engine.state is PlaybackState.PAUSED
    assert engine.position_s() == 20.0

    with pytest.raises(PlaybackEndReachedError):
        engine.resume()

    # Seeking back before duration_s allows resuming cleanly.
    engine.seek(14.0)
    engine.resume()
    assert engine.state is PlaybackState.PLAYING
    clock.advance(2.0)
    assert engine.position_s() == pytest.approx(18.0)

    # Reaching exact end again holds at duration_s; stop() rewinds for replay.
    clock.advance(1.0)
    assert engine.state is PlaybackState.PAUSED
    assert engine.position_s() == 20.0
    engine.stop()
    assert engine.state is PlaybackState.STOPPED
    assert engine.position_s() == 0.0
    engine.play()
    assert engine.state is PlaybackState.PLAYING


def test_clock_regression_rejected_during_and_across_segments() -> None:
    cfg = RecordingConfig(
        recording_id="SYNTH-REG-1",
        provenance=SourceProvenance.SYNTHETIC_FIXTURE,
        duration_s=60.0,
    )
    # 1. Regression while PLAYING
    clk_during = _MutableClock(10.0)
    engine_during = PlaybackEngine(cfg, clk_during)
    engine_during.play()
    clk_during.value = 9.5
    with pytest.raises(ClockError):
        engine_during.position_s()

    # 2. Regression across pause -> resume boundary
    clk_across = _MutableClock(10.0)
    engine_across = PlaybackEngine(cfg, clk_across)
    engine_across.play()
    clk_across.value = 15.0
    assert engine_across.position_s() == pytest.approx(5.0)
    engine_across.pause()
    clk_across.value = 12.0
    with pytest.raises(ClockError):
        engine_across.resume()
    assert engine_across.state is PlaybackState.PAUSED

    # 3. Invalid ManualClock inputs and overflow protection
    with pytest.raises(ClockError):
        ManualClock(start_s=True)  # type: ignore[arg-type]
    with pytest.raises(ClockError):
        ManualClock(start_s=float("nan"))
    with pytest.raises(ClockError):
        ManualClock(start_s="0")  # type: ignore[arg-type]

    clock = ManualClock(start_s=1e308)
    with pytest.raises(ClockError):
        ManualClock(start_s=10**400)
    with pytest.raises(ClockError):
        clock.advance(10**400)
    with pytest.raises(ClockError):
        clock.advance(-1.0)
    with pytest.raises(ClockError):
        clock.advance(True)  # type: ignore[arg-type]
    with pytest.raises(ClockError):
        clock.advance(1e308)

    engine_overflow = PlaybackEngine(cfg, _MutableClock(10**400))
    with pytest.raises(ClockError):
        engine_overflow.play()


@pytest.mark.parametrize(
    "bad_clock_value",
    [float("nan"), float("inf"), float("-inf"), True, "1.0", None],
)
def test_non_finite_or_invalid_clock_values_rejected(bad_clock_value: object) -> None:
    cfg = RecordingConfig(
        recording_id="SYNTH-CLK-BAD",
        provenance=SourceProvenance.SYNTHETIC_FIXTURE,
        duration_s=20.0,
    )
    clk = _MutableClock(0.0)
    engine = PlaybackEngine(cfg, clk)
    engine.play()
    clk.value = bad_clock_value
    with pytest.raises(ClockError):
        engine.position_s()


def test_deterministic_progression_independent_of_polling_and_system_clock_sanity() -> None:
    engine_unpolled, clk1 = _make_engine(duration_s=50.0, speed=1.25)
    engine_polled, clk2 = _make_engine(duration_s=50.0, speed=1.25)

    engine_unpolled.play()
    engine_polled.play()

    clk1.advance(16.0)
    for _ in range(8):
        clk2.advance(2.0)
        _ = engine_polled.position_s()

    assert engine_unpolled.position_s() == pytest.approx(20.0)
    assert engine_polled.position_s() == pytest.approx(20.0)
    assert engine_unpolled.state is engine_polled.state is PlaybackState.PLAYING

    # SystemMonotonicClock returns finite real float without sleeping.
    sys_clock = SystemMonotonicClock()
    now_val = sys_clock.now()
    assert isinstance(now_val, float) and math.isfinite(now_val)
