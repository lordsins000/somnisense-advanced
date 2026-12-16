"""Read-only source path safety, integrity snapshots, and M1-C2 signal exceptions."""

from __future__ import annotations

import hashlib
import os
import stat
from contextlib import contextmanager
from dataclasses import dataclass
import math
from pathlib import Path, PurePosixPath
from typing import BinaryIO, Callable, Iterator

from somnisense_sim.errors import SimulatorError
from somnisense_sim.provenance import SourceProvenance

DEFAULT_MAX_WAV_BYTES = 2_147_483_648  # matches somnisense.storage.max-audio-bytes / ServiceSettings
DEFAULT_MAX_CSV_BYTES = 536_870_912    # matches somnisense.storage.max-text-asset-bytes / ServiceSettings
HASH_CHUNK_BYTES = 65_536
_FORBIDDEN_SCHEMES = ("file:", "http:", "https:", "s3:", "ftp:")


class SignalSourceError(SimulatorError):
    """Base error for M1-C2 signal loading, validation, and integrity checks."""


class SourceIntegrityError(SignalSourceError):
    """Source path is unsafe, missing, unreadable, truncated, or modified after inspection."""


class InvalidWavError(SignalSourceError):
    """WAV recording failed container, PCM16 parameter, duration, or size validation."""


class InvalidCsvError(SignalSourceError):
    """SpO2 CSV recording failed encoding, schema, timestamp, value, or size validation."""


class UnavailableModalityError(SignalSourceError):
    """Requested signal modality is not attached to the playback session."""


@dataclass(frozen=True)
class SourceSnapshot:
    """Observed metadata and streamed SHA-256 digest captured from a local source file.

    Note: Checks detect size, mtime_ns, and inode changes between inspection and reads
    plus unexpected EOF truncation during reads. They do not lock files at the OS level
    or guarantee hardware/storage immutability for ordinary local files.
    """

    source_label: str
    provenance: SourceProvenance
    file_size_bytes: int
    mtime_ns: int
    sha256: str
    device_id: int
    inode: int


def _is_link_or_junction(path: Path) -> bool:
    try:
        if path.is_symlink():
            return True
    except OSError:
        return True
    if hasattr(os.path, "isjunction"):
        try:
            if os.path.isjunction(path):
                return True
        except OSError:
            return True
    return False


def validate_safe_source_path(path: str | Path, *, root_dir: Path | None = None) -> tuple[Path, str]:
    """Validate a local regular source file safely and return (resolved_path, safe_label).

    Absolute local paths are never returned in ``safe_label``.
    """
    if isinstance(path, bool) or not isinstance(path, (str, Path)):
        raise SourceIntegrityError("Source path must be a non-empty filesystem path.")
    raw_str = str(path)
    if not raw_str or raw_str.strip() != raw_str or "\x00" in raw_str:
        raise SourceIntegrityError("Source path is empty or contains invalid characters.")

    if root_dir is not None:
        if not isinstance(root_dir, Path):
            raise SourceIntegrityError("root_dir must be a pathlib.Path when provided.")
        if _is_link_or_junction(root_dir):
            raise SourceIntegrityError("Configured root directory must not be a symlink or junction.")
        try:
            resolved_root = root_dir.resolve(strict=True)
        except OSError as exc:
            raise SourceIntegrityError("Configured root directory is unavailable.") from exc
        if not resolved_root.is_dir():
            raise SourceIntegrityError("Configured root path must be a directory.")

        if isinstance(path, str):
            low = raw_str.lower()
            if (
                raw_str.startswith(("/", "\\"))
                or ":" in raw_str
                or "\\" in raw_str
                or ".." in raw_str
                or any(low.startswith(s) for s in _FORBIDDEN_SCHEMES)
            ):
                raise SourceIntegrityError("Relative logical key is required when root_dir is enforced.")
            rel_posix = PurePosixPath(raw_str)
        else:
            if ".." in path.parts:
                raise SourceIntegrityError("Source path must not contain parent traversal ('..').")
            if path.is_absolute():
                rel_path: Path | None = None
                for base in (root_dir, resolved_root):
                    try:
                        rel_path = path.relative_to(base)
                        break
                    except ValueError:
                        continue
                if rel_path is None:
                    raise SourceIntegrityError("Source path escapes configured root directory.")
                rel_posix = PurePosixPath(*rel_path.parts)
            else:
                if path.drive or path.root:
                    raise SourceIntegrityError("Drive-relative or rooted paths are prohibited under root_dir.")
                rel_posix = PurePosixPath(*path.parts)

        if (
            not rel_posix.parts
            or rel_posix.is_absolute()
            or any(p in ("", ".", "..") or "\\" in p or ":" in p for p in rel_posix.parts)
        ):
            raise SourceIntegrityError("Source key contains invalid path segments.")
        if ".staging" in rel_posix.parts:
            raise SourceIntegrityError("Access to .staging paths is forbidden.")

        cur = resolved_root
        for part in rel_posix.parts:
            cur = cur / part
            if _is_link_or_junction(cur):
                raise SourceIntegrityError("Symlinks and NTFS junctions are prohibited in source paths.")

        candidate = cur
        safe_label = rel_posix.as_posix()
    else:
        candidate = Path(path)
        if _is_link_or_junction(candidate):
            raise SourceIntegrityError("Symlinks and NTFS junctions are prohibited in source paths.")
        for parent in candidate.parents:
            if _is_link_or_junction(parent):
                raise SourceIntegrityError("Symlinked or junction parent directories are prohibited.")
        safe_label = candidate.name or "source"

    try:
        lstat_res = os.lstat(candidate)
    except FileNotFoundError as exc:
        raise SourceIntegrityError(f"Source file does not exist: {safe_label}.") from exc
    except OSError as exc:
        raise SourceIntegrityError(f"Unable to inspect source file: {safe_label}.") from exc

    if stat.S_ISLNK(lstat_res.st_mode):
        raise SourceIntegrityError("Symlinks are prohibited in source paths.")
    if stat.S_ISDIR(lstat_res.st_mode):
        raise SourceIntegrityError(f"Expected a regular file but received a directory: {safe_label}.")
    if not stat.S_ISREG(lstat_res.st_mode):
        raise SourceIntegrityError(f"Source path must reference a regular file: {safe_label}.")

    try:
        resolved = candidate.resolve(strict=True)
    except OSError as exc:
        raise SourceIntegrityError(f"Unable to resolve source file: {safe_label}.") from exc

    if root_dir is not None:
        try:
            resolved.relative_to(root_dir.resolve(strict=True))
        except ValueError as exc:
            raise SourceIntegrityError("Resolved source file escapes root directory.") from exc

    return resolved, safe_label


