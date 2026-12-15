# SOMNISENSE ADVANCED — Software-Only Minor Project Phase 0 Architecture & Contract Freeze Report

**Date:** 2026-12-15  
**Target Repository:** `lordsins000/somnisense-advanced`  
**Phase 0 Branch:** `integration/minor-phase0-architecture-contracts` (based on `origin/main` `17af181e7e95d92a8fd565d2b08e971d9a6bb81b`)  
**Scope:** Software-Only MCA Minor Project (Solo Developer) — **Non-Clinical Research Prototype (`NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY`)**  
**Phase 0 Verdict:** **`PASS WITH CONDITIONS (DOCUMENTED FREEZE COMPLETE — STOP PENDING PROJECT LEAD AUTHORIZATION)`**

> **Honesty & Verification Boundary:** All findings below derive directly from read-only inspection of repository sources, Git state, migrations, configuration templates, and read-only bundle manifest/SHA-256 verification. During Phase 0, **no source code or migrations were edited, no database (`:5434` or `:5435`) was accessed, no application services were started, and no tests were re-run**. Historical CI (`main` @ `758fc46`, Run `49521866098`) covers the committed `backend/` P2 baseline only (`31/31` Ubuntu PG19, `15/15` Windows); full live five-tier stack execution across untracked companion modules remains **UNVERIFIED** in Phase 0.

---

## 1. Executive Summary

SOMNISENSE ADVANCED is **already substantially implemented** across backend orchestration, PostgreSQL RLS persistence, inference wrapping, virtual retrospective playback simulation, DSP/fusion research modules, and React UI — **it must not be rebuilt from scratch**. However, Phase 0 read-only reconciliation established four structural realities that must be resolved before Phase 1 development:

1. **Branch-vs-Workspace Split:** Only `backend/`, `inference_service/`, `.github/`, `.env.example`, `pyproject.toml`, `uv.lock`, `README.md`, and `38` `docs/` files (`37` on `20f4fdb` + `P2_MAINLINE_INTEGRATION_AND_README_MODERNIZATION_REPORT.md` on `origin/main`) are committed on `origin/main` (`17af181`). Major runtime components — `frontend/` (`175` files), `src/somnisense_advanced/` (`25` files required as an editable dependency by `inference_service`), `simulator/` (`12` files), `simulator_service/` (`11` files), `infra/` (`5` files), `docker-compose.yml`, `tests/` (`17` files), and `163` docs — sit in the primary checkout as **untracked** content alongside `6` modified tracked files (`150` collapsed `git status --short` entries = `6` modified + `144` collapsed entries, or `411` untracked files under `-uall`).
2. **External Runtime Bundle Confirmed Present Read-Only:** While `./data/runtime_bundles` inside the workspace is empty, read-only verification against the configured external data root (`<SOMNISENSE_RUNTIME_BUNDLES_ROOT>/P6B_Hardened6B_DualPath_PlattCal_v1`) confirmed `bundle_manifest.json` and **all `27 / 27` artifacts pass SHA-256 and byte-size checks** (`0` mismatches, commitment `8c4b01697e95153748f55a6fc8c93f3fb1b5f14b391fb24a76343fa11eda7358`, matching `V6__register_qualified_p6b_model.sql`). Zero frozen SOMNISENSE Basic code or weights exist in this workspace.
3. **Genuine Contract Defects & Policy Mismatches Identified:**
   - **HIGH Defect (`C-01`):** `DurableInferenceQueueService.loadClaimedRunInputs` unboxes nullable `Double` (`syncSlope`, `syncInterceptS`) into primitive `double`, throwing an unhandled `NullPointerException` when a queued session omits those optional parameters.
   - **Policy Discrepancy (`C-02`):** `MESA` is explicitly placed on hold in modified research/planning docs, yet `V3`, `DomainEnums.CohortOrigin`, `ApiDtos`, `frontend/src/types/api/index.ts`, and `inference_service/schemas.py` still accept `MESA` at runtime.
   - **Medium Compatibility Defects (`C-03`, `C-04`):** `actor_subject` length cap mismatch (`128` in `simulator_service` and frontend reviewer helper vs `255` in `IdentityLifecycleService`), and `/actuator/info` enabled in YAML/filter exemptions yet returning **`401`/`403`** via `SecurityConfig.anyRequest().denyAll()`.
