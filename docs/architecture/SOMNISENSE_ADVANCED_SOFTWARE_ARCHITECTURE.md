# SOMNISENSE ADVANCED — Software Architecture Specification (Phase 1 Reconciled)

**Document Status:** Phase 1 Reconciled & Integration-Verified Architecture Baseline  
**Project Scope:** Software-Only MCA Minor Project — **Non-Clinical Research Prototype (`NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY`)**  
**Branch Baseline:** Promoted and verified on `integration/phase1-core-remediation` (`fe1a2ce`, branched from Phase 0 `9b1d835` off `origin/main` `17af181`)  

> **Scope & Verification Notice:** This document describes the software architecture observed and verified across Phases 0–1. Hardware sensor acquisition, clinical validation, and multi-node high-availability clustering remain out of scope for the Minor Project. Live execution against isolated PostgreSQL 19 (`V1`–`V14`) and single-host 5-tier CUDA E2E runtime was verified in Phase 1 (`P1-C` CI `49801231143` and `P1-D` with `ScienceDB 19070` Subject 32), while Keycloak `:8180` BFF OIDC live integration and interactive Chrome DevTools browser attachment (`DevToolsActivePort` inactive) remain deferred/unassessed conditions.

---

## 1. Repository & Workspace Baseline Reconciliation

In Phase 1 (`P1-A` commit `99e8759`), the companion workspace directories that were previously untracked in the primary checkout (`frontend/`, `src/somnisense_advanced/`, `tests/`, `simulator/`, `simulator_service/`, `infra/`, `docker-compose.yml`, `pyproject.toml`, `uv.lock`, and selected reconciled docs) were explicitly promoted into a single self-contained branch (`integration/phase1-core-remediation`), while keeping the primary checkout (`p2/p2-final-closure-readiness` @ `20f4fdb`) and `origin/main` (`17af181`) untouched:

| Directory / File Group | Git State on `integration/phase1-core-remediation` | Present on `origin/main` (`17af181`)? | Role in Software Prototype |
|---|---|---|---|
| `backend/` | Tracked (`155` files incl. `P1ContractRemediation*`) | Partial (`153` files) | Spring Boot `4.2.0` (Java `25`) API gateway, OIDC/local security chains, JPA entities, `V1`–`V14` Flyway SQL, durable queue & GPU lease orchestration, Maven test suites |
| `inference_service/` | Tracked (`19` files, `P1-B` `MESA` hold guard) | Yes (`19` files) | FastAPI internal ML service (`:8090`, `--workers 1`), CUDA/CPU PyTorch `2.11.0`, SQE wrapper, bundle SHA-256 verifier, hysteresis postprocessing |
| `.github/` | Tracked (`9` files) | Yes | GitHub Actions clean-runner CI verification workflows (`p2-qf-verification.yml`, `p2-qe-verification.yml`, P0/P1/P2 stage workflows) |
| `docs/` | Promoted core subset + Phase 0/1 architecture & QA reports | Partial (`38` files) | Architecture baselines, API catalog, engineering runbooks, P0/P1/P2 & Phase 1 QA reports |
| `.env.example`, `.gitignore`, `.python-version`, `pyproject.toml`, `uv.lock`, `README.md` | Tracked (`P1-A` synchronized `pyproject.toml` & `uv.lock`) | Yes (older revisions) | Portable template, Python root manifest, lockfile |
| `frontend/` | Tracked (`175` files, promoted `P1-A`, hardened `P1-B`) | **No** | React `19.3.1` + TypeScript `6.0.3` + Vite `8.4.1` SPA (`src/` + `18` Vitest suites) |
| `src/somnisense_advanced/` | Tracked (`25` files, promoted `P1-A`) | **No** | Editable Python DSP/model package imported directly by `inference_service` (`data/readers`, `preprocessing`, `features`, `models`, `evaluation`) |
| `tests/` | Tracked (`17` files, promoted `P1-A`) | **No** | Offline Python unit/research tests (`207/207` pass) |
| `simulator/` | Tracked (`12` files, promoted `P1-A`) | **No** | `somnisense_sim` read-only PCM16 WAV & CSV streaming parsers, monotonic clock, deterministic `PlaybackEngine` |
| `simulator_service/` | Tracked (`11` files, promoted `P1-A`, hardened `P1-B`) | **No** | FastAPI internal virtual simulator service (`:8091`, `--factory --workers 1`) with volatile in-memory `VolatilePlaybackRegistry` |
| `infra/` | Tracked (`5` files, bootstrap scripts hardened `P1-A`) | **No** | PostgreSQL role initialization SQL (`01_init_roles.sh`), offline `system_admin` bootstrap scripts, Keycloak `realm-somnisense-research.json` & bootstrap script |
| `docker-compose.yml` | Tracked (`1` file, promoted `P1-A`) | **No** | Infrastructure-only Compose (`postgres:19.0-alpine3.23` on `:5434` + opt-in `oidc-test` `postgres:18` & `keycloak:26.8.2` on `:8180`) |
| `.env`, `.venv/`, `node_modules/`, `data/`, `.pytest_cache/`, `%TEMP%` | Git-ignored | No | Host runtime configuration, virtual environments, JS dependencies, and ephemeral local storage |
| `<SOMNISENSE_RUNTIME_BUNDLES_ROOT>/P6B_Hardened6B_DualPath_PlattCal_v1` | External data root | No | Verified read-only (`bundle_manifest.json` + `27` artifacts, zero checksum drift); excluded from Git repository |

