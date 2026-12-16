"""Dedicated tests for bounded-memory streaming SpO2 CSV validation, seeking, and integrity."""

from __future__ import annotations

import hashlib
import os
import types
from pathlib import Path

import pytest

from somnisense_sim import (
    DEFAULT_MAX_CSV_BYTES,
    InvalidCsvError,
    MAX_DURATION_S,
    MISSING_CSV_TOKENS,
    SourceIntegrityError,
    SourceProvenance,
    Spo2CsvRow,
    Spo2CsvSource,
)


def test_valid_csv_and_missing_tokens_preserved_without_interpolation(tmp_path: Path) -> None:
    csv_path = tmp_path / "spo2.csv"
    content = (
        "t_rel_s,spo2_pct,hr_bpm\n"
        "0.0,98.5,72\n"
        "1.0,,71\n"
        "2.0,nan,70\n"
        "3.0,-,na\n"
        "4.0,NA,null\n"
        "5.0,none,\n"
        "6.5,95.25,68\n"
    )
    csv_path.write_text(content, encoding="utf-8", newline="")
    raw_sha = hashlib.sha256(csv_path.read_bytes()).hexdigest()

    src = Spo2CsvSource.open(csv_path, provenance=SourceProvenance.SYNTHETIC_FIXTURE, root_dir=tmp_path)
    meta = src.metadata
    assert meta.column_names == ("t_rel_s", "spo2_pct", "hr_bpm")
    assert meta.column_count == 3
    assert meta.row_count == 7
    assert meta.valid_spo2_count == 2
    assert meta.missing_spo2_count == 5
    assert meta.first_timestamp_s == 0.0
    assert meta.last_timestamp_s == 6.5
    assert meta.source.sha256 == raw_sha
    assert meta.source.source_label == "spo2.csv"
    assert str(tmp_path) not in meta.source.source_label

    rows = list(src.iter_rows())
    assert [r.spo2 for r in rows] == [98.5, None, None, None, None, None, 95.25]
    assert rows[3] == Spo2CsvRow(timestamp_s=3.0, spo2=None, extra_values=(None,))
    assert rows[0] == Spo2CsvRow(timestamp_s=0.0, spo2=98.5, extra_values=(72.0,))
    assert {"", "nan", "-", "na", "null", "none"}.issubset(MISSING_CSV_TOKENS)


@pytest.mark.parametrize(
    "bad_text",
    [
        "",                                       # empty file
        "\n\n",                                   # whitespace only
        "t_rel_s,spo2\n",                         # header only, zero data rows
        "0.0,98.0\n1.0,97.0\n",                   # missing non-numeric header
        ",spo2\n0.0,98.0\n",                      # empty header column
        "only_one_column\n0.0\n",                 # insufficient columns
        "t_rel_s,spo2\n0.0,98.0,70\n",            # too many columns in row
        "t_rel_s,spo2,hr\n0.0,98.0\n",            # too few columns in row
        "t_rel_s,spo2\n1.0,98.0\n1.0,97.0\n",     # duplicate timestamp
        "t_rel_s,spo2\n2.0,98.0\n1.0,97.0\n",     # decreasing timestamp
        "t_rel_s,spo2\n-0.1,98.0\n",              # negative timestamp
        "t_rel_s,spo2\nnan,98.0\n",               # NaN timestamp
        "t_rel_s,spo2\ninf,98.0\n",               # inf timestamp
        "t_rel_s,spo2\n-inf,98.0\n",              # -inf timestamp
        "t_rel_s,spo2\n0.0,inf\n",                # inf measurement
        "t_rel_s,spo2\n0.0,-inf\n",               # -inf measurement
        "t_rel_s,spo2\n0.0,bad_val\n",            # non-numeric measurement
        "t_rel_s,spo2\nabc,98.0\n",               # non-numeric timestamp
        f"t_rel_s,spo2\n{MAX_DURATION_S + 0.1},98.0\n",  # exceeds 172,800 s ceiling
    ],
)
def test_invalid_csv_formats_rejected(tmp_path: Path, bad_text: str) -> None:
    csv_path = tmp_path / "bad.csv"
    csv_path.write_text(bad_text, encoding="utf-8", newline="")
    with pytest.raises(InvalidCsvError):
        Spo2CsvSource.open(csv_path, provenance=SourceProvenance.SYNTHETIC_FIXTURE)


