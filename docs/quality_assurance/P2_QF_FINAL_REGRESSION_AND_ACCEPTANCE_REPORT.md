# SOMNISENSE ADVANCED — P2-QF Final Regression & Acceptance Report

**Milestone:** P2-QF (Final Regression & Acceptance ONLY)  
**Verdict:** **`PASS WITH CONDITIONS`**  
**Branch:** `p2/p2-qf-final-regression-acceptance` *(isolated from `main`; not merged)*  
**Starting Baseline Commit (`p2/p2-qe-consolidated-verification`):** `7b8e3c8` (`7b8e3c8b92b61b389923a5fb0d091032927bdd4b`)  
**CI-Verified P2-QF Commit:** `718af3b` (`718af3b0cfe92d1d79701c2fad43cc8d123026a2`)  
**Clean Hosted CI Run:** GitHub Actions run [`49509519023`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49509519023) (`workflow_dispatch` on `p2/p2-qf-final-regression-acceptance`)  
**Date:** 2026-12-15  
**Scope Disclaimer:** **Non-clinical research prototype (`NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY`).** Qualified baseline checks cover P2 reliability, backend/storage/security regressions, and offline Python/frontend suites without production edits, runtime retry activation, DB cutover, or live hardware CUDA daemon runs.

---

## 1. Executive Summary & Acceptance Verdict

**P2-QF Final Verdict: `PASS WITH CONDITIONS`.**

All executed software, reliability, storage, security, Python, and frontend regression checks **PASSED** with zero production code changes and zero new defects:

- **Hosted Ubuntu PG19 Matrix (`49509519023`):** **31/31 suites, 165/165 tests PASS** (`0` failures, `0` errors, `0` skipped, `0` flakes, `unsanitized=0`), expanding P2-QE's 27-suite matrix by adding the 4 compatible previously omitted suites (`ActuatorHealthConfigurationTest`, `M1C5UnitHardeningTest`, `M5PatientBackendUnitTest`, `RequestCorrelationTest`).
- **Hosted Windows Matrix (`49509519023`):** **15/15 suites, 100/100 tests PASS** (`0` failures, `0` errors, `0` skipped, `0` flakes, `unsanitized=0`).
- **Offline Python & Frontend Regressions (Workstation Sandbox):**
  - `inference_service/tests`: **25 passed, 1 warning** (`53.06 s`); `uv --project inference_service lock --check`: **91 packages resolved**.
  - `simulator_service/tests`: **12 passed, 1 warning** (`1.81 s`); `uv --project simulator_service lock --check`: **32 packages resolved**.
  - `frontend`: `tsc -b --noEmit` (`0`), `eslint .` (`0`), `vitest run` (**18/18 test files, 95/95 tests passed** in `32.85 s`).
- **Frozen Model & Schema Integrity:** Frozen M1 runtime bundle `P6B_Hardened6B_DualPath_PlattCal_v1` (`1.0.0`) verified **27/27 artifacts, 0 SHA-256 mismatches**; Flyway `V1`–`V14` checksums verified **14/14 unchanged**; `PredictionRunEntity.maxAttempts` remains **`1`**; `PROD_DIFF_EMPTY = true`; canonical `:5434` (`V12`) and isolated demo `:5435` (`V13`) untouched.
- **Independent Reviews (`718af3b`, CI Run `49509519023`):**
  - **Independent Code Reviewer:** **`PASS`** (zero blockers, zero warnings).
  - **Security Auditor:** **`PASS WITH CONDITIONS`** (`0` CI/code defects; conditional on explicitly preserved exclusions/boundaries in Sections 8–10: 7 excluded frozen pre-V12 legacy integration harnesses including `M1C4` and `M3BOidcBffSecurityIntegrationTest`, Windows `P0-02` `AtomicFilesystemPromotionTest` exclusion, ungated local `:5434`/`:5435` non-cutover boundary & single-disk DR exception, gated `maxAttempts=1` activation, single-host `M6-D` topology, and physical RTX 5050 CUDA / 60-minute endurance soak deferrals).

---

## 2. Verified Git Baseline, Ancestry & Preservation

