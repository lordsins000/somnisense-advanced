"""Read-only streaming reader and strictly causal 3 Hz -> 1 Hz preprocessor for APSAA v2.0.

Streams directly from ``I:\\SOMNISENSE_ADVANCED_DATA\\APSAA.zip`` without
extracting the raw archive, maps raw folder IDs to deterministic pseudonyms
(``ADV_APSAA_0001``..``ADV_APSAA_0032``) held strictly outside Git, performs
strictly causal anti-aliased decimation (0.0 s lookahead), and constructs
harmonized 1 Hz target sequences matching the Phase 4B target contract.
"""

from __future__ import annotations

import csv
import io
import json
import zipfile
from dataclasses import dataclass
from pathlib import Path
from typing import Iterator, Optional

import numpy as np
from scipy import signal

from somnisense_advanced.data.readers.sciencedb19070 import (
    CanonicalEvent,
    WavHeaderInfo,
    parse_wav_header_bytes,
)
from somnisense_advanced.preprocessing.causal_sequence import (
    STAGE_TO_CODE,
    CausalPatientSequence,
    _causal_trailing_valid_frac,
    _compute_segment_ids,
    _paint_intervals_1hz,
)
from somnisense_advanced.preprocessing.phys_pipeline import merge_intervals

# Strictly non-negative 7-tap Hamming-windowed sinc FIR (cutoff=0.40 Hz @ fs=3.0 Hz):
# exact 1.000 s integer group delay, -12.84 dB @ 0.75 Hz, -24.23 dB @ 1.0 Hz, zero overshoot.
CAUSAL_3HZ_TO_1HZ_FIR7: np.ndarray = signal.firwin(
    7, cutoff=0.40, window="hamming", fs=3.0
).astype(np.float64)
CAUSAL_3HZ_TO_1HZ_FIR7 /= float(np.sum(CAUSAL_3HZ_TO_1HZ_FIR7))

OBSTRUCTIVE_LABELS: frozenset[str] = frozenset({"Obstructive Apnea", "Hypopnea"})
MASKED_RESPIRATORY_LABELS: frozenset[str] = frozenset({"Central Apnea", "Mixed Apnea"})
NON_RESPIRATORY_LABELS: frozenset[str] = frozenset({"Desaturation", "Snore", "No Effort"})

EXPECTED_SUBJECT_SUFFIXES: tuple[str, ...] = (
    ".wav",
    "_Abdomen_EG.csv",
    "_Annotations.csv",
    "_Flow_EG.csv",
    "_Pulse_EG.csv",
    "_Snore_EG.csv",
    "_SpO2_EG.csv",
    "_Thermistor_EG.csv",
    "_Thorax_EG.csv",
)


@dataclass(frozen=True)
class ApsaaAnnotationEvent:
    """Raw and harmonized APSAA annotation record."""

    raw_event_name: str
    start_time_hhmmss: str
    onset_seconds: float
    duration_seconds: float
    offset_seconds: float
    clipped_offset_seconds: float
    is_sub_10s: bool
    is_out_of_bounds: bool
    harmonized_role: str  # "OBSTRUCTIVE_POS" | "CENTRAL_MIXED_MASK" | "NON_RESPIRATORY"


@dataclass(frozen=True)
class Apsaa1HzData:
    """Per-subject strictly causal 1 Hz sequence plus separated event sets."""

    patient_id: str
    sequence: CausalPatientSequence
    obstructive_gt_events: list[CanonicalEvent]
    central_mixed_events: list[CanonicalEvent]
    all_annotations: list[ApsaaAnnotationEvent]
    wav_header: Optional[WavHeaderInfo]
    n_spo2_3hz: int
    n_pulse_3hz: int
    spo2_valid_pct_1hz: float
    pulse_valid_pct_1hz: float
    n_clipped_events: int
    resampling_mode: str


def parse_hhmmss_seconds(time_str: str) -> float:
    """Parse ``hh:mm:ss`` elapsed recording timestamp into seconds."""
    parts = time_str.strip().split(":")
    if len(parts) != 3:
        raise ValueError(f"Expected hh:mm:ss timestamp, got {time_str!r}")
    hh, mm, ss = float(parts[0]), float(parts[1]), float(parts[2])
    if hh < 0 or mm < 0 or mm >= 60.0 or ss < 0 or ss >= 60.0:
        raise ValueError(f"Invalid hh:mm:ss component values in {time_str!r}")
    return hh * 3600.0 + mm * 60.0 + ss


