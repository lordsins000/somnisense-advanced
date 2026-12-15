# SOMNISENSE ADVANCED — Software Architecture Specification (Phase 0 Reconciliation)

**Document Status:** Phase 0 Architecture Baseline (Read-Only Reconciliation)  
**Project Scope:** Software-Only MCA Minor Project — **Non-Clinical Research Prototype (`NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY`)**  
**Branch Baseline:** Reconciles committed `origin/main` (`17af181`) and companion untracked workspace directories inspected read-only on 2026-12-15  

> **Scope & Verification Notice:** This document describes the software architecture observed directly in workspace source files, migrations, and configuration templates. Hardware sensor acquisition, clinical validation, and multi-node high-availability clustering are explicitly out of scope for the Minor Project. Live execution against PostgreSQL (`:5434` / `:5435`) and full-stack service runtime were **not** exercised during this Phase 0 audit and are classified honestly as **UNVERIFIED** in the runtime column unless established by prior historical artifacts outside Phase 0.

---

## 1. Repository & Workspace Baseline Reconciliation

A central finding of Phase 0 is the divergence between what is committed on `origin/main` (`17af181`) / `p2/p2-final-closure-readiness` (`20f4fdb`) and what exists on disk as untracked or locally modified content in the development workspace:

| Directory / File Group | Git State in Primary Checkout | Committed on `origin/main`? | Role in Software Prototype |
|---|---|---|---|
| `backend/` | Tracked (`153` files) | Yes | Spring Boot `4.2.0` (Java `25`) API gateway, OIDC/local security chains, JPA entities, `V1`–`V14` Flyway SQL, durable queue & GPU lease orchestration, Maven test suites |
| `inference_service/` | Tracked (`19` files) | Yes | FastAPI internal ML service (`:8090`, `--workers 1`), CUDA/CPU PyTorch `2.11.0`, SQE wrapper, bundle SHA-256 verifier, hysteresis postprocessing |
| `.github/` | Tracked (`9` files) | Yes | GitHub Actions clean-runner CI verification workflows (`p2-qf-verification.yml`, `p2-qe-verification.yml`, P0/P1/P2 stage workflows) |
| `docs/` (core subset) | Tracked (`38` files on `origin/main` `17af181`; `37` on `20f4fdb`; `163` untracked) | Partial | Committed root architecture, engineering runbooks, P0/P1/P2 QA reports (incl. `P2_MAINLINE_INTEGRATION_AND_README_MODERNIZATION_REPORT.md` on `origin/main`); 163 phase/milestone research & frontend docs remain untracked locally |
| `.env.example`, `.gitignore`, `.python-version`, `pyproject.toml`, `uv.lock`, `README.md` | Tracked (`README.md`, `pyproject.toml`, `uv.lock` modified locally) | Yes (committed revisions) | Portable template, Python root manifest, lockfile (`README.md` modernized cleanly on `origin/main`) |
| `docs/planning/{ANTIGRAVITY_EXECUTION_HANDOFF,PHASE_1_ROADMAP_AND_ACCEPTANCE_GATES}.md`, `docs/research/DATASET_ACCESS_AND_PROVENANCE_REGISTER.md` | Modified tracked (`M`) locally | Partial (older committed revisions) | Local working-tree updates shifting primary multimodal focus to `ScienceDB 19070 V5` and placing `MESA Sleep` and `PSG-Audio V3` on `DEFERRED_OPTIONAL` hold |
| `frontend/` | Untracked (`175` files) | **No** | React `19.3.1` + TypeScript `6.0.3` + Vite `8.4.1` SPA (`src/` 164 files + configs/Vitest suites) |
| `src/somnisense_advanced/` | Untracked (`25` files) | **No** | Editable Python DSP/model package imported directly by `inference_service` (`data/readers`, `preprocessing`, `features`, `models`, `evaluation`) |
| `tests/` | Untracked (`17` files) | **No** | Offline Python unit/research tests for `src/somnisense_advanced/` and simulator integration |
| `simulator/` | Untracked (`12` files) | **No** | `somnisense_sim` read-only PCM16 WAV & CSV streaming parsers, monotonic clock, deterministic `PlaybackEngine` |
| `simulator_service/` | Untracked (`11` files) | **No** | FastAPI internal virtual simulator service (`:8091`) with volatile in-memory `VolatilePlaybackRegistry` |
| `infra/` | Untracked (`5` files) | **No** | PostgreSQL role initialization SQL (`01_init_roles.sh`), offline `system_admin` bootstrap scripts, Keycloak `realm-somnisense-research.json` & bootstrap script |
| `docker-compose.yml` | Untracked (`1` file) | **No** | Infrastructure-only Compose (`postgres:19.0-alpine3.23` on `:5434` + opt-in `oidc-test` `postgres:18` & `keycloak:26.8.2` on `:8180`) |
| `.env`, `.venv/`, `node_modules/`, `data/`, `.pytest_cache/`, `%TEMP%` | Git-ignored | No | Host runtime configuration, virtual environments, JS dependencies, and empty local `data/` scratch storage |
| `<SOMNISENSE_RUNTIME_BUNDLES_ROOT>/P6B_Hardened6B_DualPath_PlattCal_v1` | External data root | No | Verified read-only offline (`27/27` artifacts, `0` SHA-256 mismatches, matching `V6` commitment SHA-256); excluded from Git repository |