| Check | Observed Value | Status |
|---|---|---|
| Branch | `p2/p2-qf-final-regression-acceptance` | **Verified** |
| CI-Verified Commit (`HEAD` at CI run) | `718af3b0cfe92d1d79701c2fad43cc8d123026a2` | **Verified** |
| Ancestor `7b8e3c8` (P2-QE report) | `git merge-base --is-ancestor` = `True` | **Verified** |
| Ancestor `c744950` (P2-QE test & CI code) | `git merge-base --is-ancestor` = `True` | **Verified** |
| Ancestor `16007db` (P0 NEW-9 report) | `git merge-base --is-ancestor` = `True` | **Verified** |
| Ancestor `fcc01fb` (P2-QD recovery & fencing) | `git merge-base --is-ancestor` = `True` | **Verified** |
| Ancestor `b9f9f91` (P2-QC V14 implementation) | `git merge-base --is-ancestor` = `True` | **Verified** |
| Production Code Diff (`16007db..718af3b -- backend/src/main/ backend/pom.xml`) | Empty (`PROD_DIFF_EMPTY=True`) | **Verified** |
| Branch File Delta Before This Report (`7b8e3c8..718af3b`) | Strictly [`.github/workflows/p2-qf-verification.yml`](../../.github/workflows/p2-qf-verification.yml) (`+323` lines) | **Verified** |
| Pre-Existing Local Modifications Preserved | 6 tracked files untouched & uncommitted: [`README.md`](../../README.md), [`ANTIGRAVITY_EXECUTION_HANDOFF.md`](../planning/ANTIGRAVITY_EXECUTION_HANDOFF.md), [`PHASE_1_ROADMAP_AND_ACCEPTANCE_GATES.md`](../planning/PHASE_1_ROADMAP_AND_ACCEPTANCE_GATES.md), [`DATASET_ACCESS_AND_PROVENANCE_REGISTER.md`](../research/DATASET_ACCESS_AND_PROVENANCE_REGISTER.md), `pyproject.toml`, `uv.lock` | **Verified** |

---

## 3. Complete Regression Coverage Matrix

### 3.1 Backend Test Inventory Accounting (`38` Test Classes + `1` Helper = `39` Files in `backend/src/test`)

- **Executed cleanly in P2-QF CI (`49509519023`):** **31/38** suites on Ubuntu PG19 (`165/165` passed), **15/38** suites on Windows (`100/100` passed), plus `P2QcChildWorkerCrashHelper` invoked as an OS child JVM inside `P2Qd` / `P2Qe` tests.
- **Added over P2-QE (`27` -> `31` Ubuntu; `11` -> `15` Windows):** `ActuatorHealthConfigurationTest` (`3`), `M1C5UnitHardeningTest` (`5`), `M5PatientBackendUnitTest` (`3`), and `RequestCorrelationTest` (`1`) — eliminating the 4 compatible omitted suites (`+12` tests on both Ubuntu and Windows).
- **Remaining Excluded (`7` pre-V12 legacy integration classes + Windows `P0-02`):** Documented explicitly in Section 9 with exact source causes.

### 3.2 Ubuntu PostgreSQL 19 Hosted CI Matrix (`49509519023` — `31/31` suites, `165/165` PASS)

- **Runner Environment:** Eclipse Temurin OpenJDK `25.0.5.1+2-LTS`, Apache Maven `3.9.16` (SHA-512 verified), `testcontainers/ryuk:0.14.0`, `postgres:19.0-alpine3.23`, Flyway `V1`–`V14`.

