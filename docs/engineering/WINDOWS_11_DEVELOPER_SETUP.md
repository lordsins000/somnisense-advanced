# SOMNISENSE ADVANCED — Windows 11 Developer Installation Guide

This guide covers clean workstation installation for all components of **SOMNISENSE ADVANCED** on Windows 11.

> **Research Boundary:** SOMNISENSE ADVANCED is a **non-clinical academic research prototype** (`NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY`). Do not access `F:\` or modify the frozen `SOMNISENSE Basic` installation.

---

## 1. Verified Host Toolchain Prerequisites

| Tool | Required Version / Constraint | Verified Baseline Version | Notes |
|---|---|---|---|
| **Operating System** | Windows 11 (x64) | Windows 11 | PowerShell 5.1 / 7+ |
| **Git** | Git for Windows | `2.56.0.windows.4` | Repository & worktree operations |
| **Java JDK** | Java `25` (`pom.xml` `<java.version>25</java.version>`) | OpenJDK Temurin `25.0.5.1+2-LTS` | Used via included `backend\mvnw.cmd` Maven Wrapper (`3.x`+) |
| **Node.js & npm** | `node >= 22.12.0`, `npm >= 11.0.0` (`frontend/package.json`) | Node `v26.13.1`, npm `11.20.0` | Required for Vite `8.4.1` & Vitest `5.1.2` |
| **Python & `uv`** | CPython `>=3.12,<3.13` via `uv` | `uv 0.13.9` + managed CPython `3.12.16` | Host global Python (e.g. `3.15.2`) is **not** used; `uv` manages isolated `3.12.16` venvs |
| **Docker Desktop** | Docker Engine + Compose v2 | Docker `29.9.3`, Compose `v5.7.1` | Hosts `postgres:19.0-alpine3.23` (`127.0.0.1:5434`) and Maven Testcontainers |
| **GPU / CUDA (Recommended)** | NVIDIA GPU + Driver supporting CUDA `12.8` | NVIDIA GeForce RTX 5050 Laptop GPU (`8,151 MiB` VRAM, driver `621.24`) | Inference defaults to `torch==2.11.0+cu128`; CPU fallback configured on macOS (`darwin`) |
| **Host CPU & Installed RAM** | x64 Multi-Core Host | Intel Core i7-14650HX, `24 GB` installed (`23.64 GiB` / `25,380,868,096` bytes OS-usable) | Installed RAM is distinct from runtime free-RAM telemetry (observed `4.14–8.75 GiB` available alongside WSL2/Docker and IDE load) |

---

## 2. Clone Repository & Configure `.env`

From repository root (`C:\...\SOMNISENSE_ADVANCED`):

```powershell
Copy-Item .env.example .env
```

Edit `.env` before the first PostgreSQL container boot:
1. Replace `change_me_admin_only`, `change_me_migrator_only`, and `change_me_app_only` with unique local passwords. *(Because [infra/postgres/init/01_init_roles.sh](../../infra/postgres/init/01_init_roles.sh) only runs when `somnisense_advanced_pgdata` is first created, passwords should be set prior to `docker compose up -d postgres`.)*
2. Set `SOMNISENSE_STORAGE_ROOT` and `SOMNISENSE_RUNTIME_BUNDLES_ROOT` using **forward slashes (`/`)** on Windows so Spring Boot's `.env[.properties]` loader and Python `pathlib.Path` agree:
   ```ini
   SOMNISENSE_STORAGE_ROOT=./data/app_storage
   SOMNISENSE_RUNTIME_BUNDLES_ROOT=./data/runtime_bundles
   # Or dedicated workstation drive path:
   # SOMNISENSE_STORAGE_ROOT=I:/SOMNISENSE_ADVANCED_DATA/app_storage
   # SOMNISENSE_RUNTIME_BUNDLES_ROOT=I:/SOMNISENSE_ADVANCED_DATA/runtime_bundles
   ```
3. Leave `SOMNISENSE_INFERENCE_ENABLED=false`, `SOMNISENSE_SIMULATOR_ENABLED=false`, and internal tokens **unset** in `.env`. For ordinary M5/M6 runtime set `SPRING_FLYWAY_ENABLED=false` and `SOMNISENSE_DB_PORT=5435` for isolated Stage 5 `V13`; canonical `V12` `:5434` is rejected by the backend startup guard. Docker Compose host binding remains separate under `SOMNISENSE_POSTGRES_HOST_PORT` (default `5434`). See [Environment and Security Configuration](./ENVIRONMENT_AND_SECURITY_CONFIGURATION.md).

---

## 3. Start PostgreSQL (`127.0.0.1:5434` Canonical `V12` / `127.0.0.1:5435` M5 `V13`)

Ensure Docker Desktop is running (`docker desktop start`), then start the isolated canonical database container from repository root (note: M5 features require isolated `somnisense-stage5-live-postgres` on `:5435` per [M5 Stage 5 Isolated Database Report](../milestones/integration/M5_STAGE5_ISOLATED_DATABASE_REPORT.md) until an authorized V13 cutover on `:5434`):

```powershell
docker compose up -d postgres
docker ps --filter "name=somnisense-advanced-postgres"
```

Expected status: `Up ... (healthy)` publishing `127.0.0.1:5434->5432/tcp`. *(Leave canonical `:5434` at `V12` unless explicitly executing an authorized V13 cutover with `somnisense_migrator`.)*

---

## 4. Install Three Independent Python Environments (`uv sync`)

Per M2-A packaging, root research, `inference_service`, and `simulator_service` each maintain an isolated `3.12.16` virtual environment managed by `uv` with zero manual `.pth` bridges or `PYTHONPATH` overrides:

```powershell
# 1. Root research environment (.venv — Python 3.12.16 + torch 2.11.0+cu128)
uv sync

