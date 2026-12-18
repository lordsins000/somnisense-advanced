# SOMNISENSE ADVANCED — Local Runtime Quickstart (Windows 11)

> **Non-Clinical Research Prototype:** SOMNISENSE ADVANCED is a research workstation for retrospective SpO2 and nocturnal acoustic signal quality assessment (`SQE v1.0.1`), causal multimodal fusion (`P6B_Hardened6B_DualPath_PlattCal_v1`), and abstention-aware event analysis. It is **not** intended for clinical diagnosis, screening, or treatment.

---

## 1. Prerequisites

| Requirement | Verified Version / Requirement |
|---|---|
| Operating System | Windows 11 with Windows PowerShell 5.1+ |
| Java & Maven | Temurin OpenJDK 25 + `backend\mvnw.cmd` (Maven `3.9.16` wrapper; also supports cached Maven `3.9.x`/`3.10.x` in `%USERPROFILE%\.m2`) |
| Python + uv | `uv` with CPython `3.12.x` (`inference_service` uses PyTorch `2.11.0+cu128`) |
| Node.js | Node `>= 22.12` (verified `v26.13.1`) and npm `>= 11.0` |
| Docker Desktop | Running Docker daemon with `postgres:19.0-alpine3.23` |
| GPU (Optional) | NVIDIA RTX 5050 Laptop GPU (`8,151 MiB` VRAM, CUDA 12.8); falls back to CPU if CUDA unavailable |
| Storage | Source on `C:`; frozen bundles (`I:\SOMNISENSE_ADVANCED_DATA\runtime_bundles\P6B_Hardened6B_DualPath_PlattCal_v1`) and runtime logs/storage (`I:\SOMNISENSE_ADVANCED_DATA\runtime_r7`) on `I:` |
| RAM Headroom | `>= 3.5 GiB` free physical RAM recommended before launch (`start-local.ps1` warns if lower without closing your apps) |

**Protected Resources Never Touched by R7 Controls:**
- Canonical PostgreSQL `:5434` (`somnisense-advanced-postgres`) and isolated Stage 5 DB `:5435`
- Pre-existing sibling containers (such as `:8088` SOMNISENSE Basic)
- `F:` drive and raw `ScienceDB_19070.zip` / `MESA` archives

---

## 2. First-Time Setup (Per Worktree)

Run once inside your runtime worktree root (`C:\Users\LORD\Downloads\Advanced_Minor\SOMNISENSE_ADVANCED_R7_WT`):

```powershell
# 1. Inference Python virtualenv (PyTorch CUDA + FastAPI)
Push-Location .\inference_service; uv sync --frozen; Pop-Location

# 2. Simulator Python virtualenv
Push-Location .\simulator_service; uv sync --frozen; Pop-Location

# 3. Frontend packages
Push-Location .\frontend; npm ci; Pop-Location

# 4. Pre-compile backend classes cleanly (also run automatically on first start-local.ps1 if missing)
.\backend\mvnw.cmd -f .\backend\pom.xml test-compile
```

No `.env` secrets need to be saved on disk for daily runtime control: `start-local.ps1` generates fresh transient tokens and disposable PostgreSQL passwords per session, scopes them strictly to the required processes, and deletes the temporary secrets file on `stop-local.ps1`.

---

## 3. Daily Startup, Monitoring, and Shutdown

Open one PowerShell window in the runtime worktree root:

```powershell
# Start all 5 tiers (disposable PG19 on dynamic localhost port -> Inference :8090 -> Simulator :8091 -> Spring Boot :8081 -> Vite :5173)
.\scripts\runtime\start-local.ps1

# Check live service health, PG19 readiness, GPU busy/idle state, and owned PIDs
.\scripts\runtime\status-local.ps1

# Safely stop only the owned processes + disposable PG19 container (preserves logs and generated data; idempotent)
.\scripts\runtime\stop-local.ps1
```

- **Application URL:** `http://127.0.0.1:5173/`
- All services bind strictly to `127.0.0.1` (loopback only; never exposed to LAN or public internet).
- Runtime enforces single-instance policies: **1 Spring Boot JVM (`-Xmx512m`)**, **1 Uvicorn inference worker (`--workers 1`)**, and singleton GPU fencing (`primary_cuda_gpu`).

---

## 4. Using the Local Application

1. **Local Development Sign-In:**
   - Open `http://127.0.0.1:5173/` and click **Sign In** (top-right or **Sign In (Local Dev Auth)** on the Overview page).
   - Enter a subject identifier (for example `demo.researcher`) and select `researcher_analyst` (or `system_admin`, `clinician_reviewer`, `ml_operator`, `patient`).
   - The bearer token remains strictly in browser memory (never persisted to `localStorage`/`sessionStorage`). Navigate via the sidebar links rather than browser reload so the in-memory session stays active.
