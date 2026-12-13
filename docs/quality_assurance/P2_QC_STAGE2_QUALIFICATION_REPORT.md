# P2-QC Stage 2 Implementation & Isolated CI Qualification Report

**Project:** SOMNISENSE ADVANCED  
**Milestone / Stage:** P2-QC Stage 2 — Workstream A (`V13` Decision Gate) & Workstream B (`NEW-5` Immutable Attempt Publication)  
**Branch:** `p2/p2-qc-stage2` (isolated from `main`; NOT merged into `main`)  
**Verified Code Commit:** `af62c2b` (`af62c2b...`, verified by [`Run 49138321026`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49138321026))  
**Date:** 2026-12-13  

---

## Executive Verdicts

| Scope | Verdict | Rationale |
|---|---|---|
| **Workstream A — V13 Durable Retry Scheduling** | **`BLOCKED`** *(Decision Gate Triggered)* | V13 structurally couples `lease_expires_at` and worker ownership (`worker_lease_token`, `worker_id`) in `chk_prediction_runs_lease_window` and `enforce_prediction_run_worker_fencing()`. Stopped Workstream A per Project Lead Decision Gate without modifying `V1`–`V13`, overloading ownership, substituting immediate retries, or enabling runtime retries (`PredictionRunEntity.maxAttempts` remains `1`). Delivered a standalone **`V14` `next_attempt_at` technical proposal** (§4) for separate Project Lead authorization. |
| **Workstream B — `NEW-5` Immutable Attempt Publication** | **`PASS WITH CONDITIONS`** | Implemented immutable attempt-specific canonical keys (`sessions/{sessionId}/runs/{runId}/published/{attemptCount}_{fencingGeneration}_{workerLeaseToken}.npz`) with `FOR UPDATE` fencing, key-match validation, and pre-existing artifact/run collision refusal. Passed **`116/116`** on `ubuntu-latest` PG19 Testcontainers (19 suites) and **`77/77`** on `windows-latest` (8 suites) in [`Run 49138321026`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49138321026) with `independent-code-reviewer` and `security-auditor` verdicts **`PASS WITH CONDITIONS`** (§5). |

---

## 1. Recorded Project Lead Decisions (2026-12-13)

1. **V13 Retry Scheduling Decision Gate:** Proceed with `InferenceRetryPolicy` qualification ONLY if V1–V13 can safely support PostgreSQL-authoritative durable delayed eligibility without retaining prior-worker `renewLease()` or ownership coupling; otherwise STOP Workstream A cleanly and prepare a `V14` `next_attempt_at` proposal (without creating a `V14` file, editing `V1`–`V13`, or substituting immediate retries).
2. **`NEW-5` Canonical Artifact Protocol:** Approve immutable attempt-specific canonical publication (`prediction_runs.output_npz_uri` updated to the committed attempt key), update internal consumers/reconciliation rules to resolve via `prediction_runs.output_npz_uri`, keep orphan reconciliation strictly read-only (zero auto-deletion), and preserve external REST, FastAPI, and `BlobStoragePort` contracts.
3. **Preserved Operational Guardrails:** Runtime `PredictionRunEntity.maxAttempts` stays `1`, P2-QD (heartbeat/outage recovery) and queue coalescing remain deferred, frozen M1–M6/SQE/Basic assets remain untouched, canonical `:5434` (`V12`) and local Stage 5 `:5435` (`V13`) remain untouched, and `p2/p2-qc-stage2` is NOT merged into `main`.

---

## 2. Workstream A Findings & Empirical V13 Decision Gate Proof

`P2QcStage2QualificationTest#workstreamADecisionGate_v13CouplingProhibitsSafeOwnershipFreeBackoffWithoutV14` verified on clean PostgreSQL `19.0` (`V1`–`V13` FORCE RLS):

1. **`chk_prediction_runs_lease_window` (`V13:290-308`) requires active ownership whenever `lease_expires_at` is set:**
   - Either `(worker_id, worker_lease_token, claimed_at, lease_expires_at, heartbeat_at)` are **all `NULL`**, or `worker_id`, `worker_lease_token`, `claimed_at`, and `lease_expires_at` are **all `NOT NULL`**.
   - Updating `worker_lease_token = NULL, worker_id = NULL, lease_expires_at = clock_timestamp() + 15s` under `ROLE_system_admin` (bypassing worker trigger, respecting RLS tenant scoping) fails with PostgreSQL **`SQLSTATE 23514`** (`CHECK` violation).
