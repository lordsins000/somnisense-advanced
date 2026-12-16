"""Bounded-memory, read-only streaming SpO2 CSV source reader."""

from __future__ import annotations

import csv
import io
import math
from dataclasses import dataclass
from pathlib import Path
from typing import Iterator

from somnisense_sim.config import MAX_DURATION_S
from somnisense_sim.integrity import (
    DEFAULT_MAX_CSV_BYTES,
    InvalidCsvError,
    SourceSnapshot,
    capture_source_snapshot,
    open_verified_binary,
    parse_finite_real,
    validate_max_bytes,
    validate_safe_source_path,
)
from somnisense_sim.provenance import SourceProvenance

MISSING_CSV_TOKENS = frozenset({"", "nan", "-", "na", "null", "none"})
DEFAULT_MAX_WINDOW_ROWS = 10_000


@dataclass(frozen=True)
class Spo2CsvRow:
    """One validated physiological CSV row with missing measurements preserved as None."""

    timestamp_s: float
    spo2: float | None
    extra_values: tuple[float | None, ...] = ()


@dataclass(frozen=True)
class CsvMetadata:
    """Summary metadata gathered in O(1) memory during streaming SpO2 CSV validation."""

    column_names: tuple[str, ...]
    column_count: int
    row_count: int
    valid_spo2_count: int
    missing_spo2_count: int
    first_timestamp_s: float
    last_timestamp_s: float
    source: SourceSnapshot


def _validate_required_time_bound(label: str, value: object) -> float:
    numeric = parse_finite_real(value, label, InvalidCsvError)
    if numeric < 0.0 or numeric > MAX_DURATION_S:
        raise InvalidCsvError(f"{label} must be finite and within [0, {MAX_DURATION_S}].")
    return numeric


def _validate_optional_time_bound(label: str, value: float | None) -> float | None:
    if value is None:
        return None
    return _validate_required_time_bound(label, value)


def _looks_numeric(token: str) -> bool:
    try:
        float(token.strip())
        return True
    except ValueError:
        return False


def _parse_measurement(token: str, col_idx: int, row_num: int) -> float | None:
    clean = token.strip()
    if clean.lower() in MISSING_CSV_TOKENS:
        return None
    try:
        val = float(clean)
    except ValueError as exc:
        raise InvalidCsvError(
            f"Invalid numeric measurement at row {row_num}, column {col_idx}: {clean!r}."
        ) from exc
    if not math.isfinite(val):
        raise InvalidCsvError(f"Non-finite measurement prohibited at row {row_num}, column {col_idx}.")
    return val


def _stream_validated_rows(
    resolved_path: Path,
    snapshot: SourceSnapshot,
    *,
    root_dir: Path | None = None,
    collect_header: list[str] | None = None,
) -> Iterator[Spo2CsvRow]:
    """Stream CSV rows in O(1) memory while validating UTF-8, header, schema, and timestamps."""
    with open_verified_binary(resolved_path, snapshot, root_dir=root_dir) as raw_fh:
        text_fh = io.TextIOWrapper(raw_fh, encoding="utf-8", errors="strict", newline="")
        try:
            reader = csv.reader(text_fh)
            try:
                header = next(reader, None)
            except (UnicodeDecodeError, csv.Error) as exc:
                raise InvalidCsvError("Malformed UTF-8 or CSV syntax in file header.") from exc

            if header is None or not header or all(not c.strip() for c in header):
                raise InvalidCsvError("SpO2 CSV is missing required header row.")
            clean_header = [c.strip() for c in header]
            if len(clean_header) < 2 or any(not col for col in clean_header):
                raise InvalidCsvError("SpO2 CSV header must contain at least 2 non-empty column names.")
            if _looks_numeric(clean_header[0]):
                raise InvalidCsvError("SpO2 CSV appears to be missing a non-numeric timestamp header.")

            if collect_header is not None:
                collect_header.extend(clean_header)

            n_cols = len(clean_header)
            prev_t = -math.inf
            row_count = 0
            while True:
                try:
                    raw_row = next(reader)
                except StopIteration:
                    break
                except (UnicodeDecodeError, csv.Error) as exc:
                    raise InvalidCsvError("Malformed UTF-8 or CSV content while streaming SpO2 rows.") from exc

                if not raw_row or all(not c.strip() for c in raw_row):
                    continue
                row_count += 1
                if len(raw_row) != n_cols:
                    raise InvalidCsvError(
                        f"CSV column count mismatch at row {row_count}: expected {n_cols}, got {len(raw_row)}."
                    )

                try:
                    t_rel = float(raw_row[0].strip())
                except ValueError as exc:
                    raise InvalidCsvError(f"Invalid numeric timestamp at CSV row {row_count}.") from exc
                if not math.isfinite(t_rel) or t_rel < 0.0 or t_rel <= prev_t:
                    raise InvalidCsvError(
                        f"SpO2 CSV timestamps must be finite, non-negative, and strictly increasing (row {row_count})."
                    )
                if t_rel > MAX_DURATION_S:
                    raise InvalidCsvError(
                        f"SpO2 CSV timestamp {t_rel} exceeds {MAX_DURATION_S:.0f}s maximum limit."
                    )
                prev_t = t_rel

                spo2_val = _parse_measurement(raw_row[1], 1, row_count)
                extra_vals = tuple(
                    _parse_measurement(tok, idx, row_count)
                    for idx, tok in enumerate(raw_row[2:], start=2)
                )
                yield Spo2CsvRow(timestamp_s=t_rel, spo2=spo2_val, extra_values=extra_vals)

            if row_count == 0:
                raise InvalidCsvError("SpO2 CSV contains header only with zero data rows.")
        finally:
            try:
                text_fh.detach()
            except ValueError:
                pass