---

## 2. Capability & Component Architecture Matrix

| # | Component | Source-Code Status | Runtime Verification Status (Phase 1) | Key Verified Modules & Boundaries |
|---|---|---|---|---|
| 1 | **Spring Boot Gateway & Orchestrator** | **IMPLEMENTED** | **VERIFIED (`P1-C` CI `49801231143` + `P1-D` live `:8081`)** | `SessionController`, `SimulatorController`, `PatientController`, `PatientPortalController`, `GovernanceAdminController`, `RegistryAndAuditController`, `AuthController`, `LocalDevAuthController`, `DurableInferenceQueueService`, `InferenceOrchestrationService`, `SimulatorOrchestrationService` |
| 2 | **PostgreSQL 19 Schema & `V1`–`V14` RLS** | **IMPLEMENTED** | **VERIFIED (`P1-C` PG19 + `P1-D` disposable `:53074`; `:5434` canonical untouched)** | [`V1`–`V14` migrations (`V14__durable_retry_scheduling.sql`)](../../backend/src/main/resources/db/migration/V14__durable_retry_scheduling.sql): `23` tables, `23` tables with `FORCE ROW LEVEL SECURITY`, `V14` `next_attempt_at` schema |
| 3 | **React Researcher & Patient SPA** | **IMPLEMENTED** *(promoted `P1-A`)* | **VERIFIED IN VITEST & PROXY (`18/18` Vitest/`98/98`, Vite `:5173 -> :8081`; Chrome DevTools DOM unassessed)** | `frontend/src/app/routes.tsx`, `frontend/src/config/navigation.ts`, `frontend/src/lib/api/client.ts`, `frontend/src/lib/auth/authAdapter.ts`, `frontend/src/types/api/index.ts`, `ReviewerAssignmentsCard.tsx`, `18` test files |
| 4 | **FastAPI Inference Service (`:8090`)** | **IMPLEMENTED** | **VERIFIED (`25/25` pytest + `P1-D` RTX 5050 live CUDA run)** | [`inference_service/somnisense_inference/main.py`](../../inference_service/somnisense_inference/main.py), `schemas.py`, `bundle.py`, `gpu_admission.py`, `inference_engine.py`, `quality_audit.py` (`--workers 1`) |
| 5 | **FastAPI Virtual Simulator (`:8091`) & Core** | **IMPLEMENTED** *(promoted `P1-A`)* | **VERIFIED (`13/13` pytest + `P1-D` live playback/window)** | `simulator_service/somnisense_sim_service/{main,schemas,registry,security,config}.py`; `simulator/somnisense_sim/{wav_source,csv_source,playback,playback_adapter,clock,integrity,provenance}.py` |
| 6 | **`src/somnisense_advanced` Research Package** | **IMPLEMENTED** *(promoted `P1-A`)* | **VERIFIED (`207/207` pytest + `P1-D` SQE/inference)** | Readers (`apsaa.py`, `sciencedb19070.py`), `audio_sync.py`, `preprocessing/`, `features/`, `models/` (`multimodal_fusion_phase6a.py`, `calibration_phase6b.py`), `evaluation/` |
| 7 | **AI Model & Qualified P6B Runtime Bundle** | **IMPLEMENTED** *(external read-only data root)* | **VERIFIED (`27/27` artifacts + `P1-D` live `.npz` SHA-256 match)** | `P6B_Hardened6B_DualPath_PlattCal_v1` (`v1.0.0`, matches `V6` digest `8c4b0169...`; `maxAttempts=1` runtime retries disabled) |
| 8 | **Causal Preprocessing & SQE (`v1.0.1`)** | **IMPLEMENTED** | **VERIFIED (`P1-D` Subject 32 QC audit `99.9367%`)** | `StreamValidator.java`, `quality_audit.py`, `audio_quality_phase6b.py`, `phase6b_qc_24_v1`, `R6`/`R7` profiles |
| 9 | **Local Filesystem Artifact Storage** | **IMPLEMENTED** | **VERIFIED ON UBUNTU CI (`49801231143`) & `P1-D` (`P0-02` NTFS lock tracked)** | [`LocalFilesystemBlobStorageAdapter.java`](../../backend/src/main/java/com/somnisense/advanced/storage/LocalFilesystemBlobStorageAdapter.java) (`.staging/`, `attempts/`, immutable `/published/`, SHA-256, path-containment & symlink rejection) |
| 10 | **Auth, Authorization, OIDC BFF & RLS** | **IMPLEMENTED** | **VERIFIED FOR LOCAL-DEV & RLS (`P1-C`/`P1-D`; live Keycloak `:8180` deferred)** | [`SecurityConfig.java`](../../backend/src/main/java/com/somnisense/advanced/security/SecurityConfig.java), [`TenantContextJpaTransactionManager.java`](../../backend/src/main/java/com/somnisense/advanced/security/TenantContextJpaTransactionManager.java), [`AccountLifecycleFilter.java`](../../backend/src/main/java/com/somnisense/advanced/security/AccountLifecycleFilter.java), [`DatabaseStartupSafetyValidator.java`](../../backend/src/main/java/com/somnisense/advanced/config/DatabaseStartupSafetyValidator.java) |
| 11 | **Containerized Multi-Service Compose / Dockerfiles** | **PARTIALLY IMPLEMENTED** *(infrastructure-only Compose)* | **NOT IMPLEMENTED** *(no app service Dockerfiles exist)* | `docker-compose.yml` provisions PG19 & opt-in Keycloak only; backend, frontend, inference, and simulator run as host processes |
| 12 | **Runtime Cohort Hold (`MESA` Policy Enforcement)** | **IMPLEMENTED (`C-02`)** | **VERIFIED (`P1-B` & `P1-D`)** | `PatientRegistryService`, `SessionService`, `InferenceOrchestrationService`, `DurableInferenceQueueService`, `inference_engine.py`, & frontend dialogs block new `MESA` writes/QC/inference (`COHORT_ON_HOLD`) while preserving historical `MESA` reads |
| 13 | **Frozen SOMNISENSE Basic Integration** | **NOT IMPLEMENTED** *(isolated by design)* | Verified absent (`0` Basic bundles/code in workspace) | Zero Basic weights or code present (`phase7_model_c` referenced strictly in prohibition comments & docs) |
| 14 | **Hardware Acquisition / Clinical Validation** | **NOT IMPLEMENTED** | **NOT IMPLEMENTED** *(future Major Project)* | Explicitly excluded under Software-Only Minor Project scope (`NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY`) |