| Test Suite | Milestone / Scope | Tests | Passed | Fail / Err / Skip | Time (s) |
|---|---|---:|---:|---:|---:|
| `ActuatorHealthConfigurationTest` *(added in P2-QF)* | M6-C health groups & fail-closed DB readiness | 3 | 3 | `0 / 0 / 0` | 0.435 |
| `config.DatabaseStartupSafetyTest` | P1 datasource & Flyway `:5434`/`:5435` startup safety | 16 | 16 | `0 / 0 / 0` | 0.150 |
| `FilesystemBlobStorageContractTest` | M6-A storage key & symlink contract | 5 | 5 | `0 / 0 / 0` | 0.064 |
| `M1C5UnitHardeningTest` *(added in P2-QF)* | M1-C5 WAV 64 KiB/4096-chunk guard, URL & token hardening | 5 | 5 | `0 / 0 / 0` | 0.074 |
| `M3CPoolSizeOneRlsIntegrationTest` | M3-C Hikari pool=1 RLS transaction isolation | 1 | 1 | `0 / 0 / 0` | 4.178 |
| `M3CRlsSpringIntegrationTest` | M3-C V12 RLS Spring/JPA integration & reviewer/tenant boundaries | 3 | 3 | `0 / 0 / 0` | 6.348 |
| `M3CV12RlsDatabaseMigrationTest` | M3-C V12 PG19 RLS policies, triggers & GUC helpers | 6 | 6 | `0 / 0 / 0` | 3.106 |
| `M4AdminGovernanceIntegrationTest` | M4 governance RBAC, tenant/user lifecycle, `/actuator/metrics/**` | 2 | 2 | `0 / 0 / 0` | 5.379 |
| `M4ProvisioningValidationUnitTest` | M4 issuer/subject & provisioning input validation | 1 | 1 | `0 / 0 / 0` | 0.512 |
| `M5PatientBackendUnitTest` *(added in P2-QF)* | M5 Stage 3A patient registry synthetic/consent/summary guards | 3 | 3 | `0 / 0 / 0` | 1.431 |
| `M5PatientPortalBackendIntegrationTest` | M5 Stage 3A PG19 patient linking, consent & sanitized summary | 1 | 1 | `0 / 0 / 0` | 27.107 |
| `M5PatientPortalPoolSizeOneIntegrationTest` | M5 Stage 3A pool=1 patient portal context cleanup | 1 | 1 | `0 / 0 / 0` | 5.970 |
| `M5Stage3BDurableQueueIntegrationTest` | M5 Stage 3B `SKIP LOCKED` durable queue & fencing | 3 | 3 | `0 / 0 / 0` | 5.245 |
| `M5Stage3BDurableQueueUnitTest` | M5 Stage 3B durable queue unit behavior | 3 | 3 | `0 / 0 / 0` | 0.030 |
| `M5Stage3CGpuLeaseIntegrationTest` | M5 Stage 3C singleton `primary_cuda_gpu` PG19 lease & timeouts | 6 | 6 | `0 / 0 / 0` | 9.493 |
| `M5Stage3CGpuLeaseUnitTest` | M5 Stage 3C GPU lease admission & contention backoff unit checks | 4 | 4 | `0 / 0 / 0` | 0.755 |
| `M5V13DatabaseMigrationTest` | M5 V13 PG19 schema, consent triggers & lease checks | 3 | 3 | `0 / 0 / 0` | 3.634 |
| `OperationalMetricsTest` | M6-C Micrometer operational counters & gauge sanity | 1 | 1 | `0 / 0 / 0` | 0.014 |
| `P0New9CoalescingUnitTest` | P0 NEW-9 single-flight `TenantDrainSlot` coalescing unit tests | 7 | 7 | `0 / 0 / 0` | 1.175 |
| `P0New9TenantDrainCoalescingIntegrationTest` | P0 NEW-9 PG19 multi-tenant saturation, shutdown & coalescing | 4 | 4 | `0 / 0 / 0` | 14.216 |
| `P2QcStage2QualificationTest` | P2-QC Stage 2 attempt-specific artifacts & retry scheduling | 10 | 10 | `0 / 0 / 0` | 6.911 |
| `P2QdReadinessAndRecoveryUnitTest` | P2-QD readiness gating, recovery retry & idempotency unit checks | 3 | 3 | `0 / 0 / 0` | 2.710 |
| `P2QdRecoveryAndFencingIntegrationTest` | P2-QD PG19 heartbeat outage, child crash & fencing integration | 9 | 9 | `0 / 0 / 0` | 16.799 |
| `P2QeConsolidatedIntegrationFailureTest` | P2-QE 10 consolidated P2-QB/V14/P2-QD/NEW-9 failure scenarios | 5 | 5 | `0 / 0 / 0` | 14.304 |
| `P2V14DurableRetrySchedulingIntegrationTest` | P2-QC V14 PG19 `next_attempt_at` non-preemption & preemption | 6 | 6 | `0 / 0 / 0` | 7.383 |
| `P2V14MigrationAndUpgradeTest` | P2-QC V14 clean V1–V14 & V13->V14 upgrade + role guards | 2 | 2 | `0 / 0 / 0` | 3.525 |
| `RequestCorrelationTest` *(added in P2-QF)* | M6-C `X-Request-ID` normalization & MDC propagation | 1 | 1 | `0 / 0 / 0` | 0.003 |
| `SecurityConfigFailClosedTest` | P1/M3-B fail-closed security config & storage traversal | 6 | 6 | `0 / 0 / 0` | 0.442 |
| `service.InferenceRetryPolicyTest` | P2-QB phase-aware retry policy & full-jitter bounds (`<= 3`) | 34 | 34 | `0 / 0 / 0` | 0.105 |
| `storage.ArtifactReconciliationDryRunQualificationTest` | M6-A orphan artifact reconciliation dry-run | 8 | 8 | `0 / 0 / 0` | 0.123 |
| `storage.AtomicFilesystemPromotionTest` | M6-A concurrent staging-to-canonical atomic move & readers | 3 | 3 | `0 / 0 / 0` | 0.074 |
| **Total (Ubuntu PG19)** | **31 Suites** | **165** | **165** | **`0 / 0 / 0`** | **151.70 (suite sum)** |

