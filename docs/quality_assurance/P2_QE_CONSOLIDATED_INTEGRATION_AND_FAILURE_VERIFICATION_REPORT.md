# SOMNISENSE ADVANCED — P2-QE Consolidated Integration & Failure Verification Report

**Milestone:** P2-QE (Consolidated Integration & Failure Verification ONLY)  
**Verdict:** **PASS**  
**Branch:** `p2/p2-qe-consolidated-verification`  
**Verified Baseline Commit (`p0/new-9-tenant-drain-coalescing`):** `16007db` (`16007db25aca78e7f49208a1a97f9154e7f93823`)  
**Verified Test & CI Code Commit:** `c744950` (`c74495018af80d3767691c1384ba1dcfd08e9148`)  
**Clean Hosted CI Run:** GitHub Actions run [`49323459118`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49323459118) (`workflow_dispatch` on `p2/p2-qe-consolidated-verification`)  
**Date:** 2026-12-14  

---

## 1. Executive Summary & Strict Verification Scope

P2-QE verified end-to-end interoperability across **P2-QB (Retry Policy)**, **V14 (Durable Retry Scheduling)**, **P2-QD (Heartbeat, Ownership, GPU Lease & Startup Recovery)**, and **P0 NEW-9 (Tenant-Level Queue Dispatch Coalescing)** on isolated PostgreSQL `19.0-alpine3.23` (`FORCE ROW LEVEL SECURITY`, Flyway `V1`–`V14`) without modifying any production application code or enabling runtime auto-retries.

All verification gates passed at commit `c744950`:
- **Production Immutability (`PROD_DIFF_EMPTY = true`):** `git diff 16007db..c744950 -- backend/src/main/ backend/pom.xml` is empty. Only [`P2QeConsolidatedIntegrationFailureTest.java`](../../backend/src/test/java/com/somnisense/advanced/P2QeConsolidatedIntegrationFailureTest.java) (`+1377` lines) and [`.github/workflows/p2-qe-verification.yml`](../../.github/workflows/p2-qe-verification.yml) (`+323` lines) were added prior to this report.
- **Ubuntu PostgreSQL 19 Hosted CI:** **27/27 suites, 153/153 tests PASS** (`0` failures, `0` errors, `0` skipped, `unsanitized=0`), including all 5 consolidated failure-injection tests in `P2QeConsolidatedIntegrationFailureTest` (`5/5 PASS` in `14.999s`).
- **Windows Hosted CI:** **11/11 suites, 88/88 tests PASS** (`0` failures, `0` errors, `0` skipped, `unsanitized=0`).
- **Schema & Default Baseline Preserved:** All `V1`–`V14` migration SHA-256 digests are unchanged (`14/14` verified), no `V15` exists, local canonical DB `:5434` (`V12`) and isolated demo DB `:5435` (`V13`) were untouched, `PredictionRunEntity.maxAttempts` remains `1` (verified directly at runtime in Scenario 10), and `main` contains zero P2-QE code merges (only `.github/workflows/p2-qe-verification.yml` was registered for `workflow_dispatch`).
- **Independent Reviews:**
  - **Security Auditor:** **PASS** (verified against `c744950` and CI run `49323459118`).
  - **Independent Code Reviewer:** **PASS** (verified against `c744950` and CI run `49323459118`, zero blockers, zero warnings, zero unresolved notes).

---

## 2. Qualified Baseline Ancestry & Guardrail Compliance