---

## 3. Core Architectural Invariants & Known Structural Gaps

1. **Five-Tier Loopback Communication Model:** All browser clients interact solely with the Spring Boot gateway (`127.0.0.1:8081` under `local` profile; `0.0.0.0:8080` under `prod`), either directly or via Vite dev proxy (`127.0.0.1:5173`). Browsers never call `:8090` (inference) or `:8091` (simulator). Internal FastAPI services require distinct `>= 16`-character `X-Internal-Service-Token` shared secrets validated in constant time (`hmac.compare_digest`) and disable OpenAPI/Swagger endpoints (`docs_url=None, openapi_url=None`).
2. **Fail-Closed Startup & Database Target Protection:** `DatabaseStartupSafetyConfiguration` registers `DatabaseStartupSafetyValidator` as a `BeanFactoryPostProcessor` executing prior to DataSource/Hikari/Flyway bean initialization. It blocks co-active `local` + `prod` profiles, unset `spring.flyway.enabled`, Flyway enabled on Stage 5 `:5435` under `local`, non-loopback PostgreSQL hosts under `local`, and any non-test usage of canonical `:5434`.
3. **Transaction-Scoped RLS Enforcement (`23` Tables):** `TenantContextJpaTransactionManager.doBegin()` validates `autoCommit=false` and binds 6 transaction-local PostgreSQL GUCs (`somnisense.tenant_id`, `somnisense.user_id`, `somnisense.actor_subject`, `somnisense.actor_roles`, `somnisense.auth_issuer`, `somnisense.auth_subject`) on the active JDBC connection via `set_config(..., true)`. Any GUC initialization failure rolls back and evicts the Hikari connection before application SQL can run.
4. **Single-GPU Worker Lease & Artifact Publication:** `InferenceOrchestrationService.drainTenantQueueInternal` first verifies `hasClaimableQueuedRuns(tenantId)` (`:1014`), acquires the singleton `primary_cuda_gpu` lease via `GpuResourceLeaseService.tryAcquire` (`:1034`; deferring via `exitBusyAndScheduleReschedule` with zero run claim when busy), checks `/internal/v1/readiness` and `/internal/v1/cuda-status` (`:1047-1055`), and only then calls `DurableInferenceQueueService.claimNextQueuedRun` (`FOR UPDATE SKIP LOCKED`, `:222,1064`) and `loadClaimedRunInputs` (`:1284`). HTTP inference executes against single-worker `:8090` (`--workers 1`, `_CUDA_EXECUTION_LOCK`, `6,144 MiB` audio memory lease) using `X-GPU-Lease-Token` + `X-GPU-Fencing-Generation`, releases the GPU lease in `finally` (`:1395`; retained until DB expiry on ambiguous read timeout `:1383-1391`), verifies output `.npz` SHA-256 checksums (`:1428`), and atomically promotes `/attempts/*.npz` into `/published/*.npz` inside `publishVerifiedResultAndComplete`.
5. **Phase 1 Remediation (`C-01` Sync Defaults):** `DurableInferenceQueueService.normalizeSyncParameters` now supplies non-persistent `1.0`/`0.0` defaults in memory during `loadClaimedRunInputs` when `recording_sessions.sync_slope`/`sync_intercept_s` are `NULL`, while keeping PostgreSQL `NULL` history untouched (`verified` in `P1ContractRemediationIntegrationTest` & `P1-D` live E2E).
6. **Gated Controls Intentionally Preserved:**
   - `PredictionRunEntity.maxAttempts` remains hardcoded to default `1` (`V13`/`V14` guard non-admin mutation); automated multi-attempt retries (`InferenceRetryPolicy` + `V14` `next_attempt_at`) are implemented cleanly in code/schema and dormant at runtime.
   - `ml_operator` exists in roles and frontend `/research` navigation (`navigation.ts:165`), yet no Spring backend endpoint grants elevated `ml_operator` privileges beyond `isAuthenticated()`.

