"""Tests for simulator provenance, configuration validation, and metadata immutability."""

from __future__ import annotations

from dataclasses import FrozenInstanceError

import pytest

from somnisense_sim import (
    ConfigurationError,
    InvalidSyncContractError,
    MAX_DURATION_S,
    MAX_PLAYBACK_SPEED,
    MIN_PLAYBACK_SPEED,
    ManualClock,
    PlaybackConfig,
    PlaybackEngine,
    ProhibitedSyncContractError,
    REAL_DISPLAY_LABEL,
    RecordingConfig,
    SYNTHETIC_DISPLAY_LABEL,
    SYNTHETIC_ID_PREFIX,
    SourceProvenance,
    SyncContract,
)


def test_valid_real_and_synthetic_configurations() -> None:
    real_cfg = RecordingConfig(
        recording_id="APSAA_0001_A",
        provenance=SourceProvenance.REAL_RECORDING,
        duration_s=120,  # int should normalize to float
    )
    assert real_cfg.recording_id == "APSAA_0001_A"
    assert real_cfg.provenance is SourceProvenance.REAL_RECORDING
    assert real_cfg.provenance.is_synthetic is False
    assert real_cfg.provenance.display_label == REAL_DISPLAY_LABEL
    assert isinstance(real_cfg.duration_s, float)
    assert real_cfg.duration_s == 120.0
    assert real_cfg.sync_contract is SyncContract.CONTRACT_A_RETROSPECTIVE
    assert real_cfg.playback.speed == 1.0
    assert dict(real_cfg.source_metadata) == {}

    synth_cfg = RecordingConfig(
        recording_id=f"{SYNTHETIC_ID_PREFIX}CASE_001",
        provenance=SourceProvenance.SYNTHETIC_FIXTURE,
        duration_s=45.5,
        sync_contract="CONTRACT_A_RETROSPECTIVE",  # type: ignore[arg-type]
        playback=PlaybackConfig(speed=2.0),
        source_metadata={"cohort": "SIM"},
    )
    assert synth_cfg.provenance is SourceProvenance.SYNTHETIC_FIXTURE
    assert synth_cfg.provenance.is_synthetic is True
    assert synth_cfg.provenance.display_label == SYNTHETIC_DISPLAY_LABEL
    assert synth_cfg.sync_contract is SyncContract.CONTRACT_A_RETROSPECTIVE
    assert synth_cfg.playback.speed == 2.0


@pytest.mark.parametrize(
    "bad_id",
    [
        "",
        " ",
        " leading_space",
        "trailing_space ",
        "-starts-with-hyphen",
        "_starts_with_underscore",
        "bad/slash",
        "bad\\backslash",
        "bad..dots",
        "bad id",
        "A" * 65,
        123,
        None,
    ],
)
def test_invalid_recording_identifiers_rejected(bad_id: object) -> None:
    with pytest.raises(ConfigurationError):
        RecordingConfig(
            recording_id=bad_id,  # type: ignore[arg-type]
            provenance=SourceProvenance.REAL_RECORDING,
            duration_s=10.0,
        )


@pytest.mark.parametrize("bad_prov", ["REAL_RECORDING", "SYNTHETIC", None, 0])
def test_invalid_provenance_rejected(bad_prov: object) -> None:
    with pytest.raises(ConfigurationError):
        RecordingConfig(
            recording_id="REC_001",
            provenance=bad_prov,  # type: ignore[arg-type]
            duration_s=10.0,
        )


@pytest.mark.parametrize(
    ("provenance", "recording_id"),
    [
        (SourceProvenance.SYNTHETIC_FIXTURE, "REC_001"),
        (SourceProvenance.SYNTHETIC_FIXTURE, "synth-001"),
        (SourceProvenance.SYNTHETIC_FIXTURE, SYNTHETIC_ID_PREFIX),
        (SourceProvenance.REAL_RECORDING, f"{SYNTHETIC_ID_PREFIX}001"),
    ],
)
def test_synthetic_identifier_prefix_rules(
    provenance: SourceProvenance, recording_id: str
) -> None:
    with pytest.raises(ConfigurationError):
        RecordingConfig(
            recording_id=recording_id,
            provenance=provenance,
            duration_s=10.0,
        )


@pytest.mark.parametrize(
    ("bad_contract", "expected_exc"),
    [
        (SyncContract.CONTRACT_B_STREAMING, ProhibitedSyncContractError),
        ("CONTRACT_B_STREAMING", ProhibitedSyncContractError),
        (SyncContract.UNSYNCHRONIZED, ProhibitedSyncContractError),
        ("UNSYNCHRONIZED", ProhibitedSyncContractError),
        ("CONTRACT_C_OTHER", InvalidSyncContractError),
        ("", InvalidSyncContractError),
        (None, InvalidSyncContractError),
        (123, InvalidSyncContractError),
    ],
)
def test_invalid_and_prohibited_sync_contracts_rejected(
    bad_contract: object, expected_exc: type[Exception]
) -> None:
    with pytest.raises(expected_exc):
        RecordingConfig(
            recording_id="REC_001",
            provenance=SourceProvenance.REAL_RECORDING,
            duration_s=10.0,
            sync_contract=bad_contract,  # type: ignore[arg-type]
        )


@pytest.mark.parametrize(
    "bad_duration",
    [
        0,
        0.0,
        -0.0,
        -1.0,
        float("nan"),
        float("inf"),
        float("-inf"),
        True,
        False,
        "10.0",
        None,
    ],
)
def test_invalid_duration_rejected(bad_duration: object) -> None:
    with pytest.raises(ConfigurationError):
        RecordingConfig(
            recording_id="REC_001",
            provenance=SourceProvenance.REAL_RECORDING,
            duration_s=bad_duration,  # type: ignore[arg-type]
        )