2. **`enforce_prediction_run_worker_fencing()` (`V13:359-563`) prevents releasing ownership while unexpired:**
   - `ROLE_system_worker` attempting to clear or reassign `worker_lease_token` / `worker_id` while `OLD.lease_expires_at >= clock_timestamp()` fails with **`SQLSTATE 42501`** (`Worker cannot reassign active lease ownership on prediction run`).
   - `ROLE_system_recovery` attempting to clear an unexpired leased run fails with **`SQLSTATE 42501`** (`Recovery cannot touch an unexpired leased prediction run`).
   - `P2_POLICY_DECISION_RECORD.md` §8 forbids using `ROLE_system_admin` elevation on retry paths.
3. **Prior-worker `renewLease()` remains permitted by `V13` on `QUEUED` retry backoff:**
   - Because the prior worker's `worker_lease_token` and `fencing_generation` remain active while `lease_expires_at` holds a future backoff timestamp, `DurableInferenceQueueService.renewLease()` on `QUEUED` succeeds (`P2QC_S2_OBS: workerTriggerSqlState=42501 chkSqlState=23514 renewedWhileQueued=true`).
   - Even adding Java-side `WHERE` predicates (such as `heartbeat_at IS NOT NULL`) would leave ownership/due-time semantically coupled in PostgreSQL and leave DB trigger `enforce_prediction_run_worker_fencing()` unfenced against prior-worker updates during the backoff window.

**Decision:** Workstream A STOPPED per the approved Decision Gate. Delayed backoff retries require the separately authorized `V14` `next_attempt_at` migration below.

---

## 3. Workstream B (`NEW-5`) Implementation Summary

1. **`DurableInferenceQueueService.ClaimedRunLease.canonicalOutputNpzKey()` (`DurableInferenceQueueService.java:71-75`):**
   - Changed canonical artifact key from fixed `sessions/{sessionId}/runs/{runId}.npz` to immutable attempt-specific `sessions/{sessionId}/runs/{runId}/published/{attemptCount}_{fencingGeneration}_{workerLeaseToken}.npz`.
2. **Fail-Closed Publication Guards (`DurableInferenceQueueService.java:419-468`):**
   - Enforces `stagingOutputNpzKey.equals(lease.stagingOutputNpzKey())`, `canonicalOutputNpzKey.equals(lease.canonicalOutputNpzKey())`, and `!canonicalOutputNpzKey.equals(stagingOutputNpzKey)`.
   - Acquires `FOR UPDATE` row lock under active `(worker_lease_token, fencing_generation, attempt_count, lease_expires_at, non-terminal)` guard.
   - Refuses publication (`StorageFailureException`) if `run.getOutputNpzKey() != null` or `blobStorage.exists(canonicalOutputNpzKey)` before invoking `blobStorage.promoteVerifiedBlob(...)`.
   - External REST DTOs (`ApiDtos.java`, `SessionController.java`), FastAPI (`schemas.py`, `inference_engine.py`, `main.py`), `BlobStoragePort`, and `LocalFilesystemBlobStorageAdapter` remain unchanged; `InferenceOrchestrationService.getRunTimeline()` already resolves `run.getOutputNpzKey()`.
3. **Internal Consumer & Reconciliation Updates:**
   - `M5Stage3BDurableQueueUnitTest.java`: updated canonical key assertion and added next-attempt key distinctness assertions (`3/3` PASS).
   - `M5Stage3CGpuLeaseIntegrationTest.java`: resolves `output_npz_uri` from `prediction_runs` instead of fixed `runs/{runId}.npz` (`6/6` PASS).
   - `M1C4EndToEndWorkflowIntegrationTest.java`: updated line `356` to resolve `run.getOutputNpzKey()` from `prediction_runs` (compiled in CI; not executed in CI because M1C4 requires local Python `.venv` and `I:\SOMNISENSE_ADVANCED_DATA`).
   - `ArtifactReconciliationDryRunQualificationTest.java`: updated `recognized()` to classify `sessions/{sid}/runs/{rid}/published/*.npz` alongside `attempts/*.npz` and legacy `runs/{rid}.npz`, and added read-only reconciliation test for aborted vs committed `/published/` artifacts (`8/8` PASS, zero deletion).
   - Retired obsolete `P2QcStage1QualificationTest.java` on `p2/p2-qc-stage2` (`rm` on Stage 2 branch only; preserved intact on `p2/p2-qc-stage1-qualification` @ `34b065d`), because its Stage 1 assertion expected overwrite at a fixed path.