| Component / Milestone | Ancestor Commit Verified | Status | Verification Scope in P2-QE |
|---|---|---|---|
| **V14 Durable Retry Scheduling** (`next_attempt_at`) | `b9f9f91` | Verified ancestor | Non-preemption behind future `next_attempt_at`; atomic transient requeue clearing `worker_lease_token`; PG19 claim ordering & `V1`–`V14` checksums |
| **P2-QD Recovery & Fencing** | `fcc01fb` | Verified ancestor | Transient heartbeat DB recovery vs `StaleWorkerLeaseException`, stale publish abort, GPU lease retention/expiry/recovery, startup readiness gating & idempotence |
| **P0 NEW-9 Queue Drain Coalescing** | `3e9fdfe` / `16007db` | Verified ancestor | Single-flight `TenantDrainSlot` coalescing (`slot.draining` / `slot.rerunRequested`), drain-exit race recovery, bounded executor saturation deferral, shutdown deferral |
| **P2-QB Retry Policy** (`InferenceRetryPolicy`) | Predecessor in baseline | Verified ancestor | Phase-aware classification (`BEFORE_DISPATCH`, `REQUEST_SENT`, `OWNERSHIP_UNCERTAIN`), full-jitter backoff bounded <= 3 attempts while default `maxAttempts = 1` remains intact |
| **Frozen Assets (`M1`, `Basic`, `V1`–`V14`)** | Baseline preserved | Untouched | Zero edits to `backend/src/main/**`, `V1`–`V14` SQL, Python model weights/SQE, or `main` source code |

---

## 3. Cross-Component Architecture Interaction Map

```mermaid
flowchart LR
    API["POST /sessions/{sid}/runs<br/>(maxAttempts=1 default;<br/>409 if session FAILED)"] --> Q["DurableInferenceQueueService<br/>PostgreSQL 19 SKIP LOCKED + FORCE RLS"]
    API --> C["InferenceOrchestrationService<br/>NEW-9 TenantDrainSlot Coalescing"]
    SR["Startup Recovery<br/>REFUSING_TRAFFIC -> ACCEPTING_TRAFFIC<br/>(recoverTenantRuns + recoverExpiredGpuLease)"] --> C
    C --> EX{"Bounded Inference Executor"}
    EX -- "TaskRejectedException &<br/>!isShutdown" --> SD["QUEUE_DISPATCH_DEFERRED<br/>EXECUTOR_QUEUE_SATURATED<br/>(remains QUEUED)"]
    EX -- "isShutdown()" --> SH["QUEUE_DISPATCH_DEFERRED<br/>EXECUTOR_SHUTDOWN_DEFERRED<br/>(remains QUEUED)"]
    EX -- "admitted" --> GPU["GpuResourceLeaseService<br/>primary_cuda_gpu singleton lease"]
    GPU -- "busy (other tenant/retained)" --> GB["QUEUE_DEFERRED GPU_LEASE_BUSY<br/>(0 attempts consumed)"]
    GPU -- "acquired" --> RDY{"FastAPI /readiness<br/>200 OK?"}
    RDY -- "503" --> RNR["Release GPU lease immediately<br/>QUEUE_DEFERRED INFERENCE_SERVICE_NOT_READY"]
    RDY -- "200 OK" --> CLAIM["claimNextQueuedRun<br/>(ignores future next_attempt_at)"]
    CLAIM --> HB["Heartbeat Thread<br/>Transient DB outage -> retry<br/>StaleWorkerLeaseException -> abort & fence"]
    CLAIM --> INF["FastAPI /infer (max 1 concurrent)"]
    INF -- "InferenceConnectException" --> REQ["handleRunExecutionFailure<br/>V14 QUEUED + next_attempt_at<br/>release GPU lease"]
    INF -- "InferenceReadTimeoutException" --> RT["Fail FAILED (attempt_count=1)<br/>Retain GPU lease until expiry/recovery"]
    HB -- "ownership intact" --> PUB["Atomic Staging Promotion +<br/>publishVerifiedResultAndComplete"]
```

---

## 4. Consolidated Failure-Injection Scenarios (`P2QeConsolidatedIntegrationFailureTest`)

All 10 required scenarios execute against real PostgreSQL `19.0-alpine3.23` (`Testcontainers`, least-privilege `somnisense_app`, `FORCE RLS`), live Spring Boot `@SpringBootTest` + `MockMvc`, `LocalFilesystemBlobStorageAdapter`, local loopback `HttpServer`, real `ThreadPoolTaskExecutor` saturation/shutdown, and a real forked child JVM (`P2QcChildWorkerCrashHelper`).

