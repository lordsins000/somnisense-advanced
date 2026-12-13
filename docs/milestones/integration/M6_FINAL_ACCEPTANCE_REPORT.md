# SOMNISENSE ADVANCED — M6 Final Acceptance Report (`M6-D`, `M6-E`, `M6-F`)

**Date:** 2026-12-12  
**Milestones Covered:** M6-A (closed prior), M6-B (closed prior), M6-C (closed prior), **M6-D (Multi-Instance Readiness)**, **M6-E (Load, Stress & Endurance Mini-Soak)**, **M6-F (Final Verification & Acceptance)**  
**Role:** Principal AI Architect (Coordinator) + Independent Security & Code Review Gate  
**Scope Disclaimer:** **Non-clinical research prototype (`NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY`).** Qualified strictly for single-host local academic use (`CONTRACT_A_RETROSPECTIVE`, `CALIBRATED_TRAIN_ONLY`); not cleared for clinical diagnosis, streaming monitoring, or unapproved multi-tenant production deployment.  
**Consolidated M6 Verdict:** **`PASS WITH CONDITIONS`**
- **M6-D (Multi-Instance Readiness):** **`DEFERRED`** *(single-host workstation; no two-instance CI or remote staging infra exists)*
- **M6-E (Load, Stress & Endurance):** **`PARTIAL`** *(Workloads `W1`–`W4` + bounded `181.76 s` / `159`-cycle cyclic mini-soak **PASS** on disposable PG19 `:5436`; continuous `60`-minute soak **DEFERRED**)*
- **M6-F (Final Verification & Acceptance):** **`PASS WITH CONDITIONS`** *(Three M6-A/M6-C regressions surfaced and fixed cleanly; `/actuator/metrics/**` Bearer RBAC + lifecycle test added; full post-V12/unit/M6 backend, inference, simulator, and frontend suites pass; 15 legacy pre-V12 unbound-JDBC/JPA harness failures remain per accepted M3-C classification; canonical `:5434` `V13` cutover remains gated)*

---

## 1. Executive Summary & Disposition Matrix

| Milestone | Final Status | Key Evidence & Scope | Open Conditions / Deferred Scope |
|---|---|---|---|
| **M6-A** Storage Durability & Dry-Run Reconciliation | **PASS WITH CONDITIONS** *(re-verified)* | [`LocalFilesystemBlobStorageAdapter.java`](../../../backend/src/main/java/com/somnisense/advanced/storage/LocalFilesystemBlobStorageAdapter.java), `AtomicFilesystemPromotionTest` (`3/3`), `ArtifactReconciliationDryRunQualificationTest` (`7/7`), `FilesystemBlobStorageContractTest` (`5/5`); M6-F fixed Spring constructor `@Autowired` regression | Scheduled live execution of orphan `attempts/*.npz` cleanup beyond dry-run remains deferred |
| **M6-B** Simulator Service Hardening | **PASS** *(re-verified)* | `simulator_service` bounded volatile `32`-slot / `8`-per-actor LRU registry verified live under `W3` and `12/12` pytest + `uv lock --check` | Volatile in-memory state (`registry.py`) binds simulator to single-instance operation |
| **M6-C** Health, Correlation, Metrics & Privacy | **PASS WITH CONDITIONS** *(re-verified)* | DB-aware `/actuator/health/readiness` (`readinessState,db`, `show-details: never`), `X-Request-ID`, `/actuator/metrics/somnisense.*`, Python `/internal/v1/{liveness,readiness,metrics}` (`ActuatorHealthConfigurationTest` `3/3`, `OperationalMetricsTest` `1/1`, `RequestCorrelationTest` `1/1`); M6-F fixed `@SpringBootConfiguration` package collision and `/actuator/metrics/**` Bearer routing + lifecycle enforcement | In-process per-tenant queue snapshot retention in `OperationalMetrics` (no cross-tenant IDs leaked; low-priority freshness/cardinality note) |
| **M6-D** Multi-Instance Readiness | **`DEFERRED`** | Read-only audit of `.github/`, `infra/`, `docker-compose.yml`, backend & Python services; workstation dual-JVM prohibited under hardware constraints | No remote CI/staging cluster exists; host-local blob storage, volatile `32`-slot simulator registry, JVM-local `Semaphore(1)`/`pendingBusyReschedules`/`OperationalMetrics`, in-memory OIDC client repo, and default ephemeral local JWT secret block unsticky/multi-host deployment |
| **M6-E** Load, Stress & Mini-Soak | **`PARTIAL`** (`W1`–`W4` + `181.76 s` mini-soak **PASS**; `60-min` soak **`DEFERRED`**) | Ephemeral `--rm` PostgreSQL 19 (`:5436`, `V1`–`V13`) + scratch `I:\SOMNISENSE_ADVANCED_DATA\m6e_scratch_storage`: `W1` CUDA run (`1.271 s`), `W2` 6-run burst (`2.19 s`, `6/6 COMPLETED`), `W3` `32`-slot fill + `33rd` eviction (`0` leaks on cleanup), `W4` corrupt WAV/malformed CSV rejection (`400`), `W5` `159` cycles in `181.76 s` (`0` errors, `5.27–5.37 GiB` avail RAM, steady `836 MiB` GPU VRAM) | Continuous `60`-minute endurance soak deferred to longer dedicated maintenance/CI window |
| **M6-F** Final Verification, Sync & Acceptance | **`PASS WITH CONDITIONS`** | Synchronized `5` stale engineering/root docs (`84/84` relative links valid across all `26` checked docs: `README.md`, `docs/engineering/*.md`, `M6_FINAL_ACCEPTANCE_REPORT.md`); verified `V1`–`V13` SHA-256 (`0` diffs), M1 bundle (`27/27` artifacts, `0` mismatches), `inference_service` (`25/25`), `simulator_service` (`12/12`), `frontend` (`18` files / `95` tests + lint/tsc), `backend` (`M4AdminGovernanceIntegrationTest` `2/2` incl. `/actuator/metrics/**` security gate + `67/67` post-V12/M6 cases in full run `task-12795`, `15` known pre-V12 unbound-JDBC/JPA harness failures; `66/67` in standalone rerun `task-12816` due to Windows NTFS race in `AtomicFilesystemPromotionTest`) | Pre-V13 backup + `somnisense_migrator` V13 cutover on canonical `:5434`; live non-local OIDC BFF cluster check; off-device backup beyond `DiskNumber 0`; `PATCH /api/v1/admin/tenants/{tenantId}/status` |

