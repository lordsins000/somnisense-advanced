"""FastAPI application for SOMNISENSE ADVANCED M1-B1 (internal-only endpoints)."""

from __future__ import annotations

import json
import logging
import re
import sys
import threading
import time
import uuid
from contextlib import asynccontextmanager
from typing import Any

import torch
from fastapi import Depends, FastAPI, Header, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse

from somnisense_inference.bundle import BundleVerificationSummary, verify_runtime_bundle
from somnisense_inference.config import ServiceSettings, get_settings
from somnisense_inference.gpu_admission import (
    GpuFencingTracker,
    get_cuda_execution_snapshot,
    parse_gpu_lease_headers,
)
from somnisense_inference.inference_engine import run_runtime_inference, slice_inference_npz
from somnisense_inference.quality_audit import run_phase6b_quality_audit
from somnisense_inference.schemas import (
    BundleStatusDto,
    ErrorResponse,
    HealthResponse,
    InferRequest,
    InferResponse,
    QualityAuditRequest,
    QualityAuditResponse,
    TimelineSliceRequest,
    TimelineSliceResponse,
)
from somnisense_inference.security import InternalSecurityError, verify_internal_token

logger = logging.getLogger("somnisense_inference")
if not logger.handlers:
    handler = logging.StreamHandler()
    handler.setFormatter(logging.Formatter("%(message)s"))
    logger.addHandler(handler)
logger.setLevel(logging.INFO)


