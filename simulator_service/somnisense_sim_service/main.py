"""FastAPI internal simulator service entrypoint (loopback port 8091)."""

from __future__ import annotations

import json
import logging
import sys
import re
import threading
import time
import uuid
from contextlib import asynccontextmanager
from typing import Any, Callable, Optional
from uuid import UUID

from fastapi import Depends, FastAPI, Header, Query, Request, Response
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse

from somnisense_sim.clock import MonotonicClock, SystemMonotonicClock
from somnisense_sim_service.config import SimulatorServiceSettings, get_simulator_settings
from somnisense_sim_service.registry import VolatilePlaybackRegistry, inspect_recording_sources
from somnisense_sim_service.schemas import (
    ControlPlaybackRequest,
    ErrorResponse,
    HealthResponse,
    InitPlaybackRequest,
    InspectRequest,
    InspectResponse,
    PlaybackStateResponse,
    WindowReadRequest,
    WindowReadResponse,
)
from somnisense_sim_service.security import SimHttpError, verify_internal_token

_LOGGER = logging.getLogger("somnisense_sim_service")
_SAFE_REQUEST_ID_RE = re.compile(r"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")


class _SimulatorMetrics:
    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._values: dict[tuple[str, str], tuple[int, float]] = {}

    def record(self, path: str, status: int, duration_seconds: float) -> None:
        routes = {"/internal/v1/health": "health", "/internal/v1/liveness": "liveness",
                  "/internal/v1/readiness": "readiness", "/internal/v1/inspect": "inspect",
                  "/internal/v1/playbacks": "playback", "/internal/v1/playbacks/{playback_id}": "playback",
                  "/internal/v1/playbacks/{playback_id}/control": "playback",
                  "/internal/v1/playbacks/{playback_id}/window": "playback", "/internal/v1/metrics": "metrics"}
        operation = routes.get(path, "other")
        outcome = "success" if status < 400 else "error"
        with self._lock:
            count, total = self._values.get((operation, outcome), (0, 0.0))
            self._values[(operation, outcome)] = (count + 1, total + max(0.0, duration_seconds))

    def snapshot(self) -> list[dict[str, Any]]:
        with self._lock:
            return [{"operation": op, "outcome": outcome, "count": count, "duration_seconds_total": total}
                    for (op, outcome), (count, total) in sorted(self._values.items())]


class StrictJSONResponse(JSONResponse):
    def render(self, content: Any) -> bytes:
        return json.dumps(
            content,
            ensure_ascii=False,
            allow_nan=False,
            separators=(",", ":"),
        ).encode("utf-8")


def _log_event(request_id: str, event: str, **fields: Any) -> None:
    safe_id = str(UUID(request_id)) if _SAFE_REQUEST_ID_RE.fullmatch(request_id or "") else str(uuid.uuid4())
    safe_event = event if re.fullmatch(r"[a-zA-Z0-9_]{1,48}", event or "") else "unclassified"
    error_code = fields.get("error_code", "")
    if not isinstance(error_code, str) or not re.fullmatch(r"[A-Z0-9_]{1,48}", error_code):
        error_code = ""
    payload = {
        "service": "simulator", "event": safe_event, "correlation_id": safe_id,
        "outcome": "error" if error_code or safe_event.endswith("error") else "success",
        "error_code": error_code, "error_type": "", "duration_ms": 0,
    }
    _LOGGER.info(json.dumps(payload, separators=(",", ":")))


