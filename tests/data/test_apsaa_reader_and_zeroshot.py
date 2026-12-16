"""Unit and integration tests for Phase 5B-01 APSAA reader, causal decimation, and frozen source models."""

from __future__ import annotations

import hashlib
import io
import json
import struct
import zipfile
from pathlib import Path

import numpy as np
import pytest
import torch

from somnisense_advanced.data.readers.apsaa import (
    CAUSAL_3HZ_TO_1HZ_FIR7,
    ApsaaReader,
    causal_decimate_3hz_to_1hz,
    parse_hhmmss_seconds,
)
from somnisense_advanced.evaluation.postprocessing import (
    HysteresisConfig,
    reconstruct_events_from_1hz_probs,
)
from somnisense_advanced.models.causal_temporal import (
    build_temporal_model,
    load_frozen_causal_artifact,
    predict_patient_sequence_causal,
    save_frozen_causal_artifact,
    save_oof_predictions_atomic,
    split_contiguous_segments,
)


def _make_minimal_wav_bytes(sr: int = 4000, n_frames: int = 4000 * 300) -> bytes:
    """Create tiny valid RIFF/PCM WAV header + dummy payload bytes for header parsing tests."""
    channels = 1
    bits = 16
    byte_rate = sr * channels * (bits // 8)
    block_align = channels * (bits // 8)
    data_bytes = n_frames * block_align
    buf = io.BytesIO()
    buf.write(b"RIFF")
    buf.write(struct.pack("<I", 36 + data_bytes))
    buf.write(b"WAVEfmt ")
    buf.write(struct.pack("<IHHIIHH", 16, 1, channels, sr, byte_rate, block_align, bits))
    buf.write(b"data")
    buf.write(struct.pack("<I", data_bytes))
    buf.write(b"\x00" * 64)
    return buf.getvalue()


def _build_synthetic_apsaa_zip(zip_path: Path, n_sec: int = 320) -> Path:
    sid = "SYNTH_01"
    n_3hz = n_sec * 3
    spo2 = np.full(n_3hz, 96.0, dtype=np.float64)
    pulse = np.full(n_3hz, 64.0, dtype=np.float64)
    # 70s dropout gap [30s..100s) -> [90..300) in 3Hz to test >60s segment reset
    spo2[90:300] = 0.0
    pulse[90:300] = 0.0
    # Obstructive Apnea at 140..165s -> desaturation around 160..185s
    spo2[480:555] = 88.0
    pulse[480:555] = 78.0

    ann_rows = [
        "Event_Name,Start_Time,Duration",
        "Snore,00:00:10,20.0",
        "Desaturation,00:02:40,25.0",
        "No Effort,00:03:20,15.0",
        "Obstructive Apnea,00:02:20,25.0",  # 140..165 -> positive (y=1)
        "Hypopnea,00:03:50,15.0",           # 230..245 -> positive (y=1)
        "Central Apnea,00:04:20,20.0",      # 260..280 -> masked (y=-1)
        "Mixed Apnea,00:04:50,15.0",        # 290..305 -> masked (y=-1)
        f"Hypopnea,00:05:10,20.0",          # 310..330 -> clips at 320s (len=10.0s, out of bounds)
    ]

    def _csv_col(arr: np.ndarray) -> str:
        return "Signal\n" + "\n".join(str(int(v)) for v in arr)

    with zipfile.ZipFile(zip_path, "w") as zf:
        zf.writestr("README.txt", "Synthetic APSAA test README\nPulse_EG: Pulse rate in beats per minute.\n")
        zf.writestr(
            "Polygraph_Sampling_Rates.csv",
            "Abdomen_EG,Flow_EG,Pulse_EG,Snore_EG,SpO2_EG,Thermistor_EG,Thorax_EG\n50,50,3,10,3,10,50\n",
        )
        zf.writestr(f"{sid}/{sid}.wav", _make_minimal_wav_bytes(sr=4000, n_frames=4000 * n_sec))
        zf.writestr(f"{sid}/{sid}_SpO2_EG.csv", _csv_col(spo2))
        zf.writestr(f"{sid}/{sid}_Pulse_EG.csv", _csv_col(pulse))
        for sig, fs in (("Flow_EG", 50), ("Thorax_EG", 50), ("Abdomen_EG", 50), ("Thermistor_EG", 10), ("Snore_EG", 10)):
            zf.writestr(f"{sid}/{sid}_{sig}.csv", "Signal\n0\n1\n")
        zf.writestr(f"{sid}/{sid}_Annotations.csv", "\n".join(ann_rows))
    return zip_path


def test_parse_hhmmss_and_filter_nonnegativity() -> None:
    assert parse_hhmmss_seconds("00:00:00") == pytest.approx(0.0)
    assert parse_hhmmss_seconds("07:29:50") == pytest.approx(7 * 3600 + 29 * 60 + 50.0)
    with pytest.raises(ValueError):
        parse_hhmmss_seconds("00:65:00")
    assert np.all(CAUSAL_3HZ_TO_1HZ_FIR7 >= 0.0)
    assert float(np.sum(CAUSAL_3HZ_TO_1HZ_FIR7)) == pytest.approx(1.0, abs=1e-6)


@pytest.mark.parametrize("mode", ["hamming_fir7", "boxcar_3tap", "drop_1tap"])
def test_causal_decimation_dc_and_future_sample_invariance(mode: str) -> None:
    n_3hz = 300
    rng = np.random.default_rng(7)
    x_a = 95.0 + rng.normal(0.0, 2.0, size=n_3hz)
    x_b = x_a.copy()
    m_a = np.ones(n_3hz, dtype=bool)
    m_b = np.ones(n_3hz, dtype=bool)

    # Mutate all samples strictly AFTER t_cut = 50s (3 Hz index 150)
    t_cut = 50
    x_b[3 * t_cut + 1 :] = 52.0

    _, y_a, ma = causal_decimate_3hz_to_1hz(x_a, m_a, mode=mode)
    _, y_b, mb = causal_decimate_3hz_to_1hz(x_b, m_b, mode=mode)
    assert np.array_equal(ma[: t_cut + 1], mb[: t_cut + 1])
    valid_prefix = ma[: t_cut + 1] > 0.5
    assert np.allclose(y_a[: t_cut + 1][valid_prefix], y_b[: t_cut + 1][valid_prefix], atol=1e-6)

    # Constant input preservation where support is full
    const = np.full(n_3hz, 93.0, dtype=np.float64)
    _, yc, mc = causal_decimate_3hz_to_1hz(const, np.ones(n_3hz, dtype=bool), mode=mode)
    assert np.allclose(yc[mc > 0.5], 93.0, atol=1e-5)

    # Dropout masking: missing at t_k must remain NaN and mask=0
    m_gap = np.ones(n_3hz, dtype=bool)
    m_gap[60:90] = False  # 20s..30s dropout
    _, yg, mg = causal_decimate_3hz_to_1hz(const, m_gap, mode=mode)
    assert np.all(mg[20:30] == 0.0)
    assert np.all(np.isnan(yg[20:30]))


def test_apsaa_reader_annotation_harmonization_and_segment_reset(tmp_path: Path) -> None:
    zpath = _build_synthetic_apsaa_zip(tmp_path / "apsaa_syn.zip", n_sec=320)
    reader = ApsaaReader(zpath)
    assert reader.list_raw_subject_ids() == ["SYNTH_01"]
    assert reader.verify_subject_completeness("SYNTH_01")
    rates = reader.read_sampling_rates()
    assert rates["SpO2_EG"] == 3.0 and rates["Pulse_EG"] == 3.0

    data = reader.load_causal_1hz_subject("SYNTH_01", pseudonym_id="ADV_APSAA_TEST_01")
    assert data.patient_id == "ADV_APSAA_TEST_01"
    assert data.wav_header is not None and data.wav_header.sample_rate_hz == 4000
    assert data.n_clipped_events == 1

    seq = data.sequence
    # 70s dropout gap at [30..100) must be masked (-1) and trigger 2 contiguous segments
    assert np.all(seq.y_1hz[30:100] == -1)
    assert len(split_contiguous_segments(seq)) == 2
    # Snore [10..30), Desaturation [165..185), No Effort [200..215) must NOT become positive (1)
    assert np.all(seq.y_1hz[10:30] == 0)
    assert np.all(seq.y_1hz[170:185] == 0)
    assert np.all(seq.y_1hz[200:215] == 0)
    # Obstructive Apnea [140..165) and Hypopnea [230..245) must be positive (1)
    assert np.all(seq.y_1hz[140:165] == 1)
    assert np.all(seq.y_1hz[230:245] == 1)
    # Central Apnea [260..280) and Mixed Apnea [290..305) must be masked (-1), NEVER 0
    assert np.all(seq.y_1hz[260:280] == -1)
    assert np.all(seq.y_1hz[290:305] == -1)
    assert len(data.obstructive_gt_events) == 3
    assert len(data.central_mixed_events) == 2


def test_frozen_source_artifact_safe_roundtrip_and_zero_shot_inference(tmp_path: Path) -> None:
    zpath = _build_synthetic_apsaa_zip(tmp_path / "apsaa_syn.zip", n_sec=320)
    reader = ApsaaReader(zpath)
    data = reader.load_causal_1hz_subject("SYNTH_01", pseudonym_id="ADV_APSAA_TEST_01")

    torch.manual_seed(123)
    model = build_temporal_model("causal_cnn", in_channels=4, hidden_channels=64)
    frozen_stats = {"spo2": (92.8, 4.1), "hr": (65.2, 11.3)}
    frozen_hyst = HysteresisConfig(smooth_s=1, t_enter=0.40, t_exit=0.25, merge_gap_s=0, min_dur_s=10.0)

    art_dir = tmp_path / "frozen_p4b01"
    save_frozen_causal_artifact(
        art_dir,
        model=model,
        arch="causal_cnn",
        modality_mode="spo2_hr",
        in_channels=4,
        hidden_channels=64,
        stats=frozen_stats,
        hysteresis=frozen_hyst,
        training_metadata={"source": "ScienceDB_19070_synthetic_test"},
    )

    p_orig = predict_patient_sequence_causal(model, data.sequence, frozen_stats, "spo2_hr", torch.device("cpu"))
    loaded_model, loaded_stats, loaded_hyst, _ = load_frozen_causal_artifact(art_dir, torch.device("cpu"))
    p_loaded = predict_patient_sequence_causal(
        loaded_model, data.sequence, loaded_stats, "spo2_hr", torch.device("cpu")
    )
    assert np.allclose(p_orig, p_loaded, atol=1e-6)
    assert loaded_stats == frozen_stats
    assert loaded_hyst == frozen_hyst

    # Corrupt checksum -> must reject safely
    manifest_path = art_dir / "frozen_model_manifest.json"
    meta = json.loads(manifest_path.read_text(encoding="utf-8"))
    meta["weights_sha256"] = "0" * 64
    manifest_path.write_text(json.dumps(meta), encoding="utf-8")
    with pytest.raises(ValueError, match="Checksum mismatch"):
        load_frozen_causal_artifact(art_dir, torch.device("cpu"))

    # Atomic OOF persistence + allow_pickle=False reload
    vm = data.sequence.y_1hz >= 0
    oof_path = tmp_path / "apsaa_oof.npz"
    save_oof_predictions_atomic(
        oof_path,
        patient_pseudonyms=np.array([data.patient_id] * int(np.sum(vm))),
        timestamps_abs_s=data.sequence.t_abs_1hz[vm],
        y_true=data.sequence.y_1hz[vm],
        y_prob=p_loaded[vm],
        outer_fold=np.zeros(int(np.sum(vm)), dtype=np.int8),
        spo2_valid_mask=data.sequence.spo2_mask[vm].astype(np.uint8),
        hr_valid_mask=data.sequence.hr_mask[vm].astype(np.uint8),
        experiment_id="P5B01_TEST",
        model_id="causal_cnn",
    )
    with np.load(oof_path, allow_pickle=False) as loaded:
        assert int(len(loaded["y_prob"])) == int(np.sum(vm))
    # Hysteresis reconstruction smoke check
    _ = reconstruct_events_from_1hz_probs(data.sequence.t_abs_1hz, p_loaded, loaded_hyst, valid_eval_mask=vm)