### 3.3 Windows Hosted CI Matrix (`49509519023` — `15/15` suites, `100/100` PASS)

| Test Suite | Tests | Passed | Fail / Err / Skip | Time (s) |
|---|---:|---:|---:|---:|
| `ActuatorHealthConfigurationTest` *(added in P2-QF)* | 3 | 3 | `0 / 0 / 0` | 10.029 |
| `config.DatabaseStartupSafetyTest` | 16 | 16 | `0 / 0 / 0` | 0.404 |
| `FilesystemBlobStorageContractTest` | 5 | 5 | `0 / 0 / 0` | 0.180 |
| `M1C5UnitHardeningTest` *(added in P2-QF)* | 5 | 5 | `0 / 0 / 0` | 2.333 |
| `M4ProvisioningValidationUnitTest` | 1 | 1 | `0 / 0 / 0` | 2.097 |
| `M5PatientBackendUnitTest` *(added in P2-QF)* | 3 | 3 | `0 / 0 / 0` | 1.093 |
| `M5Stage3BDurableQueueUnitTest` | 3 | 3 | `0 / 0 / 0` | 0.087 |
| `M5Stage3CGpuLeaseUnitTest` | 4 | 4 | `0 / 0 / 0` | 1.045 |
| `OperationalMetricsTest` | 1 | 1 | `0 / 0 / 0` | 0.025 |
| `P0New9CoalescingUnitTest` | 7 | 7 | `0 / 0 / 0` | 2.283 |
| `P2QdReadinessAndRecoveryUnitTest` | 3 | 3 | `0 / 0 / 0` | 1.005 |
| `RequestCorrelationTest` *(added in P2-QF)* | 1 | 1 | `0 / 0 / 0` | 0.059 |
| `SecurityConfigFailClosedTest` | 6 | 6 | `0 / 0 / 0` | 2.377 |
| `service.InferenceRetryPolicyTest` | 34 | 34 | `0 / 0 / 0` | 0.181 |
| `storage.ArtifactReconciliationDryRunQualificationTest` | 8 | 8 | `0 / 0 / 0` | 0.448 |
| **Total (Windows CI)** | **100** | **100** | **`0 / 0 / 0`** | **23.65 (suite sum)** |

### 3.4 Offline Python, Frontend & Bundle Regression Checks (Executed Directly Post-P2-QE)

| Component | Command / Scope | Observed Result |
|---|---|---|
| `inference_service` tests | `inference_service\.venv\Scripts\python.exe -m pytest inference_service\tests -q` | **25 passed, 1 warning** (`53.06 s`, exit `0`) |
| `inference_service` lock | `uv --project inference_service lock --check` | **Resolved 91 packages** (exit `0`) |
| `simulator_service` tests | `simulator_service\.venv\Scripts\python.exe -m pytest simulator_service\tests -q` | **12 passed, 1 warning** (`1.81 s`, exit `0`) |
| `simulator_service` lock | `uv --project simulator_service lock --check` | **Resolved 32 packages** (exit `0`) |
| Frontend typecheck & lint | `npm --prefix frontend run typecheck` & `lint` | `tsc` exit **`0`**, `eslint` exit **`0`** |
| Frontend Vitest + `axe-core` | `npm --prefix frontend run test` | **18/18 files, 95/95 tests passed** (`32.85 s`, exit `0`) |
| Frozen M1 runtime bundle | Read-only SHA-256 verification of `bundle_manifest.json` (`P6B_Hardened6B_DualPath_PlattCal_v1`, `1.0.0`) | **27/27 artifacts verified, 0 mismatches** |

---

## 4. M1–M6 Compatibility Assessment