| # | Failure Scenario | Test Method | Observed Behaviour & Key Assertions | Status |
|---|---|---|---|---|
| **1** | V14 delayed retry vs immediate same-tenant work | `combinedScenario1_4_5` | `runB1Id` hits pre-dispatch `InferenceConnectException` (attempt 1) with 900 ms V14 backoff (`attemptCount=1`, `QUEUED`, `worker_lease_token=NULL`, `next_attempt_at != NULL`, `errorCode=INFERENCE_SERVICE_UNREACHABLE_OR_TIMEOUT`). Same-tenant `runB2Id` drains to `COMPLETED` (`attemptCount=1`) while `readRunSnapshot(tenantB, runB1Id)` remains `QUEUED` at `attemptCount=1`. Afterward `runB1Id` drains cleanly via NEW-9 delayed wakeup to `COMPLETED` (`attemptCount=2`). | **PASS** |
| **2** | Multi-tenant executor saturation (`core=1, max=1, queue=2`) | `combinedScenario2_3` | 8 concurrent tenant threads burst into bounded executor; real `TaskRejectedException`s recorded (`rejections > 0`, `68` `EXECUTOR_QUEUE_SATURATED` defers observed across suite), zero `EXECUTOR_QUEUE_FULL` terminal failures, all runs complete, `MAX_OBSERVED_CONCURRENT_INFER == 1`, strictly monotonic GPU fencing generations, and cross-tenant RLS read returns empty. | **PASS** |
| **3** | Drain-exit race recovery during concurrent saturation | `combinedScenario2_3` | `queueSpy.findNextDelayedRetryWait(T0)` holds `T0` exit window via `CountDownLatch` while `t0Race2RunId` is injected concurrently alongside `T1`–`T7` burst and delayed `t0DelayedRunId`; `slot.rerunRequested` coalescing ensures `t0Race2RunId` completes and `t0DelayedRunId` finishes later (`attemptCount=2`). | **PASS** |
| **4** | Cross-worker `GPU_LEASE_BUSY` contention | `combinedScenario1_4_5` | Separate orchestrator `orchA` holds `primary_cuda_gpu` inside `/infer` for Tenant A while `orch` attempts Tenant B (`runB1Id`). `runB1Id` defers cleanly (`QUEUED`, `attemptCount == 0`, `errorCode == null`) until Tenant A finishes. | **PASS** |
| **5** | Inference readiness unavailability (`503`) | `combinedScenario1_4_5` | Two consecutive `503` responses on `/internal/v1/readiness` emit `INFERENCE_SERVICE_NOT_READY` defers and release the acquired GPU lease (`gpuLeaseService.inspectCurrentLease(tenantB).leaseToken() == null`). | **PASS** |
| **6** | Ambiguous post-dispatch read timeout, GPU retention & user retry | `combinedScenario6` | Real 250 ms `JdkClientHttpRequestFactory` read timeout fires on `run1Id` (with `max_attempts=3`). Fails closed without auto-retry (`attemptCount=1`, `FAILED`, `errorCode=INFERENCE_SERVICE_UNREACHABLE_OR_TIMEOUT`, `outputUri=null`). GPU lease remains retained (`leaseToken != null`, `tryAcquire` empty, `recoverExpiredGpuLease() == false` pre-expiry), keeping `run2Id` `QUEUED` until timeout release + expiry/recovery (`fencingGeneration > genBefore`). Sole-failed `sid` transitions via `markSessionFailedIfNoRemainingWork` so `POST /sessions/{sid}/runs` returns `409 Conflict`, while eligible `sidRetry` and prior-succeeded `sidPrevOk` receive distinct `runId`s via `202 Accepted` and complete. | **PASS** |
| **7** | Heartbeat transient DB outage vs authoritative ownership loss | `combinedScenario7` | **Phase A:** First `renewLease` call on both queue and GPU throws `DataAccessResourceFailureException`; worker recovers on same lease token and completes `runAId` (`qRenewCalls >= 2`, `gRenewCalls >= 2`). **Phase B:** Mid-inference DB expiry + `recoverTenantRuns` (`1` failed) + `recoverExpiredGpuLease()` (`true`) triggers `StaleWorkerLeaseException` on heartbeat (`staleHeartbeatDetected` latch), waits deterministically for `/infer` finish + executor termination (`awaitTermination`), and proves `runBId` stays `FAILED` (`WORKER_LEASE_EXPIRED`, `outputUri=null`), GPU lease is `null`, and `verify(queueSpy, never()).publishVerifiedResultAndComplete(argThat(runBId), ...)` across all 16 args. | **PASS** |
| **8** | Real OS child JVM crash (`SIGKILL`) + delayed-retry preservation | `combinedScenario8_9_10` | `P2QcChildWorkerCrashHelper` claims `runCrashId` (`QUEUED`, `max_attempts=2`) and is terminated with `Process.destroyForcibly()`. Seeded delayed `runDelayedId` (`1800ms` horizon) stays `QUEUED` (`attemptCount=1`) throughout recovery failure pass, recovery completion, and completion of all 3 immediate runs (`runCrashId` attempt 2, `runUnclaimedId` attempt 1, `runShutId` attempt 1), then executes after `next_attempt_at` (`attemptCount=2`). | **PASS** |
| **9** | Startup recovery transient failure & idempotence | `combinedScenario8_9_10` | Pass 1 `recoverTenantRuns(tenantE)` throws `DataAccessResourceFailureException`; `StartupRecoveryState` stays non-`COMPLETED` with `ReadinessState.REFUSING_TRAFFIC`, then retries to `COMPLETED` -> `ReadinessState.ACCEPTING_TRAFFIC`. Second `recoverOrphanedRunsOnStartup()` throws `IllegalStateException`. | **PASS** |
| **10** | Executor shutdown deferral & runtime `maxAttempts == 1` baseline | `combinedScenario8_9_10` | Real `ThreadPoolTaskExecutor` (`downPool`) calls `.shutdown()` prior to `enqueueDirect`; dispatch logs `EXECUTOR_SHUTDOWN_DEFERRED`, persists `runShutId` with `job_status=QUEUED`, `max_attempts=1`, `error_code=NULL`, and recovers cleanly on `restartedOrch` to `COMPLETED` (`attemptCount=1`). | **PASS** |

