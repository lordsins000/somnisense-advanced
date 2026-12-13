"""Environment-driven settings for the internal FastAPI AI service."""

from __future__ import annotations

import os
from functools import lru_cache
from pathlib import Path
from typing import Optional

from pydantic import Field, field_validator
from pydantic_settings import BaseSettings, SettingsConfigDict


_REPO_ROOT = Path(__file__).resolve().parents[2]


class ServiceSettings(BaseSettings):
    """Fail-closed configuration for SOMNISENSE ADVANCED inference_service."""

    model_config = SettingsConfigDict(
        env_prefix="SOMNISENSE_",
        extra="ignore",
        case_sensitive=False,
    )

    storage_root: Path = Field(default=_REPO_ROOT / "data" / "app_storage")
    runtime_bundles_root: Path = Field(default=_REPO_ROOT / "data" / "runtime_bundles")
    active_bundle_id: str = Field(default="P6B_Hardened6B_DualPath_PlattCal_v1")
    internal_service_token: Optional[str] = Field(default=None)
    host: str = Field(default="127.0.0.1")
    port: int = Field(default=8090, ge=1024, le=65535)
    allow_non_loopback: bool = Field(default=False)
    allow_symlinks: bool = Field(default=False)
    max_wav_bytes: int = Field(default=2_147_483_648, gt=0)
    max_csv_bytes: int = Field(default=536_870_912, gt=0)
    max_processed_audio_samples: int = Field(default=144_000_000, gt=0)
    max_audio_memory_budget_mb: int = Field(default=6144, gt=0)
    min_audio_coverage_ratio_for_long_timeline: float = Field(default=0.05, ge=0.0, le=1.0)
    min_spo2_density_for_long_audio: float = Field(default=0.01, ge=0.0, le=1.0)

    @field_validator("storage_root", "runtime_bundles_root", mode="before")
    @classmethod
    def _coerce_path(cls, v: object) -> Path:
        raw = str(v or "").strip()
        if not raw:
            raise ValueError("Configured storage or runtime_bundles path must not be blank.")
        candidate = Path(os.path.expanduser(raw))
        if candidate.is_absolute():
            return candidate
        return (_REPO_ROOT / candidate).resolve()

    def validate_startup(self) -> None:
        """Verify internal secret and security invariants before serving requests."""
        if self.allow_symlinks:
            raise RuntimeError("SECURITY VIOLATION: allow_symlinks must remain False.")
        if not self.allow_non_loopback and self.host.strip().lower() not in ("127.0.0.1", "::1", "localhost"):
            raise RuntimeError(
                "SECURITY VIOLATION: host must be loopback unless allow_non_loopback=True."
            )
        tok = (self.internal_service_token or "").strip()
        if len(tok) < 16:
            raise RuntimeError(
                "SECURITY VIOLATION: SOMNISENSE_INTERNAL_SERVICE_TOKEN must be configured (>= 16 chars)."
            )


@lru_cache(maxsize=1)
def get_settings() -> ServiceSettings:
    """Cached singleton settings loaded from process environment."""
    return ServiceSettings()
