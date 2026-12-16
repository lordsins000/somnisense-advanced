"""Independent streaming reader for ScienceDB 19070 V5 archives.

Implements read-only archive-member streaming via Python ``zipfile`` without
extracting the archive, without executing ``osa_data_eng.py``, and without
reusing any SOMNISENSE Basic code, scalers, imputers, or thresholds.
"""

from __future__ import annotations

import csv
import io
import json
import re
import struct
import zipfile
from dataclasses import dataclass, field
from pathlib import Path
from typing import Iterator, Optional, Sequence

import numpy as np

STAGE_CANONICAL_MAP: dict[str, str] = {
    "W": "W",
    "WAKE": "W",
    "N1": "N1",
    "N2": "N2",
    "N3": "N3",
    "R": "REM",
    "REM": "REM",
    "": "UNKNOWN",
}

MISSING_TOKENS: frozenset[str] = frozenset({"", "-", "nan", "null", "none", "na"})
_RECORDER_INDEX_RE = re.compile(r"_recorder(?:_(\d+))?\.wav$", re.IGNORECASE)


@dataclass(frozen=True)
class WavHeaderInfo:
    """Parsed RIFF/WAV header metadata."""

    member_name: str
    file_size_bytes: int
    valid_wav: bool
    audio_format_code: Optional[int]
    channels: Optional[int]
    sample_rate_hz: Optional[int]
    byte_rate: Optional[int]
    bits_per_sample: Optional[int]
    data_offset_bytes: int
    data_bytes: int
    duration_seconds: Optional[float]
    is_empty_audio: bool
    segment_index: Optional[int] = None
    error: Optional[str] = None


@dataclass(frozen=True)
class RecorderContinuityReport:
    """Index-order and segment-health report across segmented recorder WAV files.

    Note: Filename index completeness (``has_complete_segment_indices``) does NOT
    by itself prove temporal continuity across segment boundaries; boundary gaps,
    overlaps, or clock resets must be established via signal/envelope evidence.
    """

    segments: list[WavHeaderInfo]
    has_complete_segment_indices: bool
    temporal_continuity_status: str
    missing_indices: list[int]
    empty_segments: list[str]
    total_duration_seconds: float
    notes: list[str]


@dataclass(frozen=True)
class AffineClockModel:
    """Affine mapping ``t_reference = offset_seconds + rate * t_audio``."""

    offset_seconds: float
    rate: float
    r_squared: Optional[float] = None


@dataclass(frozen=True)
class TemporalCoverageSummary:
    """Recording coverage and overlap summary without zero-padding missing intervals."""

    psg_start_s: float
    psg_end_s: float
    psg_duration_s: float
    audio_start_s: Optional[float]
    audio_end_s: Optional[float]
    audio_duration_s: float
    overlap_start_s: Optional[float]
    overlap_end_s: Optional[float]
    overlap_duration_s: float
    uncovered_psg_duration_s: float
    is_partial_coverage: bool


@dataclass(frozen=True)
class CanonicalEvent:
    """Canonical respiratory event preserving raw fields for traceability."""

    raw_event_type: str
    canonical_event_type: str
    onset_abs_seconds: float
    duration_seconds: float
    offset_abs_seconds: float
    raw_sleep_stage: str
    canonical_sleep_stage: str
    is_sub_10s: bool


@dataclass(frozen=True)
class CanonicalSleepEpoch:
    """Canonical 30-second sleep-stage epoch preserving raw labels."""

    epoch_index: int
    abs_seconds: float
    raw_stage: str
    canonical_stage: str


@dataclass(frozen=True)
class AnnotationBundle:
    """Parsed JSON respiratory events and awake intervals."""

    record_start_abs_seconds: float
    awake_intervals_abs: list[tuple[float, float]]
    events: list[CanonicalEvent]
    used_evnet_start_typo: int
    malformed_events: int


