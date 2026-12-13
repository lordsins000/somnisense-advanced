# SOMNISENSE ADVANCED — Five-Service Local Operations Runbook

This runbook defines exact startup, health-check, and shutdown procedures for all five local application tiers (`127.0.0.1`).

---

## 1. Service Topology & Port Map

| Service | Host & Port | Runtime Engine | Startup Profile / Worker Policy |
|---|---|---|---|
| **PostgreSQL 19** | `127.0.0.1:5434` (Canonical `V12`) / `127.0.0.1:5435` (Isolated M5 `V13`) | Docker `postgres:19.0-alpine3.23` (`somnisense-advanced-postgres` / `somnisense-stage5-live-postgres`) | Canonical `:5434` (`V12`) vs isolated M5 Stage 5 `:5435` (`V13`, `somnisense_stage5_live_v13_pgdata`) |
| **Inference Service** | `127.0.0.1:8090` | Python `3.12.16` FastAPI (`inference_service/.venv`) | **Strictly `--workers 1`** (`_ACTIVE_AUDIO_MEMORY_BYTES`, `_CUDA_EXECUTION_LOCK`, `GpuFencingTracker`, `/internal/v1/cuda-status`) |
| **Simulator Service** | `127.0.0.1:8091` | Python `3.12.16` FastAPI (`simulator_service/.venv`) | `create_app --factory`, volatile in-memory slot registry (`32` max slots) |
| **Spring Boot Gateway** | `127.0.0.1:8081` | Java `25` Spring Boot `4.2.0` (`backend/`) | **Always `--spring.profiles.active=local`** (`-Xmx512m`), `SPRING_FLYWAY_ENABLED=false`, single JVM (`Semaphore(1)` + `primary_cuda_gpu`) |
| **React + Vite Frontend** | `127.0.0.1:5173` | Node `26` / Vite `8.4.1` (`frontend/`) | Proxies `/api`, `/dev-auth`, `/actuator/health` -> `127.0.0.1:8081` (optional `:8180` Keycloak `oidc-test`, see [`KEYCLOAK_LOCAL_OIDC_RUNBOOK.md`](./KEYCLOAK_LOCAL_OIDC_RUNBOOK.md)) |

> **Port `8080` Conflict Note:** Port `0.0.0.0:8080` is occupied on the baseline Windows host by an unrelated `httpd.exe` process. Default `prod` profile in `application.yml` binds `8080`, so local development **must** activate `--spring.profiles.active=local`, which binds `127.0.0.1:8081` (`SERVER_PORT:8081`).

---

## 2. Transient Multi-Terminal Parent-Process Provisioning

PowerShell `$env:` variables are process-scoped: setting tokens in one terminal will **not** propagate to manually opened separate terminals. To run services in separate console windows with matching ephemeral secrets, use a **single parent PowerShell orchestration window** at the repository root (`C:\Users\LORD\Downloads\Advanced_Minor\SOMNISENSE_ADVANCED`) and launch each service as a child process via `Start-Process`:

- **Ephemeral & Distinct:** Generate two distinct `48`-character hex tokens (`>= 16` chars each) in PowerShell local variables (`$tokInf`, `$tokSim`).
- **Least-Privilege Scoping:** Assign only the required token(s) and flags into `$env:` immediately before each `Start-Process` call, then clear transient `$env:` keys before launching the frontend.
- **Zero Persistence or Exposure:** Never write tokens or `enabled=true` into `.env`, never pass secrets in CLI arguments, and never print `$tokInf` / `$tokSim` to terminal output or logs.

Run this setup once in the **parent PowerShell window** (repo root) before Section 3:

```powershell
# 1. Generate distinct ephemeral tokens (>= 16 chars) in parent-shell variables (do not print; Windows PowerShell 5.1+ compatible)
$b = New-Object byte[] 24
$rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
$rng.GetBytes($b); $tokInf = [BitConverter]::ToString($b).Replace('-','')
$rng.GetBytes($b); $tokSim = [BitConverter]::ToString($b).Replace('-','')
$rng.Dispose()

# 2. Optional portable storage & bundle roots (forward slashes; omit to use ./data/* defaults or backend .env)
$env:SOMNISENSE_STORAGE_ROOT = "I:/SOMNISENSE_ADVANCED_DATA/app_storage"
$env:SOMNISENSE_RUNTIME_BUNDLES_ROOT = "I:/SOMNISENSE_ADVANCED_DATA/runtime_bundles"
```

---

## 3. Tier-by-Tier Startup, Health Checks & Expected Responses