> **Collapsed vs File-Level Status:** `git status --short` in the primary checkout displays `150` entries (`6` `M` tracked + `144` collapsed `??` directory/file lines), expanding to `411` individual untracked files via `git status --short -uall`. Untracked workspace directories must be explicitly promoted by Project Lead decision before `main` contains a self-contained single-checkout application stack.

---

## 2. Capability & Component Architecture Matrix

| # | Component | Source-Code Status | Runtime Verification Status (Phase 0) | Key Verified Modules & Boundaries |
|---|---|---|---|---|
| 1 | **Spring Boot Gateway & Orchestrator** | **IMPLEMENTED** | **UNVERIFIED** *(not launched in Phase 0; `clean test-compile` passes; prior CI on `backend/`)* | `SessionController`, `SimulatorController`, `PatientController`, `PatientPortalController`, `GovernanceAdminController`, `RegistryAndAuditController`, `AuthController`, `LocalDevAuthController`, `DurableInferenceQueueService`, `InferenceOrchestrationService`, `SimulatorOrchestrationService` |
| 2 | **PostgreSQL 19 Schema & `V1`–`V14` RLS** | **IMPLEMENTED** | **UNVERIFIED** *(live `:5434`/`:5435` untouched per Phase 0 freeze)* | [`V1`–`V14` migrations (`V14__durable_retry_scheduling.sql`)](../../backend/src/main/resources/db/migration/V14__durable_retry_scheduling.sql): `23` tables (`V1` 9, `V10` 8, `V11` 4, `V13` 2), `23` tables with `FORCE ROW LEVEL SECURITY` (`V12` 21 + `V13` 2), `V14` `next_attempt_at` retry scheduling |
| 3 | **React Researcher & Patient SPA** | **IMPLEMENTED** *(untracked locally)* | **UNVERIFIED** *(untracked; dev proxy & API client verified in source)* | `frontend/src/app/routes.tsx`, `frontend/src/config/navigation.ts`, `frontend/src/lib/api/client.ts`, `frontend/src/lib/auth/authAdapter.ts`, `frontend/src/types/api/index.ts`, `18` test files + `setup.ts` |
| 4 | **FastAPI Inference Service (`:8090`)** | **IMPLEMENTED** *(requires untracked `src/`)* | **UNVERIFIED** *(depends on external bundle + untracked `somnisense_advanced`)* | [`inference_service/somnisense_inference/main.py`](../../inference_service/somnisense_inference/main.py), `schemas.py`, `bundle.py`, `gpu_admission.py`, `inference_engine.py`, `quality_audit.py` (`--workers 1`) |
| 5 | **FastAPI Virtual Simulator (`:8091`) & Core** | **IMPLEMENTED** *(untracked locally)* | **UNVERIFIED** | `simulator_service/somnisense_sim_service/{main,schemas,registry,security,config}.py`; `simulator/somnisense_sim/{wav_source,csv_source,playback,playback_adapter,clock,integrity,provenance}.py` |
| 6 | **`src/somnisense_advanced` Research Package** | **IMPLEMENTED** *(untracked locally)* | **UNVERIFIED** | Readers (`apsaa.py`, `sciencedb19070.py`), `audio_sync.py`, `preprocessing/`, `features/`, `models/` (`multimodal_fusion_phase6a.py`, `calibration_phase6b.py`), `evaluation/` |
| 7 | **AI Model & Qualified P6B Runtime Bundle** | **PARTIALLY IMPLEMENTED** *(verified externally; absent from repo `./data/`)* | **UNVERIFIED** *(live GPU inference unrun in Phase 0; `maxAttempts=1` retry flag gated)* | `P6B_Hardened6B_DualPath_PlattCal_v1` (`v1.0.0`, `27/27` SHA-256 verified at external `<SOMNISENSE_RUNTIME_BUNDLES_ROOT>`, matches `V6` digest `8c4b0169...`) |
| 8 | **Causal Preprocessing & SQE (`v1.0.1`)** | **IMPLEMENTED** *(Java/inference wrapper tracked; core in untracked `src/`)* | **UNVERIFIED** | `StreamValidator.java`, `quality_audit.py`, `audio_quality_phase6b.py`, `phase6b_qc_24_v1` (24 causal trailing QC indicators across 1s/30s/60s/120s), `R6`/`R7` profiles |
| 9 | **Local Filesystem Artifact Storage** | **IMPLEMENTED** | **UNVERIFIED** *(live storage unchanged; `UNSANITIZED`/contract tests exist in `backend`)* | [`LocalFilesystemBlobStorageAdapter.java`](../../backend/src/main/java/com/somnisense/advanced/storage/LocalFilesystemBlobStorageAdapter.java) (`.staging/`, `attempts/`, immutable `/published/`, SHA-256, path-containment & symlink rejection) |
| 10 | **Auth, Authorization, OIDC BFF & RLS** | **IMPLEMENTED** | **UNVERIFIED** *(local-dev JWT + BFF CSRF/OIDC implemented; Keycloak requires external `:8180`)* | [`SecurityConfig.java`](../../backend/src/main/java/com/somnisense/advanced/security/SecurityConfig.java), [`TenantContextJpaTransactionManager.java`](../../backend/src/main/java/com/somnisense/advanced/security/TenantContextJpaTransactionManager.java), [`AccountLifecycleFilter.java`](../../backend/src/main/java/com/somnisense/advanced/security/AccountLifecycleFilter.java), [`DatabaseStartupSafetyValidator.java`](../../backend/src/main/java/com/somnisense/advanced/config/DatabaseStartupSafetyValidator.java) |
| 11 | **Containerized Multi-Service Compose / Dockerfiles** | **PARTIALLY IMPLEMENTED** *(infrastructure-only Compose)* | **NOT IMPLEMENTED** *(no app service Dockerfiles exist)* | `docker-compose.yml` provisions PG19 & opt-in Keycloak only; backend, frontend, inference, and simulator run as host processes |
| 12 | **Runtime Cohort Hold (`MESA` Policy Enforcement)** | **NOT IMPLEMENTED** *(allowed across SQL/Java/TS/Py)* | **NOT IMPLEMENTED** | `V3`, `DomainEnums.CohortOrigin`, `ApiDtos`, `frontend/src/types/api/index.ts`, `inference_service/schemas.py` still permit `MESA` despite research hold |
| 13 | **Frozen SOMNISENSE Basic Integration** | **NOT IMPLEMENTED** *(isolated by design)* | Verified absent (`0` Basic bundles/code in workspace) | Zero Basic weights or code present (`phase7_model_c` referenced strictly in prohibition comments & docs) |
| 14 | **Hardware Acquisition / Clinical Validation** | **NOT IMPLEMENTED** | **NOT IMPLEMENTED** *(future Major Project)* | Explicitly excluded under Software-Only Minor Project scope (`NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY`) |