---

## 4. Architecture & Data-Flow Diagrams

### 4.1 Overall Component Architecture (Committed vs. Workspace vs. Planned)

```mermaid
flowchart TB
    subgraph Promoted_Phase1 ["Promoted Modules (integration/phase1-core-remediation)"]
        SPA["React 19 + Vite SPA\n(frontend/ :5173 dev proxy)"]
        SIMSVC["FastAPI Simulator Service\n(simulator_service/ :8091 | --workers 1)"]
        SIMCORE["Simulator Playback Core\n(simulator/somnisense_sim/)"]
        PYPKG["Editable Research DSP/ML Package\n(src/somnisense_advanced/)"]
        COMPOSE["Infrastructure Compose + Init Scripts\n(docker-compose.yml & infra/)"]
    end

    subgraph Core_Services ["Core Gateway & Inference Modules"]
        GW["Spring Boot 4.2.0 API & BFF Gateway\n(backend/ :8081 local | :8080 prod)"]
        INF["FastAPI Inference Service\n(inference_service/ :8090 | --workers 1)"]
    end

    subgraph External_Runtime ["Host Infrastructure & External Data Roots"]
        PG["PostgreSQL 19 DB\n(V1-V14 | 23 FORCE RLS Tables)"]
        STORE["Shared Artifact & Stream Storage\n(SOMNISENSE_STORAGE_ROOT)"]
        BUNDLE["Frozen Qualified Bundle\n(<SOMNISENSE_RUNTIME_BUNDLES_ROOT>/P6B_Hardened6B_DualPath_PlattCal_v1)"]
        KC["Keycloak 26.8.2 OIDC IdP\n(Optional oidc-test :8180)"]
    end

    subgraph Planned_Future ["Planned Future Work (Excluded from Minor Project)"]
        HW["Physical Sensors & Edge Streaming\n(CONTRACT_B / Major Project)"]
        MULTI["Multi-Instance HA & App Dockerfiles"]
    end

    SPA -->|"HTTP /api/v1, /dev-auth, /oauth2"| GW
    GW -->|"JDBC + 6 TX GUCs (somnisense_app)"| PG
    GW -->|"Stage/Promote Shared Files"| STORE
    GW -->|"X-Internal-Service-Token + Lease Headers"| INF
    GW -->|"X-Internal-Service-Token (Distinct)"| SIMSVC
    GW -.->|"OIDC PKCE S256 (When Enabled)"| KC
    INF -->|"Python Module Import"| PYPKG
    INF -->|"Read/Verify SHA-256 Streams & Write .npz"| STORE
    INF -->|"Read-Only Manifest + 27 Artifacts"| BUNDLE
    SIMSVC --> SIMCORE
    SIMCORE -->|"Read-Only WAV/CSV Window Reads"| STORE
    COMPOSE -.->|"Provisions PG19 + Optional KC"| PG
    COMPOSE -.-> KC
    HW -.->|"Future Replacement of Ingestion"| GW
    MULTI -.->|"Future Containerization"| GW
```