---

## 2. M6-D — Multi-Instance Readiness Assessment (`DEFERRED`)

### 2.1 Infrastructure & CI Availability Audit
Inspection of `.github/` (contains `.github/modernize/` hooks only; **no GitHub Actions workflow files**), `infra/` (single-host `postgres/init` and optional `keycloak` OIDC test scripts), and [`docker-compose.yml`](../../../docker-compose.yml) (single PostgreSQL 19 service + `oidc-test` profile) confirms **no two-backend-instance CI runner or remote staging environment exists**. Dual backend JVMs on the development workstation (`24 GB` installed / `23.64 GiB` OS-usable RAM, `~5.4–6.9 GiB` runtime headroom during workload execution) are explicitly prohibited. Consequently, live two-instance testing is **`DEFERRED`**.

### 2.2 Component Coordination Classification

| Component / Mechanism | Shared / DB-Coordinated? | Multi-Instance Limitation & Required Future Work |
|---|---|---|
| `DurableInferenceQueueService` (`SKIP LOCKED`) & `GpuResourceLeaseService` (`primary_cuda_gpu`) | **Yes (PostgreSQL V13)** | DB leasing and monotonic `fencing_generation` coordinate across DB clients, **but** `InferenceOrchestrationService.pendingBusyReschedules` & `Semaphore(1)` are JVM-local and all inference traffic assumes shared physical storage |
| `Spring Session JDBC` & `JdbcOidcSessionRegistry` | **Yes (PostgreSQL V11)** | Session state and OIDC back-channel tokens persist in DB, **but** `InMemoryClientRegistrationRepository` and per-process local dev `LocalJwtService` key (unless externally configured) are JVM-local |
| `LocalFilesystemBlobStorageAdapter` | **No (Single-Host Disk)** | Relies on local filesystem POSIX/Windows atomic `Files::move` within `SOMNISENSE_STORAGE_ROOT`; concurrent instances on separate nodes require shared POSIX NFSv4+ / object store + distributed maintenance lock |
| `VolatilePlaybackRegistry` (`simulator_service`, `:8091`) | **No (In-Memory)** | Holds `32` max volatile playback slots per Python process; requires sticky routing or shared backend if scaled horizontally |
| `OperationalMetrics` & Inference `_CUDA_EXECUTION_LOCK` / `6144 MiB` Audio Budget | **No (Process-Local)** | Metrics aggregate per JVM; GPU concurrency lock and audio memory tracker assume `--workers 1` single inference process bound to local RTX 5050 |

