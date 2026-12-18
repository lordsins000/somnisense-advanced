# R0–R6 Local Runtime Validation, Model Execution, and End-to-End Demonstration Report

**Final Verdict:** **PASS WITH CONDITIONS** — Complete five-tier local runtime startup, synthetic simulator playback, causal SQE v1.0.1, GPU-accelerated frozen model (`P6B_Hardened6B_DualPath_PlattCal_v1`) inference, durable PostgreSQL 19 queue/lease execution, and live React 19 UI visualization succeeded end-to-end on Windows 11 with specific non-critical environment/configuration conditions documented below.  
**Notice:** Non-clinical research prototype only. Not validated for clinical diagnosis, screening, or treatment. Real-data / MESA / ScienceDB 19070 qualification remains `NOT ASSESSED / BLOCKED`.

---

## 1. Exact Git Baseline and Worktree Information

- **Repository:** `lordsins000/somnisense-advanced`
- **Reference Branch & Baseline:** `integration/phase1-core-remediation` @ `72b8f5322c6c65f83deab872d6634b0125b23494`
- **Runtime Worktree:** `C:\Users\LORD\Downloads\Advanced_Minor\SOMNISENSE_ADVANCED_RUNTIME_WT`
- **Runtime Branch:** `runtime/r0-r6-validation` (local-only; zero pushes, zero merges)
- **Preserved Sibling Worktrees:** `SOMNISENSE_ADVANCED` (`20f4fdb`), `SOMNISENSE_ADVANCED_P2_P3_INTEGRATION_WT` (`c268417`), `SOMNISENSE_ADVANCED_P2_WT` (`e26753d`), `SOMNISENSE_ADVANCED_P3_WT` (`ee68130`), `SOMNISENSE_ADVANCED_P4_P5_WT` (`8bc64b1`), detached Kilo (`17af181`) — all left untouched.

---

## 2. R0 — Environment Versions and Dependency Availability

| Component | Observed Version / State | Result |
|---|---|---|
| OS & Shell | Windows 11 Home Single Language (`10.0.26300`), Windows PowerShell 5.1 | **PASS** |
| Java & Build Tool | Temurin OpenJDK `25.0.5.1+2-LTS`; cached Maven `3.10.1` (`mvnw.cmd` present) | **PASS** |
| Python & Packaging | Host `Python 3.15.2`; `uv 0.13.9` synced isolated `.venv`s on CPython `3.12.16` | **PASS** |
| PyTorch & GPU Hardware | `torch==2.11.0+cu128`; NVIDIA GeForce RTX 5050 Laptop GPU (`Driver 621.24`, `8151 MiB` total / `7172 MiB` free initially) | **PASS** |
| Node.js & Frontend | Node `v26.13.1`, npm `11.20.0`; `npm ci` installed `282` packages cleanly | **PASS** |
| Docker Engine & PG Image | Docker `29.10.2` (`57d3ebd`); `postgres:19.0-alpine3.23` (`40ad7e457013`, `435 MB`) | **PASS** |
| Disk Storage (`C:` / `I:`) | `C:` NTFS `72.38 GB` free / `300.67 GB`; `I:` (`INVENTORY`) NTFS `143.53 GB` free / `252 GB`; `F:` unused | **PASS** |
| Host Physical RAM | `23.64 GiB` (`24,786,004 KiB`) usable; pre-test free physical RAM `0.82–2.95 GiB` (`16.5 GiB` pagefile free) due to running Docker/desktop apps | **PASS WITH CONDITIONS** |
| Protected Targets & Archives | `:5434` (`somnisense-advanced-postgres`), pre-existing `somnisense-*-1` containers (`:8088`), `:5435`, and `ScienceDB_19070.zip` untouched | **PASS** |
| Frozen Bundle Root | `I:\SOMNISENSE_ADVANCED_DATA\runtime_bundles\P6B_Hardened6B_DualPath_PlattCal_v1\bundle_manifest.json` (`27` artifacts) | **PASS** |

**Required Service Topology (Loopback `127.0.0.1` Only):**
1. Disposable PostgreSQL 19 (`somnisense-runtime-pg19-r0r6` -> `127.0.0.1:32769`, dynamic port, `--memory 256m`).
2. Inference FastAPI (`127.0.0.1:8090`, `--workers 1`, scoped `SOMNISENSE_INTERNAL_SERVICE_TOKEN`).
3. Simulator FastAPI (`127.0.0.1:8091`, `--no-access-log`, scoped `SOMNISENSE_SIMULATOR_SERVICE_TOKEN`).
4. Spring Boot Gateway (`127.0.0.1:8081`, `--spring.profiles.active=local`, `-Xmx512m`, `SPRING_FLYWAY_ENABLED=false`).
5. React + Vite Dev Server (`127.0.0.1:5173`, proxying `/api`, `/dev-auth`, `/actuator/health` -> `127.0.0.1:8081`, zero backend secrets inherited).