4. **Preserved Operational Safety Boundaries:** `PredictionRunEntity.maxAttempts = 1` remains gated (`V13`/`V14`), `SPRING_FLYWAY_ENABLED=false` + `DatabaseStartupSafetyValidator` protect `:5434` (`V12`) and `:5435` (`V13`), and shared storage (`<SOMNISENSE_STORAGE_ROOT>`) remains mandatory for stream/artifact interoperability across backend, inference, and simulator processes.

---

## 2. Companion Specifications Produced in Phase 0

1. [`SOMNISENSE_ADVANCED_SOFTWARE_ARCHITECTURE.md`](../architecture/SOMNISENSE_ADVANCED_SOFTWARE_ARCHITECTURE.md): Complete workspace-vs-branch file inventory, 14-component status matrix, architectural invariants, and 7 Mermaid architecture/data-flow diagrams (including overall component topology, stream ingestion, simulator playback, fenced GPU inference, DB/storage boundaries, dual-chain BFF/JWT security routing, and E2E analysis lifecycle).
2. [`SOMNISENSE_ADVANCED_API_CONTRACT_CATALOG.md`](../architecture/SOMNISENSE_ADVANCED_API_CONTRACT_CATALOG.md): Source-verified endpoint catalog covering every public Spring endpoint (`/api/v1/**`, `/dev-auth/**`, `/oauth2/**`, `/logout/**`, `/actuator/**`, `/v3/api-docs/**`), internal Inference FastAPI routes (`:8090`), internal Simulator FastAPI routes (`:8091`), React `apiClient` / `authAdapter` / Vite proxy compatibility, and Disposition Table (`C-01`–`C-06`).

---

## 3. Repository & Workspace Reconciliation Summary

- **Primary Checkout Branch:** `p2/p2-final-closure-readiness` (`20f4fdb`), kept completely untouched (`6` modified tracked files: `README.md`, `ANTIGRAVITY_EXECUTION_HANDOFF.md`, `PHASE_1_ROADMAP_AND_ACCEPTANCE_GATES.md`, `DATASET_ACCESS_AND_PROVENANCE_REGISTER.md`, `pyproject.toml`, `uv.lock`; plus `411` untracked files).
- **Mainline State (`origin/main` = `17af181`):** Contains `backend/` (`153` tracked files incl. `V1`–`V14`), `inference_service/` (`19` files), `.github/` (`9` workflows), `docs/` (`38` tracked files), and modernized `README.md` (`758fc46` merge + `17af181` report). Cannot run `inference_service` standalone from `origin/main` alone without promoting untracked `src/somnisense_advanced/` (`pyproject.toml` editable `..` dependency).
- **Phase 0 Branch (`integration/minor-phase0-architecture-contracts`):** Created in an isolated worktree from `origin/main` (`17af181`), adding strictly the three approved Phase 0 documentation deliverables without staging unrelated workspace files or merging into `main`.

---

## 4. Critical Technical Investigations Summary

### 4.1 Runtime Model Bundle (`P6B_Hardened6B_DualPath_PlattCal_v1`)
- **Workspace `./data/` vs External Data Root:** Workspace `./data/runtime_bundles` is empty (correct separation of binary checkpoints from Git). Local `.env` points `SOMNISENSE_RUNTIME_BUNDLES_ROOT` to an external workstation data root where `P6B_Hardened6B_DualPath_PlattCal_v1` (`v1.0.0`, `M1B2_QUALIFIED_NON_CLINICAL_RESEARCH_PROTOTYPE`, `active_for_research=true`, `runtime_inference_enabled=true`) was verified read-only (`27/27` artifacts, `0` SHA-256/byte-size mismatches, `bundle_sha256` = `8c4b01697e95153748f55a6fc8c93f3fb1b5f14b391fb24a76343fa11eda7358`).
- **Separation from SOMNISENSE Basic:** Confirmed zero Basic model weights, pickles, or source modules exist anywhere inside this repository.
- **Deployment Implication:** Clean checkouts or new machines require external provisioning of the verified bundle directory under `SOMNISENSE_RUNTIME_BUNDLES_ROOT` (documented portability caveat; `weights_only=true`, `allow_pickle=false`).

