# P2-QC V14 Durable Retry Scheduling — Implementation & Qualification Report

**Date:** `2026-12-14`  
**Repository:** `lordsins000/somnisense-advanced` (`PRIVATE`)  
**Implementation Branch:** `p2/p2-qc-v14-implementation` (branched from `p2/p2-qc-stage2` @ `33027f5`; **NOT** merged into `main`)  
**Verified Implementation Commit:** `b9f9f91828e1c3e4987f0b17dcb1307a2d7e834f` (`b9f9f91`)  
**CI Workflow Registration (`main`):** `.github/workflows/p2-qc-v14-verification.yml` @ `8f80a95`  
**Authoritative CI Run:** [`49255400150`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49255400150) (`status=completed`, `conclusion=success`)  
**Overall Verdict:** **PASS** *(Implementation and isolated PostgreSQL 19 qualification complete; runtime retries remain intentionally inactive at `PredictionRunEntity.maxAttempts = 1` pending separate P2-QD and queue-coalescing (`NEW-9`) authorization.)*

---

## 1. Executive Summary

Following Project Lead authorization (`2026-12-13`) based on the V13 Decision Gate findings in [P2_QC_STAGE2_QUALIFICATION_REPORT.md](P2_QC_STAGE2_QUALIFICATION_REPORT.md), the additive `V14` `next_attempt_at` migration and backend durable retry scheduling integration were implemented and qualified in isolated GitHub Actions PostgreSQL 19 execution:

- **Schema & RLS Security:** [V14__durable_retry_scheduling.sql](../../backend/src/main/resources/db/migration/V14__durable_retry_scheduling.sql) (`SHA-256: 883e9a64e5701d3f129466d6a64f5ed342570ec7d1f4c374f4dc81b3bdb23a78`) adds nullable `next_attempt_at TIMESTAMPTZ` on `public.prediction_runs`, enforces `chk_prediction_runs_retry_eligibility` (`next_attempt_at IS NULL OR job_status = 'QUEUED'`), adds partial eligibility index `idx_prediction_runs_queued_retry_eligibility`, and updates `enforce_prediction_run_worker_fencing()` (`REVOKE ALL ... FROM PUBLIC`) to separate delayed retry eligibility from active worker ownership (`worker_id`, `worker_lease_token`, `claimed_at`, `lease_expires_at`, `heartbeat_at`).
- **Backend Integration:** `PredictionRunEntity` maps `nextAttemptAt` while preserving default `maxAttempts = 1`. `DurableInferenceQueueService` enforces PostgreSQL `clock_timestamp()` gating in `hasClaimableQueuedRuns()` and `claimNextQueuedRun()`, provides `findNextDelayedRetryWait()` and `setRetryPolicy()`, and atomically revokes all five worker ownership columns while setting bounded `[0.005s, 30.0s]` PostgreSQL-clock retry eligibility in `handleRunExecutionFailure()`. `InferenceOrchestrationService` schedules single-shot delayed wakeups via `scheduleDelayedRetryWakeup()` with overflow-safe monotonic preemption, `AtomicReference<ScheduledFuture<?>>` superseded-callback isolation, startup recovery wakeup (`recoverOrphanedRunsOnStartup()`), and `drainTenantQueueInternal()` wakeup checks.
- **Frozen Baselines Preserved:** `V1`–`V13` migrations, `V5` `uq_prediction_runs_single_active_per_session`, M1 model bundles, SOMNISENSE Basic, canonical PostgreSQL `:5434` (`V12`), and Stage 5 PostgreSQL `:5435` (`V13`) were not modified or accessed.

---

## 2. Migration Checksums (`V1`–`V14`)

Verified in CI job `151535646884` (`backend/target/p2-v14-artifacts-49255400150/p2-v14-ubuntu/migration-sha256.txt`):