@dataclass(frozen=True)
class PhysiologicalSeries:
    """Parsed 1 Hz / 2 Hz physiological signal with explicit NaN missingness."""

    role: str
    relative_seconds: np.ndarray
    absolute_seconds: np.ndarray
    values: np.ndarray
    missing_count: int
    non_monotonic_count: int
    gap_count: int
    overlap_count: int


@dataclass(frozen=True)
class PatientRecordSummary:
    """Modality availability and metadata summary for one patient."""

    patient_id: str
    phone_wav: Optional[WavHeaderInfo]
    recorder_continuity: Optional[RecorderContinuityReport]
    spo2_present: bool
    hr_present: bool
    airflow_present: bool
    sleep_stage_present: bool
    annotations_present: bool
    extra_notes: list[str] = field(default_factory=list)


def normalize_sleep_stage(raw_stage: str) -> str:
    """Normalize raw sleep-stage labels (e.g. ``'R' -> 'REM'``, ``'' -> 'UNKNOWN'``)."""
    cleaned = raw_stage.strip().upper()
    return STAGE_CANONICAL_MAP.get(cleaned, f"UNKNOWN_{cleaned}" if cleaned else "UNKNOWN")


def parse_hms_to_seconds(ts_str: str) -> float:
    """Parse ``hh:mm:ss(.ms)`` string into seconds without calendar-date assumptions."""
    s = ts_str.strip()
    parts = s.split(":")
    if len(parts) != 3:
        raise ValueError(f"Expected hh:mm:ss(.ms) timestamp, got {ts_str!r}")
    hours = int(parts[0])
    minutes = int(parts[1])
    seconds = float(parts[2])
    if minutes < 0 or minutes >= 60 or seconds < 0 or seconds >= 60:
        raise ValueError(f"Out-of-range minute/second in timestamp {ts_str!r}")
    return hours * 3600.0 + minutes * 60.0 + seconds


def unwrap_clock_seconds(raw_clock_seconds: Sequence[float]) -> np.ndarray:
    """Unwrap 24-hour clock seconds monotonically across midnight rollovers."""
    if len(raw_clock_seconds) == 0:
        return np.array([], dtype=np.float64)
    arr = np.asarray(raw_clock_seconds, dtype=np.float64).copy()
    offset = 0.0
    prev = arr[0]
    for idx in range(1, len(arr)):
        cur = arr[idx]
        # Detect midnight wrap (e.g. 86399 -> 0)
        if cur + offset < prev - 43200.0:
            offset += 86400.0
        arr[idx] = cur + offset
        prev = arr[idx]
    return arr


def detect_timestamp_gaps_and_overlaps(
    timestamps_s: np.ndarray,
    expected_dt_s: float,
    tol_s: float = 1e-3,
) -> tuple[int, int, int]:
    """Return ``(non_monotonic_count, gap_count, overlap_count)`` for a time vector."""
    if len(timestamps_s) < 2:
        return (0, 0, 0)
    diffs = np.diff(timestamps_s)
    non_monotonic = int(np.sum(diffs <= 0.0 + tol_s))
    overlaps = int(np.sum(diffs < -tol_s))
    gaps = int(np.sum(diffs > expected_dt_s + tol_s))
    return (non_monotonic, gaps, overlaps)