---

## 4. Technical Proposal: Additive `V14` `next_attempt_at` Migration *(Not Implemented / Not Created)*

> **Status:** Proposal only. No `V14` SQL file was created; `V1`–`V13` checksums are verified unchanged (§6). Implementation requires explicit Project Lead authorization.

### 4.1 Schema & Index Changes (`prediction_runs`)
- Add `next_attempt_at TIMESTAMPTZ NULL` to `public.prediction_runs`.
- Add constraint: `ALTER TABLE public.prediction_runs ADD CONSTRAINT chk_prediction_runs_retry_eligibility CHECK (next_attempt_at IS NULL OR job_status = 'QUEUED');` (clears/NULLs `next_attempt_at` when active or terminal).
- Add supporting partial index for claim polling:
  `CREATE INDEX idx_prediction_runs_queued_claim_order ON public.prediction_runs (COALESCE(next_attempt_at, created_at), created_at, run_id) WHERE job_status = 'QUEUED';`

### 4.2 Trigger & Permission Updates (`enforce_prediction_run_worker_fencing`)
- Allow `ROLE_system_worker` holding valid `(worker_lease_token, fencing_generation)` on a non-terminal active run **strictly during retryable `handleRunExecutionFailure` transition to `QUEUED`** to clear ALL 5 lease ownership columns (`worker_id = NULL`, `worker_lease_token = NULL`, `claimed_at = NULL`, `lease_expires_at = NULL`, `heartbeat_at = NULL`) while setting `NEW.job_status = 'QUEUED'`, `NEW.error_code = :boundedCode`, and `NEW.next_attempt_at > pg_catalog.clock_timestamp()`.
- **Immediate ownership revocation:** Once cleared to `NULL`, `OLD.worker_lease_token` is `NULL`, immediately invalidating the prior worker's `(worker_lease_token, fencing_generation)` in PostgreSQL triggers against any stale `renewLease()`, `transitionStage()`, or `publishVerifiedResultAndComplete()` call.
- **`ROLE_system_recovery` (`recoverTenantRuns`):** Leaves `QUEUED` rows with `worker_lease_token IS NULL AND next_attempt_at > pg_catalog.clock_timestamp()` untouched (counted separately as delayed queued runs so startup recovery can schedule a bounded wakeup timer after `MIN(next_attempt_at) - clock_timestamp()`, preventing stalled backoff queues across restarts without a hot loop).

### 4.3 `DurableInferenceQueueService` Claim Query Update
- `hasClaimableQueuedRuns()` and `claimNextQueuedRun()` check:
  `AND (pr.next_attempt_at IS NULL OR pr.next_attempt_at <= pg_catalog.clock_timestamp())`
- `claimNextQueuedRun()` clears `next_attempt_at = NULL` when claiming and advancing `attempt_count + 1` and `fencing_generation + 1`.
- Activate `PredictionRunEntity.maxAttempts = 3` only after V14 + P2-QD readiness/heartbeat cancellation tests pass.

---

## 5. CI Execution History & Final Verified Test Counts

### Run Progression on `p2/p2-qc-stage2` (`lordsins000/somnisense-advanced`)