---

## 3. R1 — Database Initialization, Migration, and Downstream Service Startup

- **Disposable PG19 Container:** `somnisense-runtime-pg19-r0r6` (`postgres:19.0-alpine3.23`) bound strictly to `127.0.0.1:32769->5432/tcp`, database `somnisense_runtime_r0r6`.
- **Init Script CRLF Condition:** Initial container boot failed when mounting [`infra/postgres/init/01_init_roles.sh`](file:///C:/Users/LORD/Downloads/Advanced_Minor/SOMNISENSE_ADVANCED_RUNTIME_WT/infra/postgres/init/01_init_roles.sh) directly on Windows because Git checkout wrote CRLF line endings (`/bin/sh^M: bad interpreter: No such file or directory`). Without modifying repository source, an LF-normalized copy was mounted from scratch storage for the disposable container; roles initialized cleanly on restart.
- **Flyway Migrations V1–V14:** Executed transiently under `somnisense_migrator` via `Flyway` Java API (`FLYWAY_MIGRATIONS_EXECUTED=14 TARGET_VERSION=14 SUCCESS=true`, `00:00.800s`); verified all `14` rows `success = t` in `flyway_schema_history`.
- **Least-Privilege Roles & RLS:**
  - `somnisense_app` and `somnisense_migrator` confirmed `rolsuper=f`, `rolinherit=f`, `rolcreaterole=f`, `rolcreatedb=f`, `rolcanlogin=t`, `rolbypassrls=f`.
  - **`23/23`** non-history `public` base tables confirmed `ENABLE` + `FORCE ROW LEVEL SECURITY`.
  - Direct `psql` check as `somnisense_app`: empty tenant/role GUCs returned `0` rows from `patients`; `ROLE_system_admin` + `default_research_tenant` returned `1` active tenant.
  - Seeded `model_versions` confirmed `P6B_Hardened6B_DualPath_PlattCal_v1` (`sha16: 8c4b01697e951537`).
- **Downstream FastAPI Startup:**
  - Inference (`127.0.0.1:8090`, `--workers 1`, PID `31456`): `/internal/v1/health` `200 OK` (`status: "UP"`, `torch_device: "cuda"`, `runtime_bundle.manifest_verified: true`, `artifact_count: 27`); `/internal/v1/cuda-status` `{"busy":false,"active_slot":null}`; unauthenticated probe rejected `401`.
  - Simulator (`127.0.0.1:8091`, PID `10652`): `/internal/v1/health` `200 OK` (`status: "UP"`, `milestone_stage: "M1-C3"`, `contract_enforcement: "CONTRACT_A_RETROSPECTIVE"`, `active_playback_slots: 0`, `max_playback_slots: 32`); unauthenticated probe rejected `401`.

---

## 4. R2 — Backend and Frontend Startup, Auth, RBAC, CSRF, and CORS

- **Spring Boot Gateway (`127.0.0.1:8081`, single JVM `-Xmx512m`, PID `31612`, `SPRING_FLYWAY_ENABLED=false`, `somnisense_app` only):**
  - Started cleanly (`Started SomnisenseAdvancedApplication in 6.314 seconds`), HikariPool connected to `127.0.0.1:32769/somnisense_runtime_r0r6`.
  - `/actuator/health` -> `200 {"groups":["liveness","readiness"],"status":"UP"}`; `/readiness` -> `200 {"status":"UP"}`; `/liveness` -> `200 {"status":"UP"}`.
  - `/actuator/metrics` as `r5_admin` (`system_admin`) -> `200 OK` (`112` meters, including all `9` `somnisense.*` meters).
- **Frontend Dev Server (`127.0.0.1:5173`, Vite `8.4.1`, PID `31180`):**
  - Ready in `1249 ms`; `/` returned `200`; Vite proxy `/actuator/health` -> `200 {"status":"UP"}`.
- **Auth, CSRF, CORS & RBAC Verification (through Vite proxy):**
  - Unauthenticated `/api/v1/auth/me` & `/api/v1/models`: `401`.
  - `/api/v1/auth/csrf`: `200` (`headerName`, `parameterName`, `token` returned).
  - Direct cross-origin `OPTIONS` to `:8081` for both `http://127.0.0.1:5173` and `https://evil.example`: `401` with `Access-Control-Allow-Origin: None` (strict same-origin Vite `/api/v1` proxy isolation).
  - RBAC matrix: `r2_admin` `/auth/me` `200` (`ACTIVE`, `system_admin`) & `/admin/tenants` `200`; `r2_researcher` `/admin/users` `403 ADMIN_ROLE_REQUIRED`; `r2_ml_op` `/models` `200` & `POST /patients` `403`; `r2_reviewer` `POST /sessions` `403`; `r2_patient` `GET /sessions` `403`.
  - `GET /api/v1/audit-logs?limit=20` confirmed durable `ALLOW` and `DENY` PostgreSQL entries.

---

## 5. R3 — Virtual Simulator Validation & SQE v1.0.1

Executed via Vite proxy -> Spring Boot Gateway -> Simulator (`:8091`) & Inference SQE (`:8090`) using generated synthetic 4 kHz PCM16 WAV + 1 Hz `timestamp_s,spo2` CSV inputs stored on `I:\SOMNISENSE_ADVANCED_DATA\runtime_validation\synthetic_inputs\`:

| Scenario | Session / Playback ID | Observed Behavior & Outputs | Result |
|---|---|---|---|
| **R3-A Normal 120s (`ADV_SIM_0301`)** | Session `56974e5c-82ee-423b-bfa7-3a59a7c83383`; Playback `2b450a31-3ddc-4be6-aea2-842d3fe2c73f` | WAV `960,044 B` (`4000 Hz`, idempotent replay `200`), CSV `120` rows; finalized `STREAM_VALIDATED`; state transitions `READY -> play -> PLAYING -> seek(40s) -> pause -> PAUSED -> resume -> PLAYING -> set_speed(2.0x) -> stop -> STOPPED`; window `[40.0, 45.0)s` returned `20,000` audio frames + `5` SpO2 rows (`t=40.0s, spo2=92.06`); deleted `204` | **PASS** |
| **R3-B Missing-Data 120s (`ADV_SIM_0302`)** | Session `21faa21e-ff2e-4423-a475-861e8442dd9e` | `15/120` missing CSV tokens (`nan`, empty, `null`, `-`); simulator reported `validSpo2Count=105`, `missingSpo2Count=15`; window `20.0..23.0s` returned `spo2: null` cleanly | **PASS** |
| **R3-C Invalid Inputs (`ADV_SIM_0303/0304`)** | Session `0dbceba1-48c6-4fc6-be92-bd6193942f7e` | `syncSlope=999.0` -> `400 INVALID_SYNC_SLOPE`; corrupt WAV -> `400 INVALID_STREAM_FORMAT`; non-monotonic CSV timestamps -> `400 INVALID_STREAM_FORMAT` | **PASS** |
| **SQE v1.0.1 (`R6_Composite_Hardened6B`)** | Normal QC `388a5e95-f59d-463f-8b06-c13f1ef11a5f`; Missing QC `39231ac2-b5d4-4c2e-830e-c9fb85eea539` | `qcSchemaVersion: phase6b_qc_24_v1`: Normal `validAudioPct=100.0`, `validSpo2Pct=100.0`, `clippedMaskedPct=0.0`; Missing `validAudioPct=100.0`, `validSpo2Pct=87.5`, `clippedMaskedPct=0.0` | **PASS** |

---

## 6. R4 — Frozen Model (`P6B_Hardened6B_DualPath_PlattCal_v1`) Verification & CUDA Execution

- **Bundle & Security:** `I:\SOMNISENSE_ADVANCED_DATA\runtime_bundles\P6B_Hardened6B_DualPath_PlattCal_v1\bundle_manifest.json` (`27` artifacts verified, `bundle_sha256: 8c4b01697e95153748f55a6fc8c93f3fb1b5f14b391fb24a76343fa11eda7358`, `calibratorSha256: 30c8c8a2d3e16862e33d9e3729097e08c47bf70242481c8e56aca9e29fa7fd34`, `allow_pickle: false`).
- **Execution Mode & Fencing:** Executed sequentially on **NVIDIA GeForce RTX 5050 Laptop GPU (`cuda`, PyTorch `2.11.0+cu128`)** inside the sole `--workers 1` Uvicorn process (PID `31456`, confirmed active CUDA compute app via `nvidia-smi`). PG19 `inference_resource_leases` tracked `primary_cuda_gpu` monotonically (`fencing_generation=2`, cleanly released afterward). `prediction_runs` confirmed `attempt_count=1`, `max_attempts=1`, `fencing_generation=1`.

| Inference Run | Session / Run ID | Status & Timing | Observed Outputs & Explainability | Result |
|---|---|---|---|---|
| **Normal Synthetic Run** | Session `56974e5c-...` / Run `43bd3beb-e114-4b40-9ad0-6a211ae630fe` | `QUEUED -> INFERRING -> COMPLETED` (`2.344 s` cold model load) | `CALIBRATED_TRAIN_ONLY` / `MAXF1`; `prob1hz` `[0.073599, 0.388857]`; `meanGatePhys=0.722377`, `meanGateAudio=0.567194`, `maxGateAudioObserved=0.657217`; `events=0` (`0.00 / valid hr`); `hardQualityMaskedReasons=[]`; canonical `.npz` SHA `18c0a114b926a6a3e57dda2c1fdf775f7b32e70a335e155cca7fa935b6956b73` | **PASS** |
| **Missing-Data Run** | Session `21faa21e-...` / Run `7ca73626-ed2a-49bf-a028-8b2abd2ff66e` | `QUEUED -> LOADING_CHECKPOINTS -> COMPLETED` (`0.657 s`) | `spo2ActivePct=87.5`, `physValidFalseCount=15`, `hardQualityMaskedReasons=["spo2_partial_coverage"]`; `meanGatePhys=0.684999`, `meanGateAudio=0.703035`, `maxGateAudioObserved=0.973285`; `prob1hz` `[0.016584, 0.386071]`; canonical `.npz` SHA `b6ff1075cccc31250cdfb19f20793d89efbb3fd3da962e3fa31464dfdf702917` | **PASS** |
| **Error Handling** | Unfinalized `0dbceba1-...` & unknown tag | Rejected cleanly | Unfinalized session -> `409 SESSION_NOT_FINALIZED`; unknown `modelTag` -> `400 UNKNOWN_MODEL_TAG` | **PASS** |

---

## 7. R5 — End-to-End Frontend Visualization, Monitoring, and Audit

- **Browser Connectivity Condition:** Antigravity `chrome_devtools` MCP failed (`DevToolsActivePort` missing / remote debugging not enabled on the user's open Chrome session). Live browser verification proceeded cleanly via the host's pre-installed Playwright Chromium binary (`ms-playwright\chromium-1255`) using an isolated temporary profile over CDP (`127.0.0.1:9229`).
- **Visited Live Routes (`r3_researcher` authenticated via UI `LocalDevAuthDialog`):**
  - `/` (unauthenticated Overview), `/` (authenticated), `/recordings`, `/recordings/56974e5c-82ee-423b-bfa7-3a59a7c83383`, `/signal-quality`, `/inference-runs`, `/event-analysis`, `/simulator`.
  - **Console Errors:** `0`.
  - **Network HTTP `>= 400`:** `1` (`/favicon.ico` `404` only); `0` API `/api/v1/*` errors.
  - Persistent `NON-CLINICAL RESEARCH PROTOTYPE ONLY — NOT FOR DIAGNOSTIC OR SCREENING USE` banner, `SYNTHETIC FIXTURE — NON-CLINICAL TEST DATA` badges, `P6B_Hardened6B_DualPath_PlattCal_v1` hashes, `COMPLETED` runs (`43bd3beb-...`, `7ca73626-...`), and SQE prerequisites all rendered cleanly.
- **Audit & Monitoring Confirmation:** `GET /api/v1/audit-logs?limit=15` confirmed durable lifecycle records (`RUN_ENQUEUED`, `RUN_ENQUEUE_UNFINALIZED`, `RUN_LEASE_CLAIMED`, `GPU_LEASE_ACQUIRED`, `RUN_COMPLETED`, `GPU_LEASE_RELEASED`, `RUN_READ`, `RUN_EVENTS_READ`, `RUN_TIMELINE_READ`, `AUDIT_LOG_QUERY`).
- **Preserved Artifact Logs & Screenshots:**
  - Logs & JSON evidence: `I:\SOMNISENSE_ADVANCED_DATA\runtime_validation\logs\` (`inference.log`, `simulator.log`, `backend.log`, `frontend.log`, `r3_results.json`, `r4_results.json`, `r5_browser_report.json`) and generated synthetic inputs (`synthetic_inputs\`) / published `.npz` runs (`app_storage\sessions\`).
  - Screenshots (conversation artifact folder `87027c2e-bceb-4dd7-ac0b-aee20a1c0350\`): `r5_overview_unauth.png`, `r5_recordings.png`, `r5_recording_detail.png`, `r5_signal_quality.png`, `r5_inference_runs.png`, `r5_event_analysis.png`, `r5_simulator.png`.

---

## 8. Stage Classification Summary & Scope Exclusions

| Stage / Item | Classification | Summary |
|---|---|---|
| R0 Environment & Dependency Audit | **PASS WITH CONDITIONS** | Toolchain/GPU/bundle verified; tight physical RAM (`0.82–2.95 GiB` free before runtime) |
| R1 Disposable PG19 + FastAPI Services | **PASS WITH CONDITIONS** | PG19 `:32769` `14/14` V1–V14 & `23/23` FORCE RLS; `01_init_roles.sh` required LF normalization for Alpine `/bin/sh` |
| R2 Backend (:8081) & Frontend (:5173) | **PASS** | Health, readiness, liveness, DB connectivity, CSRF, same-origin proxy isolation, RBAC, metrics (`112`) |
| R3 Virtual Simulator & SQE v1.0.1 | **PASS** | Normal `100%/100%`, missing SpO2 `100%/87.5%`, invalid sync/WAV/CSV `400` rejections |
| R4 Frozen `P6B` Model Inference (CUDA) | **PASS** | Sequential CUDA runs completed (`2.344s`, `0.657s`), Platt calibration & gates persisted, `maxAttempts=1` |
| R5 End-to-End Browser Visualization | **PASS WITH CONDITIONS** | All 8 UI views verified via `chromium-1255` CDP (`0` console errors); `chrome_devtools` MCP blocked by absent `DevToolsActivePort` and `/favicon.ico` returned `404` |
| Keycloak OIDC (`:8180` `oidc-test`) | **NOT RUN** | Intentionally omitted under `local` profile scope & RAM headroom budget |
| Real Data / MESA / ScienceDB 19070 | **NOT ASSESSED / BLOCKED** | Excluded by frozen non-negotiable mission invariants |

---

## 9. Failed Checks, Root Causes, and Minimum Corrective Actions

1. **`infra/postgres/init/01_init_roles.sh` Alpine `/bin/sh^M` failure:**
   - **Affected Component:** `infra/postgres/init/01_init_roles.sh` / `.gitattributes`
   - **Root Cause:** Windows Git `core.autocrlf=true` checked out the shell script with CRLF (`\r\n`).
   - **Minimum Corrective Action:** Add `*.sh text eol=lf` in `.gitattributes` and renormalize shell scripts via an isolated infrastructure commit (`git rm --cached -r .` / `git add --renormalize` or targeted `.gitattributes`).
2. **`chrome_devtools` MCP attachment failure (`DevToolsActivePort` `ENOENT`):**
   - **Root Cause:** Host Google Chrome session was not launched with remote debugging enabled (`chrome://inspect/#remote-debugging`). Non-defect for the application; resolved locally using pre-installed Playwright Chromium `chromium-1255`.
3. **Minor `GET /favicon.ico` `404`:**
   - **Affected Component:** `frontend/index.html` / `frontend/public/`
   - **Root Cause:** No `favicon.ico` asset present in `frontend/public/`. Cosmetic only (`0` impact on routes or API calls).
4. **Known Pre-Existing Limitations Preserved:**
   - Aggregate `somnisense.queue.depth` and `somnisense.queue.oldest.age` fail closed to `0` under V12 `systemRecovery(null)` RLS (`prediction_runs_select`).
   - Host physical RAM sensitivity when Docker Basic containers and multiple desktop IDEs/browsers run concurrently (`-Xmx512m` single-JVM launch without Maven wrapper kept working set within budget).

---

## 10. Shutdown & Final Git State

- **Clean Shutdown Verified:** All four runtime daemons (`31456`, `10652`, `31612`, `31180`) stopped cleanly; disposable PG19 container `somnisense-runtime-pg19-r0r6` stopped and removed with `-v`; transient secrets file deleted; `REMAINING_RUNTIME_LISTENERS=0` across `5173`, `8081`, `8090`, `8091`, `32769`. Pre-existing containers (`somnisense-advanced-postgres` `:5434` and `somnisense-*-1` `:8088`) remain running and untouched.
- **V1–V14 Checksums & Invariants:** Verified `14/14 PASS` against `e14163c`..`HEAD`; zero edits to `V1`–`V14`, `PredictionRunEntity.maxAttempts = 1`, frozen M1 weights/SQE, or application source code.
- **Final Git Status:** Branch `runtime/r0-r6-validation` in `SOMNISENSE_ADVANCED_RUNTIME_WT` adds only `docs/quality_assurance/R0_R6_RUNTIME_VALIDATION_REPORT.md` (no push, no merge).