def parse_wav_header_bytes(
    head: bytes,
    member_name: str,
    file_size_bytes: int,
    segment_index: Optional[int] = None,
) -> WavHeaderInfo:
    """Parse RIFF/fmt/data chunks from bounded leading bytes of a WAV file."""
    if len(head) < 12 or head[0:4] != b"RIFF" or head[8:12] != b"WAVE":
        return WavHeaderInfo(
            member_name=member_name,
            file_size_bytes=file_size_bytes,
            valid_wav=False,
            audio_format_code=None,
            channels=None,
            sample_rate_hz=None,
            byte_rate=None,
            bits_per_sample=None,
            data_offset_bytes=0,
            data_bytes=0,
            duration_seconds=None,
            is_empty_audio=True,
            segment_index=segment_index,
            error="Invalid RIFF/WAVE header",
        )

    pos = 12
    fmt_vals: Optional[tuple[int, int, int, int, int, int]] = None
    data_bytes: Optional[int] = None
    data_offset = 0

    while pos + 8 <= len(head):
        chunk_id = head[pos : pos + 4]
        chunk_size = struct.unpack("<I", head[pos + 4 : pos + 8])[0]
        pos += 8
        if chunk_id == b"fmt " and pos + 16 <= len(head):
            fmt_vals = struct.unpack("<HHIIHH", head[pos : pos + 16])
        elif chunk_id == b"data":
            data_bytes = chunk_size
            data_offset = pos
            break
        pos += chunk_size + (chunk_size % 2)

    if fmt_vals is None:
        return WavHeaderInfo(
            member_name=member_name,
            file_size_bytes=file_size_bytes,
            valid_wav=False,
            audio_format_code=None,
            channels=None,
            sample_rate_hz=None,
            byte_rate=None,
            bits_per_sample=None,
            data_offset_bytes=0,
            data_bytes=0,
            duration_seconds=None,
            is_empty_audio=True,
            segment_index=segment_index,
            error="Missing fmt chunk",
        )

    audio_fmt, channels, sr, byte_rate, _, bps = fmt_vals
    resolved_data = data_bytes if data_bytes is not None else max(0, file_size_bytes - pos)
    duration_s = round(resolved_data / byte_rate, 6) if byte_rate > 0 else None
    is_empty = resolved_data == 0 or (duration_s is not None and duration_s <= 0.0)

    return WavHeaderInfo(
        member_name=member_name,
        file_size_bytes=file_size_bytes,
        valid_wav=True,
        audio_format_code=audio_fmt,
        channels=channels,
        sample_rate_hz=sr,
        byte_rate=byte_rate,
        bits_per_sample=bps,
        data_offset_bytes=data_offset,
        data_bytes=resolved_data,
        duration_seconds=duration_s,
        is_empty_audio=is_empty,
        segment_index=segment_index,
    )


def extract_recorder_segment_index(member_name: str) -> Optional[int]:
    """Extract 1-based segment index from ``*_recorder.wav`` or ``*_recorder_N.wav``."""
    m = _RECORDER_INDEX_RE.search(member_name)
    if not m:
        return None
    return int(m.group(1)) if m.group(1) is not None else 1


def assess_recorder_continuity(
    segments: Sequence[WavHeaderInfo],
    short_trailing_threshold_s: float = 5.0,
) -> RecorderContinuityReport:
    """Order recorder segments and check index completeness without assuming clock sync."""
    ordered = sorted(
        segments,
        key=lambda s: (s.segment_index if s.segment_index is not None else 0, s.member_name),
    )
    indices = [s.segment_index for s in ordered if s.segment_index is not None]
    missing_indices: list[int] = []
    if indices:
        expected = list(range(1, max(indices) + 1))
        missing_indices = [idx for idx in expected if idx not in indices]

    empty_segs = [s.member_name for s in ordered if s.is_empty_audio or not s.valid_wav]
    notes: list[str] = []
    for s in ordered:
        if s.valid_wav and s.duration_seconds is not None and 0.0 < s.duration_seconds < short_trailing_threshold_s:
            notes.append(f"Short segment {Path(s.member_name).name}: {s.duration_seconds:.3f}s")
    if missing_indices:
        notes.append(f"Missing segment indices: {missing_indices}")
    if empty_segs:
        notes.append(f"Empty/invalid segments: {len(empty_segs)}")

    has_complete_indices = len(ordered) > 0 and len(missing_indices) == 0 and len(empty_segs) == 0
    if not ordered:
        status = "NO_SEGMENTS"
    elif empty_segs or missing_indices:
        status = "INCOMPLETE_OR_EMPTY_SEGMENTS"
    elif len(ordered) == 1:
        status = "SINGLE_SEGMENT"
    else:
        status = "FILENAME_ORDERED_TEMPORAL_UNVERIFIED"
    total_dur = sum(s.duration_seconds or 0.0 for s in ordered if s.valid_wav)

    return RecorderContinuityReport(
        segments=ordered,
        has_complete_segment_indices=has_complete_indices,
        temporal_continuity_status=status,
        missing_indices=missing_indices,
        empty_segments=empty_segs,
        total_duration_seconds=round(total_dur, 6),
        notes=notes,
    )