def test_duration_upper_bound() -> None:
    max_cfg = RecordingConfig(
        recording_id="REC_MAX",
        provenance=SourceProvenance.REAL_RECORDING,
        duration_s=MAX_DURATION_S,
    )
    assert max_cfg.duration_s == MAX_DURATION_S

    with pytest.raises(ConfigurationError):
        RecordingConfig(
            recording_id="REC_HUGE",
            provenance=SourceProvenance.REAL_RECORDING,
            duration_s=10**400,
        )
    with pytest.raises(ConfigurationError):
        PlaybackConfig(speed=10**400)

    with pytest.raises(ConfigurationError):
        RecordingConfig(
            recording_id="REC_OVER",
            provenance=SourceProvenance.REAL_RECORDING,
            duration_s=MAX_DURATION_S + 0.001,
        )


@pytest.mark.parametrize(
    "bad_speed",
    [
        0.0,
        -1.0,
        MIN_PLAYBACK_SPEED - 1e-6,
        MAX_PLAYBACK_SPEED + 1e-6,
        float("nan"),
        float("inf"),
        True,
        "2.0",
        None,
    ],
)
def test_invalid_playback_speed_rejected(bad_speed: object) -> None:
    with pytest.raises(ConfigurationError):
        PlaybackConfig(speed=bad_speed)  # type: ignore[arg-type]


def test_boundary_playback_speeds_accepted() -> None:
    assert PlaybackConfig(speed=MIN_PLAYBACK_SPEED).speed == MIN_PLAYBACK_SPEED
    assert PlaybackConfig(speed=MAX_PLAYBACK_SPEED).speed == MAX_PLAYBACK_SPEED


def test_nested_metadata_immutability_and_distinct_keys() -> None:
    inner_list = [{"sample_rate": 16000}, bytearray(b"abc")]
    inner_set = {"audio", "spo2"}
    raw_metadata = {
        1: "int-key-value",
        "1": "str-key-value",
        "nested": {"list": inner_list, "tags": inner_set},
    }
    cfg = RecordingConfig(
        recording_id="SYNTH-META-1",
        provenance=SourceProvenance.SYNTHETIC_FIXTURE,
        duration_s=60.0,
        source_metadata=raw_metadata,
    )

    # Distinct keys must not collide via str() coercion.
    assert len(cfg.source_metadata) == 3
    assert cfg.source_metadata[1] == "int-key-value"
    assert cfg.source_metadata["1"] == "str-key-value"

    # Mutating original caller containers must not affect the stored config metadata.
    raw_metadata["1"] = "mutated"
    raw_metadata["nested"]["list"][0]["sample_rate"] = 8000
    raw_metadata["nested"]["list"][1][0] = ord("Z")
    inner_set.add("extra")

    assert cfg.source_metadata["1"] == "str-key-value"
    assert cfg.source_metadata["nested"]["list"][0]["sample_rate"] == 16000
    assert cfg.source_metadata["nested"]["list"][1] == b"abc"
    assert isinstance(cfg.source_metadata["nested"]["list"], tuple)
    assert cfg.source_metadata["nested"]["tags"] == frozenset({"audio", "spo2"})

    # Returned containers must reject mutation attempts.
    with pytest.raises(TypeError):
        cfg.source_metadata["new"] = 1  # type: ignore[index]
    with pytest.raises(TypeError):
        cfg.source_metadata["nested"]["k"] = 1  # type: ignore[index]


def test_non_mapping_and_cyclic_metadata_rejected() -> None:
    with pytest.raises(ConfigurationError):
        RecordingConfig(
            recording_id="REC_BAD_META",
            provenance=SourceProvenance.REAL_RECORDING,
            duration_s=30.0,
            source_metadata=["not", "a", "mapping"],  # type: ignore[arg-type]
        )

    cyclic: dict[str, object] = {}
    cyclic["self"] = cyclic
    with pytest.raises(ConfigurationError):
        RecordingConfig(
            recording_id="REC_CYCLIC",
            provenance=SourceProvenance.REAL_RECORDING,
            duration_s=30.0,
            source_metadata=cyclic,
        )


def test_provenance_and_config_are_immutable_and_preserved_across_playback() -> None:
    cfg = RecordingConfig(
        recording_id="SYNTH-PROV-1",
        provenance=SourceProvenance.SYNTHETIC_FIXTURE,
        duration_s=30.0,
        source_metadata={"origin": "fixture"},
    )
    with pytest.raises(FrozenInstanceError):
        cfg.provenance = SourceProvenance.REAL_RECORDING  # type: ignore[misc]
    with pytest.raises(FrozenInstanceError):
        cfg.duration_s = 10.0  # type: ignore[misc]

    clock = ManualClock()
    engine = PlaybackEngine(cfg, clock)
    with pytest.raises(AttributeError):
        engine.provenance = SourceProvenance.REAL_RECORDING  # type: ignore[misc]
    with pytest.raises(AttributeError):
        engine.config = cfg  # type: ignore[misc]

    engine.play()
    clock.advance(10.0)
    engine.pause()
    engine.seek(5.0)
    engine.stop()
    engine.finalize()

    assert engine.provenance is SourceProvenance.SYNTHETIC_FIXTURE
    assert engine.provenance.is_synthetic is True
    assert engine.config.recording_id == "SYNTH-PROV-1"
    assert engine.config.source_metadata["origin"] == "fixture"