### 4.2 Virtual Simulator Capabilities
- **Implemented:** Retrospective PCM16 WAV (1–2 ch, `4–48 kHz`) and monotonic SpO2 CSV window playback (`simulator/somnisense_sim/`), `CONTRACT_A_RETROSPECTIVE`-only enforcement (`CONTRACT_B` rejected), speed `[0.125, 16.0]`, bounded window slicing (`<= 10.0 s`, `<= 480,000` frames, `<= 10,000` rows, Base64 PCM16 + half-open `[start_s, end_s)` SpO2), pre-read inode/mtime/size + SHA-256 re-verification, and `32` global / `8` per-actor LRU slot limits with `1800 s` TTL in `VolatilePlaybackRegistry`.
- **Intentional Limits:** Volatile memory-only registry (`404 PLAYBACK_INSTANCE_NOT_FOUND` on process restart); gateway `SimulatorController` restricts all playback endpoints (`GET`/`POST`/`DELETE`) to session modifiers (`canModifySession`), excluding `clinician_reviewer`; `actor_subject` capped at `128` chars (`C-03`). No synthetic stream synthesis or physical hardware streaming exists.

### 4.3 Deployment Architecture
- **Current Topology:** Infrastructure-only `docker-compose.yml` (`postgres:19.0-alpine3.23` on `:5434` + opt-in `oidc-test` `postgres:18` & `keycloak:26.8.2` on `:8180`). Four application processes run separately on loopback (`127.0.0.1`): Vite SPA (`:5173`), Spring Boot (`:8081` `local` / `:8080` `prod`, `SPRING_FLYWAY_ENABLED=false`), Inference (`:8090`, strictly `--workers 1`), Simulator (`:8091`), sharing `<SOMNISENSE_STORAGE_ROOT>` and external `<SOMNISENSE_RUNTIME_BUNDLES_ROOT>`.
- **Absent Containerization:** Zero application Dockerfiles exist for `backend`, `frontend`, `inference_service`, or `simulator_service`; Compose does not launch app tiers.

### 4.4 MESA Dataset Hold Discrepancy
- Modified workspace planning/research docs (`DATASET_ACCESS_AND_PROVENANCE_REGISTER.md`, `ANTIGRAVITY_EXECUTION_HANDOFF.md`, `PHASE_1_ROADMAP_AND_ACCEPTANCE_GATES.md`) place `MESA` on `DEFERRED_OPTIONAL` hold behind `ScienceDB 19070 V5`, `APSAA v2.0`, `OSASUD`, `PSG-IPA`, and `UCDDB`.
- Runtime code still accepts `MESA` unconditionally across `V3` CHECK constraints, `DomainEnums.CohortOrigin`, `ApiDtos`, `SessionService`, `PatientRegistryService`, `frontend` cohort dropdowns/TS union, and `inference_service` `InferRequest.cohort_origin`.

### 4.5 End-to-End Integration Source Trace

| Workflow Step | Source Implemented? | Connected Across Tiers? | Tested Independently? | Live E2E Verified (Phase 0)? | Blocking Defects / Dependencies |
|---|---|---|---|---|---|
| 1. Auth (`local-dev` JWT / BFF OIDC CSRF) | Yes | Yes (UI <-> Spring <-> PG19/KC) | Unit/PG19 tests (`backend`, `frontend`) | **UNVERIFIED** *(OIDC requires `:8180`)* | None in local dev; `M3BOidcBffSecurityIntegrationTest` excluded pre-V12 |
| 2. Patient & Session Create + Stream Upload | Yes | Yes (`PUT` multipart `'file'`) | Contract/storage unit & PG19 | **UNVERIFIED** | `MESA` hold absent (`C-02`) |
| 3. Finalize & Simulator Inspection/Playback | Yes *(untracked sim)* | Yes (`FastApiSimulatorClient`) | Offline Python/React unit tests | **UNVERIFIED** *(volatile memory)* | `actor_subject` >128 fails (`C-03`); simulator untracked |
| 4. Quality Audit (`SQE v1.0.1`) | Yes *(requires `src/`)* | Yes (`FastApiInferenceClient`) | Python pytest + Java unit | **UNVERIFIED** | Drops 18 of 23 upstream audit fields in DB persistence (`C-05`) |
| 5. Enqueue -> Claim -> GPU Lease -> Infer -> Promote | Yes *(requires `src/` + bundle)* | Yes (`SKIP LOCKED` + `primary_cuda_gpu`) | PG19 Testcontainers CI (`49521866098`) | **UNVERIFIED** *(GPU live not run)* | **`HIGH` `C-01` NPE on omitted `syncSlope`/`syncInterceptS`**; `maxAttempts=1` retry gated; external bundle + shared storage required |
| 6. Event/Timeline Inspection & Patient Portal | Yes | Yes (RLS + consent + projection) | PG19 portal tests (`49521866098`) | **UNVERIFIED** | None blocking once run completes |