def compute_temporal_coverage(
    psg_start_s: float,
    psg_end_s: float,
    audio_start_s: Optional[float],
    audio_duration_s: float,
    clock_model: Optional[AffineClockModel] = None,
) -> TemporalCoverageSummary:
    """Compute PSG vs. audio temporal overlap without zero-padding missing intervals."""
    psg_dur = max(0.0, psg_end_s - psg_start_s)
    if audio_start_s is None or audio_duration_s <= 0.0:
        return TemporalCoverageSummary(
            psg_start_s=psg_start_s,
            psg_end_s=psg_end_s,
            psg_duration_s=psg_dur,
            audio_start_s=None,
            audio_end_s=None,
            audio_duration_s=0.0,
            overlap_start_s=None,
            overlap_end_s=None,
            overlap_duration_s=0.0,
            uncovered_psg_duration_s=psg_dur,
            is_partial_coverage=True,
        )

    if clock_model is not None:
        mapped_start = clock_model.offset_seconds + clock_model.rate * audio_start_s
        mapped_end = clock_model.offset_seconds + clock_model.rate * (audio_start_s + audio_duration_s)
    else:
        mapped_start = audio_start_s
        mapped_end = audio_start_s + audio_duration_s

    ov_start = max(psg_start_s, mapped_start)
    ov_end = min(psg_end_s, mapped_end)
    ov_dur = max(0.0, ov_end - ov_start)
    uncovered = max(0.0, psg_dur - ov_dur)

    return TemporalCoverageSummary(
        psg_start_s=psg_start_s,
        psg_end_s=psg_end_s,
        psg_duration_s=round(psg_dur, 3),
        audio_start_s=round(mapped_start, 3),
        audio_end_s=round(mapped_end, 3),
        audio_duration_s=round(max(0.0, mapped_end - mapped_start), 3),
        overlap_start_s=round(ov_start, 3) if ov_dur > 0 else None,
        overlap_end_s=round(ov_end, 3) if ov_dur > 0 else None,
        overlap_duration_s=round(ov_dur, 3),
        uncovered_psg_duration_s=round(uncovered, 3),
        is_partial_coverage=(uncovered > 1.0),
    )


def parse_annotation_json_bytes(raw_bytes: bytes) -> AnnotationBundle:
    """Defensively parse ScienceDB 19070 JSON annotations (handling ``evnet_start``)."""
    obj = json.loads(raw_bytes.decode("utf-8-sig"))
    if not isinstance(obj, dict) or "record_start" not in obj:
        raise ValueError("Annotation JSON must be a dict containing 'record_start'")

    record_start = float(obj["record_start"])
    awake_intervals: list[tuple[float, float]] = []
    for pair in obj.get("awake_intervals", []):
        if isinstance(pair, (list, tuple)) and len(pair) == 2:
            awake_intervals.append((float(pair[0]), float(pair[1])))

    events: list[CanonicalEvent] = []
    typo_count = 0
    malformed = 0

    for item in obj.get("events", []):
        if not isinstance(item, dict):
            malformed += 1
            continue
        if "evnet_start" in item:
            start_val = float(item["evnet_start"])
            typo_count += 1
        elif "event_start" in item:
            start_val = float(item["event_start"])
        else:
            malformed += 1
            continue

        if "event_duration" not in item or "event_type" not in item:
            malformed += 1
            continue

        dur = float(item["event_duration"])
        raw_type = str(item["event_type"]).strip()
        canon_type = raw_type.upper()
        raw_stage = str(item.get("sleep_stage", "")).strip()
        canon_stage = normalize_sleep_stage(raw_stage)

        events.append(
            CanonicalEvent(
                raw_event_type=raw_type,
                canonical_event_type=canon_type,
                onset_abs_seconds=start_val,
                duration_seconds=dur,
                offset_abs_seconds=round(start_val + dur, 6),
                raw_sleep_stage=raw_stage,
                canonical_sleep_stage=canon_stage,
                is_sub_10s=dur < 10.0,
            )
        )

    return AnnotationBundle(
        record_start_abs_seconds=record_start,
        awake_intervals_abs=awake_intervals,
        events=events,
        used_evnet_start_typo=typo_count,
        malformed_events=malformed,
    )