> **Observed API Constraint Note (Scenario 6):** By design in `DurableInferenceQueueService.markSessionFailedIfNoRemainingWork`, when the *only* prediction run on a recording session reaches terminal `FAILED` with no active or previously `COMPLETED` run, the session transitions to `SessionLifecycleStatus.FAILED`. Direct retry via `POST /api/v1/sessions/{sid}/runs` against that session therefore returns **`409 Conflict` (`SESSION_NOT_ELIGIBLE`)**, whereas eligible sessions (`sidRetry` or `sidPrevOk` with a prior `COMPLETED` run) return `202 Accepted` with a new `runId` and drain safely.

### Key Telemetry Verified in Hosted Ubuntu Log (`49323459118/p2-qe-ubuntu/compile-and-test.txt`)

- `QUEUE_DISPATCH_DEFERRED(EXECUTOR_QUEUE_SATURATED)`: `68`
- `QUEUE_DISPATCH_COALESCED()`: `24`
- `QUEUE_DEFERRED(GPU_LEASE_BUSY)`: `20`
- `QUEUE_STARTUP_RECOVERY()`: `6`
- `QUEUE_STARTUP_RECOVERY_DEFERRED(STARTUP_RECOVERY_DB_TRANSIENT)`: `4`
- `QUEUE_DEFERRED(INFERENCE_SERVICE_NOT_READY)`: `3`
- `QUEUE_DISPATCH_DEFERRED(EXECUTOR_SHUTDOWN_DEFERRED)`: `1`
- `QUEUE_STARTUP_RECOVERY_FAILED(STARTUP_RECOVERY_DB_TRANSIENT)`: `1`
- `QUEUE_STARTUP_RECOVERY_FAILED(STARTUP_RECOVERY_EXHAUSTED)`: `1`