Run all commands below from the **same parent PowerShell window** at the repository root. Each `Start-Process` call spawns its service in a dedicated child console window inheriting only the intended environment variables.

### Tier 1 — PostgreSQL (`127.0.0.1:5435` Isolated M5 `V13` vs. `127.0.0.1:5434` Canonical `V12`)
- **Working Directory:** Repository root (`.`)
- **Database Selection Guardrail:** Canonical `somnisense-advanced-postgres` (`127.0.0.1:5434`) remains frozen at Flyway `V12` until an authorized `V13` cutover is executed, whereas the M5 application code requires `V13` (`patient_consent_events`, `inference_resource_leases`, `prediction_runs` lease columns). For M5 local integration and academic demonstration, target the isolated Path-B container `somnisense-stage5-live-postgres` on `127.0.0.1:5435` (`13|13`, documented in [M5 Stage 5 Isolated Database Report](../milestones/integration/M5_STAGE5_ISOLATED_DATABASE_REPORT.md)).
- **Backend startup guard:** The backend validates the effective Spring datasource and Flyway settings before ordinary singleton initialization. It rejects missing or malformed targets, Flyway enabled for the Stage 5 local runtime target (`:5435`), conflicting `local` + `prod` profiles, and canonical loopback `:5434` in any ordinary application profile. Local `:5434` with Flyway disabled is also rejected; use the isolated V13 target. Testcontainers may use Flyway on random noncanonical ports.
- **Production configuration:** Supply `SOMNISENSE_DB_HOST` and `SPRING_FLYWAY_ENABLED` explicitly; set the latter to `true` only when the selected production database is intended to run configured migrations. Do not point ordinary application startup at canonical local `:5434`. Startup errors omit datasource URLs and credentials.
- **Startup & Health Check:**
  ```powershell
  # Canonical V12 container (:5434):
  docker compose up -d postgres
  docker inspect --format "{{.State.Health.Status}}" somnisense-advanced-postgres

  # Isolated M5 Stage 5 V13 container (:5435, if provisioned per M5 Stage 5 report):
  docker start somnisense-stage5-live-postgres
  docker inspect --format "{{.State.Health.Status}}" somnisense-stage5-live-postgres
  ```
  Expected: `healthy`. For optional local Keycloak (`127.0.0.1:8180`, `oidc-test`), follow [`KEYCLOAK_LOCAL_OIDC_RUNBOOK.md`](./KEYCLOAK_LOCAL_OIDC_RUNBOOK.md) (check available host RAM separately from the `24 GB` installed / `23.64 GiB` OS-usable baseline before running Keycloak concurrently with CUDA `:8090` and sibling Docker workloads, keeping `>= 4–5 GiB` free headroom).

### Tier 2 — FastAPI Inference Service (`127.0.0.1:8090`, Single Worker)
- **Child Working Directory:** `inference_service/`
- **Scoped Environment:** `SOMNISENSE_INTERNAL_SERVICE_TOKEN` (`$tokInf`), `SOMNISENSE_STORAGE_ROOT`, `SOMNISENSE_RUNTIME_BUNDLES_ROOT`, optional `SOMNISENSE_ACTIVE_BUNDLE_ID` (`P6B_Hardened6B_DualPath_PlattCal_v1`). Does **not** receive `SOMNISENSE_SIMULATOR_SERVICE_TOKEN` or enablement flags.
- **Startup Command (Child Console Window):**
  ```powershell
  Remove-Item Env:SOMNISENSE_SIMULATOR_SERVICE_TOKEN,Env:SOMNISENSE_INFERENCE_ENABLED,Env:SOMNISENSE_SIMULATOR_ENABLED -ErrorAction SilentlyContinue
  $env:SOMNISENSE_INTERNAL_SERVICE_TOKEN = $tokInf
  Start-Process -FilePath "$PWD\inference_service\.venv\Scripts\python.exe" `
    -ArgumentList "-m","uvicorn","somnisense_inference.main:app","--host","127.0.0.1","--port","8090","--workers","1" `
    -WorkingDirectory "$PWD\inference_service"
  ```
  *(Never pass `--workers > 1`: `_BUNDLE_CACHE`, `_CUDA_EXECUTION_LOCK`, `GpuFencingTracker` in `gpu_admission.py`, and the `6,144 MiB` audio memory tracker in `audio_safety.py` are process-local, and parallel CUDA workers exceed the `8,151 MiB` RTX 5050 VRAM budget. Spring Boot also enforces singleton DB GPU leasing via `X-GPU-Lease-Token` / `X-GPU-Fencing-Generation` and queries `/internal/v1/cuda-status` before claiming queued runs.)*