class Spo2CsvSource:
    """Bounded-memory streaming accessor for timestamped SpO2 CSV recordings."""

    def __init__(
        self,
        resolved_path: Path,
        metadata: CsvMetadata,
        *,
        root_dir: Path | None = None,
    ) -> None:
        self._path = resolved_path
        self._root_dir = root_dir
        self._metadata = metadata
        self._cursor_time_s = 0.0

    @classmethod
    def open(
        cls,
        path: str | Path,
        *,
        provenance: SourceProvenance,
        root_dir: Path | None = None,
        max_bytes: int = DEFAULT_MAX_CSV_BYTES,
    ) -> Spo2CsvSource:
        """Validate path safety, capture SHA-256 snapshot, and stream-validate CSV without materializing rows."""
        allowed_max = validate_max_bytes(max_bytes, DEFAULT_MAX_CSV_BYTES)
        resolved, safe_label = validate_safe_source_path(path, root_dir=root_dir)
        snapshot = capture_source_snapshot(
            resolved,
            safe_label=safe_label,
            provenance=provenance,
            max_bytes=allowed_max,
            oversize_exc_type=InvalidCsvError,
        )

        header_cols: list[str] = []
        row_count = 0
        valid_count = 0
        missing_count = 0
        first_t = 0.0
        last_t = 0.0
        for row in _stream_validated_rows(resolved, snapshot, root_dir=root_dir, collect_header=header_cols):
            if row_count == 0:
                first_t = row.timestamp_s
            last_t = row.timestamp_s
            row_count += 1
            if row.spo2 is None:
                missing_count += 1
            else:
                valid_count += 1

        metadata = CsvMetadata(
            column_names=tuple(header_cols),
            column_count=len(header_cols),
            row_count=row_count,
            valid_spo2_count=valid_count,
            missing_spo2_count=missing_count,
            first_timestamp_s=first_t,
            last_timestamp_s=last_t,
            source=snapshot,
        )
        return cls(resolved, metadata, root_dir=root_dir)

    @property
    def metadata(self) -> CsvMetadata:
        return self._metadata

    @property
    def provenance(self) -> SourceProvenance:
        return self._metadata.source.provenance

    @property
    def cursor_time_s(self) -> float:
        return self._cursor_time_s

    def iter_rows(
        self,
        *,
        start_s: float | None = None,
        end_s: float | None = None,
    ) -> Iterator[Spo2CsvRow]:
        """Yield validated rows in `[start_s, end_s)` sequentially in O(1) memory."""
        s0 = _validate_optional_time_bound("start_s", start_s)
        s1 = _validate_optional_time_bound("end_s", end_s)
        if s0 is not None and s1 is not None and s1 < s0:
            raise InvalidCsvError(f"end_s ({s1}) must be >= start_s ({s0}).")

        stream = _stream_validated_rows(self._path, self._metadata.source, root_dir=self._root_dir)
        for row in stream:
            if s0 is not None and row.timestamp_s < s0:
                continue
            if s1 is not None and row.timestamp_s >= s1:
                break
            yield row

    def seek_to_time(self, target_s: float) -> Iterator[Spo2CsvRow]:
        """Set virtual CSV seek cursor to ``target_s`` and return a sequential stream from there.

        Strategy: O(1)-memory sequential rescan discarding timestamps ``< target_s``.
        No full-file index is retained in RAM.
        """
        validated = _validate_required_time_bound("target_s", target_s)
        self._cursor_time_s = validated
        return self.iter_rows(start_s=validated)

    def read_window(
        self,
        start_s: float,
        end_s: float,
        *,
        max_rows: int = DEFAULT_MAX_WINDOW_ROWS,
    ) -> tuple[Spo2CsvRow, ...]:
        """Return bounded rows in `[start_s, end_s)` up to ``max_rows`` without loading the full CSV."""
        if isinstance(max_rows, bool) or not isinstance(max_rows, int) or max_rows <= 0:
            raise ValueError("max_rows must be a positive integer.")
        s0 = _validate_required_time_bound("start_s", start_s)
        s1 = _validate_required_time_bound("end_s", end_s)
        if s1 < s0:
            raise InvalidCsvError(f"end_s ({s1}) must be >= start_s ({s0}).")
        collected: list[Spo2CsvRow] = []
        for row in self.iter_rows(start_s=s0, end_s=s1):
            if len(collected) >= max_rows:
                raise InvalidCsvError(
                    f"CSV window [{s0}, {s1}) exceeds max_rows ({max_rows}); use iter_rows()."
                )
            collected.append(row)
        return tuple(collected)
