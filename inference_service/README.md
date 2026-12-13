# SOMNISENSE ADVANCED — Internal FastAPI AI Service (`127.0.0.1:8090`)

Isolated Python `3.12.16` internal service (never directly exposed to browser clients) providing:

- `GET /internal/v1/health`: Constant-time `X-Internal-Service-Token` check, CUDA PyTorch `2.11.0+cu128` diagnostics, `allow_pickle=False`, and cryptographic `bundle_manifest.json` + 27-artifact SHA-256 verification.
- `POST /internal/v1/quality-audit`: Path-contained, SHA-256-verified Phase 6B causal quality audit (`SQE v1.0.1`, `phase6b_qc_24_v1`).
- `POST /internal/v1/infer`: Strictly causal `P6B_Hardened6B_DualPath_PlattCal_v1` inference (`CONTRACT_A_RETROSPECTIVE`, APSAA OOF routing vs 4-fold calibrated ensemble mean), atomic `.npz` persistence (`allow_pickle=False`), and hysteresis event reconstruction.
- `POST /internal/v1/timeline-slice`: Decimated 1 Hz timeline slicing preserving `null` SpO₂ and abstention gaps.

## Environment & Execution (`M2-A` / `M2-B`)

- Managed independently via `inference_service/pyproject.toml` and `inference_service/uv.lock` (`somnisense-advanced` installed cleanly as an editable local package + `torch==2.11.0+cu128`; zero `.pth` bridges or `PYTHONPATH` needed).
- Install dependencies:
  ```powershell
  Push-Location inference_service
  uv sync
  Pop-Location
  ```
- Requires transient `SOMNISENSE_INTERNAL_SERVICE_TOKEN` (`>= 16` chars, distinct from simulator token), `SOMNISENSE_STORAGE_ROOT`, and `SOMNISENSE_RUNTIME_BUNDLES_ROOT` (relative values anchor to repository root).
- Run strictly with `--workers 1` (`_BUNDLE_CACHE` and the `6,144 MiB` process-wide audio memory lease are per-process):
  ```powershell
  inference_service\.venv\Scripts\python.exe -m uvicorn somnisense_inference.main:app --host 127.0.0.1 --port 8090 --workers 1
  ```
- Test suite (`18` tests): `inference_service\.venv\Scripts\python.exe -m pytest -q` (run inside `inference_service/`).