_SAFE_REQUEST_ID_RE = re.compile(r"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
_BUNDLE_HEALTH_TTL_SECONDS = 30.0


class _ProcessMetrics:
    _OPERATIONS = {"/internal/v1/health": "health", "/internal/v1/cuda-status": "cuda_status",
                   "/internal/v1/liveness": "liveness", "/internal/v1/readiness": "readiness",
                   "/internal/v1/quality-audit": "quality_audit", "/internal/v1/infer": "infer",
                   "/internal/v1/timeline-slice": "timeline_slice", "/internal/v1/metrics": "metrics"}

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._values: dict[tuple[str, str], tuple[int, float]] = {}

    def record(self, path: str, status: int, duration_seconds: float) -> None:
        operation = self._OPERATIONS.get(path, "other")
        outcome = "success" if status < 400 else "error"
        with self._lock:
            count, total = self._values.get((operation, outcome), (0, 0.0))
            self._values[(operation, outcome)] = (count + 1, total + max(0.0, duration_seconds))

    def snapshot(self) -> list[dict[str, Any]]:
        with self._lock:
            return [{"operation": op, "outcome": outcome, "count": count, "duration_seconds_total": total}
                    for (op, outcome), (count, total) in sorted(self._values.items())]


class StrictJSONResponse(JSONResponse):
    """JSONResponse enforcing allow_nan=False on every response."""

    def render(self, content: Any) -> bytes:
        return json.dumps(
            content,
            ensure_ascii=False,
            allow_nan=False,
            separators=(",", ":"),
        ).encode("utf-8")


def _log_event(request_id: str, event: str, **fields: Any) -> None:
    # Route fields are intentionally discarded: only fixed, bounded telemetry is emitted.
    safe_id = str(uuid.UUID(request_id)) if _SAFE_REQUEST_ID_RE.fullmatch(request_id or "") else str(uuid.uuid4())
    safe_event = event if re.fullmatch(r"[a-zA-Z0-9_]{1,48}", event or "") else "unclassified"
    error_code = fields.get("error_code", "")
    if not isinstance(error_code, str) or not re.fullmatch(r"[A-Z0-9_]{1,48}", error_code):
        error_code = ""
    payload = {
        "service": "inference",
        "event": safe_event,
        "correlation_id": safe_id,
        "outcome": "error" if error_code or safe_event.endswith("error") else "success",
        "error_code": error_code,
        "error_type": "",
        "duration_ms": 0,
    }
    logger.info(json.dumps(payload, separators=(",", ":")))


def create_app(settings_override: ServiceSettings | None = None) -> FastAPI:
    """App factory supporting isolated testing with injected ServiceSettings."""

    def resolve_settings() -> ServiceSettings:
        return settings_override if settings_override is not None else get_settings()

    @asynccontextmanager
    async def lifespan(_: FastAPI):
        cfg = resolve_settings()
        cfg.validate_startup()
        yield

    app = FastAPI(
        title="SOMNISENSE ADVANCED Internal AI Service",
        version="0.1.0",
        docs_url=None,
        redoc_url=None,
        openapi_url=None,
        default_response_class=StrictJSONResponse,
        lifespan=lifespan,
    )
    app.state.gpu_fencing_tracker = GpuFencingTracker()
    app.state.process_metrics = _ProcessMetrics()
    app.state.bundle_health_lock = threading.Lock()
    app.state.bundle_health_checked_at = 0.0
    app.state.bundle_health_value = None

    @app.middleware("http")
    async def correlation_middleware(request: Request, call_next):
        started = time.monotonic()
        raw_req_id = (request.headers.get("X-Request-ID") or "").strip()
        req_id = str(uuid.UUID(raw_req_id)) if _SAFE_REQUEST_ID_RE.fullmatch(raw_req_id) else str(uuid.uuid4())
        request.state.request_id = req_id
        response = await call_next(request)
        response.headers["X-Request-ID"] = req_id
        request.state.route_template = getattr(request.scope.get("route"), "path", "other")
        app.state.process_metrics.record(request.state.route_template, response.status_code, time.monotonic() - started)
        logger.info(json.dumps({
            "service": "inference", "event": "request_complete", "correlation_id": req_id,
            "outcome": "success" if response.status_code < 400 else "error",
            "error_code": "", "error_type": "", "duration_ms": min(86_400_000, int((time.monotonic() - started) * 1000)),
        }, separators=(",", ":")))
        return response

    @app.exception_handler(InternalSecurityError)
    async def handle_security_error(request: Request, exc: InternalSecurityError):
        req_id = getattr(request.state, "request_id", str(uuid.uuid4()))
        _log_event(req_id, "internal_error", error_code=exc.error_code, status=exc.status_code)
        body = ErrorResponse(error_code=exc.error_code, detail=exc.detail, request_id=req_id)
        return StrictJSONResponse(status_code=exc.status_code, content=body.model_dump())

    @app.exception_handler(RequestValidationError)
    async def handle_validation_error(request: Request, exc: RequestValidationError):
        req_id = getattr(request.state, "request_id", str(uuid.uuid4()))
        _log_event(
            req_id,
            "validation_error",
            n_errors=len(exc.errors()),
            locs=[list(e.get("loc", ())) for e in exc.errors()[:5]],
            types=[str(e.get("type", "")) for e in exc.errors()[:5]],
        )
        body = ErrorResponse(
            error_code="VALIDATION_ERROR",
            detail="Request validation failed.",
            request_id=req_id,
        )
        return StrictJSONResponse(status_code=422, content=body.model_dump())

    @app.exception_handler(Exception)
    async def handle_unexpected_error(request: Request, exc: Exception):
        req_id = getattr(request.state, "request_id", str(uuid.uuid4()))
        _log_event(req_id, "unexpected_error", exc_type=type(exc).__name__)
        body = ErrorResponse(
            error_code="INTERNAL_SERVICE_ERROR",
            detail="Internal service execution error.",
            request_id=req_id,
        )
        return StrictJSONResponse(status_code=500, content=body.model_dump())

    def require_internal_auth(
        request: Request,
        x_internal_service_token: str | None = Header(default=None, alias="X-Internal-Service-Token"),
    ) -> ServiceSettings:
        cfg = resolve_settings()
        verify_internal_token(x_internal_service_token, cfg.internal_service_token)
        return cfg

    @app.get("/internal/v1/health", response_model=HealthResponse)
    def internal_health(
        request: Request,
        cfg: ServiceSettings = Depends(require_internal_auth),
    ) -> HealthResponse:
        bundle_dto: BundleStatusDto
        status: str = "UP"
        try:
            now = time.monotonic()
            with app.state.bundle_health_lock:
                cached = app.state.bundle_health_value
                if cached is None or now - app.state.bundle_health_checked_at >= _BUNDLE_HEALTH_TTL_SECONDS:
                    try:
                        cached = (verify_runtime_bundle(cfg.runtime_bundles_root, cfg.active_bundle_id), None)
                    except InternalSecurityError as exc:
                        cached = (None, exc.error_code)
                    app.state.bundle_health_value = cached
                    app.state.bundle_health_checked_at = now
            summary, verification_error = cached
            if summary is None:
                raise InternalSecurityError(500, verification_error or "BUNDLE_UNVERIFIED", "Runtime bundle is unverified.")
            bundle_dto = BundleStatusDto(
                bundle_id=summary.bundle_id,
                bundle_version=summary.bundle_version,
                bundle_sha256=summary.bundle_sha256,
                qualification_status=summary.qualification_status,
                active_for_research=summary.active_for_research,
                runtime_inference_enabled=summary.runtime_inference_enabled,
                artifact_count=summary.artifact_count,
                manifest_verified=True,
            )
        except InternalSecurityError as exc:
            status = "DEGRADED"
            bundle_dto = BundleStatusDto(
                bundle_id=cfg.active_bundle_id,
                bundle_version="unknown",
                bundle_sha256=None,
                qualification_status="UNVERIFIED",
                active_for_research=False,
                runtime_inference_enabled=False,
                artifact_count=0,
                manifest_verified=False,
                verification_error=exc.error_code,
            )

        _log_event(request.state.request_id, "health_check", status=status, bundle_verified=bundle_dto.manifest_verified)
        return HealthResponse(
            status="UP" if status == "UP" else "DEGRADED",
            python_version=sys.version.split()[0],
            torch_version=torch.__version__,
            torch_device="cuda" if torch.cuda.is_available() else "cpu",
            allow_pickle=False,
            inference_enabled=bool(bundle_dto.manifest_verified and bundle_dto.runtime_inference_enabled),
            runtime_bundle=bundle_dto,
        )

    @app.get("/internal/v1/liveness")
    def internal_liveness(cfg: ServiceSettings = Depends(require_internal_auth)) -> dict[str, str]:
        del cfg
        return {"status": "UP"}

    @app.get("/internal/v1/readiness")
    def internal_readiness(request: Request, cfg: ServiceSettings = Depends(require_internal_auth)):
        health = internal_health(request, cfg)
        if health.status != "UP":
            return JSONResponse(status_code=503, content={"status": "DOWN"})
        return {"status": "UP"}

    @app.get("/internal/v1/cuda-status")
    def internal_cuda_status(
        cfg: ServiceSettings = Depends(require_internal_auth),
    ) -> dict[str, Any]:
        del cfg
        return get_cuda_execution_snapshot()

    @app.get("/internal/v1/metrics")
    def internal_metrics(cfg: ServiceSettings = Depends(require_internal_auth)) -> dict[str, Any]:
        del cfg
        return {"service": "inference", "requests": app.state.process_metrics.snapshot(),
                "gpu_execution": {"active": int(get_cuda_execution_snapshot()["busy"]), "max_concurrency": 1}}

    @app.post("/internal/v1/quality-audit", response_model=QualityAuditResponse)
    def internal_quality_audit(
        payload: QualityAuditRequest,
        request: Request,
        cfg: ServiceSettings = Depends(require_internal_auth),
    ) -> QualityAuditResponse:
        resp = run_phase6b_quality_audit(
            payload,
            storage_root=cfg.storage_root,
            max_wav_bytes=cfg.max_wav_bytes,
            max_csv_bytes=cfg.max_csv_bytes,
            max_processed_audio_samples=cfg.max_processed_audio_samples,
            max_audio_memory_budget_mb=cfg.max_audio_memory_budget_mb,
            min_audio_coverage_ratio_for_long_timeline=cfg.min_audio_coverage_ratio_for_long_timeline,
            min_spo2_density_for_long_audio=cfg.min_spo2_density_for_long_audio,
        )
        _log_event(
            request.state.request_id,
            "quality_audit_complete",
            session_id=str(payload.session_id),
            profile=payload.qc_rule_profile,
            n_seconds=resp.n_seconds_evaluated,
        )
        return resp

    @app.post("/internal/v1/infer", response_model=InferResponse)
    def internal_infer(
        payload: InferRequest,
        request: Request,
        x_gpu_lease_token: str | None = Header(default=None, alias="X-GPU-Lease-Token"),
        x_gpu_fencing_generation: str | None = Header(default=None, alias="X-GPU-Fencing-Generation"),
        cfg: ServiceSettings = Depends(require_internal_auth),
    ) -> InferResponse:
        lease_token, fencing_gen = parse_gpu_lease_headers(x_gpu_lease_token, x_gpu_fencing_generation)
        resp = run_runtime_inference(
            payload,
            storage_root=cfg.storage_root,
            bundles_root=cfg.runtime_bundles_root,
            active_bundle_id=cfg.active_bundle_id,
            max_wav_bytes=cfg.max_wav_bytes,
            max_csv_bytes=cfg.max_csv_bytes,
            max_processed_audio_samples=cfg.max_processed_audio_samples,
            max_audio_memory_budget_mb=cfg.max_audio_memory_budget_mb,
            min_audio_coverage_ratio_for_long_timeline=cfg.min_audio_coverage_ratio_for_long_timeline,
            min_spo2_density_for_long_audio=cfg.min_spo2_density_for_long_audio,
            gpu_lease_token=lease_token,
            gpu_fencing_generation=fencing_gen,
            fencing_tracker=app.state.gpu_fencing_tracker,
        )
        _log_event(
            request.state.request_id,
            "infer_complete",
            run_id=str(payload.run_id),
            session_id=str(payload.session_id),
            gpu_fencing_generation=fencing_gen,
            aggregation_policy=resp.aggregation_policy,
            folds_executed=resp.folds_executed,
            n_seconds=resp.n_seconds_total,
            n_events=len(resp.predicted_events),
            abstained_full=resp.abstained_full,
        )
        return resp

    @app.post("/internal/v1/timeline-slice", response_model=TimelineSliceResponse)
    def internal_timeline_slice(
        payload: TimelineSliceRequest,
        request: Request,
        cfg: ServiceSettings = Depends(require_internal_auth),
    ) -> TimelineSliceResponse:
        resp = slice_inference_npz(payload, storage_root=cfg.storage_root)
        _log_event(
            request.state.request_id,
            "timeline_slice_complete",
            run_id=str(payload.run_id),
            n_points=resp.n_points,
        )
        return resp

    return app


app = create_app()