# 2. Inference service environment (inference_service/.venv — editable somnisense-advanced + CUDA Torch)
Push-Location inference_service
uv sync
Pop-Location

# 3. Simulator service environment (simulator_service/.venv — editable somnisense-sim, zero ML deps)
Push-Location simulator_service
uv sync
Pop-Location
```

Verify lockfiles and PyTorch/CUDA detection without modifying any environment:

```powershell
uv lock --check
Push-Location inference_service; uv lock --check; Pop-Location
Push-Location simulator_service; uv lock --check; Pop-Location

inference_service\.venv\Scripts\python.exe -c "import sys, torch, somnisense_advanced, somnisense_inference; print(sys.version.split()[0], torch.__version__, torch.cuda.is_available())"
simulator_service\.venv\Scripts\python.exe -c "import sys, somnisense_sim, somnisense_sim_service; print(sys.version.split()[0], 'simulator ok')"
```

---

## 5. Provision & Verify the Qualified Runtime Bundle

Follow [Runtime Bundle Provisioning and Verification Guide](./RUNTIME_BUNDLE_PROVISIONING_AND_VERIFICATION_GUIDE.md) to verify `P6B_Hardened6B_DualPath_PlattCal_v1` (`27` artifacts, `8c4b01697e95153748f55a6fc8c93f3fb1b5f14b391fb24a76343fa11eda7358`) inside `SOMNISENSE_RUNTIME_BUNDLES_ROOT` without overwriting existing artifacts.

---

## 6. Resolve Backend Dependencies & Verify Build (`backend/`)

Docker Desktop must be running so Maven Testcontainers can spin up ephemeral `postgres:19.0-alpine3.23` containers:

```powershell
Push-Location backend
.\mvnw.cmd test
Pop-Location
```

The first run downloads Maven dependencies and applies Flyway migrations `V1`–`V13` automatically inside ephemeral Testcontainers PostgreSQL 19 (`28` Java test classes covering V1–V13 migrations, OIDC BFF, RLS context, admin governance, patient consent/portal, durable queue, GPU lease serialization, M6-A atomic storage/dry-run reconciliation, and M6-C observability). `21` unit and V12+/M4/M5/M6 test classes (`67/67` cases) pass with `0` failures and `0` skipped, while `7` pre-V12 legacy integration classes carry `15` known unbound-JDBC/JPA test-harness failures documented in `M3_C_PRE_CUTOVER_READINESS_REPORT.md` (e.g., targeted M6-A/M6-C/M5 suite `-Dtest="ActuatorHealthConfigurationTest,OperationalMetricsTest,RequestCorrelationTest,AtomicFilesystemPromotionTest,ArtifactReconciliationDryRunQualificationTest,M5Stage3BDurableQueueIntegrationTest,M5Stage3CGpuLeaseIntegrationTest"` passes cleanly).

---

## 7. Install Frontend Dependencies & Verify Build (`frontend/`)

```powershell
Push-Location frontend
npm ci
npm run typecheck
npm run lint
npm test
npm run build
Pop-Location
```

Expected result: `18` Vitest test files pass cleanly (`npm test`), `tsc -b --noEmit` and `eslint .` exit `0`, and `vite build` emits `frontend/dist/`. *(Note: Playwright/`@playwright/test` is not declared in `package.json`; interactive Chromium E2E checks in Stage 5C–5D used the cached isolated `chromium-1255` binary via Chrome DevTools Protocol.)*

---

## 8. Common Installation & Startup Troubleshooting

| Symptom | Root Cause | Verified Remediation |
|---|---|---|
| `uv sync` installs wrong Python (`3.15.x`) or fails on packages | Global system Python picked up instead of `uv`-managed Python `3.12` | Ensure `.python-version` (`3.12`) is honored: run `uv python install 3.12.16` then re-run `uv sync` |
| `torch.cuda.is_available()` is `False` on Windows | NVIDIA driver too old for CUDA `12.8` or CPU wheel manually installed | Confirm NVIDIA driver via `nvidia-smi` (RTX 5050 verified on `621.24`), delete `.venv` only after checking `uv lock --check`, and run `uv sync --reinstall-package torch` |
| Spring Boot rejects database/Flyway configuration | Missing/malformed database target, canonical local `:5434`, or Flyway enabled for isolated runtime `:5435` | Set `--spring.profiles.active=local`, `$env:SOMNISENSE_DB_PORT = "5435"`, and `$env:SPRING_FLYWAY_ENABLED = "false"`; never expose or print the datasource URL |
| Spring Boot fails with `Port 8080 was already in use` | Running default `prod` profile (`8080`, e.g., occupied by host `httpd.exe`) instead of `local` | Always start with `--spring.profiles.active=local` (binds `127.0.0.1:8081`) |
| Hibernate `ddl-auto: validate` fails on missing `V13` columns/tables (`:5434`) | Canonical `:5434` is frozen at `V12`, while runtime M5 expects `V13` | Set `$env:SOMNISENSE_DB_PORT = "5435"` and `$env:SPRING_FLYWAY_ENABLED = "false"` for the isolated M5 `V13` database |
| `cmd /c mvnw.cmd ...` drops `-Dspring-boot.run.*` properties | `cmd.exe` quote-stripping around `.cmd` wrapper arguments | Launch `backend\mvnw.cmd` or `npm.cmd` directly via PowerShell `Start-Process` per [LOCAL_OPERATIONS_RUNBOOK.md](./LOCAL_OPERATIONS_RUNBOOK.md) |
| Low available RAM / OOM when running Keycloak + CUDA Inference + JVM together | Runtime available RAM (`4–9 GiB` free out of `23.64 GiB` / `24 GB` installed) becomes tight under concurrent WSL2/Docker + heavyweight JVMs | Do not run `oidc-test` Keycloak concurrently with live GPU inference unless runtime free RAM is `>= 4–5 GiB` |
| `Unable to initialize storage root` / missing backslash folder | Single backslashes (`I:\foo\bar`) stripped by Spring `.env[.properties]` | Always use forward slashes (`I:/foo/bar` or `./data/app_storage`) in `.env` |
| Inference `/internal/v1/health` returns `DEGRADED` (`inference_enabled: false`) | `SOMNISENSE_RUNTIME_BUNDLES_ROOT` missing `P6B_Hardened6B_DualPath_PlattCal_v1` or checksum mismatch | Verify path and run offline check in [RUNTIME_BUNDLE_PROVISIONING_AND_VERIFICATION_GUIDE.md](./RUNTIME_BUNDLE_PROVISIONING_AND_VERIFICATION_GUIDE.md) |
| Testcontainers fails in `.\mvnw.cmd test` | Docker Desktop stopped or Docker socket unreachable | Run `docker desktop start`, wait for `docker ps` to succeed, then retry `.\mvnw.cmd test` |
