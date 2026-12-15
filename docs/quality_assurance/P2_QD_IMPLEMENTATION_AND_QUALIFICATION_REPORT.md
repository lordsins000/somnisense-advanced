# P2-QD Heartbeat Outage, GPU Safety & Startup Recovery — Implementation & Qualification Report

**Date:** `2026-12-14`  
**Repository:** `lordsins000/somnisense-advanced` (`PRIVATE`)  
**Implementation Branch:** `p2/p2-qd-recovery` (branched from `p2/p2-qc-v14-implementation` @ `a36c3c2`; **NOT** merged into `main`)  
**Verified Implementation Commit:** `25d2ef54761db6aaeafd867d4b5a21d6d92ed4ae` (`25d2ef5`)  
**CI Workflow Registration (`main`):** `.github/workflows/p2-qd-verification.yml` @ `893bb45a5d1ecd6ec81f59b2573471fa17be500b` (`893bb45`)  
**Authoritative CI Run:** [`49266156228`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49266156228) (`status=completed`, `conclusion=success`)  
**Overall Verdict:** **PASS** *(Workstreams A, B, and C implemented and qualified in clean GitHub Actions PG19 + Windows verification with `Security Auditor: PASS` and `Independent Code Reviewer: PASS`. Runtime retries remain intentionally inactive at `PredictionRunEntity.maxAttempts = 1` pending separate P0 `NEW-9` implementation and qualification.)*

---

## 1. Executive Summary & Readiness Decision

P2-QD hardened worker lease heartbeat outage handling, post-dispatch timeout / GPU lease safety, and idempotent startup orphan recovery without modifying `V1`–`V14` migrations, frozen M1/SOMNISENSE Basic contracts, or canonical/Stage-5 databases:

1. **Workstream A — Heartbeat Ownership & Fencing (`InferenceOrchestrationService.java`, `GpuResourceLeaseService.java`):**
   - Replaced binary heartbeat boolean cancellation with `HeartbeatOwnershipState` (`CONFIRMED`, `UNCERTAIN`, `AUTHORITATIVELY_LOST`), distinguishing authoritative loss (`StaleWorkerLeaseException`, `StaleGpuLeaseException`, token/generation mismatch, non-transient exceptions) from transient database failures (`isTransientDatabaseFailure()`).
   - Added bounded renewal retries while conservative monotonic deadline margin remains (`effectiveBaselineNanos` anchored prior to GPU lease acquisition / run claim), escalating cleanly to `AUTHORITATIVELY_LOST` (`LEASE_MARGIN_EXHAUSTED`) once margin is exhausted.
   - Safe downstream HTTP cancellation interrupts the blocked `/internal/v1/infer` wait only inside `synchronized (httpWaitLock)` when `inCancellableHttpWait` is active, immediately resetting interrupt state via `Thread.interrupted()` so cleanup/fencing never runs interrupted.
   - Pre-publication gates (`ensureOwnershipConfirmedOrVerify`) block `POSTPROCESSING`, `publishVerifiedResultAndComplete()`, and unconfirmed failure mutations unless DB verification confirms the exact same valid token/generation and unexpired lease. `gpuOwnershipLost` suppresses stale `releaseLeaseSafely()` calls against newer owners, and `releaseLeaseSafely()` safely catches `TransactionException` alongside `StaleGpuLeaseException | DataAccessException`.
2. **Workstream B — Ambiguous Inference & GPU Safety (`FastApiInferenceClient.java`, `InferenceOrchestrationService.java`):**
   - Post-dispatch `InferenceReadTimeoutException` (`REQUEST_SENT`) and post-dispatch cancellations/non-connect transport errors retain the DB GPU lease (`retainGpuLeaseOnTimeout`) until authoritative DB expiry/recovery, without issuing immediate queue retries.
   - Added `FastApiInferenceClient.isInferenceServiceReady()` (`/internal/v1/readiness`); `drainTenantQueueInternal()` requires both DB GPU lease acquisition and inference readiness (`status = UP`) + `/internal/v1/cuda-status` (`busy = false`) before claiming or dispatching subsequent runs, while preserving immutable `NEW-5` attempt-scoped canonical publication paths.