| Baseline Milestone | Core Guarantees & Contracts | P2-QF Verification Evidence | Status |
|---|---|---|---|
| **M1** Session ingestion, WAV/SpO₂ validation, QC, P6B inference contract & bundle | Non-clinical scope; WAV 64 KiB/4096-chunk guard; frozen M1 bundle checksums; `inference_service`/`simulator_service` HTTP contracts; frontend workflows | `M1C5UnitHardeningTest` (`5/5`), `M5Stage3BDurableQueueIntegrationTest` (`3/3`), `inference_service` pytest (`25/25`), `simulator_service` pytest (`12/12`), frozen bundle (`27/27` SHA-256), `frontend` Vitest (`95/95`) *(live Windows `.venv` `M1C3`/`M1C4`/`M1C5Hardening` excluded from CI — see Section 9)* | **PASS WITH CONDITIONS** |
| **M2** Governance registries, reviewer assignments, loopback & token separation | Distinct internal tokens, loopback guards, read-only model registry, audit logs | `M1C5UnitHardeningTest` (`5/5`), `M3CRlsSpringIntegrationTest` (`3/3`), `M4AdminGovernanceIntegrationTest` (`2/2`), `frontend` `governanceWorkflow.test.tsx` (`7/7`) | **PASS** |
| **M3 (M3-A/B/C)** Identity lifecycle, OIDC BFF/CSRF & PostgreSQL 19 `FORCE RLS` | Split `somnisense_app`/`somnisense_migrator` roles, 6 transaction GUCs, pool=1 reuse/eviction, BFF fail-closed config | `M3CV12RlsDatabaseMigrationTest` (`6/6`), `M3CRlsSpringIntegrationTest` (`3/3`), `M3CPoolSizeOneRlsIntegrationTest` (`1/1`), `SecurityConfigFailClosedTest` (`6/6`), `frontend` `bffOidcAuthAndCsrf.test.tsx` (`4/4`) *(legacy unbound `M3A`/`M3B` excluded — see Section 9)* | **PASS WITH CONDITIONS** |
| **M4** Admin tenant/user governance & `/actuator/metrics/**` RBAC | `system_admin` governance isolation, last-admin protection, issuer/subject validation | `M4AdminGovernanceIntegrationTest` (`2/2`), `M4ProvisioningValidationUnitTest` (`1/1`), `frontend` `governanceWorkflow.test.tsx` (`7/7`) | **PASS** |
| **M5** Patient registry/portal (`V13`), durable queue (`SKIP LOCKED`) & GPU lease | Non-synthetic 1:1 linking, append-only consent withdrawal, sanitized portal summaries, `primary_cuda_gpu` singleton lease | `M5V13DatabaseMigrationTest` (`3/3`), `M5PatientBackendUnitTest` (`3/3`), `M5PatientPortalBackendIntegrationTest` (`1/1`), `M5PatientPortalPoolSizeOneIntegrationTest` (`1/1`), `M5Stage3B*` (`6/6`), `M5Stage3C*` (`10/10`), `frontend` `patientRegistryAndPortalWorkflow.test.tsx` (`6/6`) | **PASS** |
| **M6** Storage durability (`M6-A`), simulator LRU (`M6-B`), health/metrics/correlation (`M6-C`) | Attempt-specific atomic promotion, dry-run reconciliation, `/actuator/health/{liveness,readiness}`, `X-Request-ID`, metrics | `FilesystemBlobStorageContractTest` (`5/5` U/W), `ArtifactReconciliationDryRunQualificationTest` (`8/8` U/W), `AtomicFilesystemPromotionTest` (`3/3` Ubuntu; Windows `P0-02` tracked), `ActuatorHealthConfigurationTest` (`3/3` U/W), `RequestCorrelationTest` (`1/1` U/W), `OperationalMetricsTest` (`1/1` U/W), `simulator_service` (`12/12`) | **PASS WITH CONDITIONS** |

---

## 5. P2 Reliability Acceptance Matrix