def parse_physiological_csv_bytes(
    raw_bytes: bytes,
    role: str,
    expected_dt_s: float = 1.0,
) -> PhysiologicalSeries:
    """Parse SpO2/HR/Flow_DR CSVs without replacing missing tokens (e.g. ``'-'``) with zeros."""
    text = raw_bytes.decode("utf-8-sig", errors="replace")
    reader = csv.reader(io.StringIO(text))
    header = next(reader, None)
    if header is None or len(header) < 3:
        raise ValueError(f"Invalid physiological CSV header for role={role}: {header!r}")

    rel_list: list[float] = []
    abs_raw_list: list[float] = []
    vals: list[float] = []
    missing_count = 0

    for row in reader:
        if len(row) < 3:
            continue
        rel_list.append(parse_hms_to_seconds(row[0]))
        abs_raw_list.append(parse_hms_to_seconds(row[1]))
        raw_val = row[2].strip()
        if raw_val.lower() in MISSING_TOKENS:
            vals.append(np.nan)
            missing_count += 1
        else:
            vals.append(float(raw_val))

    rel_arr = np.asarray(rel_list, dtype=np.float64)
    abs_arr = unwrap_clock_seconds(abs_raw_list)
    val_arr = np.asarray(vals, dtype=np.float64)
    non_mono, gaps, overlaps = detect_timestamp_gaps_and_overlaps(rel_arr, expected_dt_s=expected_dt_s)

    return PhysiologicalSeries(
        role=role,
        relative_seconds=rel_arr,
        absolute_seconds=abs_arr,
        values=val_arr,
        missing_count=missing_count,
        non_monotonic_count=non_mono,
        gap_count=gaps,
        overlap_count=overlaps,
    )


def parse_sleep_stage_csv_bytes(raw_bytes: bytes) -> list[CanonicalSleepEpoch]:
    """Parse 30-second sleep-stage CSV preserving raw labels and normalizing ``R -> REM``."""
    text = raw_bytes.decode("utf-8-sig", errors="replace")
    reader = csv.reader(io.StringIO(text))
    header = next(reader, None)
    if header is None or len(header) < 3:
        raise ValueError(f"Invalid sleep-stage CSV header: {header!r}")

    epochs: list[CanonicalSleepEpoch] = []
    raw_abs: list[float] = []
    raw_rows: list[tuple[int, str]] = []
    for row in reader:
        if len(row) < 3:
            continue
        epoch_idx = int(row[0].strip())
        raw_abs.append(parse_hms_to_seconds(row[1]))
        raw_rows.append((epoch_idx, row[2].strip()))

    unwrapped = unwrap_clock_seconds(raw_abs)
    for (epoch_idx, raw_stage), abs_s in zip(raw_rows, unwrapped):
        epochs.append(
            CanonicalSleepEpoch(
                epoch_index=epoch_idx,
                abs_seconds=float(abs_s),
                raw_stage=raw_stage,
                canonical_stage=normalize_sleep_stage(raw_stage),
            )
        )
    return epochs


def unwrap_psg_minus_record_start(psg_start_abs_s: float, record_start_abs_s: float) -> tuple[float, bool]:
    """Compute unwrapped ``psg_start - record_start`` in seconds, handling midnight rollover.

    When ``record_start`` occurs before midnight (e.g. ~21:00–23:59) and PSG begins
    after midnight (``00:xx:xx``), raw ``psg_start - record_start`` is negative and
    must be unwrapped by adding ``86400.0`` seconds.
    """
    delta = float(psg_start_abs_s) - float(record_start_abs_s)
    if delta < 0.0:
        return delta + 86400.0, True
    return delta, False