| Version | File | SHA-256 | Baseline Drift |
|---|---|---|---|
| `V1` | `backend/src/main/resources/db/migration/V1__initial_core_schema.sql` | `c3516804c4da69f0a312ee730c840927a859268a0e376bbca7d8c9b5b7aadfe4` | Zero drift |
| `V2` | `backend/src/main/resources/db/migration/V2__roles_and_seed_models.sql` | `3a4293b5b649231e0354c1e3ff1ce09fa312d22ba16a63953cc733ebb06e9171` | Zero drift |
| `V3` | `backend/src/main/resources/db/migration/V3__retention_and_timeline_constraints.sql` | `489b5457532ca50753630eda86b3052c8f66c2cd4f46c3e0eed813ef3d145a34` | Zero drift |
| `V4` | `backend/src/main/resources/db/migration/V4__tighten_app_role_privileges.sql` | `96365765ab3cce6dae3d43ee252f05b01ab1e6faa73252393dda58a943172ac2` | Zero drift |
| `V5` | `backend/src/main/resources/db/migration/V5__active_run_unique_index.sql` | `fc60a105f71508be080a6b22ebcaa740be8825cf22bcdefda48cb8690fb6083c` | Zero drift |
| `V6` | `backend/src/main/resources/db/migration/V6__register_qualified_p6b_model.sql` | `669caafe12b45d4fe1e3cf1145b0e1a36a8db0535baf6d3a795d8859dc07e202` | Zero drift |
| `V7` | `backend/src/main/resources/db/migration/V7__recording_session_finalization.sql` | `db6445fcbf5e0bb28f28c4ac57df8e3f7bc305d99321051a47f3edd98357a4d3` | Zero drift |
| `V8` | `backend/src/main/resources/db/migration/V8__prediction_run_quality_reference.sql` | `075ff77f8acacf154b35eda5cfe37bfaac9dc917d91e0dedfb16a988727e9489` | Zero drift |
| `V9` | `backend/src/main/resources/db/migration/V9__harden_prediction_run_lineage_immutability.sql` | `34a3cb651d5f9680d9ab9e7312f6a9d000ba548d0a8b94dbdd73b326bdc1276f` | Zero drift |
| `V10` | `backend/src/main/resources/db/migration/V10__identity_tenant_lifecycle_foundation.sql` | `c9c18318e829fc0e2d9c11290f83bfeb6817bcad8a326ab70b07c88166a513e8` | Zero drift |
| `V11` | `backend/src/main/resources/db/migration/V11__oidc_bff_session_and_authorized_client.sql` | `4205c2298625ac070f3923f01947539fbdf6c218df39bb395ca14ee810250dfc` | Zero drift |
| `V12` | `backend/src/main/resources/db/migration/V12__rls_context_helpers_and_policies.sql` | `c12d1905c14051a5ac39fb2277fd4744bd155c61259e2771c28410e71dc8d2c0` | Zero drift |
| `V13` | `backend/src/main/resources/db/migration/V13__m5_patient_consent_durable_queue_and_gpu_leases.sql` | `27b8939ebeb13483553eb55171c9569bf3aaa49cd01ba9e0ecc1eeceeba28b40` | Zero drift |
| `V14` | `backend/src/main/resources/db/migration/V14__durable_retry_scheduling.sql` | `883e9a64e5701d3f129466d6a64f5ed342570ec7d1f4c374f4dc81b3bdb23a78` | Additive V14 baseline |

---

## 3. Clean-Runner CI Verification Evidence (`Run 49255400150`)

- **Tooling:** Eclipse Temurin JDK `25.0.5.1+2`, checksum-verified Apache Maven `3.9.16`, isolated Testcontainers PostgreSQL `19` (`ubuntu-latest`)
- **Downloaded sanitized evidence:** `backend/target/p2-v14-artifacts-49255400150/` (`29/29` Surefire XML reports sanitized with `0` unsanitized XMLs)
- **Compilation:** `94` main files + `34` test files compiled cleanly (`BUILD SUCCESS`)

### 3.1 Ubuntu PostgreSQL 19 Verification Matrix (`151535646884`) — **`124/124` PASS (`0` failed, `0` errors, `0` skipped)**

| Test Suite | Tests | Passed | Failures / Errors / Skipped |
|---|---:|---:|---:|
| `FilesystemBlobStorageContractTest` | 5 | 5 | `0 / 0 / 0` |
| `M3CPoolSizeOneRlsIntegrationTest` | 1 | 1 | `0 / 0 / 0` |
| `M3CRlsSpringIntegrationTest` | 3 | 3 | `0 / 0 / 0` |
| `M3CV12RlsDatabaseMigrationTest` | 6 | 6 | `0 / 0 / 0` |
| `M4AdminGovernanceIntegrationTest` | 2 | 2 | `0 / 0 / 0` |
| `M4ProvisioningValidationUnitTest` | 1 | 1 | `0 / 0 / 0` |
| `M5PatientPortalBackendIntegrationTest` | 1 | 1 | `0 / 0 / 0` |
| `M5PatientPortalPoolSizeOneIntegrationTest` | 1 | 1 | `0 / 0 / 0` |
| `M5Stage3BDurableQueueIntegrationTest` | 3 | 3 | `0 / 0 / 0` |
| `M5Stage3BDurableQueueUnitTest` | 3 | 3 | `0 / 0 / 0` |
| `M5Stage3CGpuLeaseIntegrationTest` | 6 | 6 | `0 / 0 / 0` |
| `M5Stage3CGpuLeaseUnitTest` | 4 | 4 | `0 / 0 / 0` |
| `M5V13DatabaseMigrationTest` | 3 | 3 | `0 / 0 / 0` |
| `P2QcStage2QualificationTest` | 10 | 10 | `0 / 0 / 0` |
| `P2V14DurableRetrySchedulingIntegrationTest` | 6 | 6 | `0 / 0 / 0` |
| `P2V14MigrationAndUpgradeTest` | 2 | 2 | `0 / 0 / 0` |
| `SecurityConfigFailClosedTest` | 6 | 6 | `0 / 0 / 0` |
| `DatabaseStartupSafetyTest` | 16 | 16 | `0 / 0 / 0` |
| `InferenceRetryPolicyTest` | 34 | 34 | `0 / 0 / 0` |
| `ArtifactReconciliationDryRunQualificationTest` | 8 | 8 | `0 / 0 / 0` |
| `AtomicFilesystemPromotionTest` | 3 | 3 | `0 / 0 / 0` |
| **Total (`21` suites)** | **124** | **124** | **`0 / 0 / 0`** |

