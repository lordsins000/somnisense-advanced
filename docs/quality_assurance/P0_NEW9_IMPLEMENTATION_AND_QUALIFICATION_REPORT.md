# SOMNISENSE ADVANCED — P0 NEW-9 Implementation & Qualification Report

**Finding:** P0 NEW-9 — Tenant-Level Queue Dispatch Coalescing  
**Branch:** `p0/new-9-tenant-drain-coalescing` (branched from P2-QD baseline `fcc01fbd79c8313ef56a452dbea2c5f99cd2b711`)  
**Merge Status:** Kept on isolated branch `p0/new-9-tenant-drain-coalescing` (not merged into `main`)  
**Qualified Head Commit (Code + Tests + CI Workflow):** `3e9fdfe` (`3e9fdfe245cdd1d45040061ca12a4dc55d2a4dcb`)  
**Final Verdict:** **`PASS`**

---

## 1. Executive Summary

Prior to P0 NEW-9, concurrent `enqueueRun(...)` calls, startup recovery passes, delayed retry wakeups, and busy reschedules submitted redundant `drainTenantQueue(tenantId)` tasks per run directly into the bounded `inferenceExecutor`. Because `inferenceConcurrencyGuard` (`new Semaphore(1)`) serializes active backend drain execution while the executor has a small queue capacity, concurrent bursts could saturate the executor and fail newly persisted durable runs with terminal `EXECUTOR_QUEUE_FULL` (`HTTP 503`) errors.

P0 NEW-9 replaces uncoalesced per-run dispatch on the durable queue path with per-tenant coalesced dispatch and non-failing saturation deferral in [`InferenceOrchestrationService.java`](../../backend/src/main/java/com/somnisense/advanced/service/InferenceOrchestrationService.java):

- **Single queued or active drain per tenant:** `TenantDrainSlot` tracks `taskQueued`, `draining`, `rerunRequested`, `pendingBusyAttempt`, and `consecutiveExecutorRejections` per `UUID tenantId`. Concurrent signals arriving while a drain task is queued or actively running coalesce cleanly (`QUEUE_DISPATCH_COALESCED`).
- **Race-safe drain-exit re-check:** Every normal exit from `drainTenantQueueInternal` (`!hasClaimableQueuedRuns`, `claimed.isEmpty()`, and `requeuedForRetry && !hasClaimableQueuedRuns`) re-checks `slot.rerunRequested` inside `synchronized (slot)` before clearing `slot.draining = false` and exiting. Busy deferrals (`GPU_LEASE_BUSY`, `INFERENCE_SERVICE_NOT_READY`, `CUDA_INFERENCE_BUSY`) clear `slot.draining = false` and read/reset `slot.rerunRequested` before invoking `scheduleBoundedBusyReschedule(...)` via `exitBusyAndScheduleReschedule(...)`.
- **Saturation deferral without `EXECUTOR_QUEUE_FULL`:** Executor `RejectedExecutionException` / `TaskRejectedException` on the durable path keeps runs persisted in `QUEUED` state (`errorCode = null`), returns `202 Accepted` (`JobStatus.QUEUED`), caps consecutive executor-rejection reschedules at `MAX_EXECUTOR_REJECTION_RETRIES = 8` (1 initial attempt + 8 retries = 9 total submissions), and halts immediately during executor/scheduler shutdown (`EXECUTOR_SHUTDOWN_DEFERRED`) so startup recovery (`recoverOrphanedRunsOnStartup()`) safely resumes queued runs.
- **Preserved legacy path and frozen baselines:** When `durableQueueService == null`, `enqueueRun(...)` preserves the original synchronous rejection path (`markRunFailed(runId, "EXECUTOR_QUEUE_FULL", ...)` + `HTTP 503`). `PredictionRunEntity.maxAttempts = 1`, `V1`–`V14` migrations, single-worker/single-GPU concurrency, PostgreSQL 19 `FORCE RLS`, and absence of any periodic recovery sweeper remain intact.

---

## 2. Implementation & Commit Inventory