def causal_decimate_3hz_to_1hz(
    values_3hz: np.ndarray,
    valid_mask_3hz: np.ndarray,
    *,
    mode: str = "hamming_fir7",
    min_support_frac: float = 0.50,
) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Strictly causal 3 Hz -> 1 Hz anti-aliased decimation (0.0 s future lookahead).

    Sample ``k`` on the 1 Hz grid sits at ``t_k = k.0 s`` (3 Hz index ``i = 3 * k``)
    and uses solely causal 3 Hz samples ``<= 3 * k``. Missing samples are handled by
    normalized masked convolution requiring BOTH valid current sample ``i = 3 * k``
    and causal filter support weight ``>= min_support_frac`` so gaps are never
    zero-filled or bridged into valid signal segments.
    """
    x = np.asarray(values_3hz, dtype=np.float64)
    m = np.asarray(valid_mask_3hz, dtype=bool)
    if len(x) != len(m):
        raise ValueError(f"Length mismatch: values={len(x)} vs mask={len(m)}")

    if mode == "hamming_fir7":
        coeffs = CAUSAL_3HZ_TO_1HZ_FIR7
    elif mode == "boxcar_3tap":
        coeffs = np.array([1.0 / 3.0, 1.0 / 3.0, 1.0 / 3.0], dtype=np.float64)
    elif mode == "drop_1tap":
        coeffs = np.array([1.0], dtype=np.float64)
    else:
        raise ValueError(f"Unsupported causal resampling mode: {mode!r}")

    n_1hz = len(x) // 3
    t_1hz = np.arange(n_1hz, dtype=np.float64)
    if n_1hz == 0:
        return (
            t_1hz,
            np.zeros(0, dtype=np.float32),
            np.zeros(0, dtype=np.float32),
        )

    num_taps = len(coeffs)
    # coeffs[0] is applied to newest sample (lag 0), coeffs[num_taps-1] to oldest (lag num_taps-1)
    weights = coeffs.astype(np.float64)
    out_vals = np.full(n_1hz, np.nan, dtype=np.float32)
    out_mask = np.zeros(n_1hz, dtype=np.float32)

    x_clean = np.where(m, x, 0.0)
    m_f = m.astype(np.float64)

    idx_1hz = np.arange(n_1hz, dtype=np.int64) * 3
    num_acc = np.zeros(n_1hz, dtype=np.float64)
    den_acc = np.zeros(n_1hz, dtype=np.float64)

    for lag in range(num_taps):
        src_idx = idx_1hz - lag
        in_bounds = src_idx >= 0
        safe_idx = np.maximum(0, src_idx)
        w = float(weights[lag])
        valid_tap = in_bounds & (m_f[safe_idx] > 0.5)
        num_acc += w * np.where(valid_tap, x_clean[safe_idx], 0.0)
        den_acc += w * valid_tap.astype(np.float64)

    current_ok = m[idx_1hz]
    ok = current_ok & (den_acc >= min_support_frac - 1e-9)
    out_vals[ok] = (num_acc[ok] / den_acc[ok]).astype(np.float32)
    out_mask[ok] = 1.0
    return t_1hz, out_vals, out_mask


def ensure_apsaa_pseudonym_map(zip_path: Path, map_path: Path) -> dict[str, str]:
    """Create or load deterministic external pseudonym map stored strictly outside Git."""
    if map_path.exists():
        data = json.loads(map_path.read_text(encoding="utf-8"))
        return dict(data["raw_folder_to_pseudonym"])

    with zipfile.ZipFile(zip_path, "r") as zf:
        raw_ids = sorted({n.split("/")[0] for n in zf.namelist() if "/" in n and n.split("/")[0]})
    mapping = {raw_id: f"ADV_APSAA_{idx + 1:04d}" for idx, raw_id in enumerate(raw_ids)}
    map_path.parent.mkdir(parents=True, exist_ok=True)
    payload = {
        "schema_version": "1.0.0",
        "dataset": "APSAA_v2.0",
        "privacy_notice": "PRIVATE LOCAL MAP ONLY — DO NOT COMMIT OR REDISTRIBUTE",
        "n_subjects": len(mapping),
        "raw_folder_to_pseudonym": mapping,
    }
    map_path.write_text(json.dumps(payload, indent=2), encoding="utf-8")
    return mapping


class ApsaaReader:
    """Read-only streaming reader for ``APSAA.zip`` preserving raw immutability."""

    def __init__(self, zip_path: Path) -> None:
        self.zip_path = Path(zip_path)
        if not self.zip_path.exists():
            raise FileNotFoundError(f"APSAA archive not found: {self.zip_path}")

    def list_raw_subject_ids(self) -> list[str]:
        with zipfile.ZipFile(self.zip_path, "r") as zf:
            return sorted({n.split("/")[0] for n in zf.namelist() if "/" in n and n.split("/")[0]})

    def read_sampling_rates(self) -> dict[str, float]:
        with zipfile.ZipFile(self.zip_path, "r") as zf:
            raw = zf.read("Polygraph_Sampling_Rates.csv").decode("utf-8", errors="replace")
        rows = list(csv.DictReader(io.StringIO(raw)))
        if not rows:
            raise ValueError("Polygraph_Sampling_Rates.csv is empty.")
        return {k.strip(): float(v) for k, v in rows[0].items() if k is not None}

    def read_readme(self) -> str:
        with zipfile.ZipFile(self.zip_path, "r") as zf:
            return zf.read("README.txt").decode("utf-8", errors="replace")

    def verify_subject_completeness(self, raw_subject_id: str) -> bool:
        with zipfile.ZipFile(self.zip_path, "r") as zf:
            names = set(zf.namelist())
        return all(f"{raw_subject_id}/{raw_subject_id}{sfx}" in names for sfx in EXPECTED_SUBJECT_SUFFIXES)

    def read_wav_header(self, raw_subject_id: str) -> WavHeaderInfo:
        member = f"{raw_subject_id}/{raw_subject_id}.wav"
        with zipfile.ZipFile(self.zip_path, "r") as zf:
            info = zf.getinfo(member)
            with zf.open(member) as f:
                prefix = f.read(4096)
        return parse_wav_header_bytes(prefix, member, info.file_size)

    def iter_wav_chunks(
        self,
        raw_subject_id: str,
        chunk_seconds: float = 60.0,
    ) -> Iterator[np.ndarray]:
        """Stream 16-bit PCM WAV audio in bounded chunks directly from APSAA.zip."""
        member = f"{raw_subject_id}/{raw_subject_id}.wav"
        with zipfile.ZipFile(self.zip_path, "r") as zf:
            info = zf.getinfo(member)
            with zf.open(info, "r") as f:
                head = f.read(4096)
            hdr = parse_wav_header_bytes(head, member, info.file_size)
            if (
                not hdr.valid_wav
                or hdr.audio_format_code != 1
                or hdr.sample_rate_hz is None
                or hdr.channels is None
                or hdr.bits_per_sample != 16
            ):
                raise ValueError(f"Unsupported APSAA WAV format: {hdr}")
            if hdr.is_empty_audio:
                return

            bytes_per_frame = hdr.channels * 2
            chunk_bytes = max(bytes_per_frame, int(chunk_seconds * hdr.sample_rate_hz) * bytes_per_frame)

            with zf.open(info, "r") as f:
                f.read(hdr.data_offset_bytes)
                remaining = hdr.data_bytes
                rem = b""
                while remaining > 0:
                    to_read = min(chunk_bytes, remaining)
                    raw = f.read(to_read)
                    if not raw:
                        break
                    remaining -= len(raw)
                    buf = rem + raw
                    usable = (len(buf) // bytes_per_frame) * bytes_per_frame
                    rem = buf[usable:]
                    if usable > 0:
                        arr = np.frombuffer(buf[:usable], dtype="<i2")
                        if hdr.channels > 1:
                            arr = arr.reshape(-1, hdr.channels)
                        yield arr

    def read_signal_csv(self, raw_subject_id: str, signal_name: str) -> np.ndarray:
        member = f"{raw_subject_id}/{raw_subject_id}_{signal_name}.csv"
        with zipfile.ZipFile(self.zip_path, "r") as zf:
            with zf.open(member) as f:
                lines = f.read().decode("utf-8", errors="replace").splitlines()
        if not lines or lines[0].strip() != "Signal":
            raise ValueError(f"Unexpected header in {member}: {lines[0] if lines else 'EMPTY'}")
        vals = np.empty(len(lines) - 1, dtype=np.float64)
        for idx, line in enumerate(lines[1:]):
            s = line.strip()
            vals[idx] = float(s) if s else np.nan
        return vals

    def read_annotations_raw(
        self, raw_subject_id: str, max_signal_dur_s: Optional[float] = None
    ) -> list[ApsaaAnnotationEvent]:
        member = f"{raw_subject_id}/{raw_subject_id}_Annotations.csv"
        with zipfile.ZipFile(self.zip_path, "r") as zf:
            text = zf.read(member).decode("utf-8", errors="replace")
        reader = csv.DictReader(io.StringIO(text))
        events: list[ApsaaAnnotationEvent] = []
        for row in reader:
            ename = row["Event_Name"].strip()
            t_str = row["Start_Time"].strip()
            onset = parse_hhmmss_seconds(t_str)
            dur = float(row["Duration"])
            offset = onset + dur
            is_oob = False
            clipped_offset = offset
            if max_signal_dur_s is not None:
                if offset > max_signal_dur_s:
                    is_oob = True
                    clipped_offset = max_signal_dur_s
            if ename in OBSTRUCTIVE_LABELS:
                role = "OBSTRUCTIVE_POS"
            elif ename in MASKED_RESPIRATORY_LABELS:
                role = "CENTRAL_MIXED_MASK"
            elif ename in NON_RESPIRATORY_LABELS:
                role = "NON_RESPIRATORY"
            else:
                raise ValueError(f"Unrecognized APSAA annotation label {ename!r} in {member}")
            events.append(
                ApsaaAnnotationEvent(
                    raw_event_name=ename,
                    start_time_hhmmss=t_str,
                    onset_seconds=onset,
                    duration_seconds=dur,
                    offset_seconds=offset,
                    clipped_offset_seconds=clipped_offset,
                    is_sub_10s=(dur < 10.0 - 1e-9),
                    is_out_of_bounds=is_oob,
                    harmonized_role=role,
                )
            )
        return events

    def load_causal_1hz_subject(
        self,
        raw_subject_id: str,
        *,
        pseudonym_id: Optional[str] = None,
        resampling_mode: str = "hamming_fir7",
        spo2_min_valid: float = 50.0,
        spo2_max_valid: float = 100.0,
        pulse_min_valid: float = 25.0,
        pulse_max_valid: float = 220.0,
        min_spo2_30s_cov: float = 0.70,
        gap_reset_s: int = 60,
        include_wav_header: bool = True,
        require_pseudonym: bool = False,
    ) -> Apsaa1HzData:
        """Build Phase-4B-compatible strictly causal 1 Hz sequence from APSAA subject."""
        if require_pseudonym and (not pseudonym_id or not pseudonym_id.startswith("ADV_APSAA_")):
            raise ValueError("require_pseudonym=True enforces explicit ADV_APSAA_* pseudonymization.")
        pid = pseudonym_id or raw_subject_id
        spo2_3hz = self.read_signal_csv(raw_subject_id, "SpO2_EG")
        pulse_3hz = self.read_signal_csv(raw_subject_id, "Pulse_EG")
        n_3hz = min(len(spo2_3hz), len(pulse_3hz))
        spo2_3hz = spo2_3hz[:n_3hz]
        pulse_3hz = pulse_3hz[:n_3hz]

        s_valid_3hz = np.isfinite(spo2_3hz) & (spo2_3hz >= spo2_min_valid) & (spo2_3hz <= spo2_max_valid)
        p_valid_3hz = np.isfinite(pulse_3hz) & (pulse_3hz >= pulse_min_valid) & (pulse_3hz <= pulse_max_valid)

        t_1hz, s_1hz, s_mask_1hz = causal_decimate_3hz_to_1hz(
            spo2_3hz, s_valid_3hz, mode=resampling_mode
        )
        _, p_1hz, p_mask_1hz = causal_decimate_3hz_to_1hz(
            pulse_3hz, p_valid_3hz, mode=resampling_mode
        )
        n_1hz = len(t_1hz)
        max_dur_s = float(n_1hz)

        anns = self.read_annotations_raw(raw_subject_id, max_signal_dur_s=max_dur_s)

        pos_canonical: list[CanonicalEvent] = []
        cm_canonical: list[CanonicalEvent] = []
        sub10_intervals: list[tuple[float, float]] = []
        n_clipped = 0

        for ev in anns:
            if ev.harmonized_role == "NON_RESPIRATORY":
                continue
            if ev.onset_seconds >= max_dur_s:
                continue
            clipped_end = min(ev.clipped_offset_seconds, max_dur_s)
            clipped_dur = clipped_end - ev.onset_seconds
            if clipped_dur <= 0.0:
                continue
            if ev.is_out_of_bounds:
                n_clipped += 1
            if clipped_dur < 10.0 - 1e-9:
                sub10_intervals.append((ev.onset_seconds, clipped_end))
                continue
            canon = CanonicalEvent(
                raw_event_type=ev.raw_event_name,
                canonical_event_type="HYPO" if ev.raw_event_name == "Hypopnea" else ev.raw_event_name,
                onset_abs_seconds=ev.onset_seconds,
                duration_seconds=clipped_dur,
                offset_abs_seconds=clipped_end,
                raw_sleep_stage="",
                canonical_sleep_stage="UNKNOWN",
                is_sub_10s=False,
            )
            if ev.harmonized_role == "OBSTRUCTIVE_POS":
                pos_canonical.append(canon)
            elif ev.harmonized_role == "CENTRAL_MIXED_MASK":
                cm_canonical.append(canon)

        pos_merged = merge_intervals([(e.onset_abs_seconds, e.offset_abs_seconds) for e in pos_canonical])
        cm_merged = merge_intervals([(e.onset_abs_seconds, e.offset_abs_seconds) for e in cm_canonical])
        sub10_merged = merge_intervals(sub10_intervals)

        pos_mask = _paint_intervals_1hz(0.0, n_1hz, pos_merged)
        cm_mask = _paint_intervals_1hz(0.0, n_1hz, cm_merged)
        sub10_mask = _paint_intervals_1hz(0.0, n_1hz, sub10_merged)

        cov30 = _causal_trailing_valid_frac(s_mask_1hz, window_len=30)
        cov_ok = (cov30 >= min_spo2_30s_cov) & (s_mask_1hz > 0.5)

        y_1hz = np.full(n_1hz, -1, dtype=np.int8)
        y_1hz[cov_ok & (~pos_mask) & (~cm_mask) & (~sub10_mask)] = 0
        y_1hz[cov_ok & pos_mask] = 1

        seg_ids = _compute_segment_ids(s_mask_1hz, max_gap_s=gap_reset_s)
        stage_codes = np.full(n_1hz, STAGE_TO_CODE["UNKNOWN"], dtype=np.int8)

        seq = CausalPatientSequence(
            patient_id=pid,
            t_abs_1hz=t_1hz,
            spo2_raw=s_1hz,
            spo2_mask=s_mask_1hz,
            hr_raw=p_1hz,
            hr_mask=p_mask_1hz,
            flow_mean_raw=None,
            flow_rms_raw=None,
            flow_mask=None,
            y_1hz=y_1hz,
            stage_code_1hz=stage_codes,
            segment_id_1hz=seg_ids,
            spo2_causal_30s_valid_frac=cov30,
            midnight_wrapped=False,
        )

        wav_hdr = self.read_wav_header(raw_subject_id) if include_wav_header else None
        return Apsaa1HzData(
            patient_id=pid,
            sequence=seq,
            obstructive_gt_events=pos_canonical,
            central_mixed_events=cm_canonical,
            all_annotations=anns,
            wav_header=wav_hdr,
            n_spo2_3hz=len(spo2_3hz),
            n_pulse_3hz=len(pulse_3hz),
            spo2_valid_pct_1hz=round(float(np.mean(s_mask_1hz) * 100.0), 4),
            pulse_valid_pct_1hz=round(float(np.mean(p_mask_1hz) * 100.0), 4),
            n_clipped_events=n_clipped,
            resampling_mode=resampling_mode,
        )