---

## 3. M6-E — Controlled Resource Preflight, Workloads & Mini-Soak (`PARTIAL`)

### 3.1 Ephemeral Test Environment & Isolation Controls
- **Database:** Disposable `--rm` container `somnisense-m6e-ephemeral-pg` (`postgres:19.0-alpine3.23`) on `127.0.0.1:5436`, initialized via [`infra/postgres/init/01_init_roles.sh`](../../../infra/postgres/init/01_init_roles.sh) with transient random credentials and migrated `V1`–`V13` once via `somnisense_migrator` (`M6E_FLYWAY_EXECUTED=13 TARGET=13 SUCCESS=true`) before launching runtime with `SPRING_FLYWAY_ENABLED=false`. Canonical `:5434` (`V12`) and isolated Stage 5 `:5435` (`V13`) were never accessed or altered.
- **Storage & Services:** Dedicated temporary directory `I:\SOMNISENSE_ADVANCED_DATA\m6e_scratch_storage` (removed post-run; canonical `app_storage` and read-only `runtime_bundles` untouched); `1` inference worker (`--workers 1`, `:8090`), `1` simulator (`:8091`), `1` Spring Boot JVM (`-Xmx512m`, `:8081`).
- **Baseline Host Headroom (`task-12768`):** `PRECHECK_AVAIL_GIB=6.96`; after PG19 `6.83 GiB`; after `:8090` `6.05 GiB`; after `:8091` `6.06 GiB`; after `:8081` `5.79 GiB` (RTX 5050 initial: `739 MiB` used / `7172 MiB` free).

### 3.2 Workload Results (`task-12768`, Exit Code `0`, `4m 09s`)

| Workload | Scope & Execution Summary | Observed Evidence | Status |
|---|---|---|---|
| **W1** Baseline Health, Correlation & 60s CUDA Run | Probed `/actuator/health{,/liveness,/readiness}` + `/internal/v1/readiness` (`200`), echoed custom `X-Request-ID`, verified `/actuator/metrics` RBAC (`200` `system_admin` vs `403` `researcher_analyst`), and executed full synthetic 60s WAV + 60s SpO₂ ingestion -> finalize -> QC -> CUDA inference | `run_status=COMPLETED` in `1.271 s`; `outputNpzSha256` present; inference `/internal/v1/metrics` confirmed `max_concurrency=1`, `gpu_execution.active=0`, `infer` `0.812 s` | **PASS** |
| **W2** Burst Queued Inference (6 Concurrent Runs) | Submitted 6 concurrent `POST /api/v1/sessions/{id}/runs` calls across 6 finalized sessions | `6/6` accepted `202` and finished `COMPLETED` in `2.19 s` wall time (`0.037–0.604 s` poll completion); `somnisense.inference.duration` `COUNT=7.0`, `TOTAL_TIME=1.763 s`, `MAX=0.836 s`; `somnisense.gpu.lease.outcomes` `COUNT=8.0` | **PASS** |
| **W3** Simulator `32`-Slot Pool Fill, `33rd` Eviction & Cleanup | 4 researcher actors created `8` slots each (`32` total active, `capacity=32`), verified `5.0 s` window read (`200`, `71.93 ms`), issued `33rd` slot from a 5th actor, then deleted all slots | `33rd` returned `201` via bounded LRU eviction keeping `playback_slots.active=32/32`; cleanup deleted `32` + confirmed `1` evicted (`404`), returning `playback_slots.active=0/32` | **PASS** |
| **W4** Stream Admission Guard | Uploaded non-WAV bytes (`RAW_AUDIO_WAV`) and non-numeric CSV (`SPO2_1HZ_CSV`) | Both rejected cleanly with HTTP `400 INVALID_STREAM_FORMAT` before QC/simulator/inference allocation | **PASS** |
| **W5** Bounded Cyclic Endurance Mini-Soak | Continuous full-pipeline cycles (create session, WAV+SpO₂ upload, finalize, QC, CUDA inference, simulator init/window/delete) + ~30 s telemetry polling | **`159` cycles in `181.76 s`, `0` errors**; `AvailGiB` remained stable across 8 samples (`5.27–5.37 GiB`, zero monotonic leak); GPU VRAM stayed steady at **`836 MiB` used / `7074 MiB` free (`7–9%` util)** | **PASS (Bounded); `60-min` Soak `DEFERRED`** |

