# SOMNISENSE ADVANCED — Internal FastAPI Simulator Service (`127.0.0.1:8091`)

Isolated, ML-free Python `3.12.16` internal service providing deterministic retrospective playback (`CONTRACT_A_RETROSPECTIVE`) over finalized recording assets without modifying files or triggering AI inference.

## Volatile Playback Lifecycle

- Playback registry state is bounded and held only in process memory. On graceful shutdown or process restart, all active playback state is lost; clients must explicitly reinitialize playback and receive a new playback ID. Playback state is not restored from storage.
- Idle slots expire after `SOMNISENSE_SIMULATOR_SLOT_TTL_SECONDS` and are reclaimed on the next registry access or capacity check. If a source disappears or changes during a window read, the read fails with a sanitized source error and that playback slot is removed; retry by explicitly reinitializing after the source has been restored and verified.
- Source readers open files only for each bounded read and close them before returning. Shutdown clears the registry; it does not delete source artifacts.

## Environment & Execution (`M2-A` / `M2-B`)

- Managed independently via `simulator_service/pyproject.toml` and `simulator_service/uv.lock` with editable local dependency `somnisense-sim` (`../simulator`). Contains **zero** ML dependencies (`torch`, `numpy`, `scipy`, `somnisense_inference` excluded and enforced by test).
- Install dependencies:
  ```powershell
  Push-Location simulator_service
  uv sync
  Pop-Location
  ```
- Requires transient `SOMNISENSE_SIMULATOR_SERVICE_TOKEN` (`>= 16` chars, distinct from `SOMNISENSE_INTERNAL_SERVICE_TOKEN`) and `SOMNISENSE_STORAGE_ROOT`.
- Start using the documented FastAPI application factory (`main.py` defines `create_app()` and `main()` without a module-level `app`):
  ```powershell
  simulator_service\.venv\Scripts\python.exe -m somnisense_sim_service.main
  # Or explicitly:
  simulator_service\.venv\Scripts\python.exe -m uvicorn somnisense_sim_service.main:create_app --factory --host 127.0.0.1 --port 8091 --no-access-log
  ```
- Simulator API tests (`12` tests): `simulator_service\.venv\Scripts\python.exe -m pytest -q tests/test_simulator_api.py` (run inside `simulator_service/`).