def classify_phase3e_alignment(
    *,
    has_phone: bool,
    has_recorder: bool,
    combined_coverage_ratio: float,
    dual_audio_evaluable: bool,
    dual_audio_mean_r: Optional[float],
    dual_audio_lag_spread_s: Optional[float],
    has_verified_sample_zero_timestamp: bool = False,
    flow_mean_r: Optional[float] = None,
    flow_lag_spread_s: Optional[float] = None,
) -> str:
    """Classify a patient's absolute audio-to-PSG alignment readiness for Phase 3E.

    Relative smartphone-to-recorder correlation alone never qualifies a recording
    as ``ABSOLUTE_AUDIO_PSG_ALIGNMENT_VERIFIED``.
    """
    if has_verified_sample_zero_timestamp or (
        flow_mean_r is not None
        and flow_mean_r >= 0.60
        and flow_lag_spread_s is not None
        and flow_lag_spread_s <= 2.0
    ):
        return "ABSOLUTE_AUDIO_PSG_ALIGNMENT_VERIFIED"

    if dual_audio_evaluable and dual_audio_mean_r is not None and dual_audio_mean_r < 0.25:
        return "ALIGNMENT_AMBIGUOUS"

    if not has_phone or not has_recorder or combined_coverage_ratio < 0.90:
        return "PARTIAL_AUDIO_COVERAGE"

    if (
        dual_audio_mean_r is not None
        and dual_audio_mean_r >= 0.40
        and dual_audio_lag_spread_s is not None
        and dual_audio_lag_spread_s <= 5.0
    ):
        return "METADATA_ANCHORED_WITH_QUANTIFIED_UNCERTAINTY"

    if dual_audio_mean_r is not None and dual_audio_mean_r >= 0.25:
        return "RELATIVE_AUDIO_ALIGNMENT_ONLY"

    return "ABSOLUTE_ALIGNMENT_UNRESOLVED"