---

## 3. Core Architectural Invariants & Known Structural Gaps

1. **Five-Tier Loopback Communication Model:** All browser clients interact solely with the Spring Boot gateway (`127.0.0.1:8081` under `local` profile; `0.0.0.0:8080` under `prod`), either directly or via Vite dev proxy (`127.0.0.1:5173`). Browsers never call `:8090` (inference) or `:8091` (simulator). Internal FastAPI services require distinct `>= 16`-character `X-Internal-Service-Token` shared secrets validated in constant time (`hmac.compare_digest`) and disable OpenAPI/Swagger endpoints (`docs_url=None, openapi_url=None`).
2. **Fail-Closed Startup & Database Target Protection:** `DatabaseStartupSafetyConfiguration` registers `DatabaseStartupSafetyValidator` as a `BeanFactoryPostProcessor` executing prior to DataSource/Hikari/Flyway bean initialization. It blocks co-active `local` + `prod` profiles, unset `spring.flyway.enabled`, Flyway enabled on Stage 5 `:5435` under `local`, non-loopback PostgreSQL hosts under `local`, and any non-test usage of canonical `:5434`.
3. **Transaction-Scoped RLS Enforcement (`23` Tables):** `TenantContextJpaTransactionManager.doBegin()` validates `autoCommit=false` and binds 6 transaction-local PostgreSQL GUCs (`somnisense.tenant_id`, `somnisense.user_id`, `somnisense.actor_subject`, `somnisense.actor_roles`, `somnisense.auth_issuer`, `somnisense.auth_subject`) on the active JDBC connection via `set_config(..., true)`. Any GUC initialization failure rolls back and evicts the Hikari connection before application SQL can run.
4. **Single-GPU Worker Lease & Artifact Publication:** `InferenceOrchestrationService.drainTenantQueueInternal` first verifies `hasClaimableQueuedRuns(tenantId)` (`:1014`), acquires the singleton `primary_cuda_gpu` lease via `GpuResourceLeaseService.tryAcquire` (`:1034`; deferring via `exitBusyAndScheduleReschedule` with zero run claim when busy), checks `/internal/v1/readiness` and `/internal/v1/cuda-status` (`:1047-1055`), and only then calls `DurableInferenceQueueService.claimNextQueuedRun` (`FOR UPDATE SKIP LOCKED`, `:222,1064`) and `loadClaimedRunInputs` (`:1284`). HTTP inference executes against single-worker `:8090` (`--workers 1`, `_CUDA_EXECUTION_LOCK`, `6,144 MiB` audio memory lease) using `X-GPU-Lease-Token` + `X-GPU-Fencing-Generation`, releases the GPU lease in `finally` (`:1395`; retained until DB expiry on ambiguous read timeout `:1383-1391`), verifies output `.npz` SHA-256 checksums (`:1428`), and atomically promotes `/attempts/*.npz` into `/published/*.npz` inside `publishVerifiedResultAndComplete`.
5. **High-Severity Latent Defect Found in Phase 0:** `DurableInferenceQueueService.loadClaimedRunInputs` (`DurableInferenceQueueService.java:91-92,410-411`) unboxes nullable `RecordingSessionEntity.getSyncSlope()` and `getSyncInterceptS()` (`Double`) into primitive `double` fields of `ClaimedRunInputs`, risking `NullPointerException` when a queued session was created with omitted `syncSlope` or `syncInterceptS` (`InferenceOrchestrationService.enqueueRun` `:856-857` supplies `1.0`/`0.0` defaults only on its `QueuedContext` fallback, not inside `loadClaimedRunInputs`).
6. **Gated Controls Intentionally Preserved:**
   - `PredictionRunEntity.maxAttempts` remains hardcoded to default `1` (`V13`/`V14` guard non-admin mutation); automated multi-attempt retries (`InferenceRetryPolicy` + `V14` `next_attempt_at`) are implemented cleanly in code/schema and dormant at runtime.
   - `ml_operator` exists in roles and frontend `/research` navigation (`navigation.ts:165`), yet no Spring backend endpoint grants elevated `ml_operator` privileges beyond `isAuthenticated()`.