- **Health Check & Expected Response (Parent Shell):**
  ```powershell
  Invoke-RestMethod -Uri "http://127.0.0.1:8090/internal/v1/health" -Headers @{ "X-Internal-Service-Token" = $tokInf }
  ```
  Expected `200 OK` JSON fields: `"status": "UP"`, `"torch_version": "2.11.0+cu128"`, `"torch_device": "cuda"`, `"allow_pickle": false`, `"inference_enabled": true`, `"runtime_bundle.manifest_verified": true`, `"artifact_count": 27`.

### Tier 3 — FastAPI Simulator Service (`127.0.0.1:8091`)
- **Child Working Directory:** `simulator_service/`
- **Scoped Environment:** `SOMNISENSE_SIMULATOR_SERVICE_TOKEN` (`$tokSim`, distinct from `$tokInf`), `SOMNISENSE_STORAGE_ROOT`. Does **not** receive `SOMNISENSE_INTERNAL_SERVICE_TOKEN` or enablement flags.
- **Startup Command (Child Console Window, Factory Entry Point):**
  ```powershell
  Remove-Item Env:SOMNISENSE_INTERNAL_SERVICE_TOKEN,Env:SOMNISENSE_INFERENCE_ENABLED,Env:SOMNISENSE_SIMULATOR_ENABLED -ErrorAction SilentlyContinue
  $env:SOMNISENSE_SIMULATOR_SERVICE_TOKEN = $tokSim
  Start-Process -FilePath "$PWD\simulator_service\.venv\Scripts\python.exe" `
    -ArgumentList "-m","somnisense_sim_service.main" `
    -WorkingDirectory "$PWD\simulator_service"
  ```
  *(Equivalent factory CLI: `... -ArgumentList "-m","uvicorn","somnisense_sim_service.main:create_app","--factory","--host","127.0.0.1","--port","8091","--no-access-log"`. Plain `uvicorn ...:app` fails because `main.py` exposes `create_app()` instead of module-level `app`.)*
- **Health Check & Expected Response (Parent Shell):**
  ```powershell
  Invoke-RestMethod -Uri "http://127.0.0.1:8091/internal/v1/health" -Headers @{ "X-Internal-Service-Token" = $tokSim }
  ```
  Expected `200 OK`: `"status": "UP"`, `"milestone_stage": "M1-C3"`, `"contract_enforcement": "CONTRACT_A_RETROSPECTIVE"`, `"active_playback_slots": 0`, `"max_playback_slots": 32`.

### Tier 4 — Spring Boot REST Gateway (`127.0.0.1:8081`)
- **Child Working Directory:** `backend/`
- **Scoped Environment:** `SOMNISENSE_DB_PORT` (`"5435"` for isolated M5 `V13` DB), `SPRING_FLYWAY_ENABLED="false"` (mandatory on normal application startup so `.env` migrator credentials never execute unintended migrations), both matching tokens (`SOMNISENSE_INTERNAL_SERVICE_TOKEN` = `$tokInf`, `SOMNISENSE_SIMULATOR_SERVICE_TOKEN` = `$tokSim`), and both transient enablement flags (`SOMNISENSE_INFERENCE_ENABLED="true"`, `SOMNISENSE_SIMULATOR_ENABLED="true"`). When invoked via `mvnw.cmd`/`npm.cmd` wrappers, prefer `Start-Process` directly over `cmd.exe /c` string quoting so `-Dspring-boot.run.*` arguments are preserved cleanly.
- **Safe value check (never print a datasource URL or credentials):** `Write-Output "DB_PORT=$env:SOMNISENSE_DB_PORT FLYWAY=$env:SPRING_FLYWAY_ENABLED PROFILE=local"`. Expected values are `DB_PORT=5435 FLYWAY=false PROFILE=local`. The local YAML defaults the DB port to `:5435` but defaults `SPRING_FLYWAY_ENABLED` to `true`; if the environment/.env override is absent, the startup guard rejects the local `:5435` + Flyway-enabled combination. Explicitly set `SPRING_FLYWAY_ENABLED=false` for ordinary local runtime. An unsafe port or Flyway override is rejected.
- **Startup Command (Child Console Window):**
  ```powershell
  $env:SOMNISENSE_DB_PORT = "5435"
  $env:SPRING_FLYWAY_ENABLED = "false"
  $env:SOMNISENSE_INTERNAL_SERVICE_TOKEN = $tokInf
  $env:SOMNISENSE_SIMULATOR_SERVICE_TOKEN = $tokSim
  $env:SOMNISENSE_INFERENCE_ENABLED = "true"
  $env:SOMNISENSE_SIMULATOR_ENABLED = "true"
  Start-Process -FilePath "$PWD\backend\mvnw.cmd" `
    -ArgumentList "spring-boot:run","-Dspring-boot.run.profiles=local","-Dspring-boot.run.jvmArguments=-Xmx512m" `
    -WorkingDirectory "$PWD\backend"
  ```