| Artifact | Purpose | Location |
|---|---|---|
| Per-tenant coalescing, race-safe drain loop, bounded rejection deferral, busy-exit ordering, and legacy preservation | Production orchestration changes | [`backend/src/main/java/com/somnisense/advanced/service/InferenceOrchestrationService.java`](../../backend/src/main/java/com/somnisense/advanced/service/InferenceOrchestrationService.java) |
| Deterministic coalescing, exit-race, saturation, shutdown-cap, busy-order, and legacy-503 unit tests (7 tests) | Fast JVM unit verification | [`backend/src/test/java/com/somnisense/advanced/P0New9CoalescingUnitTest.java`](../../backend/src/test/java/com/somnisense/advanced/P0New9CoalescingUnitTest.java) |
| Isolated PostgreSQL 19.0 (`V1`–`V14` `FORCE RLS`) burst, multi-tenant saturation, exit-race, and shutdown-recovery tests (4 tests) | Real DB & MockMvc integration verification | [`backend/src/test/java/com/somnisense/advanced/P0New9TenantDrainCoalescingIntegrationTest.java`](../../backend/src/test/java/com/somnisense/advanced/P0New9TenantDrainCoalescingIntegrationTest.java) |
| Hosted Ubuntu PG19 + Windows CI matrix (SHA-pinned actions, SHA-512 Maven 3.9.16, Surefire XML/log scrubbing) | Reproducible CI verification | [`.github/workflows/p0-new9-verification.yml`](../../.github/workflows/p0-new9-verification.yml) |

### Commits on `p0/new-9-tenant-drain-coalescing`
1. `5b798e2` — Initial tenant-level queue drain coalescing implementation, unit/PG19 integration suites, and CI workflow (also registered `.github/workflows/p0-new9-verification.yml` on `main` via single-file CI workflow API update without merging code).
2. `09b13fb` — Stub `findWithPatientBySessionId` and `findLockedBySessionId` in `P0New9CoalescingUnitTest`.
3. `48ce41d` — Stub `runRepo.saveAndFlush` in `P0New9CoalescingUnitTest`.
4. `47ca271` — Add `MAX_EXECUTOR_REJECTION_RETRIES = 8`, `isExecutorShuttingDown()`, and unit test readiness stub (`isInferenceServiceReady()`).
5. `3e9fdfe` — Address independent review conditions: `exitBusyAndScheduleReschedule(...)` ordering, separate `TenantDrainSlot.consecutiveExecutorRejections` counter, unexpected `Throwable` `taskQueued` cleanup, Python `Basic [REDACTED]` regex parity, and 2 new regression tests (`gpuBusyExitPreservesConcurrentRescheduleTimerWakeupWhenTimerFiresBeforeDrainingCleared` and `tenGpuBusyDefersFollowedByExecutorRejectionDoesNotHitRejectionCapAndRecovers`).

---

## 3. Qualification & Test Evidence

### 3.1 Local Compilation
- Command: `.\backend\mvnw.cmd -f backend\pom.xml clean test-compile`
- Result: **`BUILD SUCCESS`** (`8.415 s`) — compiled `94` main source files and `38` test source files cleanly after final code edit.

### 3.2 Hosted GitHub Actions Verification (`49310139359` on `3e9fdfe`)
- Workflow: `p0-new9-verification.yml` (`workflow_dispatch` against `refs/heads/p0/new-9-tenant-drain-coalescing`)
- **Ubuntu PostgreSQL 19 Matrix (`151725171040`, `2m59s`):** **26 / 26 suites, 148 / 148 tests passed**, `0` failures, `0` errors, `0` skipped.
  - `P0New9CoalescingUnitTest`: **7 / 7 passed**
  - `P0New9TenantDrainCoalescingIntegrationTest`: **4 / 4 passed** (12-run MockMvc single-tenant burst returning 12 x `202 Accepted`; 12-tenant saturation burst under `core=1, max=1, queue=2` proving real `TaskRejectedException` saturation > 0 while all 12 reach `COMPLETED` with `MAX_OBSERVED_CONCURRENT_INFER == 1`, strictly increasing `X-GPU-Fencing-Generation`, and cross-tenant RLS isolation; deterministic enqueue-during-drain-exit race with `submissions == 1`; shutdown rejection cap of 9 attempts + startup recovery completion).
  - Full regression matrix (`P2QdRecoveryAndFencingIntegrationTest` 9/9, `P2QdReadinessAndRecoveryUnitTest` 3/3, `P2V14DurableRetrySchedulingIntegrationTest` 6/6, `P2V14MigrationAndUpgradeTest` 2/2, `P2QcStage2QualificationTest` 10/10, `M3CRlsSpringIntegrationTest` 3/3, `M3CPoolSizeOneRlsIntegrationTest` 1/1, `M3CV12RlsDatabaseMigrationTest` 6/6, `M5V13DatabaseMigrationTest` 3/3, `M5Stage3B` 6/6, `M5Stage3C` 10/10, `M4AdminGovernance` 2/2, `M5PatientPortal` 2/2, `InferenceRetryPolicyTest` 34/34, storage/security suites 39/39): **100% pass**.