### 3.2 Windows Unit, Storage & Security Regression (`151535647604`) — **`77/77` PASS (`0` failed, `0` errors, `0` skipped)**

| Test Suite | Tests | Passed | Failures / Errors / Skipped |
|---|---:|---:|---:|
| `DatabaseStartupSafetyTest` | 16 | 16 | `0 / 0 / 0` |
| `FilesystemBlobStorageContractTest` | 5 | 5 | `0 / 0 / 0` |
| `M4ProvisioningValidationUnitTest` | 1 | 1 | `0 / 0 / 0` |
| `M5Stage3BDurableQueueUnitTest` | 3 | 3 | `0 / 0 / 0` |
| `M5Stage3CGpuLeaseUnitTest` | 4 | 4 | `0 / 0 / 0` |
| `SecurityConfigFailClosedTest` | 6 | 6 | `0 / 0 / 0` |
| `InferenceRetryPolicyTest` | 34 | 34 | `0 / 0 / 0` |
| `ArtifactReconciliationDryRunQualificationTest` | 8 | 8 | `0 / 0 / 0` |
| **Total (`8` suites)** | **77** | **77** | **`0 / 0 / 0`** |

### 3.3 V14-Specific Test Verification Coverage

- **`P2V14MigrationAndUpgradeTest` (`2/2` PASS):**
  - `upgradePreservesV1ToV13ChecksumsExistingRowsAndSecurityInvariants`: validates clean `V1`–`V14` (`14` migrations), incremental `V13` -> `V14` upgrade preserving `V1`–`V13` checksums and rows, `ROLE_system_recovery` inability to mutate `next_attempt_at` (`42501`), and preserved RLS/role constraints.
  - `databaseConstraintsAndTriggersEnforceAtomicRetryOwnershipRevocationAndClockGating`: validates `chk_prediction_runs_retry_eligibility` (`23514`), rejection of non-null ownership fields / past `next_attempt_at` / blank `error_code` / oversized `129`-character `error_code` (`42501`), atomic clearing of all five ownership columns on retry requeue, and clearing of `next_attempt_at` on claim.
- **`P2V14DurableRetrySchedulingIntegrationTest` (`6/6` PASS):**
  - `atomicOwnershipRevocationClockSkewImmunityAndThreeAttemptBoundWithFullJitter`: validates atomic 5-column ownership revocation, stale-worker rejection across `renewLease`, `transitionStage`, `handleRunExecutionFailure`, and `publishVerifiedResultAndComplete`, recovery preservation of delayed `QUEUED` retries, PostgreSQL `clock_timestamp()` immunity against JVM clock skew, and 3-total-attempt enforcement (`COMPLETED` / terminal `FAILED` with canonical `NEW-5` paths).
  - `tenCompetingClaimersYieldSingleWinnerAfterEligibilityAndTenantRlsIsolatesTenants`: verifies 10 concurrent workers contending across retry eligibility win exactly once with strict tenant RLS isolation.
  - `permanentAndAmbiguousOutcomesBypassRetryAndRespectFullJitterBounds`: validates immediate terminal handling without retry for permanent/ambiguous outcomes and full-jitter bounds (`<= 30s`).
  - `defaultEntityMaxAttemptsRemainsOneAndTransientFailureWithoutActivationFailsImmediately`: proves runtime safety default `maxAttempts = 1` remains inactive and unchanged.
  - `boundedWakeupCompletesDelayedRetryAfterRestartAndInitialBusyWithoutHotLoop`: proves 503 `CUDA_INFERENCE_BUSY` -> immediate orchestrator restart (`recoverOrphanedRunsOnStartup`) -> bounded single-shot delayed wakeup completes Attempt 2 to `COMPLETED`.
  - `earlierDelayedRetryPreemptsLongerWakeupWithoutHotLoop`: proves a `450ms`-delayed run in the same tenant preempts an armed `15s` wakeup timer cleanly (`< 4s`, completing in `0.629s` total test runtime), leaves the longer-delayed run `QUEUED` untouched, and bounds `hasClaimableQueuedRuns` / `findNextDelayedRetryWait` via `Mockito.spy` (`atMost(6)` calls — zero busy-polling hot loop).

