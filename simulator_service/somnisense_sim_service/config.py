"""Fail-closed environment configuration for the internal simulator HTTP service."""

from __future__ import annotations

import os
from functools import lru_cache
from pathlib import Path
from typing import Optional

from pydantic import Field, field_validator
from pydantic_settings import BaseSettings, SettingsConfigDict


_REPO_ROOT = Path(__file__).resolve().parents[2]


class SimulatorServiceSettings(BaseSettings):
    """Settings for port-8091 internal simulator service (never inherits inference token)."""

    model_config = SettingsConfigDict(
        env_prefix="SOMNISENSE_",
        extra="ignore",
        case_sensitive=False,
    )

    storage_root: Path = Field(default=_REPO_ROOT / "data" / "app_storage")
    simulator_host: str = Field(default="127.0.0.1")
    simulator_port: int = Field(default=8091, ge=1024, le=65535)
    simulator_service_token: Optional[str] = Field(default=None)
    allow_symlinks: bool = Field(default=False)
    max_wav_bytes: int = Field(default=2_147_483_648, gt=0)
    max_csv_bytes: int = Field(default=536_870_912, gt=0)
    simulator_max_slots: int = Field(default=32, ge=1, le=256)
    simulator_max_slots_per_actor: int = Field(default=8, ge=1, le=64)
    simulator_slot_ttl_seconds: int = Field(default=1800, ge=30, le=86400)
    simulator_max_window_seconds: float = Field(default=10.0, gt=0.0, le=60.0)
    simulator_allow_non_loopback: bool = Field(default=False)

    @field_validator("storage_root", mode="before")
    @classmethod
    def _coerce_path(cls, v: object) -> Path:
        raw = str(v or "").strip()
        if not raw:
            raise ValueError("Configured storage_root path must not be blank.")
        candidate = Path(os.path.expanduser(raw))
        if candidate.is_absolute():
            return candidate
        return (_REPO_ROOT / candidate).resolve()

    def validate_startup(self) -> None:
        """Fail closed if symlink prohibition, loopback host, or internal secret is violated."""
        if self.allow_symlinks:
            raise RuntimeError("SECURITY VIOLATION: allow_symlinks must remain False.")
        if not self.simulator_allow_non_loopback and self.simulator_host not in ("127.0.0.1", "::1", "localhost"):
            raise RuntimeError(
                "SECURITY VIOLATION: simulator_host must be loopback unless simulator_allow_non_loopback=True."
            )
        tok = (self.simulator_service_token or "").strip()
        if len(tok) < 16:
            raise RuntimeError(
                "SECURITY VIOLATION: SOMNISENSE_SIMULATOR_SERVICE_TOKEN must be configured (>= 16 chars)."
            )


@lru_cache(maxsize=1)
def get_simulator_settings() -> SimulatorServiceSettings:
    """Cached singleton settings loaded from environment variables."""
    return SimulatorServiceSettings()