---

## 5. Genuine Implementation Gaps, Risks & Dependencies

1. **Gap G1 — Untracked Core Modules on `main`:** Until `frontend/`, `src/somnisense_advanced/`, `tests/` (`17` Python test files referenced by `testpaths = ["tests"]` in local `pyproject.toml`), `simulator/`, `simulator_service/`, `infra/`, and `docker-compose.yml` are promoted intentionally, `main` cannot run the full stack or `inference_service`/Python tests standalone.
2. **Gap G2 — Null Sync Parameter NPE (`C-01`, HIGH):** Queued runs created via `POST /api/v1/sessions` with `syncSlope=null` or `syncInterceptS=null` crash inside `DurableInferenceQueueService.loadClaimedRunInputs`.
3. **Gap G3 — Simulator Subject Cap (`C-03`) & Actuator Config (`C-04`):** Users with `oidc_subject` length `129..255` fail simulator calls; `/actuator/info` is exposed in YAML yet returns `401`/`403`.
4. **Gap G4 — MESA Policy Gap (`C-02`):** Schema/UI/DB allow `MESA` despite research governance hold.
5. **Gap G5 — Shared Filesystem Coupling & Single-Node Volatile Simulator:** All tiers must mount the same `<SOMNISENSE_STORAGE_ROOT>`; simulator state resets on restart; zero app Dockerfiles exist.
6. **Risk — Live DB Cutover (`:5434` V12 vs `:5435` V13 vs V14) & Workstation RAM Headroom:** Application code targets `V14` schema while `:5434`/`:5435` were historically at `V12`/`V13` (exact current live DB state unverified in Phase 0); single-GPU `--workers 1` and single-JVM execution constraints apply on developer laptops.

---

## 6. Solo-Developer Dependency-Driven Roadmap

All tasks below are scoped sequentially for one developer (respecting single-JVM / single `--workers 1` GPU limits and avoiding unnecessary full-stack runs):

### Track Classification
- **Already Works (Source + Clean-Runner CI):** `backend/` V1–V14 RLS, fail-closed startup guards, P2 durable queue/recovery/coalescing (`31/31` Ubuntu + `15/15` Windows CI on `main`), storage atomic staging/promotion, offline `src/` DSP/fusion math & `P6B` bundle integrity (`27/27` SHA-256 verified).
- **Requires Source Integration / Promotion:** Promoting agreed untracked directories (`frontend/`, `src/`, `tests/`, `simulator/`, `simulator_service/`, `infra/`, `docker-compose.yml`) cleanly without overwriting tracked `README.md` or leaking secrets.
- **Requires Bugfix / Policy Implementation (Small, Scoped):** `C-01` unboxing fix, `C-02` MESA hold gate (if approved), `C-03` `actor_subject` `255`-char alignment, `C-04` `/actuator/info` alignment, and optional `C-06` TS `'REVOKED'` / `ml_operator` cleanup.
- **Depends on External Bundle + Shared Storage:** Live `:8090` `quality-audit`, `:8090` `infer`, `:8091` `inspect`/playback, and E2E `COMPLETED` runs.
- **Independent of Bundle:** Git branch promotion, `C-01`/`C-03`/`C-04` code fixes + unit tests, frontend `vitest`/`tsc` verification, and Compose/PostgreSQL `V14` schema migration on the authorized target DB.

### Recommended Phase 1 Plan *(Do Not Start Without Project Lead Authorization)*