def create_app(
    settings_override: Optional[SimulatorServiceSettings] = None,
    *,
    clock_factory: Callable[[], MonotonicClock] = SystemMonotonicClock,
) -> FastAPI:
    """Create the isolated internal simulator FastAPI application."""
    registry = VolatilePlaybackRegistry(clock_factory=clock_factory)

    def _active_settings() -> SimulatorServiceSettings:
        return settings_override if settings_override is not None else get_simulator_settings()

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        logging.basicConfig(stream=sys.stdout, level=logging.INFO, format="%(message)s")
        # Suppress Uvicorn's access records even when launched by an unconfigured CLI.
        logging.getLogger("uvicorn.access").disabled = True
        _active_settings().validate_startup()
        registry.clear()
        yield
        registry.clear()

    app = FastAPI(
        title="SOMNISENSE ADVANCED Internal Simulator Service",
        version="0.1.0",
        docs_url=None,
        redoc_url=None,
        openapi_url=None,
        default_response_class=StrictJSONResponse,
        lifespan=lifespan,
    )
    app.state.registry = registry
    app.state.process_metrics = _SimulatorMetrics()

    def _require_internal_auth(
        x_internal_service_token: Optional[str] = Header(default=None, alias="X-Internal-Service-Token"),
    ) -> None:
        settings = _active_settings()
        verify_internal_token(x_internal_service_token, settings.simulator_service_token)

    @app.middleware("http")
    async def request_context_middleware(request: Request, call_next):
        started = time.monotonic()
        raw_id = (request.headers.get("X-Request-ID") or "").strip()
        req_id = str(UUID(raw_id)) if _SAFE_REQUEST_ID_RE.fullmatch(raw_id) else str(uuid.uuid4())
        request.state.request_id = req_id
        response = await call_next(request)
        response.headers["X-Request-ID"] = req_id
        response.headers["Cache-Control"] = "no-store"
        route_path = getattr(request.scope.get("route"), "path", "other")
        app.state.process_metrics.record(route_path, response.status_code, time.monotonic() - started)
        _LOGGER.info(json.dumps({
            "service": "simulator", "event": "request_complete", "correlation_id": req_id,
            "outcome": "success" if response.status_code < 400 else "error",
            "error_code": "", "error_type": "", "duration_ms": min(86_400_000, int((time.monotonic() - started) * 1000)),
        }, separators=(",", ":")))
        return response

    @app.exception_handler(SimHttpError)
    async def handle_sim_error(request: Request, exc: SimHttpError):
        req_id = getattr(request.state, "request_id", str(uuid.uuid4()))
        _log_event(req_id, "sim_error", status=exc.status_code, error_code=exc.error_code)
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
        )
        body = ErrorResponse(
            error_code="VALIDATION_ERROR",
            detail="Request failed schema validation.",
            request_id=req_id,
        )
        return StrictJSONResponse(status_code=422, content=body.model_dump())

    @app.exception_handler(Exception)
    async def handle_unexpected_error(request: Request, _exc: Exception):
        req_id = getattr(request.state, "request_id", str(uuid.uuid4()))
        _log_event(req_id, "unexpected_error", status=500)
        body = ErrorResponse(
            error_code="INTERNAL_ERROR",
            detail="Internal simulator error.",
            request_id=req_id,
        )
        return StrictJSONResponse(status_code=500, content=body.model_dump())

    @app.get(
        "/internal/v1/health",
        response_model=HealthResponse,
        dependencies=[Depends(_require_internal_auth)],
    )
    def health(request: Request) -> HealthResponse:
        settings = _active_settings()
        req_id = getattr(request.state, "request_id", "unknown")
        active = registry.active_count()
        _log_event(req_id, "sim_health", active_slots=active)
        return HealthResponse(
            active_playback_slots=active,
            max_playback_slots=settings.simulator_max_slots,
        )

    @app.get("/internal/v1/liveness", dependencies=[Depends(_require_internal_auth)])
    def liveness() -> dict[str, str]:
        return {"status": "UP"}

    @app.get("/internal/v1/readiness", dependencies=[Depends(_require_internal_auth)])
    def readiness() -> dict[str, str]:
        return {"status": "UP"}

    @app.get("/internal/v1/metrics", dependencies=[Depends(_require_internal_auth)])
    def metrics() -> dict[str, Any]:
        settings = _active_settings()
        return {"service": "simulator", "requests": app.state.process_metrics.snapshot(),
                "playback_slots": {"active": registry.active_count(), "capacity": settings.simulator_max_slots}}

    @app.post(
        "/internal/v1/inspect",
        response_model=InspectResponse,
        dependencies=[Depends(_require_internal_auth)],
    )
    def inspect_sources(req: InspectRequest, request: Request) -> InspectResponse:
        settings = _active_settings()
        req_id = getattr(request.state, "request_id", "unknown")
        resp = inspect_recording_sources(req, settings)
        _log_event(req_id, "sim_inspect_ok", session_id=str(req.session_id))
        return resp

    @app.post(
        "/internal/v1/playbacks",
        status_code=201,
        response_model=PlaybackStateResponse,
        dependencies=[Depends(_require_internal_auth)],
    )
    def init_playback(req: InitPlaybackRequest, request: Request) -> PlaybackStateResponse:
        settings = _active_settings()
        req_id = getattr(request.state, "request_id", "unknown")
        resp = registry.create_playback(req, settings)
        _log_event(req_id, "sim_playback_init", playback_id=str(resp.playback_id), session_id=str(req.session_id))
        return resp

    @app.get(
        "/internal/v1/playbacks/{playback_id}",
        response_model=PlaybackStateResponse,
        dependencies=[Depends(_require_internal_auth)],
    )
    def get_playback_state(
        playback_id: UUID,
        request: Request,
        session_id: UUID = Query(...),
        actor_subject: str = Query(..., min_length=1, max_length=255),
    ) -> PlaybackStateResponse:
        cleaned_actor = actor_subject.strip()
        if not cleaned_actor:
            raise SimHttpError(422, "VALIDATION_ERROR", "actor_subject must not be blank.")
        settings = _active_settings()
        req_id = getattr(request.state, "request_id", "unknown")
        resp = registry.get_state(playback_id, session_id, cleaned_actor, settings)
        _log_event(req_id, "sim_playback_state", playback_id=str(playback_id), state=resp.state)
        return resp

    @app.post(
        "/internal/v1/playbacks/{playback_id}/control",
        response_model=PlaybackStateResponse,
        dependencies=[Depends(_require_internal_auth)],
    )
    def control_playback(
        playback_id: UUID,
        req: ControlPlaybackRequest,
        request: Request,
    ) -> PlaybackStateResponse:
        settings = _active_settings()
        req_id = getattr(request.state, "request_id", "unknown")
        resp = registry.control(playback_id, req, settings)
        _log_event(req_id, "sim_playback_control", playback_id=str(playback_id), action=req.action, state=resp.state)
        return resp

    @app.post(
        "/internal/v1/playbacks/{playback_id}/window",
        response_model=WindowReadResponse,
        dependencies=[Depends(_require_internal_auth)],
    )
    def read_playback_window(
        playback_id: UUID,
        req: WindowReadRequest,
        request: Request,
    ) -> WindowReadResponse:
        settings = _active_settings()
        req_id = getattr(request.state, "request_id", "unknown")
        resp = registry.read_window(playback_id, req, settings)
        _log_event(req_id, "sim_playback_window", playback_id=str(playback_id), position_s=resp.position_s)
        return resp

    @app.delete(
        "/internal/v1/playbacks/{playback_id}",
        status_code=204,
        dependencies=[Depends(_require_internal_auth)],
    )
    def delete_playback(
        playback_id: UUID,
        request: Request,
        session_id: UUID = Query(...),
        actor_subject: str = Query(..., min_length=1, max_length=255),
    ) -> Response:
        cleaned_actor = actor_subject.strip()
        if not cleaned_actor:
            raise SimHttpError(422, "VALIDATION_ERROR", "actor_subject must not be blank.")
        req_id = getattr(request.state, "request_id", "unknown")
        registry.delete_playback(playback_id, session_id, cleaned_actor)
        _log_event(req_id, "sim_playback_deleted", playback_id=str(playback_id))
        return Response(status_code=204)

    return app


def main() -> None:
    import uvicorn

    settings = get_simulator_settings()
    settings.validate_startup()
    app = create_app(settings)
    uvicorn.run(app, host=settings.simulator_host, port=settings.simulator_port, log_level="info", access_log=False)


if __name__ == "__main__":
    main()