---

## 4. Independent Security & Code Review Verdicts

| Review Discipline | Verdict | Verified Scope |
|---|---|---|
| **Security Auditor (`82276c93`)** | **`PASS`** | Audited `V14__durable_retry_scheduling.sql`, trigger search_path/role isolation, RLS tenant bounds, `chk_prediction_runs_retry_eligibility`, and `DurableInferenceQueueService` / `InferenceOrchestrationService` boundaries. (`V14` SQL remained byte-identical through `b9f9f91`.) |
| **Independent Code Reviewer (`d061f33b`)** | **`PASS`** | Audited initial implementation (`8141628`) as `PASS WITH CONDITIONS` and confirmed all conditions closed in commit `b9f9f91` (`8141628..b9f9f91`) against CI Run `49255400150` artifacts. |

---

## 5. Modified & Added Implementation Files (`33027f5..b9f9f91`)

| File | Summary of Change |
|---|---|
| `backend/src/main/resources/db/migration/V14__durable_retry_scheduling.sql` | Additive `next_attempt_at`, constraint, partial claim index, and hardened worker-fencing trigger update |
| `backend/src/main/java/com/somnisense/advanced/domain/PredictionRunEntity.java` | Nullable `nextAttemptAt` JPA field (`maxAttempts = 1` preserved) |
| `backend/src/main/java/com/somnisense/advanced/service/DurableInferenceQueueService.java` | PG-clock eligibility checks, `findNextDelayedRetryWait`, `setRetryPolicy`, and atomic 5-field retry requeue |
| `backend/src/main/java/com/somnisense/advanced/service/InferenceOrchestrationService.java` | Delayed retry wakeup scheduling, overflow-safe preemption, `AtomicReference` callback guard, startup & `claimed.isEmpty()` wakeup hooks |
| `backend/src/test/java/com/somnisense/advanced/M5V13DatabaseMigrationTest.java` | Explicit `.target("13")` for clean `V13` baseline and upgrade assertions |
| `backend/src/test/java/com/somnisense/advanced/M5Stage3BDurableQueueIntegrationTest.java` | Poll past deterministic PG jitter on transient busy retry integration assertion |
| `backend/src/test/java/com/somnisense/advanced/P2V14MigrationAndUpgradeTest.java` | V14 clean/upgrade, role isolation, constraint, trigger, and `>128`-char `error_code` verification |
| `backend/src/test/java/com/somnisense/advanced/P2V14DurableRetrySchedulingIntegrationTest.java` | 6 PG19 integration tests covering concurrency, clock skew, stale publish, restart wakeup, and preemption/hot-loop bounds |
| `.github/workflows/p2-qc-v14-verification.yml` | Clean-runner PostgreSQL 19 & Windows verification workflow |

---

## 6. Preserved Boundaries & Remaining Tracked Conditions

1. **Runtime Retries Remain Inactive (`maxAttempts = 1`):** Enqueue defaults (`PredictionRunEntity.maxAttempts = 1`) were deliberately kept unchanged. Enabling multi-attempt retries in production requires separate P2-QD authorization (heartbeat cancellation, recovery outage tolerance, ambiguous-execution GPU lease expiry handling, and queue dispatch coalescing `NEW-9`).
2. **Database Isolation Preserved:** Neither canonical PostgreSQL `:5434` (`V12`) nor Stage 5 demonstration PostgreSQL `:5435` (`V13`) received `V14`. Cutover remains separately authorized work after branch review/merge decisions.
3. **Out-of-Matrix & Tracked Pre-Existing Items:**
   - `M1C4EndToEndWorkflowIntegrationTest` requires a local Python `.venv` and local runtime bundle storage and remains outside GitHub-hosted CI.
   - Windows `AtomicFilesystemPromotionTest` (`P0-02` Windows NTFS sharing-lock behavior) remains intentionally excluded from the `windows-latest` CI selector and tracked for P5.
   - `RejectedExecutionException` scheduler-saturation fallback paths (`InferenceOrchestrationService.java`) remain verified by code inspection.