---

## 4. Architecture & Data-Flow Diagrams

### 4.1 Overall Component Architecture (Committed vs. Workspace vs. Planned)

```mermaid
flowchart TB
    subgraph Workspace_Untracked ["Local Companion Workspace (Untracked on main)"]
        SPA["React 19 + Vite SPA\n(frontend/ :5173 dev proxy)"]
        SIMSVC["FastAPI Simulator Service\n(simulator_service/ :8091)"]
        SIMCORE["Simulator Playback Core\n(simulator/somnisense_sim/)"]
        PYPKG["Editable Research DSP/ML Package\n(src/somnisense_advanced/)"]
        COMPOSE["Infrastructure Compose + Init Scripts\n(docker-compose.yml & infra/)"]
    end

    subgraph Committed_Main ["Committed Git Baseline (main @ 17af181)"]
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
    CLAIM --> LOAD["DurableInferenceQueueService.loadClaimedRunInputs\n(KNOWN DEFECT C-01: Nullable Double->double NPE on Omitted Sync Params)"]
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
    S4 --> S5["5. Worker + GPU Execution\n(LOADING_CHECKPOINTS..POSTPROCESSING -> COMPLETED/ABSTAINED_FULL/FAILED) [C-01 NPE & E2E UNVERIFIED]"]
    S5 --> S6["6. Analysis Inspection\n(Events, Timeline, Patient Portal Summary) [Implemented; Consent + Ownership RLS]"]
    S4 -.->|"Dormant P2 Policy (maxAttempts=1)"| S7["Automatic Multi-Attempt Retries\n(V14 next_attempt_at) [Implemented in Code/SQL; DISABLED at Runtime]"]
    S1 -.->|"Future Capstone (Not Implemented)"| S8["Live Sensor / CONTRACT_B Streaming\n[NOT IMPLEMENTED]"]
```