### 4.2 Recording Ingestion Pipeline (`PUT /api/v1/sessions/{sessionId}/streams/{streamKind}`)

```mermaid
flowchart LR
    C["Client / React UI\n(PUT multipart/form-data file or application/octet-stream)"] --> SEC["Chain 1/2 Auth + AccountLifecycleFilter\n(Bind DbExecutionContext GUCs)"]
    SEC --> PRE["StreamUploadAuthorizationFilter\n(Pre-Multipart Session Ownership Check)"]
    PRE --> CTRL["SessionController\n(uploadStreamMultipart / uploadStreamOctet)"]
    CTRL --> ADAPTER["LocalFilesystemBlobStorageAdapter.stageValidatedStream\n(Path Containment + Re-parse/Symlink Reject)"]
    ADAPTER --> STAGE[".staging/ingest_*.tmp\n(Size Cap -> 413 Check + SHA-256 Digest)"]
    STAGE --> VAL["StreamValidator (Ingest Mode)\n(PCM16 1-2ch 4-48kHz WAV | Non-Decreasing SpO2 CSV <= 172,800s)"]
    VAL -->|"Valid"| MOVE["Atomic Move or Idempotent SHA-256 Replay\n(201 New / 200 Replay / 409 Conflict)"]
    MOVE --> DB["PostgreSQL stream_assets Row\n(Relative Key + SHA-256 + Sample Rate)"]
    VAL -->|"Invalid"| REJ["Delete Staged Temp File\n(HTTP 400 INVALID_STREAM_FORMAT / 413)"]
```

### 4.3 Simulator Playback Lifecycle (Implemented Software Retrospective Only)