2. **Create & Upload a Synthetic Recording (`/recordings`):**
   - Create a synthetic session (`SYNTHETIC_SIM`, `CONTRACT_A_RETROSPECTIVE`), upload PCM16 mono/stereo WAV (`RAW_AUDIO_WAV`, `4,000–48,000 Hz`) and UTF-8 1 Hz SpO2 CSV (`SPO2_1HZ_CSV`, columns `timestamp_s,spo2`), then **Finalize** the session.
3. **Run Virtual Simulator (`/simulator`):**
   - Initialize a volatile playback slot over the finalized session and test **Play**, **Pause**, **Resume**, **Seek**, playback speed (`0.125x`–`16x`), and synchronized 1 Hz/audio window reads.
4. **Run Signal Quality Assessment (`/signal-quality`):**
   - Trigger retrospective causal SQE `v1.0.1` (default profile `R6_Composite_Hardened6B`) to generate `phase6b_qc_24_v1` audio/SpO2 validity metrics.
5. **Execute Frozen Model Inference & Inspect Results (`/inference-runs` -> `/event-analysis`):**
   - Dispatch an async run with `P6B_Hardened6B_DualPath_PlattCal_v1`. `PredictionRunEntity.maxAttempts` remains `1` and automatic retries remain disabled.
   - Once `COMPLETED`, inspect calibrated probability traces (`CALIBRATED_TRAIN_ONLY`), branch gate weights (`meanGatePhys`, `meanGateAudio`), abstention/masking reasons, and **Predicted Event Rate (/valid hr)** in `/event-analysis`.

---

## 5. Inspecting Service Health & Evidence Locations

- **PowerShell Status:** `.\scripts\runtime\status-local.ps1` (or `-Json`)
- **Backend Health Probes:** `http://127.0.0.1:8081/actuator/health`, `/readiness`, `/liveness`
- **Admin Audit & Metrics:** Query `/api/v1/audit-logs` or `http://127.0.0.1:8081/actuator/metrics` using a `system_admin` bearer token.
- **Persistent R7 Artifacts (preserved across `stop-local.ps1`):**
  - Logs (per-run): `I:\SOMNISENSE_ADVANCED_DATA\runtime_r7\logs\<runId>\`
  - Storage (`.wav`, `.csv`, published `.npz`): `I:\SOMNISENSE_ADVANCED_DATA\runtime_r7\app_storage\`
  - Curated Demonstration Package: `I:\SOMNISENSE_ADVANCED_DATA\demo_package\`

---

## 6. CPU vs GPU Execution

- Before launching `:8090`, `start-local.ps1` probes `torch.cuda.is_available()` inside `inference_service\.venv`.
- When CUDA 12.8 and the RTX 5050 Laptop GPU are available, `inference_service` executes on `cuda` with strict `--workers 1` and PostgreSQL `primary_cuda_gpu` fencing. If CUDA is unavailable, PyTorch falls back to CPU cleanly.

---

## 7. Common Errors & Troubleshooting

| Error Category | Meaning | Resolution |
|---|---|---|
| `[MISSING_DEPENDENCY]` | Missing `.venv`, `node_modules`, Docker daemon, Java, or Maven | Start Docker Desktop and run Section 2 First-Time Setup steps |
| `[INSUFFICIENT_RESOURCES]` | Critical low disk (`C:`/`I:`) or low RAM warning | Free disk space or close unused desktop apps if host RAM is heavily loaded |
| `[PORT_CONFLICT]` | Port `8090`, `8091`, `8081`, or `5173` already occupied | Run `status-local.ps1` / `stop-local.ps1` if an R7 session is active, or inspect the external listener (`Get-NetTCPConnection`) — R7 refuses to kill unknown processes |
| `[DATABASE_STARTUP_ERROR]` | PG19 container or Flyway V1–V14 / RLS check failed | Check Docker Desktop status and inspect `logs\<runId>\flyway.log` |
| `[MODEL_ARTIFACT_ERROR]` | Missing or SHA-256-mismatched bundle under `I:\SOMNISENSE_ADVANCED_DATA\runtime_bundles` | Verify bundle directory and `bundle_manifest.json` integrity |
| `[SERVICE_HEALTH_ERROR]` | Service failed `/health` or `/readiness` within timeout | Inspect `inference.*.log`, `simulator.*.log`, `backend.*.log`, or `frontend.*.log` under `runtime_r7\logs\<runId>\` |

---

## 8. Local-Only Security Limitations

- Local development uses `LocalDevAuthController` (`/dev-auth/token`) strictly under `--spring.profiles.active=local` bound to `127.0.0.1`; this profile is fail-closed blocked in `prod`.
- Keycloak OIDC (`:8180`, `oidc-test`) is not started by `start-local.ps1`.
- Never expose `:5173`, `:8081`, `:8090`, `:8091`, or the disposable PG19 port beyond loopback `127.0.0.1`.