def test_invalid_utf8_and_size_bounds_rejected(tmp_path: Path) -> None:
    bad_utf8 = tmp_path / "bad_utf8.csv"
    bad_utf8.write_bytes(b"t_rel_s,spo2\n0.0,\xff\xfe\n")
    with pytest.raises(InvalidCsvError):
        Spo2CsvSource.open(bad_utf8, provenance=SourceProvenance.SYNTHETIC_FIXTURE)

    oversize = tmp_path / "oversize.csv"
    oversize.write_text("t_rel_s,spo2\n0.0,98.0\n1.0,97.0\n", encoding="utf-8")
    with pytest.raises(InvalidCsvError):
        Spo2CsvSource.open(oversize, provenance=SourceProvenance.SYNTHETIC_FIXTURE, max_bytes=16)
    with pytest.raises(ValueError):
        Spo2CsvSource.open(
            oversize,
            provenance=SourceProvenance.SYNTHETIC_FIXTURE,
            max_bytes=DEFAULT_MAX_CSV_BYTES + 1,
        )


def test_bounded_memory_streaming_windowing_and_seeking(tmp_path: Path) -> None:
    csv_path = tmp_path / "stream.csv"
    with open(csv_path, "w", encoding="utf-8", newline="") as fh:
        fh.write("t_rel_s,spo2\n")
        for sec in range(20):
            val = "" if 5 <= sec <= 8 else str(98 - (sec % 3))
            fh.write(f"{float(sec)},{val}\n")

    before_sha = hashlib.sha256(csv_path.read_bytes()).hexdigest()
    src = Spo2CsvSource.open(csv_path, provenance=SourceProvenance.REAL_RECORDING)

    # iter_rows returns a streaming generator, never materializing a list
    stream = src.iter_rows(start_s=2.0, end_s=10.0)
    assert isinstance(stream, types.GeneratorType)
    assert next(stream).timestamp_s == 2.0

    # read_window respects half-open [start_s, end_s) and max_rows bound
    w1 = src.read_window(4.0, 10.0)
    w2 = src.read_window(10.0, 14.0)
    assert [r.timestamp_s for r in w1] == [4.0, 5.0, 6.0, 7.0, 8.0, 9.0]
    assert [r.spo2 for r in w1[1:5]] == [None, None, None, None]
    assert [r.timestamp_s for r in w2] == [10.0, 11.0, 12.0, 13.0]

    with pytest.raises(InvalidCsvError):
        src.read_window(0.0, 10.0, max_rows=3)

    # Seek into missing interval preserves exact missing rows and allows deterministic re-seek
    seek_stream_1 = list(src.seek_to_time(6.0))
    assert src.cursor_time_s == 6.0
    assert seek_stream_1[0] == Spo2CsvRow(timestamp_s=6.0, spo2=None)
    seek_stream_2 = list(src.seek_to_time(6.0))
    assert seek_stream_1 == seek_stream_2

    # Source file remains completely unmodified
    assert hashlib.sha256(csv_path.read_bytes()).hexdigest() == before_sha


def test_csv_path_safety_and_post_open_change_detection(tmp_path: Path) -> None:
    with pytest.raises(SourceIntegrityError):
        Spo2CsvSource.open(tmp_path / "missing.csv", provenance=SourceProvenance.SYNTHETIC_FIXTURE)
    with pytest.raises(SourceIntegrityError):
        Spo2CsvSource.open(tmp_path, provenance=SourceProvenance.SYNTHETIC_FIXTURE)

    csv_path = tmp_path / "changed.csv"
    csv_path.write_text("t_rel_s,spo2\n0.0,98.0\n1.0,97.0\n", encoding="utf-8")
    link_path = tmp_path / "changed_link.csv"
    try:
        os.symlink(csv_path, link_path)
    except OSError:
        pass
    else:
        with pytest.raises(SourceIntegrityError):
            Spo2CsvSource.open(link_path, provenance=SourceProvenance.SYNTHETIC_FIXTURE, root_dir=tmp_path)

    src = Spo2CsvSource.open("changed.csv", provenance=SourceProvenance.SYNTHETIC_FIXTURE, root_dir=tmp_path)
    # Required time bounds must reject None cleanly with InvalidCsvError (even under python -O)
    with pytest.raises(InvalidCsvError):
        src.seek_to_time(None)  # type: ignore[arg-type]
    with pytest.raises(InvalidCsvError):
        src.read_window(None, 1.0)  # type: ignore[arg-type]
    with pytest.raises(InvalidCsvError):
        src.read_window(0.0, None)  # type: ignore[arg-type]

    csv_path.write_text("t_rel_s,spo2\n0.0,99.0\n", encoding="utf-8")
    with pytest.raises(SourceIntegrityError):
        list(src.iter_rows())