def validate_max_bytes(max_bytes: int, default_limit: int) -> int:
    if isinstance(max_bytes, bool) or not isinstance(max_bytes, int) or max_bytes <= 0:
        raise ValueError("max_bytes must be a positive integer.")
    if max_bytes > default_limit:
        raise ValueError(f"max_bytes ({max_bytes}) exceeds configured limit ({default_limit}).")
    return max_bytes


def parse_finite_real(
    value: object,
    label: str,
    exc_type: type[SignalSourceError] | Callable[[str], Exception],
) -> float:
    """Validate finite real int/float excluding bool and huge-int float OverflowError."""
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise exc_type(f"{label} must be a finite real number.")
    try:
        numeric = float(value)
    except OverflowError as exc:
        raise exc_type(f"{label} must be finite.") from exc
    if not math.isfinite(numeric):
        raise exc_type(f"{label} must be finite.")
    return 0.0 if numeric == 0.0 else numeric


def capture_source_snapshot(
    resolved_path: Path,
    *,
    safe_label: str,
    provenance: SourceProvenance,
    max_bytes: int,
    oversize_exc_type: type[SignalSourceError],
) -> SourceSnapshot:
    """Open file read-only, check size limits, and stream SHA-256 in 64 KiB chunks."""
    if not isinstance(provenance, SourceProvenance):
        raise ValueError("provenance must be a SourceProvenance value.")
    try:
        with open(resolved_path, "rb") as fh:
            st_before = os.fstat(fh.fileno())
            if not stat.S_ISREG(st_before.st_mode):
                raise SourceIntegrityError(f"Source is not a regular file: {safe_label}.")
            file_size = st_before.st_size
            if file_size <= 0 or file_size > max_bytes:
                raise oversize_exc_type(
                    f"Source file {safe_label} size ({file_size} bytes) is outside allowed bounds (1..{max_bytes})."
                )
            hasher = hashlib.sha256()
            total_read = 0
            while True:
                chunk = fh.read(HASH_CHUNK_BYTES)
                if not chunk:
                    break
                total_read += len(chunk)
                if total_read > max_bytes:
                    raise oversize_exc_type(f"Source file {safe_label} grew beyond allowed byte limit during read.")
                hasher.update(chunk)
            st_after = os.fstat(fh.fileno())
            if (
                total_read != st_before.st_size
                or st_after.st_size != st_before.st_size
                or st_after.st_mtime_ns != st_before.st_mtime_ns
            ):
                raise SourceIntegrityError(f"Source file {safe_label} changed or truncated while hashing.")
            return SourceSnapshot(
                source_label=safe_label,
                provenance=provenance,
                file_size_bytes=st_after.st_size,
                mtime_ns=st_after.st_mtime_ns,
                sha256=hasher.hexdigest(),
                device_id=st_after.st_dev,
                inode=st_after.st_ino,
            )
    except SignalSourceError:
        raise
    except OSError as exc:
        raise SourceIntegrityError(f"I/O failure while reading source file {safe_label}.") from exc


@contextmanager
def open_verified_binary(resolved_path: Path, snapshot: SourceSnapshot, *, root_dir: Path | None = None) -> Iterator[BinaryIO]:
    """Open a previously inspected source file read-only after re-validating path and stat metadata."""
    checked_path, _ = validate_safe_source_path(resolved_path, root_dir=root_dir)
    try:
        with open(checked_path, "rb") as fh:
            st = os.fstat(fh.fileno())
            if not stat.S_ISREG(st.st_mode):
                raise SourceIntegrityError(f"Source is no longer a regular file: {snapshot.source_label}.")
            if (
                st.st_size != snapshot.file_size_bytes
                or st.st_mtime_ns != snapshot.mtime_ns
                or st.st_dev != snapshot.device_id
                or st.st_ino != snapshot.inode
            ):
                raise SourceIntegrityError(
                    f"Source file {snapshot.source_label} was modified or replaced after initial inspection."
                )
            yield fh
            st_end = os.fstat(fh.fileno())
            if (
                st_end.st_size != snapshot.file_size_bytes
                or st_end.st_mtime_ns != snapshot.mtime_ns
                or st_end.st_dev != snapshot.device_id
                or st_end.st_ino != snapshot.inode
            ):
                raise SourceIntegrityError(
                    f"Source file {snapshot.source_label} changed or truncated during read."
                )
    except SignalSourceError:
        raise
    except OSError as exc:
        raise SourceIntegrityError(f"I/O failure reading {snapshot.source_label}.") from exc