- **Health Check & Expected Response (Parent Shell):**
  ```powershell
  Invoke-RestMethod -Uri "http://127.0.0.1:8081/actuator/health"
  ```
  Expected `200 OK`: `{"status":"UP","groups":["liveness","readiness"]}`. `/actuator/health/liveness` is process-focused and excludes PostgreSQL. `/actuator/health/readiness` includes `readinessState` and the database indicator; database outage returns HTTP `503`. Health detail and component output are disabled. PowerShell 5.1 `Invoke-WebRequest` may return Actuator JSON `.Content` as `byte[]`; `Invoke-RestMethod` parses JSON directly.

### Health, metrics and log privacy

- Backend health endpoints are public for local probe compatibility and expose only aggregate status. Liveness does not depend on PostgreSQL; readiness does. No component detail, exception text, connection data or storage paths are returned.
- Backend `/actuator/metrics/**` is exposed only to authenticated `ROLE_system_admin`; no Prometheus exporter or remote scrape endpoint is enabled. Do not forward it through Vite or an external proxy.
- Inference and simulator `/internal/v1/liveness`, `/internal/v1/readiness` and `/internal/v1/metrics` require their existing internal service token. Inference readiness reports `503` if its runtime bundle is unverified. Health verification is cached for 30 seconds; inference execution still performs strict bundle verification before loading/executing artifacts. Simulator readiness describes process/volatile registry availability; full capacity is reported as a metric and does not itself mark the process unready.
- Metrics use fixed operation/outcome labels only. Queue depth/oldest age, GPU lease outcomes and active execution, inference duration/outcome, filesystem operation duration/failure/bytes, and simulator active slots/capacity contain no patient, tenant, session, run, playback or request IDs.
- Backend queue metric aggregation retains one in-process snapshot per tenant observed by the worker; entries are not currently evicted and can become stale if a tenant stops being polled. This is a low-priority memory/metric freshness limitation; metrics remain identifier-free and no cleanup or queue behavior is implied.
- Application telemetry is structured JSON with the C1 opaque UUID correlation ID and bounded fields. Never add tokens, bodies, physiological samples, patient data, actor identifiers, host paths or exception messages. Keep simulator Uvicorn `--no-access-log` enabled because access logs can include query parameters.

### Tier 5 — React + Vite Frontend (`http://127.0.0.1:5173`)
- **Child Working Directory:** `frontend/`
- **Scoped Environment:** Clear all internal tokens and service flags from the parent shell **before** spawning Vite so the frontend never inherits backend secrets. Optional `DEV_API_PROXY_TARGET` (defaults to `http://127.0.0.1:8081` in `vite.config.ts`).
- **Startup Command (Child Console Window):**
  ```powershell
  Remove-Item Env:SOMNISENSE_INTERNAL_SERVICE_TOKEN,Env:SOMNISENSE_SIMULATOR_SERVICE_TOKEN,Env:SOMNISENSE_INFERENCE_ENABLED,Env:SOMNISENSE_SIMULATOR_ENABLED -ErrorAction SilentlyContinue
  Remove-Variable tokInf,tokSim -ErrorAction SilentlyContinue
  Start-Process -FilePath "npm.cmd" -ArgumentList "run","dev" -WorkingDirectory "$PWD\frontend"
  ```
- **Health Check:** Open `http://127.0.0.1:5173/` or verify Vite dev proxy `http://127.0.0.1:5173/actuator/health` returns `200 {"status":"UP"}`. *(Do **not** use `npm run preview` on `:4173` for full-stack integration; `vite.config.ts` only configures API proxying on `server` `:5173`.)*

---

## 4. Safe Shutdown & Fail-Closed Verification

Shut down stateless tiers cleanly in reverse order so active async tasks finish before terminating downstream Python workers:

1. **Await active runs:** Confirm zero `prediction_runs` remain in non-terminal states (`QUEUED`/`INFERRING`), or allow `InferenceClientConfig`'s 10 s shutdown await window to drain.
2. **Stop Tier 5 (Vite `:5173`):** Press `Ctrl+C` in the spawned Vite child console window.
3. **Stop Tier 4 (Spring Boot `:8081`):** Press `Ctrl+C` cleanly in the spawned Maven/Spring Boot child console window (avoid sudden kills mid-run; on restart, `ApplicationReadyEvent` startup recovery preserves unclaimed `QUEUED` runs for automatic draining, clears expired `primary_cuda_gpu` leases while preserving monotonic `fencing_generation`, and marks expired leased in-flight runs `FAILED` / `WORKER_LEASE_EXPIRED` or unleased active runs `FAILED` / `ORPHANED_BY_RESTART`). *(Note: unpromoted crash-residue `.npz` files under `sessions/{sessionId}/runs/{runId}/attempts/` remain ignored on canonical reads and require manual/periodic cleanup if a JVM died mid-inference.)*
4. **Stop Tiers 2 & 3 (`:8090` & `:8091`):** Press `Ctrl+C` cleanly in each spawned Python child console window. Expect volatile simulator slots to reset to `0`.
5. **Confirm transient variables cleared & verify closed ports (Parent Shell):**
   ```powershell
   Remove-Item Env:SOMNISENSE_DB_PORT,Env:SPRING_FLYWAY_ENABLED,Env:SOMNISENSE_INTERNAL_SERVICE_TOKEN,Env:SOMNISENSE_SIMULATOR_SERVICE_TOKEN,Env:SOMNISENSE_INFERENCE_ENABLED,Env:SOMNISENSE_SIMULATOR_ENABLED -ErrorAction SilentlyContinue
   Remove-Variable tokInf,tokSim -ErrorAction SilentlyContinue
   @(5173,8081,8090,8091) | ForEach-Object { $p=$_; $c=Get-NetTCPConnection -LocalPort $p -State Listen -ErrorAction SilentlyContinue; Write-Host "PORT ${p}: $(if($c){'LISTEN'}else{'CLOSED'})" }
   ```
6. **PostgreSQL (`:5434` / `:5435`):** Leave the active container running if continuing local work, or run `docker compose stop postgres` / `docker stop somnisense-stage5-live-postgres`. **Never run `docker compose down -v`.**

---

## 5. Common Runtime Failure Modes

| Error / HTTP Status | Meaning | Resolution |
|---|---|---|
| `501 SIMULATOR_SERVICE_DISABLED` or `501 INFERENCE_SERVICE_M1B_PENDING` | Fail-closed flags still `false` | Restart `:8081` with transient `SOMNISENSE_SIMULATOR_ENABLED=true` / `SOMNISENSE_INFERENCE_ENABLED=true` |
| `504 INFERENCE_SERVICE_UNREACHABLE_OR_TIMEOUT` / `504 SIMULATOR_SERVICE_UNREACHABLE_OR_TIMEOUT` | `:8090` or `:8091` stopped or timed out | Verify Python health endpoints; note mid-inference HTTP read timeouts fail non-retryably and retain DB GPU lease up to `60s` expiry before recovery |
| `GPU_LEASE_BUSY` / `CUDA_INFERENCE_BUSY` (queued deferral) | Another run or GPU worker holds `primary_cuda_gpu` / `_CUDA_EXECUTION_LOCK` | Expected serialization behavior; run stays `QUEUED` via bounded `2s..15s` backoff without consuming `attempt_count` |
| `500 STORAGE_CHECKSUM_MISMATCH` | Stored WAV/SpO₂ asset or output `.npz` failed SHA-256 verification | Fail-closed integrity protection; inspect disk asset vs DB SHA-256 checksum |
| `502 INFERENCE_AUTH_FAILED` / `502 SIMULATOR_AUTH_FAILED` / `INVALID_INTERNAL_TOKEN` | Backend and FastAPI internal tokens differ or tokens collide | Ensure distinct matching `>= 16`-char tokens in Spring Boot and target FastAPI shells |
| `404 PLAYBACK_INSTANCE_NOT_FOUND` | Simulator `:8091` restarted or TTL (`1800 s`) expired | Re-initialize playback slot from UI (`Initialize Playback Slot`) |
| `409 SESSION_NOT_FINALIZED` | Attempted simulator/QC/inference on unfinalized session | Finalize streams cleanly via `Recording Detail -> Finalize Recording` first |
| `403 PATIENT_PORTAL_LINK_REQUIRED` / `PATIENT_CONSENT_REQUIRED` | Patient account lacks an `ACTIVE` 1:1 `patient_user_links` row or `GRANTED` `PORTAL_SUMMARY_READ` consent | Provision 1:1 link via `/patients` or `/admin` (`system_admin`) and ensure active consent |