- **Windows Regression (`151725170490`, `1m14s`):** **11 / 11 suites, 88 / 88 tests passed**, `0` failures, `0` errors, `0` skipped (including `P0New9CoalescingUnitTest` 7/7).
- **Artifact Sanitization & Migration Integrity:**
  - `UNSANITIZED_XMLS=0` across all 37 downloaded Surefire XML files (no `<properties>`, `<system-out>`, `<system-err>`, credentials, or runner paths).
  - All `V1`–`V14` SQL migration SHA-256 digests (`migration-sha256.txt`) matched baseline `fcc01fb` (`14/14` unchanged; `V14` = `883e9a64e5701d3f129466d6a64f5ed342570ec7d1f4c374f4dc81b3bdb23a78`, `V13` = `27b8939ebeb13483553eb55171c9569bf3aaa49cd01ba9e0ecc1eeceeba28b40`, `V12` = `c12d1905c14051a5ac39fb2277fd4744bd155c61259e2771c28410e71dc8d2c0`).

---

## 4. Independent Security & Code Reviews

1. **Security Auditor** (`f30fb4e2-d1a5-4727-b4fd-e9f2b0f73454`): Initially `PASS` on `47ca271` with two Low notes and one workflow regex parity note; after remediation commit `3e9fdfe` and CI run `49310139359`, confirmed final **`PASS`** with zero remaining findings across tenant isolation, `V14 FORCE RLS`, bounded heap/scheduler growth, fail-closed deferral/shutdown, frozen baselines, and sanitized CI evidence.
2. **Independent Code Reviewer** (`3131b5ed-46cc-441a-a850-7cdd54563c12`): Initially `PASS WITH CONDITIONS` on `47ca271` (flagging busy-exit `draining`/`rerunRequested` ordering and shared `pendingBusyAttempt` conflation); after inspecting commit `3e9fdfe` and CI run `49310139359`, confirmed both conditions resolved and returned final **`PASS`**.

---

## 5. Preserved Boundaries & Residual Observations

- **Preserved baselines:** `PredictionRunEntity.maxAttempts = 1` unchanged; `V1`–`V14` unchanged (no `V15`); no periodic recovery sweeper added; SOMNISENSE Basic, M1 bundle, and canonical/isolated databases (`:5434` V12, `:5435` V13) untouched; local pre-existing unstaged edits on the 6 unrelated workspace files preserved untouched; branch not merged into `main`.
- **Non-blocking observations:**
  - Coalescing state (`tenantDrainSlots`) is JVM-local (matching existing single-JVM / single-GPU backend architecture); multi-instance backend scaling remains governed by PostgreSQL `FOR UPDATE SKIP LOCKED` and singleton `inference_resource_leases`.
  - In `drainTenantQueueInternal`, if a fresh `enqueueRun` submits a new task in the sub-microsecond window between clearing `slot.draining = false` and executing `finally { if (clearTaskQueuedFlag) slot.taskQueued = false; }`, the `finally` block can clear the newly submitted task's `taskQueued` flag; this cannot drop a wakeup (the task is already queued on `inferenceExecutor` and serialized by `inferenceConcurrencyGuard`) and at most allows one extra task submission during that window.
