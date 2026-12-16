"""Integration tests connecting M1-C2 WAV/CSV sources with M1-C1 PlaybackEngine."""

from __future__ import annotations

import hashlib
import os
import struct
import subprocess
import sys
from pathlib import Path

import pytest

from somnisense_sim import (
    ConfigurationError,
    ManualClock,
    PlaybackConfig,
    PlaybackEngine,
    PlaybackSignalAdapter,
    PlaybackState,
    ProhibitedSyncContractError,
    RecordingConfig,
    SourceProvenance,
    Spo2CsvSource,
    SyncContract,
    UnavailableModalityError,
    WavAudioSource,
)


def _write_test_wav(path: Path, *, sample_rate_hz: int = 4000, duration_s: int = 10) -> bytes:
    n_frames = sample_rate_hz * duration_s
    pcm_payload = struct.pack(f"<{n_frames}h", *[(i % 1000) - 500 for i in range(n_frames)])
    fmt = struct.pack("<HHIIHH", 1, 1, sample_rate_hz, sample_rate_hz * 2, 2, 16)
    body = b"fmt " + struct.pack("<I", len(fmt)) + fmt + b"data" + struct.pack("<I", len(pcm_payload)) + pcm_payload
    raw = b"RIFF" + struct.pack("<I", 4 + len(body)) + b"WAVE" + body
    path.write_bytes(raw)
    return pcm_payload


def _write_test_csv(path: Path, duration_s: int = 10) -> None:
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write("t_rel_s,spo2\n")
        for s in range(duration_s):
            val = "-" if s in (4, 5) else str(97.0 - 0.1 * s)
            fh.write(f"{float(s)},{val}\n")


def test_playback_adapter_progression_pause_resume_seek_and_determinism(tmp_path: Path) -> None:
    wav_path = tmp_path / "audio.wav"
    csv_path = tmp_path / "spo2.csv"
    pcm_payload = _write_test_wav(wav_path, sample_rate_hz=4000, duration_s=10)
    _write_test_csv(csv_path, duration_s=10)

    wav_file_sha = hashlib.sha256(wav_path.read_bytes()).hexdigest()
    csv_file_sha = hashlib.sha256(csv_path.read_bytes()).hexdigest()

    wav_src = WavAudioSource.open(wav_path, provenance=SourceProvenance.SYNTHETIC_FIXTURE, root_dir=tmp_path)
    csv_src = Spo2CsvSource.open(csv_path, provenance=SourceProvenance.SYNTHETIC_FIXTURE, root_dir=tmp_path)

    cfg = RecordingConfig(
        recording_id="SYNTH-INTEG-001",
        provenance=SourceProvenance.SYNTHETIC_FIXTURE,
        duration_s=10.0,
        sync_contract=SyncContract.CONTRACT_A_RETROSPECTIVE,
        playback=PlaybackConfig(speed=1.0),
    )
    clock = ManualClock()
    engine = PlaybackEngine(cfg, clock)
    adapter = PlaybackSignalAdapter(engine, audio_source=wav_src, spo2_source=csv_src)

    assert adapter.has_audio is True
    assert adapter.has_spo2 is True
    assert adapter.provenance is SourceProvenance.SYNTHETIC_FIXTURE

    engine.play()
    clock.advance(3.0)
    step_at_3 = adapter.read_current_step(window_s=4.0)
    assert step_at_3.position_s == pytest.approx(3.0)
    assert step_at_3.audio is not None
    assert step_at_3.audio.start_frame == 12_000
    assert step_at_3.audio.frame_count == 16_000
    assert step_at_3.audio.pcm_bytes == pcm_payload[12_000 * 2 : 28_000 * 2]
    assert step_at_3.spo2 is not None
    assert [(r.timestamp_s, r.spo2) for r in step_at_3.spo2.rows] == [
        (3.0, 96.7),
        (4.0, None),
        (5.0, None),
        (6.0, 96.4),
    ]

    # Pause + resume keeps source content and position consistent
    engine.pause()
    clock.advance(50.0)
    assert adapter.read_audio_window(4.0).pcm_bytes == step_at_3.audio.pcm_bytes
    engine.resume()
    clock.advance(1.0)
    assert engine.position_s() == pytest.approx(4.0)

    # Seeking changes virtual cursor only; repeated reads are identical and source files untouched
    engine.seek(3.0)
    assert engine.state is PlaybackState.PLAYING
    repeat_at_3 = adapter.read_current_step(window_s=4.0)
    assert repeat_at_3 == step_at_3

    assert [r.timestamp_s for r in csv_src.iter_rows()] == [float(i) for i in range(10)]
    assert hashlib.sha256(wav_path.read_bytes()).hexdigest() == wav_file_sha
    assert hashlib.sha256(csv_path.read_bytes()).hexdigest() == csv_file_sha