| Run | Commit | Ubuntu PG19 | Windows Unit/Storage | Outcome & Resolution |
|---|---|---:|---:|---|
| [`49136162273`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49136162273) | `6b2f2ff` | `115/116` (`1` fail) | Skipped (Maven zip hash mismatch) | Identified RLS filtering `MIG_USER` on SQLSTATE `23514` check + wrong Windows Maven SHA-512 in workflow. |
| [`49136513592`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49136513592) | `b83ae16` | `115/116` (`1` fail) | `8/9` suites (`1` fail) | SQLSTATE `42501` check expected `"42501"` text inside Spring wrapper; Windows `FilesystemBlobStorageContractTest` needed `JAVA_TOOL_OPTIONS=-Djava.io.tmpdir=$RUNNER_TEMP`. |
| [`49136919120`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49136919120) | `6253e66` | **`116/116` PASS** | `77/77` (`8` suites PASS) + `AtomicFilesystemPromotionTest` **`1` error (`2/3`)** | Windows reproduced known **`P0-02`** NTFS sharing lock error on concurrent reader vs `REPLACE_EXISTING` target in `AtomicFilesystemPromotionTest`. |
| [`49137313343`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49137313343) | `645614b` | **`116/116` PASS** | **`77/77` PASS** (`8` suites) | Scoped Windows job to Windows-compatible suites while preserving `AtomicFilesystemPromotionTest` (`3/3`) on Ubuntu. |
| **[`49138321026`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49138321026)** | **`af62c2b`** *(Final Code)* | **`116/116` PASS** (`19` suites) | **`77/77` PASS** (`8` suites) | Applied all review remediations (`stagingOutputNpzKey` check, child `try/finally`, retired Stage 1 test on Stage 2 branch, stripped/scrubbed Windows XMLs). **Authoritative PASS.** |

### Final Per-Suite Surefire Counts (`Run 49138321026`, Temurin `25.0.5.1+2`, Maven `3.9.16`)

Downloaded sanitized artifacts: `backend/target/p2-qc-stage2-artifacts-49138321026/` (`p2-qc-stage2-ubuntu/`, `p2-qc-stage2-windows/` — `0` unsanitized XMLs).

| Suite | Ubuntu PG19 (`Tests / Pass / Fail / Err / Skip`) | Windows (`Tests / Pass / Fail / Err / Skip`) |
|---|---:|---:|
| `P2QcStage2QualificationTest` | `10 / 10 / 0 / 0 / 0` | — |
| `M5Stage3BDurableQueueIntegrationTest` | `3 / 3 / 0 / 0 / 0` | — |
| `M5Stage3CGpuLeaseIntegrationTest` | `6 / 6 / 0 / 0 / 0` | — |
| `M5V13DatabaseMigrationTest` | `3 / 3 / 0 / 0 / 0` | — |
| `M3CV12RlsDatabaseMigrationTest` | `6 / 6 / 0 / 0 / 0` | — |
| `M3CPoolSizeOneRlsIntegrationTest` | `1 / 1 / 0 / 0 / 0` | — |
| `M3CRlsSpringIntegrationTest` | `3 / 3 / 0 / 0 / 0` | — |
| `M4AdminGovernanceIntegrationTest` | `2 / 2 / 0 / 0 / 0` | — |
| `M5PatientPortalBackendIntegrationTest` | `1 / 1 / 0 / 0 / 0` | — |
| `M5PatientPortalPoolSizeOneIntegrationTest` | `1 / 1 / 0 / 0 / 0` | — |
| `AtomicFilesystemPromotionTest` | `3 / 3 / 0 / 0 / 0` | *(Run `49136919120`: `1` `P0-02` NTFS error)* |
| `FilesystemBlobStorageContractTest` | `5 / 5 / 0 / 0 / 0` | `5 / 5 / 0 / 0 / 0` |
| `ArtifactReconciliationDryRunQualificationTest` | `8 / 8 / 0 / 0 / 0` | `8 / 8 / 0 / 0 / 0` |
| `M5Stage3BDurableQueueUnitTest` | `3 / 3 / 0 / 0 / 0` | `3 / 3 / 0 / 0 / 0` |
| `M5Stage3CGpuLeaseUnitTest` | `4 / 4 / 0 / 0 / 0` | `4 / 4 / 0 / 0 / 0` |
| `InferenceRetryPolicyTest` | `34 / 34 / 0 / 0 / 0` | `34 / 34 / 0 / 0 / 0` |
| `M4ProvisioningValidationUnitTest` | `1 / 1 / 0 / 0 / 0` | `1 / 1 / 0 / 0 / 0` |
| `SecurityConfigFailClosedTest` | `6 / 6 / 0 / 0 / 0` | `6 / 6 / 0 / 0 / 0` |
| `DatabaseStartupSafetyTest` | `16 / 16 / 0 / 0 / 0` | `16 / 16 / 0 / 0 / 0` |
| **Total** | **`116 / 116 / 0 / 0 / 0`** | **`77 / 77 / 0 / 0 / 0`** |