| Requirement (Section 2B) | Supporting Proof in CI Run `49509519023` | Verdict |
|---|---|---|
| **No duplicate inference execution** | `P2QeConsolidatedIntegrationFailureTest` (`5/5`), `P2QdRecoveryAndFencingIntegrationTest` (`9/9`), `M5Stage3CGpuLeaseIntegrationTest` (`6/6`): `MAX_OBSERVED_CONCURRENT_INFER == 1`, stale publish blocked even on HTTP `200`, read timeout retains GPU lease until expiry. | **PASS** |
| **No lost queued work** | `P0New9TenantDrainCoalescingIntegrationTest` (`4/4`), `P2QeConsolidatedIntegrationFailureTest` (`combinedScenario2_3`, `combinedScenario8_9_10`): drain-exit `slot.rerunRequested` race recovery, executor saturation deferrals (`68` in P2-QE), `EXECUTOR_SHUTDOWN_DEFERRED` + restart recovery (`runShutId` completes). | **PASS** |
| **Correct ownership fencing** | `P2V14MigrationAndUpgradeTest` (`2/2`), `P2QdRecoveryAndFencingIntegrationTest` (`9/9`), `P2QeConsolidatedIntegrationFailureTest` (`combinedScenario7` Phase B): PostgreSQL triggers reject stale `worker_lease_token`/`fencing_generation`, combined worker+recovery/researcher+recovery roles, and non-admin `max_attempts` changes; stale heartbeat blocks `publishVerifiedResultAndComplete`. | **PASS** |
| **No premature retry** | `P2V14DurableRetrySchedulingIntegrationTest` (`6/6`), `P2QeConsolidatedIntegrationFailureTest` (`combinedScenario1_4_5`, `combinedScenario8_9_10`): future `next_attempt_at` rows stay `QUEUED` (`attempt_count=1`) while same-tenant/startup immediate runs execute first. | **PASS** |
| **Correct handling of ambiguous execution** | `InferenceRetryPolicyTest` (`34/34`), `P2QeConsolidatedIntegrationFailureTest` (`combinedScenario6`): post-dispatch `InferenceReadTimeoutException` (`REQUEST_SENT`) fails closed (`FAILED`, `attempt_count=1`, `outputUri=null`) with zero auto-retry and retains DB GPU lease. | **PASS** |
| **Recovery after transient DB and service failures** | `P2QdRecoveryAndFencingIntegrationTest` (`9/9`), `P2QeConsolidatedIntegrationFailureTest` (`combinedScenario1_4_5`, `combinedScenario7`, `combinedScenario8_9_10`): transient `renewLease` DB failures recover on same token; transient startup recovery failures hold `ReadinessState.REFUSING_TRAFFIC` until `COMPLETED` -> `ACCEPTING_TRAFFIC`; readiness `503` releases unused GPU lease; `InferConnect` requeues atomically. | **PASS** |
| **Safe executor saturation & shutdown** | `P0New9CoalescingUnitTest` (`7/7`), `P0New9TenantDrainCoalescingIntegrationTest` (`4/4`), `P2QeConsolidatedIntegrationFailureTest` (`combinedScenario2_3`, `combinedScenario8_9_10`): `TaskRejectedException` leaves persisted rows `QUEUED` without `EXECUTOR_QUEUE_FULL` terminal failure; real shut-down `ThreadPoolTaskExecutor` logs `EXECUTOR_SHUTDOWN_DEFERRED`. | **PASS** |
| **Single-worker / single-GPU constraints** | `M5Stage3CGpuLeaseIntegrationTest` (`6/6`), `P2QeConsolidatedIntegrationFailureTest` (`5/5`), `inference_service` pytest (`25/25`): `primary_cuda_gpu` singleton lease + monotonic `X-GPU-Fencing-Generation` + `_CUDA_EXECUTION_LOCK` / `--workers 1` pattern preserved. | **PASS** |
| **Preservation of user-visible behaviour** | `PredictionRunEntity.maxAttempts = 1` default verified at runtime (`runShutId`); `markSessionFailedIfNoRemainingWork` transitions sole-failed sessions (`409` retry) while eligible/prior-succeeded sessions return `202` with a new `runId`; M1–M6 APIs unchanged. | **PASS** |

---

## 6. Security & Independent Review Results

- **Security Auditor (`PASS WITH CONDITIONS` against `718af3b` & CI Run `49509519023`):**
  - Confirmed `PROD_DIFF_EMPTY`, `PredictionRunEntity.maxAttempts = 1` & V13/V14 `max_attempts` trigger protection (`42501`), SHA-pinned CI workflow with `contents: read`, `persist-credentials: false`, SHA-512 verified Maven, `env:` variable gating, `14/14` V1–V14 checksum parity, `0` leaked credentials/paths across all `46` Surefire XMLs and CI logs, `FORCE RLS` across V1–V14 tables, split non-superuser DB roles, fail-closed startup/security/storage guards, and GPU/worker ownership fencing.
  - Basis for `PASS WITH CONDITIONS`: the preserved non-execution of the 7 frozen pre-V12 legacy suites (notably `M3BOidcBffSecurityIntegrationTest`), the non-cutover state of local DBs (`:5434` V12, `:5435` V13) & single-disk `DiskNumber 0` DR exception, the gated `maxAttempts=1` activation boundary, and deferred single-host/hardware/soak items.
- **Independent Code Reviewer (`PASS` against `718af3b` & CI Run `49509519023`):**
  - Confirmed zero blockers and zero warnings across all `31/31` Ubuntu XMLs (`165/165`) and `15/15` Windows XMLs (`100/100`), preserved `14/14` `V1`–`V14` hashes, preserved 6 local modified files, accurate classification of the 7 excluded pre-V12/local suites and Windows `P0-02` `AtomicFilesystemPromotionTest`, and complete P2 reliability & operational acceptance coverage.

---

## 7. Flyway `V1`–`V14` Migration Integrity (`migration-sha256.txt`)

All 14 SQL migrations matched baseline LF-normalized SHA-256 digests in CI run `49509519023`; no `V15` was created and neither local database (`:5434` V12, `:5435` V13) was touched:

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

## 8. Operational Acceptance Assessment