3. **Workstream C — Startup Recovery & Readiness Gate (`InferenceOrchestrationService.java`):**
   - **Readiness Gate Decision (Compatible — Implemented):** Inspection of `application.yml` (`management.endpoint.health.group.readiness.include: readinessState,db`, `http-mapping.out-of-service: 503`, `show-details: never`), `SecurityConfig`, and `ActuatorHealthConfigurationTest` confirmed that publishing `ReadinessState.REFUSING_TRAFFIC` via `AvailabilityChangeEvent` integrates natively with Spring Boot's existing `readinessState` contributor without breaking `ActuatorHealthConfigurationTest` or public health-redaction rules. `guardReadinessOnAvailabilityChange` keeps `/actuator/health/readiness` at `503 OUT_OF_SERVICE` (while `/actuator/health/liveness` stays `200 UP`) whenever startup recovery fails transiently, switching to `ReadinessState.ACCEPTING_TRAFFIC` (`200 UP`) once bounded exponential-backoff recovery completes without restarting the application.
   - Added observable `StartupRecoveryState` (`NOT_STARTED`, `IN_PROGRESS`, `COMPLETED`, `RETRY_SCHEDULED`, `FAILED_EXHAUSTED`) and thread-safe `executeIdempotentRecoveryPass()` returning `RecoveryPassResult` without duplicate audit logs or result edits across repeated invocations, preserving M3-C's single-shot post-completion `IllegalStateException` guard on `recoverOrphanedRunsOnStartup()`. Post-completion transient failures in `executeIdempotentRecoveryPass()` return `FAILED_EXHAUSTED` with bounded error codes without mutating readiness or scheduling no-op startup retries.
   - **No periodic recovery sweeper** was introduced (`P2-QD` boundary preserved).

---

## 2. Clean-Runner CI Verification Evidence (`Run 49266156228`)

- **Tooling:** Eclipse Temurin JDK `25.0.5.1+2`, checksum-verified Apache Maven `3.9.16`, isolated Testcontainers PostgreSQL `19` (`ubuntu-latest`)
- **Downloaded sanitized evidence:** `backend/target/p2-qd-artifacts-49266156228/` (`34/34` Surefire XML reports sanitized with `UNSANITIZED_XMLS=0`; zero secrets, JDBC URLs, or patient pseudonyms leaked)
- **Compilation:** `94` main files + `36` test files compiled cleanly (`BUILD SUCCESS`)

### 2.1 Ubuntu PostgreSQL 19 Verification Matrix (`151572334420`) — **`139/139` PASS (`0` failed, `0` errors, `0` skipped)**

| Test Suite | Tests | Passed | Failures / Errors / Skipped |
|---|---:|---:|---:|
| `ActuatorHealthConfigurationTest` | 3 | 3 | `0 / 0 / 0` |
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
| `P2QdReadinessAndRecoveryUnitTest` | 3 | 3 | `0 / 0 / 0` |
| `P2QdRecoveryAndFencingIntegrationTest` | 9 | 9 | `0 / 0 / 0` |
| `P2V14DurableRetrySchedulingIntegrationTest` | 6 | 6 | `0 / 0 / 0` |
| `P2V14MigrationAndUpgradeTest` | 2 | 2 | `0 / 0 / 0` |
| `SecurityConfigFailClosedTest` | 6 | 6 | `0 / 0 / 0` |
| `DatabaseStartupSafetyTest` | 16 | 16 | `0 / 0 / 0` |
| `InferenceRetryPolicyTest` | 34 | 34 | `0 / 0 / 0` |
| `ArtifactReconciliationDryRunQualificationTest` | 8 | 8 | `0 / 0 / 0` |
| `AtomicFilesystemPromotionTest` | 3 | 3 | `0 / 0 / 0` |
| **Total (`24` suites)** | **139** | **139** | **`0 / 0 / 0`** |

### 2.2 Windows Unit, Storage & Security Regression (`151572334811`) — **`83/83` PASS (`0` failed, `0` errors, `0` skipped)**