### Key Runtime Telemetry (`P2QC_S2_OBS` from `lifecycle-sanitized.txt`)
- `workstreamADecisionGate`: `workerTriggerSqlState=42501`, `chkSqlState=23514`, `renewedWhileQueued=true`
- `realChildProcessKillQueued`: `childExitCode=137` (`SIGKILL` via `Process.destroyForcibly`), committed `/published/2_2_<token>.npz`
- `postPromotionNoOverwrite`: orphan `/published/1_1_<token>.npz` preserved untouched while committed run wrote disjoint `/published/...npz`
- `realChildProcessKillMidInference`: `childExitCode=137` (`SIGKILL`), run failed safely (`WORKER_LEASE_EXPIRED`), zero `/published/` file created, `/attempts/1_1_<token>.npz` preserved read-only

---

## 6. Migration Checksum Verification (`V1`–`V13`)

Verified in CI (`migration-sha256.txt` from `Run 49138321026`, exact LF SHA-256 parity with P1/Stage 1 baseline):
- `V12__rls_context_helpers_and_policies.sql`: `c12d1905c14051a5ac39fb2277fd4744bd155c61259e2771c28410e71dc8d2c0`
- `V13__m5_patient_consent_durable_queue_and_gpu_leases.sql`: `27b8939ebeb13483553eb55171c9569bf3aaa49cd01ba9e0ecc1eeceeba28b40`
- `V1`–`V11`: all unchanged. Neither canonical `:5434` (`V12`) nor Stage 5 `:5435` (`V13`) was touched.

---

## 7. Independent Reviews & Remaining Conditions / Limitations

- **Independent Code Review (`03cb28fe`):** Reviewed through `645614b` -> `PASS WITH CONDITIONS`. Raised W1 (retire Stage 1 overwrite test before unfiltered `mvn test` — fixed in `af62c2b` and re-verified in `Run 49138321026`), W2 (`P0-02` Windows `AtomicFilesystemPromotionTest` remains open for P5), N1 (`M1C4` updated/compiled but unexecuted in CI without local Python/`I:\`), and N2 (`stagingOutputNpzKey` validation + test cleanups — fixed in `af62c2b`).
- **Security Audit (`4610177d`):** Reviewed through `645614b` -> `PASS WITH CONDITIONS`. Raised Finding 1 (sanitize Windows Surefire XMLs — fixed in `af62c2b` and verified `UNSANITIZED_XMLS=0` in `Run 49138321026`), Finding 2 (`stagingOutputNpzKey` lease match — fixed in `af62c2b`), Finding 3 (`LocalFilesystemBlobStorageAdapter.promoteVerifiedBlob` preserves `BlobStoragePort` `REPLACE_EXISTING` with theoretical out-of-band OS-writer TOCTOU only under shared storage-root write access), and doc-sync note on `M6_A_ARTIFACT_RECONCILIATION_DESIGN.md`.
- **Simulation / Durability Boundaries:** Post-promotion exception, `BEFORE UPDATE` flush failure, `DEFERRABLE INITIALLY DEFERRED` commit failure, and post-commit response loss use in-process/DB-trigger simulation. Child-process `SIGKILL` tests use `P2QcChildWorkerCrashHelper` (direct JDBC under `FORCE RLS` + `ROLE_system_worker`) rather than a second full Spring Boot JVM. No `fsync` / `FileChannel.force` / power-loss durability is provided or claimed.
- **Next Required Approval Gate:** Project Lead review and explicit authorization of either the **`V14` `next_attempt_at` migration proposal (§4)** or keeping delayed retry disabled (`maxAttempts = 1`) before progressing to **P2-QD** (heartbeat loss / startup recovery hardening) and P5 consolidated CI.
