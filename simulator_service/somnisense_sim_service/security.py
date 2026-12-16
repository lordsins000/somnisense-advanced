"""Internal authentication and safe storage containment helpers for simulator service."""

from __future__ import annotations

import hmac
import re
from pathlib import Path
from typing import Optional

from somnisense_sim.integrity import SourceSnapshot, validate_safe_source_path

_SHA256_RE = re.compile(r"^[a-f0-9]{64}$")


class SimHttpError(Exception):
    """Structured non-leaking HTTP error mapped cleanly by FastAPI exception handlers."""

    def __init__(self, status_code: int, error_code: str, detail: str) -> None:
        super().__init__(detail)
        self.status_code = status_code
        self.error_code = error_code
        self.detail = detail


def verify_internal_token(provided: Optional[str], expected: Optional[str]) -> None:
    """Constant-time verification of X-Internal-Service-Token."""
    expected_clean = (expected or "").strip()
    if len(expected_clean) < 16:
        raise SimHttpError(
            500,
            "INTERNAL_AUTH_MISCONFIGURED",
            "Internal simulator authentication token is not configured.",
        )
    provided_clean = (provided or "").strip()
    if not provided_clean or not hmac.compare_digest(
        provided_clean.encode("utf-8"),
        expected_clean.encode("utf-8"),
    ):
        raise SimHttpError(
            401,
            "INVALID_INTERNAL_TOKEN",
            "Missing or invalid X-Internal-Service-Token.",
        )


def normalize_sha256(digest: str, label: str = "sha256") -> str:
    if not isinstance(digest, str) or not _SHA256_RE.match(digest.strip().lower()):
        raise SimHttpError(400, "INVALID_SHA256_DIGEST", f"Invalid SHA-256 format for {label}.")
    return digest.strip().lower()


def verify_snapshot_checksum(snapshot: SourceSnapshot, expected_sha256: str, label: str) -> None:
    """Verify inspected SourceSnapshot SHA-256 matches expected digest in constant time."""
    expected = normalize_sha256(expected_sha256, label=label)
    actual = snapshot.sha256.lower()
    if not hmac.compare_digest(actual, expected):
        raise SimHttpError(
            409,
            "ARTIFACT_CHECKSUM_MISMATCH",
            f"SHA-256 verification failed for {label}.",
        )


def check_storage_key_syntactic(storage_key: str, *, root_dir: Path) -> Path:
    """Resolve and verify storage_key safely under root_dir using M1-C2 integrity rules."""
    resolved, _ = validate_safe_source_path(storage_key, root_dir=root_dir)
    return resolved