---

## 5. Hosted CI Verification Results (`49323459118`)

- **Tooling:** Eclipse Temurin OpenJDK `25.0.5.1+2-LTS`, Apache Maven `3.9.16`, PostgreSQL `19.0-alpine3.23`.
- **Sanitization:** `unsanitized=0` across all 38 Surefire XMLs (`<properties>`, `<system-out>`, `<system-err>` stripped), `compile-and-test.txt`, `lifecycle-sanitized.txt`, `summary.md`, `migration-sha256.txt`, and `tool-versions.txt`.

### 5.1 Ubuntu PostgreSQL 19 Matrix (`27/27` suites, `153/153` tests PASS)

| Test Suite | Tests | Passed | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|---:|
| `FilesystemBlobStorageContractTest` | 5 | 5 | 0 | 0 | 0 |
| `M3CPoolSizeOneRlsIntegrationTest` | 1 | 1 | 0 | 0 | 0 |
| `M3CRlsSpringIntegrationTest` | 3 | 3 | 0 | 0 | 0 |
| `M3CV12RlsDatabaseMigrationTest` | 6 | 6 | 0 | 0 | 0 |
| `M4AdminGovernanceIntegrationTest` | 2 | 2 | 0 | 0 | 0 |
| `M4ProvisioningValidationUnitTest` | 1 | 1 | 0 | 0 | 0 |
| `M5PatientPortalBackendIntegrationTest` | 1 | 1 | 0 | 0 | 0 |
| `M5PatientPortalPoolSizeOneIntegrationTest` | 1 | 1 | 0 | 0 | 0 |
| `M5Stage3BDurableQueueIntegrationTest` | 3 | 3 | 0 | 0 | 0 |
| `M5Stage3BDurableQueueUnitTest` | 3 | 3 | 0 | 0 | 0 |
| `M5Stage3CGpuLeaseIntegrationTest` | 6 | 6 | 0 | 0 | 0 |
| `M5Stage3CGpuLeaseUnitTest` | 4 | 4 | 0 | 0 | 0 |
| `M5V13DatabaseMigrationTest` | 3 | 3 | 0 | 0 | 0 |
| `OperationalMetricsTest` | 1 | 1 | 0 | 0 | 0 |
| `P0New9CoalescingUnitTest` | 7 | 7 | 0 | 0 | 0 |
| `P0New9TenantDrainCoalescingIntegrationTest` | 4 | 4 | 0 | 0 | 0 |
| `P2QcStage2QualificationTest` | 10 | 10 | 0 | 0 | 0 |
| `P2QdReadinessAndRecoveryUnitTest` | 3 | 3 | 0 | 0 | 0 |
| `P2QdRecoveryAndFencingIntegrationTest` | 9 | 9 | 0 | 0 | 0 |
| **`P2QeConsolidatedIntegrationFailureTest`** | **5** | **5** | **0** | **0** | **0** |
| `P2V14DurableRetrySchedulingIntegrationTest` | 6 | 6 | 0 | 0 | 0 |
| `P2V14MigrationAndUpgradeTest` | 2 | 2 | 0 | 0 | 0 |
| `SecurityConfigFailClosedTest` | 6 | 6 | 0 | 0 | 0 |
| `config.DatabaseStartupSafetyTest` | 16 | 16 | 0 | 0 | 0 |
| `service.InferenceRetryPolicyTest` | 34 | 34 | 0 | 0 | 0 |
| `storage.ArtifactReconciliationDryRunQualificationTest` | 8 | 8 | 0 | 0 | 0 |
| `storage.AtomicFilesystemPromotionTest` | 3 | 3 | 0 | 0 | 0 |
| **Total (Ubuntu PG19)** | **153** | **153** | **0** | **0** | **0** |

### 5.2 Windows Unit, Storage & Security Matrix (`11/11` suites, `88/88` tests PASS)