```mermaid
sequenceDiagram
    participant UI as Researcher SPA / Client
    participant GW as Spring Boot (:8081)
    participant DB as PostgreSQL (stream_assets + RLS)
    participant SIM as Simulator Service (:8091)
    participant DISK as Shared Storage (Read-Only)

    UI->>GW: POST /api/v1/sessions/{id}/simulator/playbacks
    GW->>DB: Load session (status=READY, finalizedAt!=null) + WAV/CSV keys
    GW->>SIM: POST /internal/v1/playbacks (X-Internal-Service-Token)
    SIM->>DISK: Verify path containment, symlinks, SHA-256 & headers
    SIM->>SIM: Allocate slot in VolatilePlaybackRegistry (<=32 total, <=8/actor)
    SIM-->>GW: 201 PlaybackStateResponse (READY, position_s=0)
    GW-->>UI: 201 PlaybackStateResponse

    UI->>GW: POST .../control ("play" | "pause" | "resume" | "seek" | "set_speed" | "stop" | "finalize")
    GW->>SIM: POST /internal/v1/playbacks/{pid}/control
    SIM-->>GW: 200 Updated PlaybackStateResponse

    UI->>GW: POST .../window (windowS <= 10.0)
    GW->>SIM: POST /internal/v1/playbacks/{pid}/window
    SIM->>DISK: Re-verify file identity & read bounded WAV PCM16 + CSV rows
    SIM-->>GW: 200 WindowReadResponse (pcm16_base64 + SpO2 [start, end))
    GW-->>UI: 200 PlaybackWindowResponse (Base64 audio + SpO2 points)

    Note over SIM: Process restart clears all in-memory slots -> 404 PLAYBACK_INSTANCE_NOT_FOUND
```

### 4.4 Backend-to-Inference Fenced Execution

```mermaid
flowchart TD
    ENQ["InferenceOrchestrationService.enqueueRun\n(Session READY + finalizedAt + Latest QC + maxAttempts=1)"] --> SLOT["TenantDrainSlot Queue Coalescer\n(P0 NEW-9 Single Active/Pending Drain per Tenant)"]
    SLOT --> HAS["DurableInferenceQueueService.hasClaimableQueuedRuns"]
    HAS -->|"Claimable Run Exists"| LEASE["GpuResourceLeaseService.tryAcquire\n(Acquire singleton 'primary_cuda_gpu' lease + fencing_generation++)"]
    LEASE -->|"Busy"| BACKOFF["exitBusyAndScheduleReschedule\n(No Run Claimed; Keep QUEUED + Zero attempt_count Penalty)"]
    LEASE -->|"Acquired"| READY["Check /internal/v1/readiness & /internal/v1/cuda-status\n(If Not Ready/Busy -> Release GPU Lease + Reschedule)"]
    READY --> CLAIM["DurableInferenceQueueService.claimNextQueuedRun\n(PG19 FOR UPDATE SKIP LOCKED under ROLE_system_worker)"]
    CLAIM --> LOAD["DurableInferenceQueueService.loadClaimedRunInputs\n(C-01 Resolved: normalizeSyncParameters Defaults Nulls to 1.0/0.0)"]
    LOAD --> HTTP["FastApiInferenceClient.inferWithGpuLease\n(X-Internal-Service-Token + X-GPU-Lease-Token + X-GPU-Fencing-Generation)"]
    HTTP -->|"Single Worker :8090"| PYGATE["GpuFencingTracker + _CUDA_EXECUTION_LOCK\n(Verify 27-Artifact SHA-256 Bundle + 6,144 MiB Audio Budget)"]
    PYGATE --> RUNMODEL["Strict Causal P6B_Hardened6B_DualPath_PlattCal_v1\n(CONTRACT_A_RETROSPECTIVE -> Stage Attempt .npz)"]
    RUNMODEL --> REL["finally: Release GPU Lease Immediately\n(Retained Until Expiry Only on Ambiguous Read Timeout)"]
    REL --> VERIFY["Backend Validates Output SHA-256 & publishVerifiedResultAndComplete\n(Atomic /attempts/*.npz -> /published/*.npz + Commit COMPLETED or ABSTAINED_FULL)"]
```

### 4.5 Data Persistence & Artifact Storage Boundaries