class ScienceDB19070Reader:
    """Streaming read-only reader for ``ScienceDB_19070.zip``."""

    def __init__(self, zip_path: Path | str) -> None:
        self.zip_path = Path(zip_path)
        if not self.zip_path.exists():
            raise FileNotFoundError(f"Archive not found: {self.zip_path}")

    def _patient_members(self, zf: zipfile.ZipFile, raw_patient_id: str) -> dict[str, list[zipfile.ZipInfo]]:
        prefix = f"Data/{raw_patient_id}/"
        grouped: dict[str, list[zipfile.ZipInfo]] = {
            "phone_wav": [],
            "recorder_wav": [],
            "spo2": [],
            "hr": [],
            "airflow": [],
            "sleep_stage": [],
            "annotation": [],
        }
        for info in zf.infolist():
            if info.is_dir():
                continue
            fn = info.filename.replace("\\", "/")
            if not fn.startswith(prefix):
                continue
            low = Path(fn).name.lower()
            if low.endswith("_phone.wav"):
                grouped["phone_wav"].append(info)
            elif "_recorder" in low and low.endswith(".wav"):
                grouped["recorder_wav"].append(info)
            elif low.endswith("_spo2.csv"):
                grouped["spo2"].append(info)
            elif low.endswith("_hr.csv"):
                grouped["hr"].append(info)
            elif low.endswith("_flow_dr.csv"):
                grouped["airflow"].append(info)
            elif low.endswith("_sleep_stage.csv"):
                grouped["sleep_stage"].append(info)
            elif low.endswith("_annotation.json"):
                grouped["annotation"].append(info)
        return grouped

    def summarize_patient(self, raw_patient_id: str, output_patient_id: str) -> PatientRecordSummary:
        """Read patient metadata and WAV headers via bounded ZIP reads."""
        with zipfile.ZipFile(self.zip_path, "r") as zf:
            members = self._patient_members(zf, raw_patient_id)

            phone_info: Optional[WavHeaderInfo] = None
            if members["phone_wav"]:
                m = members["phone_wav"][0]
                head = zf.open(m, "r").read(65536)
                phone_info = parse_wav_header_bytes(head, m.filename, m.file_size)

            rec_cont: Optional[RecorderContinuityReport] = None
            if members["recorder_wav"]:
                seg_infos: list[WavHeaderInfo] = []
                for m in members["recorder_wav"]:
                    head = zf.open(m, "r").read(65536)
                    idx = extract_recorder_segment_index(m.filename)
                    seg_infos.append(parse_wav_header_bytes(head, m.filename, m.file_size, segment_index=idx))
                rec_cont = assess_recorder_continuity(seg_infos)

            return PatientRecordSummary(
                patient_id=output_patient_id,
                phone_wav=phone_info,
                recorder_continuity=rec_cont,
                spo2_present=len(members["spo2"]) > 0,
                hr_present=len(members["hr"]) > 0,
                airflow_present=len(members["airflow"]) > 0,
                sleep_stage_present=len(members["sleep_stage"]) > 0,
                annotations_present=len(members["annotation"]) > 0,
            )

    def read_annotations(self, raw_patient_id: str) -> Optional[AnnotationBundle]:
        with zipfile.ZipFile(self.zip_path, "r") as zf:
            members = self._patient_members(zf, raw_patient_id)
            if not members["annotation"]:
                return None
            return parse_annotation_json_bytes(zf.open(members["annotation"][0], "r").read())

    def read_physiological(self, raw_patient_id: str, role: str) -> Optional[PhysiologicalSeries]:
        expected_dt = 0.5 if role == "airflow" else 1.0
        with zipfile.ZipFile(self.zip_path, "r") as zf:
            members = self._patient_members(zf, raw_patient_id)
            if not members.get(role):
                return None
            return parse_physiological_csv_bytes(
                zf.open(members[role][0], "r").read(),
                role=role,
                expected_dt_s=expected_dt,
            )

    def read_sleep_stages(self, raw_patient_id: str) -> Optional[list[CanonicalSleepEpoch]]:
        with zipfile.ZipFile(self.zip_path, "r") as zf:
            members = self._patient_members(zf, raw_patient_id)
            if not members["sleep_stage"]:
                return None
            return parse_sleep_stage_csv_bytes(zf.open(members["sleep_stage"][0], "r").read())

    def iter_wav_chunks(
        self,
        member_name: str,
        chunk_seconds: float = 30.0,
    ) -> Iterator[np.ndarray]:
        """Stream 16-bit PCM WAV audio in bounded chunks without full-file RAM allocation."""
        with zipfile.ZipFile(self.zip_path, "r") as zf:
            info = zf.getinfo(member_name)
            with zf.open(info, "r") as f:
                head = f.read(65536)
            hdr = parse_wav_header_bytes(head, member_name, info.file_size)
            if not hdr.valid_wav or hdr.sample_rate_hz is None or hdr.channels is None or hdr.bits_per_sample != 16:
                raise ValueError(f"Unsupported WAV format for chunk streaming: {hdr}")
            if hdr.is_empty_audio:
                return

            bytes_per_frame = hdr.channels * 2
            chunk_bytes = max(bytes_per_frame, int(chunk_seconds * hdr.sample_rate_hz) * bytes_per_frame)

            with zf.open(info, "r") as f:
                f.read(hdr.data_offset_bytes)
                remaining = hdr.data_bytes
                while remaining > 0:
                    to_read = min(chunk_bytes, remaining)
                    raw = f.read(to_read)
                    if not raw:
                        break
                    usable = (len(raw) // bytes_per_frame) * bytes_per_frame
                    if usable > 0:
                        arr = np.frombuffer(raw[:usable], dtype="<i2")
                        if hdr.channels > 1:
                            arr = arr.reshape(-1, hdr.channels)
                        yield arr
                    remaining -= len(raw)