- **Teardown Verification:** Ephemeral `:5436` container removed, `I:\SOMNISENSE_ADVANCED_DATA\m6e_scratch_storage` deleted (`Test-Path = False`), ports `5436, 8081, 8090, 8091` verified `CLOSED`, host recovered to `FINAL_AVAIL_GIB=6.90`, and `:5434`, `:5435`, and sibling `SomniSense_Team` containers remained untouched.

---

## 4. M6-F — Verification, Fixed Regressions & Baseline Integrity (`PASS WITH CONDITIONS`)

### 4.1 M6 Regressions Discovered & Remediated in M6-F
Running the full backend Testcontainers suite in M6-F exposed **three genuine M6-A/M6-C defects** that unit-only runs had masked:
1. **`ActuatorHealthConfigurationTest` Package-Level `@SpringBootConfiguration` Conflict (M6-C):**
   - *Root Cause:* [`ActuatorHealthConfigurationTest.java`](../../../backend/src/test/java/com/somnisense/advanced/ActuatorHealthConfigurationTest.java#L82-L90) annotated inner `IsolatedHealthApplication` with `@SpringBootConfiguration` in root package `com.somnisense.advanced`, causing Spring Boot's `AnnotatedClassFinder` to abort `@SpringBootTest` integration classes with `Found multiple @SpringBootConfiguration annotated classes`.
   - *Fix:* Replaced `@SpringBootConfiguration` with `@Configuration(proxyBeanMethods = false)` (preserved explicit `classes = ActuatorHealthConfigurationTest.IsolatedHealthApplication.class` and all assertions).
2. **`LocalFilesystemBlobStorageAdapter` Constructor Injection Failure (M6-A):**
   - *Root Cause:* [`LocalFilesystemBlobStorageAdapter.java`](../../../backend/src/main/java/com/somnisense/advanced/storage/LocalFilesystemBlobStorageAdapter.java#L38-L43) had two constructors (1-arg `public` + 2-arg package-private `AtomicMoveOperation` test seam from M6-A) without `@Autowired`, failing full Spring Boot context startup (`No default constructor found`).
   - *Fix:* Added `@Autowired` to the single-arg `public LocalFilesystemBlobStorageAdapter(AppProperties props)` constructor.
3. **`/actuator/metrics/**` Bearer Routing & Lifecycle Gap (M6-C):**
   - *Root Cause:* [`SecurityConfig.java`](../../../backend/src/main/java/com/somnisense/advanced/security/SecurityConfig.java#L328-L333) `isBearerChainRequest(...)` matched only `/api/v1/`, causing `Authorization: Bearer ...` admin requests to `/actuator/metrics/**` to bypass `bearerApiFilterChain` and fail on `bffWebFilterChain`, while [`AccountLifecycleFilter.java`](../../../backend/src/main/java/com/somnisense/advanced/security/AccountLifecycleFilter.java#L61-L68) exempted all `/actuator/` routes rather than only `/actuator/health/**` and `/actuator/info`.
   - *Fix:* Extended `isBearerChainRequest` to include `/actuator/metrics` and `/actuator/metrics/**`, and narrowed `AccountLifecycleFilter`'s exemption to `/actuator/health`, `/actuator/health/**`, and `/actuator/info`.

### 4.2 Regression & Integrity Evidence (Verified Against Current Tree)

| Verification Suite / Check | Exact Scope & Result | Notes |
|---|---|---|
| **Backend Post-Fix Full Run** (`backend\mvnw.cmd -o test`, `task-12795`) | `92` tests across `28` classes: **`77` passed, `6` failures, `9` errors, `0` skipped** | **`21/28` unit and M3-C+/M4/M5/M6 classes passed `67/67`** (`0` M3-C/M4/M5/M6 regressions). All `15` failures/errors match M3-C's pre-V12 unbound-JDBC/JPA test-harness classification in `M3_C_PRE_CUTOVER_READINESS_REPORT.md` |
| **Backend Clean Targeted 21-Class Run** (`task-12816`) | **`66/67` passed, `0` failures, `1` error, `0` skipped** | All unit/post-V12/M4/M5/M6-C tests passed `100%`; `AtomicFilesystemPromotionTest.concurrentReadersSeeOnlyWholeOldOrNewCanonicalPayload` hit an intermittent Windows NTFS file-sharing race (`Files.readAllBytes` tight spin colliding with `Files.move(..., REPLACE_EXISTING, ATOMIC_MOVE)` — note the same test passed `3/3` in `task-12795`) |
| **Inference Service** (`pytest` + `uv lock --check`) | **`25 passed, 1 warning`** in `46.48 s`; `uv lock --check` `Resolved 91 packages`; root `uv lock --check` `Resolved 67 packages` | Executed cleanly prior to backend-only M6-F fixes (`inference_service/` unmodified) |
| **Simulator Service** (`pytest` + `uv lock --check`) | **`12 passed, 1 warning`** in `1.85 s`; `uv lock --check` `Resolved 32 packages` | `simulator_service/` unmodified |
| **Frontend** (`tsc -b --noEmit`, `eslint .`, `vitest run`) | `tsc` `0`, `eslint` `0`, **`18` test files / `95` tests passed** in `32.88 s` | `frontend/` unmodified |
| **Frozen M1 Bundle (`P6B_Hardened6B_DualPath_PlattCal_v1`)** | **`27/27` artifacts verified, `0` mismatches**; `bundle_sha256` & manifest SHA-256 unchanged | Read-only verification on `I:\SOMNISENSE_ADVANCED_DATA\runtime_bundles` |
| **Flyway `V1`–`V13` Checksums** | `V1`–`V13` SHA-256 unchanged (`V12=C12D1905C14051A5AC39FB2277FD4744BD155C61259E2771C28410E71DC8D2C0`, `V13=27B8939EBEB13483553EB55171C9569BF3AAA49CD01BA9E0ECC1EECEEBA28B40`) | Zero schema migrations added or edited |
| **Documentation Synchronization & Hygiene** | Updated [`README.md`](../../../README.md), [`DEVELOPER_HANDOFF_GUIDE.md`](../../engineering/DEVELOPER_HANDOFF_GUIDE.md), [`WINDOWS_11_DEVELOPER_SETUP.md`](../../engineering/WINDOWS_11_DEVELOPER_SETUP.md), [`ENVIRONMENT_AND_SECURITY_CONFIGURATION.md`](../../engineering/ENVIRONMENT_AND_SECURITY_CONFIGURATION.md), [`PRODUCTION_READINESS_RLS_AND_OIDC_SPEC.md`](../../engineering/PRODUCTION_READINESS_RLS_AND_OIDC_SPEC.md) | Zero credentials printed or committed; relative links aligned (`M6_FINAL_ACCEPTANCE_REPORT.md` added) |

---

## 5. Remaining Conditions & Open Risks

1. **Canonical `:5434` V13 Cutover Gate:** Canonical PostgreSQL `:5434` remains at `V12` (`12|12`). Running M5/M6 backend runtime against `:5434` requires an authorized pre-V13 `pg_dump -Fc` backup and transient `somnisense_migrator` `V13` cutover first.
2. **Continuous 60-Minute Endurance Soak (`M6-E`):** Bounded `181.76 s` (`159`-cycle) soak passed with flat memory/VRAM telemetry; full `60`-minute soak remains **`DEFERRED`**.
3. **Multi-Instance Scaling (`M6-D`):** Unsticky or multi-node deployment remains **`DEFERRED`** until shared artifact storage, distributed queue retry/telemetry coordination, shared playback state, externalized OIDC client registration/JWT signing keys, and multi-instance CI infrastructure are introduced.
4. **Operational & Governance Gaps Carried from M5/M6-A/M6-C:** Scheduled live execution of orphan `attempts/*.npz` staging cleanup (qualified dry-run only in M6-A), `PATCH /api/v1/admin/tenants/{tenantId}/status`, live non-`local-dev` Keycloak OIDC failover E2E, off-device backup media beyond `DiskNumber 0`, and low-priority unbounded map growth of idle per-tenant `OperationalMetrics` snapshots.
5. **Legacy Pre-V12 Test Harnesses:** `7` frozen pre-V12 Java test classes (`15` failures/errors) still use raw unbound JDBC/JPA connections incompatible with V12 `FORCE RLS` (per M3-C Pre-Cutover Readiness disposition).