| Operational Area | Observed Evidence | Status / Constraint |
|---|---|---|
| **Clean Startup & Shutdown Safety** | `DatabaseStartupSafetyTest` (`16/16`), `SecurityConfigFailClosedTest` (`6/6`), `P2QeConsolidatedIntegrationFailureTest` (`EXECUTOR_SHUTDOWN_DEFERRED` via `ThreadPoolTaskExecutor.shutdown()`), `shutdownHeartbeatScheduler()` cleanup across tests | **PASS** *(pre-existing Surefire 30 s fork-kill notice logged at JVM teardown after all `165/165` tests passed due to `spring-session-1` polling stopped Testcontainers PG — `compile-and-test.txt:1408`)* |
| **DB Connectivity & Recovery** | PostgreSQL `19.0-alpine3.23` Testcontainers + `M3CPoolSizeOneRlsIntegrationTest` (`1/1`) + `M5PatientPortalPoolSizeOneIntegrationTest` (`1/1`) + `P2Qd`/`P2Qe` transient outage & startup recovery (`ReadinessState.REFUSING_TRAFFIC` -> `ACCEPTING_TRAFFIC`) | **PASS** |
| **Inference Readiness & Queue Stability** | `ActuatorHealthConfigurationTest` (`3/3`), `P2QdReadinessAndRecoveryUnitTest` (`3/3`), `P0New9` (`11/11`), `P2Qe` (`5/5`) proving `/internal/v1/readiness` `503` releases unused GPU lease and bounded executor saturation keeps runs `QUEUED` | **PASS** |
| **Logging & Monitoring** | `RequestCorrelationTest` (`1/1`), `OperationalMetricsTest` (`1/1`), `M4AdminGovernanceIntegrationTest` (`/actuator/metrics/**` Bearer RBAC) | **PASS WITH PRE-EXISTING NOTE** *(`TelemetryLog` duplicate `correlation_id` key under `StructuredLogEncoder` on `WORKER_HEARTBEAT_UNCERTAIN` — see Section 10)* |
| **Workstation Resource Constraints** | Live OS telemetry during P2-QF: **`23.64` GiB OS-usable RAM**, **`2.36` GiB currently free** (`< 3.50` GiB Stage 5D threshold). | **CONSTRAINED** *(Supports 1 JVM + 1 `--workers 1` inference process only when >= `3.50` GiB free RAM is available; dual-JVM local concurrency remains unsafe.)* |

---

## 9. Excluded Tests & Hardware Limitations (Exact Reconciliation)

### 9.1 Excluded Legacy / Local-Environment Backend Suites (`7` of `38` Test Classes)

All 7 excluded classes match [`M3_C_PRE_CUTOVER_READINESS_REPORT.md`](../milestones/platform/M3_C_PRE_CUTOVER_READINESS_REPORT.md) (`15` historical pre-V12 unbound-JDBC/JPA / pre-D2 harness incompatibilities under `FORCE RLS`):

| Excluded Test Class | Unbound / Pre-D2 Cases | Additional Local Environment Dependency | Compensating Coverage Executed in P2-QF |
|---|---:|---|---|
| `M1AApplicationIntegrationTest` | 1 (`:171-228` unbound `somnisense_app` SQL -> `42501`) | None (Testcontainers PG19) | `M3CV12*` (`6/6`), `M3CRlsSpring*` (`3/3`), `DatabaseStartupSafetyTest` (`16/16`) |
| `M1B2InferenceIntegrationTest` | 2 (`:301-314` `@BeforeEach` unbound `model_versions`) | None (Testcontainers + loopback HTTP) | `M5Stage3BDurableQueueIntegrationTest` (`3/3`), `P2Qe` (`5/5`) |
| `M1C3SimulatorIntegrationTest` | 2 (`:427, 452` unbound JPA/SQL) | Spawns local `inference_service/.venv/Scripts/python.exe` (`uvicorn`) | `simulator_service/tests` (`12/12`), `FilesystemBlobStorageContractTest` (`5/5`) |
| **`M1C4EndToEndWorkflowIntegrationTest`** | 2 (`:471` unbound JPA; `:548` pre-D2 `system_admin` w/o `X-Tenant-ID`) | Spawns local `inference_service/.venv/Scripts/python.exe` (sim + inf) & requires `I:\SOMNISENSE_ADVANCED_DATA\runtime_bundles` (`P6B_Hardened6B_DualPath_PlattCal_v1`) | `M1C5UnitHardeningTest` (`5/5`), `P2Qe` (`5/5`), `inference_service/tests` (`25/25`), `simulator_service/tests` (`12/12`), frozen M1 bundle (`27/27`) |
| `M1C5HardeningIntegrationTest` | 1 (`:327` unbound `auditLogRepository.findAll()`) | Spawns local `inference_service/.venv/Scripts/python.exe` & requires `I:\SOMNISENSE_ADVANCED_DATA\runtime_bundles` | `M1C5UnitHardeningTest` (`5/5`), `M4AdminGovernanceIntegrationTest` (`2/2`), `SecurityConfigFailClosedTest` (`6/6`) |
| `M3AIdentityTenantLifecycleIntegrationTest` | 4 (`:168, 291, 415, 531` unbound `userRepository`) | None (Testcontainers PG19) | `M3CRlsSpringIntegrationTest` (`3/3`), `M4AdminGovernanceIntegrationTest` (`2/2`), `M4ProvisioningValidationUnitTest` (`1/1`) |
| `M3BOidcBffSecurityIntegrationTest` | 3 (`:298, 491` unbound `oidc_provider_sessions`; `:699` inline bootstrap SQL) | None (Testcontainers + loopback HTTP) | `M3CV12RlsDatabaseMigrationTest` (`6/6`), `SecurityConfigFailClosedTest` (`6/6`), `frontend` `bffOidcAuthAndCsrf.test.tsx` (`4/4`) *(Note: live OIDC BFF regression itself awaits harness modernization)* |