| Phase 1 Step | Objective | Dependencies | Estimated Scope / Verification |
|---|---|---|---|
| **P1-A: Branch Promotion & Dirty-Tree Cleanse** | Promote Project-Lead-approved untracked directories (`frontend/`, `src/`, `tests/`, `simulator/`, `simulator_service/`, `infra/`, `docker-compose.yml`) + selected doc updates onto a dedicated integration branch off `main` (`17af181`) while reconciling the 6 local modified files | Decision #1 (baseline promotion list) | Git status clean; zero `.env`/secret/host-path commits |
| **P1-B: Contract Defect & Policy Remediation** | Fix **HIGH `C-01`** (`Double` -> `1.0`/`0.0` defaults in `DurableInferenceQueueService.loadClaimedRunInputs` + regression test), **MEDIUM `C-03`** (`actor_subject` `255` chars across `simulator_service` + `client.ts` + `AssignReviewerRequest` Bean Validation), **MEDIUM `C-04`** (`/actuator/info` deny/disable alignment), and implement Project-Lead decision on **`C-02` (`MESA` hold)** + **`C-06`** (`REVOKED` TS cleanup) | Decision #3 (`MESA` hold), Decision #5 (Defect fixes authorization) | Targeted Maven unit/PG19, Python pytest, and Vitest suites pass cleanly |
| **P1-C: Isolated DB `V14` Readiness & Single-Tier Smoke** | Under explicit DB authorization, verify or bring an isolated integration PostgreSQL instance cleanly to `V14` (never touching canonical `:5434` unapproved), verify offline `inference_service` + `simulator_service` + `frontend` test suites independently | Decision #5 (authorized DB target & migration policy), external `<SOMNISENSE_RUNTIME_BUNDLES_ROOT>` & shared `<SOMNISENSE_STORAGE_ROOT>` | Flyway `14|14`; individual tier tests & `/internal/v1/readiness` `200` (`--workers 1`) |
| **P1-D: Controlled Single-Host Live E2E Qualification** | Launch PostgreSQL (`V14`) -> Inference (`:8090`, `--workers 1`) -> Simulator (`:8091`, if enabled) -> Spring Boot (`:8081`, `SPRING_FLYWAY_ENABLED=false`) -> Vite (`:5173`) sequentially; verify omitted-`syncSlope` queued inference (`C-01` fix), simulator playback windowing, `ScienceDB 19070` / `APSAA` / synthetic smoke, and patient consent/summary isolation | P1-B + P1-C passing; `>= 3.50 GiB` free host RAM before 1-JVM + `--workers 1` launch (per `P2_QF` constraints) | Recorded live E2E evidence + updated QA report *(keeping `maxAttempts=1` unless separately authorized)* |

---

## 7. Decisions Requiring Project Lead Approval Before Phase 1

1. **Workspace Promotion Scope:** Which of the untracked local directories (`frontend/`, `src/`, `tests/`, `simulator/`, `simulator_service/`, `infra/`, `docker-compose.yml`, untracked `docs/`) and 6 locally modified files (`ANTIGRAVITY_EXECUTION_HANDOFF.md`, `PHASE_1_ROADMAP_AND_ACCEPTANCE_GATES.md`, `DATASET_ACCESS_AND_PROVENANCE_REGISTER.md`, `pyproject.toml`, `uv.lock`, local `README.md` diff vs modernized `main`) should be committed to establish the single-checkout Minor Project mainline?
2. **External Runtime Bundle Distribution:** Confirm whether `<SOMNISENSE_RUNTIME_BUNDLES_ROOT>/P6B_Hardened6B_DualPath_PlattCal_v1` (verified intact externally during Phase 0) remains an external host prerequisite documented via `.env.example` / setup guide rather than tracked in Git.
3. **`MESA` Hold Enforcement (`C-02`):** Should `MESA` be rejected cleanly at API/UI validation layers (e.g., rejecting new `MESA` patient/session creation or inference submission with a documented error code while preserving `V3` schema history), or remain permitted in schema as `DEFERRED_OPTIONAL`?
4. **Target Deployment Packaging for Submission:** Confirm whether Software-Only Minor Project submission uses the current local multi-process launch model (Docker PG19 + host JVM/FastAPI/Vite processes) or additionally authorizes Dockerfiles/full-stack Compose in a later phase.
5. **Phase 1 Authorization, Target Database & Live Auth/Simulator Mode:** Authorize fixing defects `C-01`, `C-03`, `C-04` (and `C-06`), specify which PostgreSQL instance/port (`:5435` isolated vs ephemeral CI/Testcontainers vs authorized `:5434` cutover with verified off-device backup) is approved for `V14` live integration, and confirm whether `P1-D` runs `local-dev` JWT or Keycloak (`:8180`) BFF-OIDC (noting `M3BOidcBffSecurityIntegrationTest` remains pre-V12) and requires `SOMNISENSE_SIMULATOR_ENABLED=true` (`:8091`).

---

**Phase 0 Stop Notice:** All three Phase 0 architecture and API contract freeze documents are complete on branch `integration/minor-phase0-architecture-contracts`. No application code, APIs, frontend components, migrations, models, bundles, or live databases were altered. **Stopped awaiting Project Lead review and explicit Phase 1 authorization.**