| Test Suite | Tests | Passed | Failures / Errors / Skipped |
|---|---:|---:|---:|
| `ActuatorHealthConfigurationTest` | 3 | 3 | `0 / 0 / 0` |
| `DatabaseStartupSafetyTest` | 16 | 16 | `0 / 0 / 0` |
| `FilesystemBlobStorageContractTest` | 5 | 5 | `0 / 0 / 0` |
| `M4ProvisioningValidationUnitTest` | 1 | 1 | `0 / 0 / 0` |
| `M5Stage3BDurableQueueUnitTest` | 3 | 3 | `0 / 0 / 0` |
| `M5Stage3CGpuLeaseUnitTest` | 4 | 4 | `0 / 0 / 0` |
| `P2QdReadinessAndRecoveryUnitTest` | 3 | 3 | `0 / 0 / 0` |
| `SecurityConfigFailClosedTest` | 6 | 6 | `0 / 0 / 0` |
| `InferenceRetryPolicyTest` | 34 | 34 | `0 / 0 / 0` |
| `ArtifactReconciliationDryRunQualificationTest` | 8 | 8 | `0 / 0 / 0` |
| **Total (`10` suites)** | **83** | **83** | **`0 / 0 / 0`** |

### 2.3 Mandatory P2-QD Scenario Coverage (`P2QdRecoveryAndFencingIntegrationTest` `9/9` + `P2QdReadinessAndRecoveryUnitTest` `3/3`)

| Scenario Requirement | Verified Test Method(s) |
|---|---|
| 1. One-off & sustained DB outages during queue heartbeat | `oneOffQueueHeartbeatDbOutageResumesAfterSameTokenVerificationAndCompletes`, `sustainedQueueHeartbeatDbOutageCancelsDownstreamBlocksPublishAndRetainsGpuLease` |
| 2. DB failures & authoritative loss during GPU heartbeat | `gpuHeartbeatTransientOutageRecoversWhileAuthoritativeGpuLossAbortsWithoutReleasingNewOwner` |
| 3. Ownership loss & stale-token rejection | `workerOwnershipLossDuringSlowInferenceCancelsWaitDeletesStagingAndBlocksStalePublish`, `gpuHeartbeatTransientOutageRecoversWhileAuthoritativeGpuLossAbortsWithoutReleasingNewOwner` |
| 4. Slow inference beyond HTTP read timeout | `slowInferenceBeyondReadTimeoutRetainsGpuRequiresExpiryAndReadinessBeforeNextRun` |
| 5–6. Process termination during inference & non-overlap GPU resolution | `childProcessTerminationMidInferenceBlocksOverlapUntilAuthoritativeGpuRecovery` (real child JVM `P2QcChildWorkerCrashHelper` + `destroyForcibly()`) |
| 7. Startup recovery failure -> bounded retry recovery without restart & fail-closed readiness | `startupRecoveryTransientFailureFailsReadinessClosedThenRecoversWithoutRestartIncludingDelayedV14Retry` (`MockMvc` `/actuator/health/readiness` `503` -> `200`, `/liveness` `200`), `P2QdReadinessAndRecoveryUnitTest` (`3/3`) |
| 8. Repeated recovery without duplicate audits/results | `repeatedRecoveryIsIdempotentWithoutDuplicateAuditsAndPreservesTenantRlsIsolation` |
| 9. Tenant RLS isolation | `repeatedRecoveryIsIdempotentWithoutDuplicateAuditsAndPreservesTenantRlsIsolation` (plus `M3C`/`M5` suites) |
| 10. No publication after unconfirmed ownership | `noPublicationWhenInferReturns200WhileOwnershipRemainsUncertain`, `sustainedQueueHeartbeatDbOutageCancelsDownstreamBlocksPublishAndRetainsGpuLease` |
| 11. Recovery of V14 delayed queued retries | `startupRecoveryTransientFailureFailsReadinessClosedThenRecoversWithoutRestartIncludingDelayedV14Retry` |
| 12. Existing queue, GPU, storage & security regression | All `24` Ubuntu suites (`139/139`) + `10` Windows suites (`83/83`) |

---

## 3. Migration Checksum Verification (`V1`–`V14`)

Verified in CI job `151572334420` (`backend/target/p2-qd-artifacts-49266156228/p2-qd-ubuntu/migration-sha256.txt`) — **14/14 zero drift**:

| Version | SHA-256 |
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

## 4. P0 `NEW-9` Queue Dispatch Coalescing Dependency (Explicitly Out of P2-QD Scope)

`P0 NEW-9` was inspected and intentionally left **unimplemented**:

- `InferenceOrchestrationService.enqueueRun()` and `performTenantScopedRecoveryPass()` still submit per-trigger `drainTenantQueue(tenantId)` tasks to bounded `inferenceExecutor`. Although `inferenceConcurrencyGuard` serializes drain execution inside the JVM and `pendingDelayedRetryWakeups`/`pendingBusyReschedules` coalesce timer-based reschedules, concurrent initial `enqueueRun` bursts can still saturate `inferenceExecutor` capacity and trigger `TaskRejectedException` -> `EXECUTOR_QUEUE_FULL`.
- **`NEW-9` remains a mandatory prerequisite before enabling `PredictionRunEntity.maxAttempts > 1`.**

---

## 5. Independent Security & Code Review Verdicts

| Review Discipline | Verdict | Scope & Notes |
|---|---|---|
| **Security Auditor (`8ae9d30d`)** | **`PASS`** | Re-verified `90fd2fc..25d2ef5` and Run `49266156228` artifacts (`14/14` V1–V14 hashes unchanged, `maxAttempts = 1`, zero `ROLE_system_admin` escalations in P2-QD, zero unredacted leaks). Low/informational notes: `isInferenceServiceReady()` `404` fallback for lightweight test stubs and pre-existing `loadClaimedRunInputs` `ROLE_system_admin` read (commit `0de40a6`). |
| **Independent Code Reviewer (`5df7ff86`)** | **`PASS`** | Initial `90fd2fc` `PASS WITH CONDITIONS` resolved cleanly in `25d2ef5` (post-completion recovery readiness isolation, pre-GPU baseline capture, `TransactionException` release catch, clean test assertion), confirmed against Run `49266156228`. |

---

## 6. Modified & Added Implementation Files (`a36c3c2..25d2ef5`)

| File | Summary of Change |
|---|---|
| `backend/src/main/java/com/somnisense/advanced/service/FastApiInferenceClient.java` | Added `isInferenceServiceReady()` (`/internal/v1/readiness`) and shared `requireInternalServiceToken()` helper |
| `backend/src/main/java/com/somnisense/advanced/service/GpuResourceLeaseService.java` | Caught `TransactionException` cleanly alongside `StaleGpuLeaseException \| DataAccessException` in `releaseLeaseSafely()` |
| `backend/src/main/java/com/somnisense/advanced/service/InferenceOrchestrationService.java` | Added `HeartbeatOwnershipState` outage classification & bounded retries, safe HTTP cancellation + interrupt clearing, `ensureOwnershipConfirmedOrVerify` publication gates, readiness+CUDA claim gating, bounded startup recovery retries, fail-closed `ReadinessState.REFUSING_TRAFFIC` guard, and `executeIdempotentRecoveryPass()` |
| `backend/src/test/java/com/somnisense/advanced/P2QdReadinessAndRecoveryUnitTest.java` | 3 Windows/Linux unit tests for FastAPI readiness contract, transient startup recovery + fail-closed `ReadinessState`, post-completion pass isolation, and bounded exhaustion |
| `backend/src/test/java/com/somnisense/advanced/P2QdRecoveryAndFencingIntegrationTest.java` | 9 isolated PG19 integration tests covering all mandatory heartbeat, timeout, child crash, GPU lease, readiness, idempotency, RLS, uncertain-publish, and V14 delayed-retry scenarios |
| `.github/workflows/p2-qd-verification.yml` | Clean-runner PG19 (`24` suites) & Windows (`10` suites) verification workflow |

---

## 7. Preserved Boundaries & Residual Risks

1. **Runtime Retries Remain Inactive (`maxAttempts = 1`):** Enqueue defaults remain unchanged until P0 `NEW-9` queue coalescing is separately implemented, qualified, and approved alongside branch promotion/cutover authorization.
2. **Database & Baseline Isolation Preserved:** Canonical PostgreSQL `:5434` (`V12`) and Stage 5 PostgreSQL `:5435` (`V13`) were not modified or accessed; no `V15` migration, no periodic sweeper, and no changes to M1–M6 or SOMNISENSE Basic were introduced.
3. **Out-of-Matrix & Residual Notes:**
   - `M1C4EndToEndWorkflowIntegrationTest` requires a local Python `.venv` and local bundle storage and stays outside GitHub-hosted CI.
   - Windows `AtomicFilesystemPromotionTest` (`P0-02` Windows NTFS sharing-lock behavior) stays excluded from `windows-latest` CI and tracked for P5.
   - `FastApiInferenceClient.isInferenceServiceReady()` `404` fallback supports minimal HTTP test stubs and should be restricted to test/stub mode if strict misconfiguration detection is added in production hardening.