def test_unavailable_modalities_provenance_mismatch_and_contract_rules(tmp_path: Path) -> None:
    wav_path = tmp_path / "real.wav"
    _write_test_wav(wav_path, sample_rate_hz=4000, duration_s=5)
    real_wav = WavAudioSource.open(wav_path, provenance=SourceProvenance.REAL_RECORDING)

    synth_cfg = RecordingConfig(
        recording_id="SYNTH-MISMATCH-1",
        provenance=SourceProvenance.SYNTHETIC_FIXTURE,
        duration_s=5.0,
    )
    with pytest.raises(ConfigurationError):
        PlaybackSignalAdapter(PlaybackEngine(synth_cfg, ManualClock()), audio_source=real_wav)

    real_cfg = RecordingConfig(
        recording_id="REAL_AUDIO_ONLY",
        provenance=SourceProvenance.REAL_RECORDING,
        duration_s=5.0,
    )
    adapter = PlaybackSignalAdapter(PlaybackEngine(real_cfg, ManualClock()), audio_source=real_wav)
    assert adapter.has_audio is True
    assert adapter.has_spo2 is False
    step = adapter.read_current_step(2.0)
    assert step.audio is not None and step.spo2 is None
    with pytest.raises(UnavailableModalityError):
        adapter.read_spo2_window(2.0)

    # Engine duration longer than WAV duration: clamp read safely & return empty at/past end
    longer_cfg = RecordingConfig(
        recording_id="REAL_LONGER_ENGINE",
        provenance=SourceProvenance.REAL_RECORDING,
        duration_s=8.0,
    )
    longer_clock = ManualClock()
    longer_engine = PlaybackEngine(longer_cfg, longer_clock)
    longer_adapter = PlaybackSignalAdapter(longer_engine, audio_source=real_wav)
    longer_engine.play()
    longer_clock.advance(4.0)  # [4.0, 6.0) overlaps [4.0, 5.0) of WAV
    tail_slice = longer_adapter.read_audio_window(2.0)
    assert tail_slice.frame_count == 4000
    longer_clock.advance(4.0)  # engine hits end (8.0 == duration_s > 5.0 wav duration)
    assert longer_engine.position_s() == 8.0
    end_slice = longer_adapter.read_audio_window(1.0)
    assert end_slice.frame_count == 0 and end_slice.pcm_bytes == b""

    # Prohibited sync contracts remain rejected
    for bad_contract in (SyncContract.CONTRACT_B_STREAMING, SyncContract.UNSYNCHRONIZED):
        with pytest.raises(ProhibitedSyncContractError):
            RecordingConfig(
                recording_id="REC_BAD_SYNC",
                provenance=SourceProvenance.REAL_RECORDING,
                duration_s=5.0,
                sync_contract=bad_contract,
            )


def test_simulator_isolation_no_ml_gpu_or_backend_imports() -> None:
    sim_root = str(Path(__file__).resolve().parents[2] / "simulator")
    env = dict(os.environ)
    env["PYTHONPATH"] = sim_root
    code = (
        "import sys, somnisense_sim; "
        "forbidden = ('torch', 'tensorflow', 'numpy', 'fastapi', 'inference_service'); "
        "loaded = [m for m in forbidden if m in sys.modules]; "
        "assert not loaded, loaded"
    )
    proc = subprocess.run(
        [sys.executable, "-c", code],
        env=env,
        capture_output=True,
        text=True,
        check=False,
    )
    assert proc.returncode == 0, proc.stderr or proc.stdout