### 9.2 Windows Exclusion & Hosted CI Hardware Limits
- **Windows `AtomicFilesystemPromotionTest` (`P0-02`):** Passed **`3/3`** on Ubuntu PG19 (`0.074 s`); excluded on `windows-latest` CI due to tracked Windows NTFS sharing-lock contention between concurrent `Files.readAllBytes` readers and `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)`.
- **Physical RTX 5050 CUDA & Live Hardware Limitations:** Hosted GitHub CI runners are CPU-only (`linux`/`windows` VM without NVIDIA GPU or `inference_service/.venv` bundle). Real CUDA `torch` execution/OOM/process-kill behavior, dual-instance multi-host topology (`M6-D`), and 60-minute continuous endurance soak (`M6-E`) cannot be established by hosted CI alone and are NOT claimed as newly re-verified under P2-QF.

---

## 10. Outstanding Defects & Residual Risks

1. **Zero P2 Production Defects:** No defects were introduced or found across P2-QB, V14, P2-QD, P0 NEW-9, or P2-QE under `maxAttempts = 1`.
2. **Pre-Existing `TelemetryLog` `correlation_id` Duplicate-Key Log Defect (`TelemetryLog.java:25` + `InferenceOrchestrationService.java:1242`):** Observed in `49509519023/p2-qf-ubuntu/compile-and-test.txt` (`L259-299, L434-472`) during `WORKER_HEARTBEAT_UNCERTAIN` when `StructuredLogEncoder` throws `IllegalStateException: The name 'correlation_id' has already been written` and drops that console telemetry line. Pre-existing in `backend/src/main/**`; outside P2-QF verification scope; tracked for remediation alongside minor M5/M6 hygiene items.
3. **Surefire 30 s Teardown Wait (`compile-and-test.txt:1408`):** `spring-session-1` background task retrying stopped Testcontainers PostgreSQL pools after `165/165` completion causes Surefire fork timeout kill after `BUILD SUCCESS`.
4. **Windows Workflow Cosmetic Check (`p2-qf-verification.yml:321`):** Enforces `P2QF_WIN_XML_COUNT -eq 15` and `P2QF_WIN_PROBLEMS -eq 0` without a separate `P2QF_WIN_TESTS -lt 1` guard (all 15 XMLs were verified directly to total `100` tests).
5. **Pre-Existing Backlog & Cutover Gates:** 7 legacy pre-V12 harnesses (`M3B` OIDC BFF, `M1C4`, etc.), Windows `P0-02` atomic file-replacement behavior, off-device backup storage beyond `DiskNumber 0`, authorized `V14` cutover on `:5434`/`:5435`, and separate Project Lead approval for `maxAttempts > 1` activation remain open.

---

## 11. Final Acceptance Boundary

- **`PredictionRunEntity.maxAttempts = 1`** and runtime auto-retry disablement remain strictly enforced.
- Branch `p2/p2-qf-final-regression-acceptance` remains **unmerged** (`main` untouched except workflow registration of `workflow_dispatch` YAML).
- Local databases (`:5434` V12, `:5435` V13), `V1`–`V14` SQL migrations, frozen M1 bundle, and SOMNISENSE Basic remain untouched.
- **Stop Condition:** P2-QF is formally closed with verdict **`PASS WITH CONDITIONS`**. No branch promotion, DB cutover, runtime retry activation, or subsequent phase work will begin without explicit Project Lead authorization.
