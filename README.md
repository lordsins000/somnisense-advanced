# SOMNISENSE ADVANCED

**Quality-Aware Multimodal Sleep-Related Respiratory Event Detection Research Framework**

[![Platform](https://img.shields.io/badge/Platform-Java%2025%20%7C%20Spring%20Boot%204.2.0-1f6feb.svg)](#technology-stack)
[![AI Runtime](https://img.shields.io/badge/AI%20Runtime-Python%203.12%20%7C%20FastAPI%20%7C%20PyTorch%202.11-0e8a16.svg)](#aiml-multimodal-fusion--calibration)
[![Database](https://img.shields.io/badge/PostgreSQL%2019-Flyway%20V1--V14%20%7C%2023%20FORCE%20RLS-336791.svg)](#security--reliability-architecture)
[![Baseline](https://img.shields.io/badge/P2%20Reliability-PASS%20WITH%20CONDITIONS-f59e0b.svg)](#current-project-status-p2-mainline)
[![Scope](https://img.shields.io/badge/Scope-Non--Clinical%20Research%20Prototype-b91c1c.svg)](#non-clinical-research-disclaimer)

---

## Non-Clinical Research Disclaimer

> **NON-CLINICAL RESEARCH PROTOTYPE (`NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY`)**  
> SOMNISENSE ADVANCED is an academic software research prototype developed solely for retrospective signal-processing and machine-learning evaluation (`CONTRACT_A_RETROSPECTIVE`, `CALIBRATED_TRAIN_ONLY`). It is **not** a medical device and is **not** cleared for clinical diagnosis, patient screening, real-time monitoring, physiological alerting, or treatment decisions. All outputs, calibrated event probabilities, and participant-facing summaries are strictly informational and non-diagnostic.

---

## Overview & Problem Statement

Automated overnight respiratory event detection from ambient audio and peripheral oxygen saturation (SpO₂) frequently degrades under real-world recording artifacts: background noise, microphone clipping, motion dropouts, and unsynchronized streams. Standard single-modality models either trigger excessive false alarms on degraded windows or mask missing data through acausal interpolation, overstating performance while hiding uncertainty.

**SOMNISENSE ADVANCED** addresses these limitations through a fail-closed, security-isolated research architecture:

1. **Causal Dual-Modality Fusion:** Pairs 4,000 Hz PCM16 respiratory audio with 1 Hz SpO₂ without interpolation or future lookahead.
2. **Trailing Signal Quality Gating (`SQE v1.0.1`):** Evaluates 24 trailing quality indicators across 1s, 30s, 60s, and 120s windows (`phase6b_qc_24_v1`) to enforce calibrated abstention on corrupted intervals (`R6` / `R7`).
3. **Tenant-Isolated & Auditable Execution:** Enforces PostgreSQL 19 Row-Level Security (`FORCE RLS`) across 23 tables, single-GPU worker lease fencing, SHA-256 verified model bundles, and immutable artifact promotion before any inference result is queryable.

### Project Scope: Software Minor Project vs. Planned Hardware Capstone

- **Current Delivery (Minor Project — Software Only):** Complete backend API and OIDC BFF gateway (`backend/`), internal CUDA/CPU PyTorch inference service entrypoint (`inference_service/`), PostgreSQL 19 RLS + durable queue schema (`V1`–`V14`), architecture/security/QA documentation (`docs/`), and P1/P2 durability, recovery, and CI verification suites. Companion workspace modules — editable `src/somnisense_advanced/` Python DSP/model code (required by `inference_service/pyproject.toml`), `frontend` React 19 SPA, `simulator_service`, and frozen runtime model weights — reside outside this committed Git branch in the companion development workspace.
- **Future Capstone Extensions (*Planned*):** Live embedded acoustic/SpO₂ hardware acquisition, hardware-in-the-loop edge streaming (`CONTRACT_B`), and multi-instance high-availability clustering remain **planned future work** and are not implemented in the current software prototype.

---

## Key Capabilities

- **Multi-Tenant Identity, OIDC BFF & Governance (`M3-A` – `M4`):**
  - Keycloak OIDC Authorization Code + PKCE (`S256`) Backend-for-Frontend integration via Spring Session JDBC (`OidcBffConfiguration`), alongside strict `@Profile("local")` development authentication (`LocalDevAuthController`) that fails closed outside local development.
  - Per-transaction PostgreSQL GUC binding (`TenantContextJpaTransactionManager`), account lifecycle enforcement (`AccountLifecycleFilter`: `PENDING_ACTIVATION`, `ACTIVE`, `SUSPENDED`), tenant switching (`X-Tenant-ID`), reviewer delegation, and escape-safe filterable audit logs.
- **Patient Registry & Privacy-Preserving Portal (`M5`):**
  - Tenant-scoped pseudonymous patient registry (`PatientController`), admin-managed 1:1 patient-user links (excluding synthetic patients), and append-only `PORTAL_SUMMARY_READ` consent grant/withdrawal events (`patient_consent_events`).
  - Narrow, sanitized non-clinical participant summaries (`PatientPortalController`) preventing access to base clinical tables, raw audio/SpO₂ streams, or internal diagnostic fields.
- **Durable Queue, Single-GPU Lease & Fail-Closed Recovery (`M5`, `M6`, `P2`):**
  - Tenant-by-tenant `FOR UPDATE SKIP LOCKED` job claiming, singleton PostgreSQL GPU lease (`primary_cuda_gpu`) with monotonic `fencing_generation`, and single-worker Python CUDA admission mutex + `6,144 MiB` audio memory lease (`--workers 1`).
  - Attempt-scoped staging with atomic `/published/` artifact promotion (`P0 NEW-5`), tenant-level queue dispatch coalescing (`TenantDrainSlot`, `P0 NEW-9`), heartbeat resilience distinguishing uncertain DB outages from authoritative lease loss (`P2-QD`), startup recovery gating readiness via `ReadinessState.REFUSING_TRAFFIC`, and pure backoff retry classification (`InferenceRetryPolicy`, `V14` `next_attempt_at`).
  - **Current Runtime Retry Flag:** `PredictionRunEntity.maxAttempts` remains **`1`** by default; runtime automatic retries remain disabled until explicitly enabled in an authorized cutover.

---

## System Architecture

```mermaid
flowchart LR
    UI["Clients & Companion SPA\n(React 19 / REST Gateway Consumers)"] -->|"HTTPS / Cookie Session or Bearer JWT"| API["Spring Boot 4.2.0 Gateway & Worker\n(backend/ :8081 local | :8080 prod)"]
    API -->|"OIDC PKCE S256 (Optional)"| IDP["External Identity Provider\n(Keycloak OIDC — PKCE BFF Supported)"]
    API -->|"SQL + 6 Transaction GUCs (somnisense_app)"| PG["PostgreSQL 19\n(Flyway V1-V14 | 23 FORCE RLS Tables)"]
    API -->|"Atomic /published/ Promotion"| STORE["Local Artifact & Stream Storage\n(SOMNISENSE_STORAGE_ROOT)"]
    API -->|"X-Internal-Service-Token (Loopback / HTTPS)"| INF["FastAPI Inference Service\n(inference_service/ :8090 | --workers 1)"]
    INF -->|"Lazy Manifest + SHA-256 Verify"| BUNDLE["Frozen Model Bundle\n(P6B_Hardened6B_DualPath_PlattCal_v1)"]
    API -.->|"Fail-Closed Client (Optional Companion)"| SIM["Simulator Service\n(Companion Workspace :8091)"]
```

### Committed Repository Layout

| Path | Role & Contents |
|---|---|
| [`backend/`](backend/) | Java 25 / Spring Boot 4.2.0 gateway, REST controllers, Spring Security BFF/JWT filters, JPA entities, `V1`–`V14` Flyway SQL migrations, durable queue/GPU lease orchestration, and Maven test suites. |
| [`inference_service/`](inference_service/) | Isolated Python 3.12 FastAPI inference service (`--workers 1`), bundle integrity verifier, causal `SQE v1.0.1` quality audit wrapper, CUDA/CPU inference engine, and pytest suites (imports companion `somnisense_advanced` package). |
| [`.github/workflows/`](.github/workflows/) | Clean-runner GitHub Actions verification workflows (`p2-qf-verification.yml`, `p2-qe-verification.yml`, and P0/P1/P2 stage workflows) on Ubuntu PostgreSQL 19 (Testcontainers) and Windows. |
| [`docs/`](docs/) | Architecture baseline, environment/security guide, local operations & Windows setup runbooks, baseline research charter/audits, P0 risk register, and P1/P2 QA qualification reports. |
| [`.env.example`](.env.example) & [`pyproject.toml`](pyproject.toml) | Portable template configuration (`./data/*` relative roots, `SPRING_FLYWAY_ENABLED=false`) and base Python package dependencies (`uv.lock`). |

---

## Technology Stack

| Layer | Technologies & Verified Versions | Source |
|---|---|---|
| **Backend Gateway & Worker** | Java 25, Spring Boot `4.2.0`, Spring Security (OAuth2 Resource Server & Client, Spring Session JDBC), Spring Data JPA / Hibernate, Flyway PostgreSQL, springdoc-openapi `3.2.1` | [`backend/pom.xml`](backend/pom.xml) |
| **Database & Isolation** | PostgreSQL `19` (`V1`–`V14` Flyway migrations, 23 `FORCE RLS` tables, `FOR UPDATE SKIP LOCKED`, advisory/lease fencing) | [`backend/src/main/resources/db/migration/`](backend/src/main/resources/db/migration/) |
| **Inference Microservice & Base Python** | Python `>=3.12,<3.13`, FastAPI (`>=0.115.0,<1.0.0`), Uvicorn (`>=0.32.0`), Pydantic (`>=2.9.0`), `httpx` (`>=0.27.0`), PyTorch `2.11.0` (`cu128` on Win/Linux, `cpu` on macOS), NumPy `>=2.0`, SciPy `>=1.14`, Pandas `>=2.2`, `pyedflib`, `soundfile`, `lxml`, `defusedxml` | [`inference_service/pyproject.toml`](inference_service/pyproject.toml), [`pyproject.toml`](pyproject.toml) |
| **Companion Modules *(Outside Branch)*** | Editable `src/somnisense_advanced/` model/DSP package, frozen runtime model bundle weights, React `19` + TypeScript frontend SPA, and volatile Python playback `simulator_service` | Separate companion workspace modules |

---

## End-to-End Platform Workflow

1. **Session & Dual-Stream Intake:** Authenticated `researcher_analyst` creates a tenant-scoped session (`POST /api/v1/sessions`), uploads a 4,000 Hz PCM16 WAV audio stream and 1 Hz SpO₂ CSV (`PUT /api/v1/sessions/{sessionId}/streams/{streamKind}`), and finalizes the session (`POST /api/v1/sessions/{sessionId}/finalize`).
2. **Causal Quality Audit (`SQE v1.0.1`):** Backend calls `POST /internal/v1/quality-audit` on `inference_service` (`POST /api/v1/sessions/{sessionId}/quality-check`) to compute causal window eligibility (`phase6b_qc_24_v1`) before inference.
3. **Durable Queuing & Coalesced Dispatch:** `POST /api/v1/sessions/{sessionId}/runs` inserts a `QUEUED` `prediction_runs` row and signals per-tenant coalescing (`TenantDrainSlot`).
4. **Fenced Execution & Atomic Publication:** Worker claims the eligible run via `SKIP LOCKED`, acquires the singleton `primary_cuda_gpu` PostgreSQL lease, executes `POST /internal/v1/infer` (`--workers 1`), stages outputs under attempt-specific paths, validates SHA-256 checksums, atomically promotes artifacts into immutable `/published/` storage, and persists calibrated predictions and events inside the same commit lifecycle.
5. **Participant Consent & Sanitized Summaries:** Authorized administrators create patient-user links (`PUT /api/v1/admin/patients/{patientId}/user-links/{userId}`); linked participants manage their `PORTAL_SUMMARY_READ` consent (`POST /api/v1/patient/consent/withdraw`) and view strictly filtered, non-clinical summaries (`GET /api/v1/patient/summary`, `GET /api/v1/patient/summary/sessions/{sessionId}`).

---

## AI/ML Multimodal Fusion & Calibration

| Attribute | Verified Baseline (`P6B_Hardened6B_DualPath_PlattCal_v1`) |
|---|---|
| **Causality Contract** | `CONTRACT_A_RETROSPECTIVE` (strictly causal trailing windows; no non-causal lookahead; missing SpO₂ preserved without interpolation) |
| **Evaluation Cohort** | APSAA v2.0 retrospective sleep cohort (`N = 31` subjects, `4 / 31` meeting `<= 10/hr` false-alarm attainment per [`P0_MASTER_RISK_REGISTER.md`](docs/milestones/integration/P0_MASTER_RISK_REGISTER.md)); `SCIENCEDB_19070` excluded from cross-modal timeline inference |
| **Signal Quality Gate** | `SQE v1.0.1` (`phase6b_qc_24_v1`): 24 causal trailing QC features across 1s, 30s, 60s, and 120s horizons (`R6` / `R7` gating) |
| **Model & Calibration** | Bounded quality-aware dual-path fusion architecture with out-of-fold Platt scaling (`CALIBRATED_TRAIN_ONLY`); full Phase 5/6 experimental reports live in the companion research workspace |
| **Bundle Security** | `bundle_manifest.json` + 27-file SHA-256 integrity verification run lazily on `/internal/v1/health` & `/internal/v1/readiness` (cached) and prior to `/internal/v1/infer` (`weights_only=true`, `allow_pickle=false`) |

---

## Security & Reliability Architecture

- **PostgreSQL 19 Row-Level Security (`V12`–`V14`):** All `23` application tables enable `FORCE ROW LEVEL SECURITY` with fail-closed `TenantContextJpaTransactionManager` transaction-local GUC binding; the application runtime role (`somnisense_app`) is least-privilege and non-superuser, separate from schema migration ownership (`somnisense_migrator`).
- **Database Startup Safety (`P1`):** `DatabaseStartupSafetyValidator` aborts startup prior to singleton initialization if `local` and `prod` profiles co-activate, if Flyway is enabled on protected local integration targets, or if runtime startup targets a protected canonical database port.
- **Filesystem & Path Hardening:** `LocalFilesystemBlobStorageAdapter` and Python storage handlers enforce `Path` containment and reject traversal (`..`), URI schemes, symlinks, NTFS junctions, and reparse points across Windows and Linux (`SecurityConfigFailClosedTest`, `FilesystemBlobStorageContractTest`).
- **P2 Reliability Programme Controls:**
  - `P1`: Startup datasource/Flyway validation and portable filesystem resolution.
  - `P2-QB`: Pure `InferenceRetryPolicy` (max `3` attempts, full-jitter exponential backoff `2s` base / `30s` cap; retries eligible for `BEFORE_DISPATCH` transient failures plus explicit `503 CUDA_INFERENCE_BUSY` / `503 AUDIO_CONCURRENCY_BUDGET_EXHAUSTED` contention, while unknown mid-inference read timeouts remain non-retryable `AMBIGUOUS`).
  - `P2-QC` & `V14`: Additive `next_attempt_at` column (`V14__durable_retry_scheduling.sql`) separating retry eligibility from worker lease expiry (`lease_expires_at`), paired with worker crash recovery checks.
  - `P2-QD`: Lease heartbeat resilience retaining execution continuity on brief transient DB errors while aborting immediately on confirmed lease loss (`fencing_generation` mismatch), plus `ReadinessState.REFUSING_TRAFFIC` on startup recovery failure.
  - `P0 NEW-9`: Per-tenant `TenantDrainSlot` dispatch coalescing keeping bounded executors free of duplicate drain storms (`EXECUTOR_QUEUE_FULL` avoided on saturated dispatch).
- **Important Residual Governance Guardrail:** `PredictionRunEntity.maxAttempts` defaults to **`1`** on this branch; automated multi-attempt retries are tested at policy/integration level and remain disabled at runtime until authorized. Canonical database migration cutovers (`V13`/`V14`) also remain separately gated.

---

## Portable Quickstart & Local Development

### 1. Prerequisites

- **Java 25** (Eclipse Temurin JDK 25) and Maven Wrapper (`backend/mvnw` / `backend/mvnw.cmd`)
- **Python 3.12** and [`uv`](https://docs.astral.sh/uv/)
- **PostgreSQL 19** (dedicated local integration instance migrated to `V14` via `somnisense_migrator` prior to app startup)
- **Companion Workspace Dependencies (for Live Inference):** Editable `src/somnisense_advanced/` at the repository root and verified runtime bundle directory placed under `SOMNISENSE_RUNTIME_BUNDLES_ROOT` (`./data/runtime_bundles/P6B_Hardened6B_DualPath_PlattCal_v1`)

### 2. Configure Portable Environment Variables

Copy `.env.example` to a git-ignored `.env` file and provide isolated local PostgreSQL credentials using forward slashes (`/`):

```bash
cp .env.example .env
```

Keep fail-closed defaults in `.env` at rest:
- `SPRING_FLYWAY_ENABLED=false`
- `SOMNISENSE_INFERENCE_ENABLED=false`
- `SOMNISENSE_STORAGE_ROOT=./data/app_storage`
- `SOMNISENSE_RUNTIME_BUNDLES_ROOT=./data/runtime_bundles`

> **Never commit `.env`, database passwords, JWT signing keys, or `X-Internal-Service-Token` values.** Internal tokens (`>= 16` chars) must be generated ephemerally in your current shell session rather than stored on disk.

### 3. Run the Inference Service (`127.0.0.1:8090`, `--workers 1`, Requires Companion Package)

When `src/somnisense_advanced/` and the runtime bundle are present in the workspace:

```bash
cd inference_service
uv sync
```

Export an ephemeral token in your shell (`SOMNISENSE_INTERNAL_SERVICE_TOKEN`), set `SOMNISENSE_STORAGE_ROOT` and `SOMNISENSE_RUNTIME_BUNDLES_ROOT` if not using defaults, and start **strictly single-worker**:

```bash
uv run python -m uvicorn somnisense_inference.main:app --host 127.0.0.1 --port 8090 --workers 1
```

### 4. Run the Spring Boot API Gateway (`127.0.0.1:8081` Local Profile)

From `backend/` (with PostgreSQL migrated and `SPRING_FLYWAY_ENABLED=false`):

```powershell
# Windows PowerShell
cd backend
.\mvnw.cmd --batch-mode clean test-compile
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=local"
```

```bash
# Linux / macOS
cd backend
./mvnw --batch-mode clean test-compile
./mvnw spring-boot:run -Dspring-boot.run.profiles=local
```

When the inference service is healthy, export `SOMNISENSE_INFERENCE_ENABLED=true` and the matching transient `SOMNISENSE_INTERNAL_SERVICE_TOKEN` in the backend shell environment to enable quality-check and inference routes.

For full local startup order, fail-closed security flags, and Windows 11 development details, see [`ENVIRONMENT_AND_SECURITY_CONFIGURATION.md`](docs/engineering/ENVIRONMENT_AND_SECURITY_CONFIGURATION.md), [`LOCAL_OPERATIONS_RUNBOOK.md`](docs/engineering/LOCAL_OPERATIONS_RUNBOOK.md), and [`WINDOWS_11_DEVELOPER_SETUP.md`](docs/engineering/WINDOWS_11_DEVELOPER_SETUP.md).

---

## Testing & CI Verification Matrix

Clean-runner verification is automated in [`.github/workflows/p2-qf-verification.yml`](.github/workflows/p2-qf-verification.yml):

| Suite / Environment | Scope Covered | Verified Baseline (`P2-QF`) |
|---|---|---|
| **Ubuntu PostgreSQL 19 (Testcontainers `postgres:19.0-alpine3.23`)** | Full V1–V14 migrations, 23-table `FORCE RLS`, durable queue/fencing (`SKIP LOCKED`), V14 `next_attempt_at`, P2-QD recovery, P0 NEW-9 coalescing, patient portal isolation, admin governance, storage durability | **31 / 31 test suites** (`165 / 165` tests pass, `0` skipped) |
| **Windows Server Runner (Java 25 / Maven 3.9.16)** | Non-Docker unit, storage path containment (`SecurityConfigFailClosedTest`, `FilesystemBlobStorageContractTest`), startup validation, retry policy, coalescing & recovery unit suites | **15 / 15 test suites** (`100 / 100` tests pass, `0` skipped) |
| **Internal Inference Service (`pytest`)** | Causal QC, audio safety & `6,144 MiB` lease, GPU admission & fencing (`gpu_admission.py`), SHA-256 bundle integrity (requires companion `src/somnisense_advanced/` & runtime bundle) | Offline pytest suite in [`inference_service/tests/`](inference_service/tests/) |

> Note: `7` legacy pre-V12 Testcontainers integration test classes (`15` historical pre-V12/pre-D2 cases, some also invoking local Python `.venv`/runtime bundles) expect unbound JDBC/JPA execution without explicit GUC binding and remain excluded from the V12+ post-RLS matrix per [`P2_QF_FINAL_REGRESSION_AND_ACCEPTANCE_REPORT.md`](docs/quality_assurance/P2_QF_FINAL_REGRESSION_AND_ACCEPTANCE_REPORT.md).

---

## Current Project Status (P2 Mainline)

- **P2 Reliability & Integration Closure:** **`PASS WITH CONDITIONS`** — P1 startup safety, P2-QB retry policy, P2-QC child-crash qualification, V14 additive retry schema, P2-QD heartbeat & readiness recovery, P0 NEW-9 tenant drain coalescing, P2-QE consolidated failure matrix, and P2-QF full regression acceptance are integrated and verified across the P2 reliability baseline.
- **Verified Conditions Carried Forward:**
  1. Runtime retries remain gated (`PredictionRunEntity.maxAttempts = 1`); enabling automatic retries requires an authorized runtime policy flip.
  2. Canonical local database cutover to `V13`/`V14` and multi-instance HA deployment remain separately gated outside this integration.
  3. Companion workspace modules (`src/somnisense_advanced/`, `frontend`, `simulator_service`, and frozen runtime model weights) remain outside this committed branch.

---

## Documentation Index

| Category | Key Documents |
|---|---|
| **Architecture & Configuration** | [`ADVANCED_TARGET_ARCHITECTURE.md`](docs/architecture/ADVANCED_TARGET_ARCHITECTURE.md), [`ENVIRONMENT_AND_SECURITY_CONFIGURATION.md`](docs/engineering/ENVIRONMENT_AND_SECURITY_CONFIGURATION.md), [`LOCAL_OPERATIONS_RUNBOOK.md`](docs/engineering/LOCAL_OPERATIONS_RUNBOOK.md), [`WINDOWS_11_DEVELOPER_SETUP.md`](docs/engineering/WINDOWS_11_DEVELOPER_SETUP.md) |
| **P-Track & P2 Qualification** | [`P-TRACK_MASTER_EXECUTION_REGISTER.md`](docs/quality_assurance/P-TRACK_MASTER_EXECUTION_REGISTER.md), [`P2_FINAL_CLOSURE_AND_INTEGRATION_READINESS_REPORT.md`](docs/quality_assurance/P2_FINAL_CLOSURE_AND_INTEGRATION_READINESS_REPORT.md), [`P2_QF_FINAL_REGRESSION_AND_ACCEPTANCE_REPORT.md`](docs/quality_assurance/P2_QF_FINAL_REGRESSION_AND_ACCEPTANCE_REPORT.md), [`P2_QE_CONSOLIDATED_INTEGRATION_AND_FAILURE_VERIFICATION_REPORT.md`](docs/quality_assurance/P2_QE_CONSOLIDATED_INTEGRATION_AND_FAILURE_VERIFICATION_REPORT.md) |
| **Security & Engineering Design** | [`P0_MASTER_RISK_REGISTER.md`](docs/milestones/integration/P0_MASTER_RISK_REGISTER.md), [`P1_CONFIGURATION_SAFETY_REMEDIATION_REPORT.md`](docs/milestones/integration/P1_CONFIGURATION_SAFETY_REMEDIATION_REPORT.md), [`P2_POLICY_DECISION_RECORD.md`](docs/quality_assurance/P2_POLICY_DECISION_RECORD.md), [`P2_V14_IMPLEMENTATION_AND_QUALIFICATION_REPORT.md`](docs/quality_assurance/P2_V14_IMPLEMENTATION_AND_QUALIFICATION_REPORT.md), [`P0_NEW9_IMPLEMENTATION_AND_QUALIFICATION_REPORT.md`](docs/quality_assurance/P0_NEW9_IMPLEMENTATION_AND_QUALIFICATION_REPORT.md) |
| **Research & Governance** | [`PHASE_1_RESEARCH_CHARTER.md`](docs/research/PHASE_1_RESEARCH_CHARTER.md), [`BASELINE_MODEL_AND_TARGET_AUDIT.md`](docs/research/BASELINE_MODEL_AND_TARGET_AUDIT.md), [`VALIDATION_AND_STATISTICAL_ANALYSIS_PLAN.md`](docs/research/VALIDATION_AND_STATISTICAL_ANALYSIS_PLAN.md), [`DATA_GOVERNANCE_AND_AI_TOOL_POLICY.md`](docs/ethics/DATA_GOVERNANCE_AND_AI_TOOL_POLICY.md) |