| Test Suite | Tests | Passed | Failures | Errors | Skipped | Time (s) |
|---|---:|---:|---:|---:|---:|---:|
| `config.DatabaseStartupSafetyTest` | 16 | 16 | 0 | 0 | 0 | 1.742 |
| `FilesystemBlobStorageContractTest` | 5 | 5 | 0 | 0 | 0 | 0.336 |
| `M4ProvisioningValidationUnitTest` | 1 | 1 | 0 | 0 | 0 | 3.343 |
| `M5Stage3BDurableQueueUnitTest` | 3 | 3 | 0 | 0 | 0 | 0.079 |
| `M5Stage3CGpuLeaseUnitTest` | 4 | 4 | 0 | 0 | 0 | 3.601 |
| `OperationalMetricsTest` | 1 | 1 | 0 | 0 | 0 | 0.056 |
| `P0New9CoalescingUnitTest` | 7 | 7 | 0 | 0 | 0 | 2.422 |
| `P2QdReadinessAndRecoveryUnitTest` | 3 | 3 | 0 | 0 | 0 | 1.188 |
| `SecurityConfigFailClosedTest` | 6 | 6 | 0 | 0 | 0 | 2.311 |
| `service.InferenceRetryPolicyTest` | 34 | 34 | 0 | 0 | 0 | 0.524 |
| `storage.ArtifactReconciliationDryRunQualificationTest` | 8 | 8 | 0 | 0 | 0 | 0.138 |
| **Total (Windows)** | **88** | **88** | **0** | **0** | **0** | — |

---

## 6. Flyway `V1`–`V14` Integrity Verification (`migration-sha256.txt`)

All 14 Flyway SQL migration scripts matched their committed baseline SHA-256 digests cleanly inside CI run `49323459118`:

| Migration | SHA-256 (LF-normalized) |
|---|---|
| `V1__initial_core_schema.sql` | `c3516804c4da69f0a312ee730c840927a859268a0e376bbca7d8c9b5b7aadfe4` |
| `V2__roles_and_seed_models.sql` | `3a4293b5b649231e0354c1e3ff1ce09fa312d22ba16a63953cc733ebb06e9171` |
| `V3__retention_and_timeline_constraints.sql` | `489b5457532ca50753630eda86b3052c8f66c2cd4f46c3e0eed813ef3d145a34` |
| `V4__tighten_app_role_privileges.sql` | `96365765ab3cce6dae3d43ee252f05b01ab1e6faa73252393dda58a943172ac2` |
| `V5__active_run_unique_index.sql` | `fc60a105f71508be080a6b22ebcaa740be8825cf22bcdefda48cb8690fb6083c` |
| `V6__register_qualified_p6b_model.sql` | `669caafe12b45d4fe1e3cf1145b0e1a36a8db0535baf6d3a795d8859dc07e202` |
| `V7__recording_session_finalization.sql` | `db6445fcbf5e0bb28f28c4ac57df8e3f7bc305d99321051a47f3edd98357a4d3` |
| `V8__prediction_run_quality_reference.sql` | `075ff77f8acacf154b35eda5cfe37bfaac9dc917d91e0dedfb16a988727e9489` |
| `V9__harden_prediction_run_lineage_immutability.sql` | `34a3cb651d5f9680d9ab9e7312f6a9d000ba548d0a8b94dbdd73b326bdc1276f` |
| `V10__identity_tenant_lifecycle_foundation.sql` | `c9c18318e829fc0e2d9c11290f83bfeb6817bcad8a326ab70b07c88166a513e8` |
| `V11__oidc_bff_session_and_authorized_client.sql` | `4205c2298625ac070f3923f01947539fbdf6c218df39bb395ca14ee810250dfc` |
| `V12__rls_context_helpers_and_policies.sql` | `c12d1905c14051a5ac39fb2277fd4744bd155c61259e2771c28410e71dc8d2c0` |
| `V13__m5_patient_consent_durable_queue_and_gpu_leases.sql` | `27b8939ebeb13483553eb55171c9569bf3aaa49cd01ba9e0ecc1eeceeba28b40` |
| `V14__durable_retry_scheduling.sql` | `883e9a64e5701d3f129466d6a64f5ed342570ec7d1f4c374f4dc81b3bdb23a78` |