```mermaid
flowchart LR
    subgraph PostgreSQL_19 ["PostgreSQL 19 (FORCE RLS on All 23 Tables)"]
        CORE["Domain & Research Tables (V1, V10, V13)\npatients, recording_sessions, session_reviewer_assignments,\nstream_assets, signal_quality_assessments, model_versions,\nprediction_runs, predicted_event_intervals, patient_consent_events"]
        GOV["Identity & Tenant Maps (V10)\ntenants, users, platform_roles, tenant_memberships,\npatient_user_links, session_tenant_map,\ntenant_patient_links, session_owner_user_map"]
        BFF["BFF & OIDC Session Store (V11)\nspring_session, spring_session_attributes,\noauth2_authorized_client, oidc_provider_sessions"]
        LEASES["Audit & Cluster Fencing (V1, V13)\naudit_logs, inference_resource_leases"]
    end

    subgraph Filesystem_Root ["Shared Filesystem (<SOMNISENSE_STORAGE_ROOT>)"]
        STG[".staging/\n(Uncommitted Uploads)"]
        ATT["sessions/{sid}/runs/{rid}/attempts/\n(Worker-Isolated Inference Outputs)"]
        PUB["sessions/{sid}/runs/{rid}/published/\n(SHA-256 Verified Immutable Timeline Sources)"]
        RAW["sessions/{sid}/streams/\n(Immutable Verified WAV/CSV Streams)"]
    end

    CORE -->|"Relative Logical Storage Keys + SHA-256"| RAW
    CORE -->|"Relative Logical NPZ Key + SHA-256"| PUB
    STG -->|"Atomic Rename on Validation"| RAW
    ATT -->|"SHA-256 Check + Atomic Promote"| PUB
```

### 4.6 Frontend Communication & Dual Security Chain Routing

```mermaid
flowchart LR
    BR["Browser (React 19 SPA)\n(Auth Mode: local-dev OR bff-oidc)"] -->|"Vite Dev Proxy (:5173 -> :8081)"| EDGE["Spring Security Request Pipeline"]
    EDGE -->|"RequestCorrelationFilter"| COR["X-Request-ID Binding"]
    COR -->|"Authorization: Bearer OR Enabled /dev-auth/token"| CH1["Chain 1: bearerApiFilterChain (Stateless)\n(HS256 Local Dev JWT OR Resource Server OIDC JWT)"]
    COR -->|"No Bearer Header"| CH2["Chain 2: bffWebFilterChain (Stateful)\n(SOMNISENSE_SESSION / __Host-SOMNISENSE_SESSION + X-XSRF-TOKEN)"]
    CH1 --> ALF1["AccountLifecycleFilter + StreamUploadAuthorizationFilter"]
    CH2 --> ALF2["AccountLifecycleFilter + StreamUploadAuthorizationFilter"]
    ALF1 --> MVC["Public REST Controllers (/api/v1/**)\n(Never Proxies Direct Calls to :8090 / :8091)"]
    ALF2 --> MVC
    CH2 -.->|"OIDC Flow (When Keycloak :8180 Active)"| OAUTH["/oauth2/authorization/** & /login/oauth2/code/** & /logout/connect/back-channel/**"]
```

### 4.7 End-to-End Analysis Lifecycle (Implemented vs. Unverified & Planned)

```mermaid
flowchart LR
    S1["1. Patient & Session Create\n(CREATED) [Implemented; UI/API aligned]"] --> S2["2. Stream Upload & Finalize\n(READY + finalized_at) [Implemented; Strictly <= 172,799s Check + :8091 Inspect]"]
    S2 --> S3["3. Causal QC Audit\n(SQE v1.0.1) [Implemented; Calls :8090/internal/v1/quality-audit]"]
    S3 --> S4["4. Enqueue Inference\n(QUEUED, maxAttempts=1) [Implemented; P0 NEW-9 Coalesced]"]
    S4 --> S5["5. Worker + GPU Execution\n(LOADING_CHECKPOINTS..POSTPROCESSING -> COMPLETED/ABSTAINED_FULL/FAILED) [C-01 Fixed & P1-D Live E2E Verified]"]
    S5 --> S6["6. Analysis Inspection\n(Events, Timeline, Patient Portal Summary) [Implemented; Consent + Ownership RLS]"]
    S4 -.->|"Dormant P2 Policy (maxAttempts=1)"| S7["Automatic Multi-Attempt Retries\n(V14 next_attempt_at) [Implemented in Code/SQL; DISABLED at Runtime]"]
    S1 -.->|"Future Capstone (Not Implemented)"| S8["Live Sensor / CONTRACT_B Streaming\n[NOT IMPLEMENTED]"]
```
