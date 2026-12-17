"""Process-wide CUDA inference mutex, admission control, and GPU fencing enforcement."""

from __future__ import annotations

import threading
import uuid
from contextlib import contextmanager
from typing import Any, Iterator, Optional

import torch

from somnisense_inference.security import InternalSecurityError

_CUDA_EXECUTION_LOCK = threading.Lock()
_ACTIVE_STATE_LOCK = threading.Lock()
_ACTIVE_SLOT: Optional[dict[str, Any]] = None
_ACTIVE_QC_COUNT: int = 0


class GpuFencingTracker:
    """Tracks the highest accepted GPU fencing generation inside a running FastAPI app instance."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._last_generation: int = 0
        self._last_token: Optional[str] = None

    def verify_and_advance(self, generation: int, token: str) -> None:
        with self._lock:
            if generation < self._last_generation:
                raise InternalSecurityError(
                    409,
                    "STALE_GPU_LEASE_GENERATION",
                    f"Rejected stale GPU fencing_generation {generation} (current >= {self._last_generation}).",
                )
            if generation == self._last_generation and self._last_token is not None and self._last_token != token:
                raise InternalSecurityError(
                    409,
                    "STALE_GPU_LEASE_GENERATION",
                    "Rejected mismatched GPU lease token for current fencing_generation.",
                )
            self._last_generation = generation
            self._last_token = token

    def require_headerless_if_unstarted(self) -> None:
        with self._lock:
            if self._last_generation > 0:
                raise InternalSecurityError(
                    409,
                    "STALE_GPU_LEASE_GENERATION",
                    "GPU fencing is active on this inference instance; X-GPU-Lease-Token and X-GPU-Fencing-Generation are required.",
                )

    def snapshot(self) -> tuple[int, Optional[str]]:
        with self._lock:
            return self._last_generation, self._last_token


def parse_gpu_lease_headers(
    gpu_lease_token: Optional[str],
    gpu_fencing_generation: Optional[str],
) -> tuple[Optional[str], Optional[int]]:
    """Validate optional X-GPU-Lease-Token and X-GPU-Fencing-Generation header pair."""
    tok_raw = (gpu_lease_token or "").strip()
    gen_raw = (gpu_fencing_generation or "").strip()

    if not tok_raw and not gen_raw:
        return None, None
    if not tok_raw or not gen_raw:
        raise InternalSecurityError(
            400,
            "INVALID_GPU_LEASE_HEADER",
            "X-GPU-Lease-Token and X-GPU-Fencing-Generation must both be provided when fencing is enabled.",
        )

    try:
        parsed_uuid = str(uuid.UUID(tok_raw))
    except ValueError as exc:
        raise InternalSecurityError(
            400,
            "INVALID_GPU_LEASE_HEADER",
            "X-GPU-Lease-Token must be a valid UUID.",
        ) from exc

    try:
        parsed_gen = int(gen_raw)
    except ValueError as exc:
        raise InternalSecurityError(
            400,
            "INVALID_GPU_LEASE_HEADER",
            "X-GPU-Fencing-Generation must be a positive integer.",
        ) from exc

    if parsed_gen < 1:
        raise InternalSecurityError(
            400,
            "INVALID_GPU_LEASE_HEADER",
            "X-GPU-Fencing-Generation must be >= 1.",
        )

    return parsed_uuid, parsed_gen


def get_cuda_execution_snapshot() -> dict[str, Any]:
    """Return read-only status of the process-wide CUDA inference mutex."""
    with _ACTIVE_STATE_LOCK:
        active = dict(_ACTIVE_SLOT) if _ACTIVE_SLOT is not None else None
    return {
        "busy": _CUDA_EXECUTION_LOCK.locked() or active is not None,
        "active_slot": active,
    }


def get_quality_audit_active_count() -> int:
    """Return the number of currently active quality-audit executions."""
    with _ACTIVE_STATE_LOCK:
        return int(_ACTIVE_QC_COUNT)


@contextmanager
def acquire_quality_audit_slot() -> Iterator[None]:
    """Fail closed immediately when active inference holds the protected GPU/memory reservation."""
    global _ACTIVE_QC_COUNT
    with _ACTIVE_STATE_LOCK:
        if _ACTIVE_SLOT is not None:
            raise InternalSecurityError(
                503,
                "CUDA_INFERENCE_BUSY",
                "Primary CUDA/inference reservation is active; retry quality audit after inference completes.",
            )
        # Non-blocking probe covers callers/tests holding _CUDA_EXECUTION_LOCK directly.
        if not _CUDA_EXECUTION_LOCK.acquire(blocking=False):
            raise InternalSecurityError(
                503,
                "CUDA_INFERENCE_BUSY",
                "Primary CUDA/inference reservation is active; retry quality audit after inference completes.",
            )
        _CUDA_EXECUTION_LOCK.release()
        _ACTIVE_QC_COUNT += 1

    try:
        yield
    finally:
        with _ACTIVE_STATE_LOCK:
            _ACTIVE_QC_COUNT = max(0, _ACTIVE_QC_COUNT - 1)


@contextmanager
def acquire_cuda_execution_slot(
    run_id: Optional[str] = None,
    *,
    gpu_lease_token: Optional[str] = None,
    gpu_fencing_generation: Optional[int] = None,
    fencing_tracker: Optional[GpuFencingTracker] = None,
) -> Iterator[None]:
    """Fail-closed process-wide mutex permitting at most one active heavy CUDA inference run."""
    global _ACTIVE_SLOT
    acquired = _CUDA_EXECUTION_LOCK.acquire(blocking=False)
    if not acquired:
        raise InternalSecurityError(
            503,
            "CUDA_INFERENCE_BUSY",
            "Primary CUDA inference slot is busy; only one concurrent inference run is permitted.",
        )

    try:
        with _ACTIVE_STATE_LOCK:
            if _ACTIVE_QC_COUNT > 0:
                raise InternalSecurityError(
                    503,
                    "CUDA_INFERENCE_BUSY",
                    "Quality audit reservation is active; retry inference after quality audit completes.",
                )
        if fencing_tracker is not None:
            if gpu_fencing_generation is not None and gpu_lease_token is not None:
                fencing_tracker.verify_and_advance(gpu_fencing_generation, gpu_lease_token)
            else:
                fencing_tracker.require_headerless_if_unstarted()

        with _ACTIVE_STATE_LOCK:
            _ACTIVE_SLOT = {
                "run_id": run_id,
                "fencing_generation": gpu_fencing_generation,
            }
        yield
    finally:
        with _ACTIVE_STATE_LOCK:
            _ACTIVE_SLOT = None
        try:
            if torch.cuda.is_available():
                torch.cuda.empty_cache()
        except Exception:
            pass
        _CUDA_EXECUTION_LOCK.release()