---

## 7. Independent Review Summary & Non-Blocking Observations

- **Security Auditor (`PASS`, commit `c744950`, run `49323459118`):** Confirmed zero production source changes, `V1`–`V14` checksum integrity, `maxAttempts == 1` default enforcement, fail-closed `FORCE RLS` & lease/timeout invariants, SHA-pinned workflow security with `WIN_TEST_OUTCOME` passed via `env:`, `P2QE_WIN_PROBLEMS == 0` gate enforcement, and `unsanitized=0` across all 43 CI artifact files.
- **Independent Code Reviewer (`PASS`, commit `c744950`, run `49323459118`):** Confirmed zero blockers, zero warnings, and zero unresolved notes, including full closure of prior post-drain `next_attempt_at` non-preemption checks (Scenarios 1 & 8), deterministic `StaleWorkerLeaseException` heartbeat wait + `runBId`-scoped `never().publishVerifiedResultAndComplete(...)` check (Scenario 7 Phase B), real `ThreadPoolTaskExecutor` `.shutdown()` triggering `EXECUTOR_SHUTDOWN_DEFERRED` (Scenario 10), `shutdownHeartbeatScheduler()` cleanup in all `finally` blocks, and hardened Windows XML gating.
- **Pre-existing / Non-Blocking Observations (No P2-QE Production Edits Applied):**
  1. **Logback `StructuredLogEncoder` `correlation_id` Warning (`TelemetryLog.java` + `InferenceOrchestrationService.java`):** During `WORKER_HEARTBEAT_UNCERTAIN` (`compile-and-test.txt`), `InferenceOrchestrationService` populates MDC `correlation_id` on `inference-lease-heartbeat` while `TelemetryLog.emit()` also writes key `correlation_id`, triggering Logback `IllegalStateException: The name 'correlation_id' has already been written` on console emission. Pre-existing in `backend/src/main/**`; did not alter DB or state-machine correctness.
  2. **Surefire Fork JVM Exit Note (`compile-and-test.txt:1387`):** After all 153 Ubuntu tests passed and Maven reported `BUILD SUCCESS`, Surefire's `System.exit(0)` shutdown wait logged a 30 s fork-kill notice during JVM cleanup.
  3. **Hardware CUDA Daemon Scope:** Physical RTX 5050 CUDA inference daemon OOM/kill testing remains hardware-dependent outside GitHub-hosted CPU runners; P2-QE exercised the Java orchestration, PostgreSQL 19 fencing/leases, HTTP readiness/timeout/connect contracts over loopback HTTP, and real OS child JVM termination (`P2QcChildWorkerCrashHelper`).

---

## 8. Exclusions, Residual Risks & Authorization Boundary

- **Runtime Retries Disabled:** `PredictionRunEntity.maxAttempts = 1` and `V13` column default `1` remain unchanged. Controlled per-environment retry activation and any multi-instance/hardware CUDA daemon validation belong to subsequent Project Lead authorization (**P2-QF**).
- **Local Pre-Existing Working Tree:** Six tracked files outside P2-QE (`README.md`, `docs/planning/ANTIGRAVITY_EXECUTION_HANDOFF.md`, `docs/planning/PHASE_1_ROADMAP_AND_ACCEPTANCE_GATES.md`, `docs/research/DATASET_ACCESS_AND_PROVENANCE_REGISTER.md`, `pyproject.toml`, `uv.lock`) remain untouched in the local workspace and uncommitted.
- **Branch State:** Work remains isolated on `p2/p2-qe-consolidated-verification`. Not merged into `main`.

**Final P2-QE Verdict: `PASS` — Ready for Project Lead review and P2-QF authorization decision.**
