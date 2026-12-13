"""Internal authentication, canonical path containment, symlink rejection, and streaming SHA-256."""

from __future__ import annotations

import hashlib
import hmac
import os
import re
from pathlib import Path, PurePosixPath
from typing import Optional

_SAFE_LOGICAL_KEY_RE = re.compile(r"^[a-zA-Z0-9_\-./]+$")
_FORBIDDEN_SCHEMES = ("file:", "http:", "https:", "s3:", "ftp:")
_SHA256_RE = re.compile(r"^[a-f0-9]{64}$")


class InternalSecurityError(Exception):
    """Base controlled security exception mapped to clean HTTP status codes."""

    def __init__(self, status_code: int, error_code: str, detail: str) -> None:
        super().__init__(detail)
        self.status_code = status_code
        self.error_code = error_code
        self.detail = detail


def verify_internal_token(provided: Optional[str], expected: Optional[str]) -> None:
    """Constant-time validation of X-Internal-Service-Token using hmac.compare_digest."""
    expected_clean = (expected or "").strip()
    if len(expected_clean) < 16:
        raise InternalSecurityError(
            500,
            "INTERNAL_AUTH_MISCONFIGURED",
            "Internal service authentication token is not configured.",
        )
    provided_clean = (provided or "").strip()
    if not provided_clean or not hmac.compare_digest(
        provided_clean.encode("utf-8"), expected_clean.encode("utf-8")
    ):
        raise InternalSecurityError(
            401,
            "INVALID_INTERNAL_TOKEN",
            "Missing or invalid X-Internal-Service-Token.",
        )


def normalize_sha256(digest: str, label: str = "sha256") -> str:
    """Validate lowercase/hex SHA-256 string (64 hex chars)."""
    if not isinstance(digest, str) or not _SHA256_RE.match(digest.strip().lower()):
        raise InternalSecurityError(400, "INVALID_SHA256_DIGEST", f"Invalid SHA-256 format for {label}.")
    return digest.strip().lower()


def compute_file_sha256(path: Path) -> str:
    """Stream file SHA-256 digest in bounded 64 KiB chunks."""
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def verify_file_sha256(path: Path, expected_sha256: str, label: str = "artifact") -> str:
    """Compare streamed file SHA-256 against expected digest in constant time."""
    expected = normalize_sha256(expected_sha256, label=label)
    actual = compute_file_sha256(path).lower()
    if not hmac.compare_digest(actual, expected):
        raise InternalSecurityError(
            500,
            "ARTIFACT_CHECKSUM_MISMATCH",
            f"SHA-256 verification failed for {label}.",
        )
    return actual


def _is_link_or_junction(path: Path) -> bool:
    return path.is_symlink() or (hasattr(os.path, "isjunction") and os.path.isjunction(path))


def resolve_contained_path(
    root: Path,
    logical_key: str,
    *,
    must_exist: bool = True,
    forbid_staging: bool = True,
    expected_sha256: Optional[str] = None,
) -> Path:
    """Resolve a strictly relative logical key inside ``root`` with symlink and traversal rejection."""
    if not isinstance(logical_key, str) or not logical_key or logical_key.strip() != logical_key:
        raise InternalSecurityError(400, "INVALID_STORAGE_KEY", "Logical storage key must be non-empty.")

    low = logical_key.lower()
    if (
        logical_key.startswith("/")
        or logical_key.startswith("\\")
        or ":" in logical_key
        or "\\" in logical_key
        or ".." in logical_key
        or any(low.startswith(s) for s in _FORBIDDEN_SCHEMES)
        or not _SAFE_LOGICAL_KEY_RE.match(logical_key)
    ):
        raise InternalSecurityError(400, "INVALID_STORAGE_KEY", "Rejected malformed logical storage key.")

    posix = PurePosixPath(logical_key)
    if not posix.parts or posix.is_absolute() or any(part in ("", ".", "..") for part in posix.parts):
        raise InternalSecurityError(400, "INVALID_STORAGE_KEY", "Logical key contains invalid path segments.")
    if forbid_staging and ".staging" in posix.parts:
        raise InternalSecurityError(400, "STAGING_KEY_FORBIDDEN", "Access to .staging paths is forbidden.")

    try:
        resolved_root = root.resolve(strict=True)
    except FileNotFoundError as exc:
        raise InternalSecurityError(500, "STORAGE_ROOT_MISSING", "Configured root directory does not exist.") from exc

    if _is_link_or_junction(root):
        raise InternalSecurityError(500, "SYMLINK_PROHIBITED", "Configured root directory must not be a symlink.")

    candidate = resolved_root.joinpath(*posix.parts)
    normalized = Path(str(candidate)).resolve(strict=False)
    try:
        normalized.relative_to(resolved_root)
    except ValueError as exc:
        raise InternalSecurityError(400, "PATH_ESCAPE_REJECTED", "Logical key escapes storage root.") from exc
    if normalized == resolved_root:
        raise InternalSecurityError(400, "INVALID_STORAGE_KEY", "Logical key cannot reference storage root itself.")

    # Walk segments without following symlinks or Windows NTFS junctions
    walk_cur = resolved_root
    for part in posix.parts:
        walk_cur = walk_cur / part
        if _is_link_or_junction(walk_cur):
            raise InternalSecurityError(400, "SYMLINK_PROHIBITED", "Symlinks are prohibited in controlled storage.")

    if must_exist:
        if not candidate.exists() or not candidate.is_file():
            raise InternalSecurityError(404, "ASSET_NOT_FOUND", "Requested storage asset does not exist.")
        strict_resolved = candidate.resolve(strict=True)
        try:
            strict_resolved.relative_to(resolved_root)
        except ValueError as exc:
            raise InternalSecurityError(400, "PATH_ESCAPE_REJECTED", "Resolved asset escapes storage root.") from exc
        if expected_sha256 is not None:
            verify_file_sha256(strict_resolved, expected_sha256, label=logical_key)
        return strict_resolved

    return candidate
