# P2-QC Stage 1 Qualification Report

**Project:** SOMNISENSE ADVANCED  
**Stage:** P2-QC Stage 1 technical qualification  
**Status:** **`QUALIFIED WITH CONDITIONS`** — `P2QcStage1QualificationTest` compiled and passed **`7/7`** on isolated GitHub Actions Ubuntu PostgreSQL 19 Testcontainers ([`Run 49133789617`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49133789617), commit `6a6655f366b0df15d002a31099157c3e7dea30d6`). Production implementation, `V14`, runtime retries (`maxAttempts=1`), and P2-QD remain unauthorized.  
**Scope:** Test-only V13 scheduling and P0 NEW-5 publication-boundary qualification. No production implementation is authorized by this stage.

## Executive result

1. **GitHub access & publication resolved:** Using the authenticated `lordsins000` `gh` CLI session (`repo`, `workflow` scopes), `.github/workflows/p2-qc-stage1-qualification.yml` was registered on `main` (`1cc259c`, manual `workflow_dispatch` only) while keeping qualification code and documentation isolated on dedicated branch `p2/p2-qc-stage1-qualification` without merging into `main`.
2. **CI Attempt 1 diagnosis & harness fix:** Initial dispatch [`Run 49133438231`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49133438231) (`9dfe8e1f2cad433184a4fcf414776e911a4d65be`) compiled cleanly but failed `0/7` (`7` errors) on V1 constraint `patients_patient_pseudonym_check` (`^ADV_[A-Z]+_[0-9]{4,}$`). Fixing the synthetic pseudonym generator (`ADV_PQC_50001+`), aligning `expireLease()` to `V13` constraint `lease_expires_at >= claimed_at` (`lease_expires_at = claimed_at` + database expiry poll), and adding sanitized `P2QC_OBS` telemetry without altering assertions produced commit `6a6655f366b0df15d002a31099157c3e7dea30d6`.
3. **CI Attempt 2 (`Run 49133789617`) passed `7/7`:** On `ubuntu-latest` (Temurin `25.0.5.1+2`, SHA-512 verified Apache Maven `3.9.16`), `94` main + `31` test source files compiled cleanly, `postgres:19.0-alpine3.23` (`f728bad712f9...`) started on a dynamic port with `testcontainers/ryuk:0.14.0`, Flyway applied `V1`–`V13` in `0.439s`, and **`P2QcStage1QualificationTest` passed `7/7` (`0` failures, `0` errors, `0` skipped, `27.019 s`)**.
4. **Empirical findings:**
   - **Workstream A (V13):** Future `lease_expires_at` gated premature worker claims and preserved queued state across recovery until DB-clock expiry (`recoveredExpiredQueued=1`, single concurrent reclaim winner with `finalGeneration=2`), **but retained `first.workerLeaseToken()` and allowed `renewLease()` (`renewedExpiryAfterInitial=true`) while `QUEUED`**, confirming ownership/due-time coupling.
   - **Workstream B (P0 NEW-5):** Post-promotion exception, DB flush failure (`BEFORE UPDATE`), and deferred commit failure (`CONSTRAINT TRIGGER ... DEFERRABLE INITIALLY DEFERRED`) all rolled PostgreSQL back to `POSTPROCESSING` while leaving promoted/overwritten canonical bytes on disk. Immutable attempt-specific publication can preserve external REST/FastAPI/storage contracts if canonical keys are read from `prediction_runs.output_npz_uri`.

## Environment, CI runs, and evidence status

| Item | Evidence | Result |
|---|---|---|
| GitHub CLI identity | `gh auth status` (`lordsins000`, `repo` + `workflow` scopes; tokens masked) | **PASS** (earlier failure was sandbox-specific) |
| Repository & branches | `lordsins000/somnisense-advanced` (`PRIVATE`): `main` @ `1cc259c` (workflow registration only), `p2/p2-qc-stage1-qualification` @ `6a6655f366b0df15d002a31099157c3e7dea30d6` (not merged into `main`) | **PASS** |
| Attempt 1 | [`Run 49133438231`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49133438231) (`9dfe8e1f2cad433184a4fcf414776e911a4d65be`) | `failure` (`0/7` passed, `7` errors — `patients_patient_pseudonym_check` in harness seed) |
| Attempt 2 | [`Run 49133789617`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49133789617), Job [`151142787950`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49133789617/job/151142787950) (`6a6655f366b0df15d002a31099157c3e7dea30d6`) | **`success`** — Compile `PASS` (`94` main + `31` test), **`7/7` PASS** (`0` fail/err/skip) |
| Toolchain & OS | `ubuntu-latest` (`Linux 7.0.0-1020-azure`, `amd64`), Eclipse Adoptium `Temurin-25.0.5.1+2`, Apache Maven `3.9.16` (SHA-512 verified) | Captured in `tool-versions.txt` |
| Container & Flyway lifecycle | `testcontainers/ryuk:0.14.0` (`RyukResourceReaper`), `postgres:19.0-alpine3.23` (`f728bad712f9...`, started in `PT5.49401579S`, dynamic JDBC URL `jdbc:[REDACTED]`), Flyway `V1`–`V13` applied in `0.439s`, `@AfterAll postgres.stop()` | `77` sanitized lifecycle lines captured in `testcontainers-lifecycle-sanitized.txt` |
| Downloaded artifacts | `backend/target/p2-qc-stage1-artifacts-49133789617/p2-qc-stage1-qualification/` (`summary.md`, `tool-versions.txt`, `p2qc-stage1-compile-and-test.txt`, `testcontainers-lifecycle-sanitized.txt`, `surefire/TEST-com.somnisense.advanced.P2QcStage1QualificationTest-p2qc-stage1.xml`) | Preserved locally under ignored `backend/target/` |
| Shared databases | Canonical `:5434` (`V12`) and local Stage 5 `:5435` (`V13`) | Untouched; zero connections |

*(Historical note: prior offline local Maven compilation attempts stopped at `Fatal error compiling` for `<user-profile>\.m2\repository\org\slf4j\jul-to-slf4j\2.0.20\jul-to-slf4j-2.0.20.jar`; superseded by clean GitHub Actions `Run 49133789617`.)*

## Observed test counts, DB states, and filesystem hashes (`Run 49133789617`)

Executed command on `ubuntu-latest`:

```bash
mvn --batch-mode --no-transfer-progress \
  '-Dsurefire.reportNameSuffix=p2qc-stage1' \
  '-Dtest=P2QcStage1QualificationTest' \
  -f backend/pom.xml test
```

Exact Surefire result: **`Tests run: 7, Failures: 0, Errors: 0, Skipped: 0`** (`Time elapsed: 27.019 s`).

| Test Method (`P2QcStage1QualificationTest`) | Duration (s) | Observed DB State & Injected Failure Behavior (`P2QC_OBS`) | Observed Filesystem Bytes & SHA-256 |
|---|---:|---|---|
| `v13LeaseExpiryCanPersistAsDelayedQueuedEligibilityButStillRepresentsWorkerOwnership` | 1.160 | Pre-due claim/recovery blocked; `renewLease` succeeded (`renewedExpiryAfterInitial=true`); after expiry recovery (`recoveredExpiredQueued=1`), 2 concurrent workers yielded 1 reclaim (`state=QUEUED`, `attemptCount=2`, `finalGeneration=2`) | Synthetic run only; no canonical blob written |
| `failedPromotionBeforeCanonicalMovePreservesExistingCanonicalBytesAndDatabaseState` | 0.046 | Promotion hash check failed before move; DB remained `POSTPROCESSING` | Prior canonical `22` B (`d6f440be857897c0a5d30068fc0f77fc0256669239b7dbe2ba8c2ec6bbd215ba`) and staged `18` B (`ba452cd9ddac5b70879c721d3b7fc31b52f4d75340dd690d001699967841531d`) intact |
| `exceptionImmediatelyAfterPromotionLeavesCanonicalOrphanAndRollsBackDatabase` | 0.047 | Injected `P2QC_TEST_AFTER_PROMOTION` rolled DB back to `POSTPROCESSING` | Promoted `19` B (`ae0cb55f281ab8bf9750c800bb22b654bd7a8f03051297a15c5417f730100811`) overwrote prior canonical (`d6f440be...`); `stagingExists=false` |
| `databaseFlushFailureAfterPromotionLeavesCanonicalOrphan` | 0.138 | `BEFORE UPDATE` trigger failure rolled DB back to `POSTPROCESSING` | Orphaned canonical `21` B (`fc5103747efd22fae513cfca11e421ac1edfedd9b70253d905dc990e2e3f8205`) left on disk |
| `deferredCommitFailureAfterPromotionLeavesCanonicalOrphan` | 0.109 | `DEFERRABLE INITIALLY DEFERRED` commit trigger failure rolled DB back to `POSTPROCESSING` | Orphaned canonical `22` B (`f2827a9b9075763a087b26477d8af3d94ebb19687dfdd52b5d2325ec1c4df4f6`) left on disk |
| `staleWorkerCannotPublishAndRepeatedRecoveryDoesNotAlterCommittedArtifact` | 0.090 | Old worker rejected (`StaleWorkerLeaseException`); current worker committed (`state=COMPLETED`, `attemptCount=2`); 2 recovery calls and post-completion publish left state unchanged | Canonical untouched: `16` B (`236301f8cec9e21e7bcefa18b077941290c8ea92c007c181945b378289f913e5`) |
| `simulatedLostResponseAfterCommitLeavesConsistentCommittedState` | 0.871 | Post-commit `SimulatedResponseLoss` left DB `COMPLETED` (`attemptCount=1`) | Canonical intact: `25` B (`075a2e8591b561ffa382c85573d73b333e315c4f6c5508cb3de897a2a835713b`); `stagingExists=false` |

## Independent assessment (Workstreams A, B, C)

### A. V13 retry scheduling and ownership semantics

Experimentally verified on PostgreSQL `19.0` (`V1`–`V13`) that `lease_expires_at` can mechanically delay `claimNextQueuedRun()` and prevent premature `recoverTenantRuns()` clearing while in the future, then converge to a single reclaim winner (`finalGeneration=2`). However, **repurposing `lease_expires_at` alone is NOT qualified as safe** because the requeued `QUEUED` row retains `first.workerLeaseToken()` and `renewLease()` continues to accept `QUEUED`, allowing a prior worker/heartbeat to push back the due time (`renewedExpiryAfterInitial=true`). Stage 2 must explicitly choose among: (1) immediate bounded V13 retries for verified pre-execution transient failures, (2) a constrained V13 design that revokes `QUEUED` renewal or clears ownership cleanly without breaking V13 triggers, or (3) a separately authorized `V14` `next_attempt_at` column. Runtime `maxAttempts` remains **`1`**.

### B. NEW-5 publication consistency and recovery

Confirmed empirically across three fault boundaries (`exceptionImmediatelyAfterPromotion`, `databaseFlushFailureAfterPromotion`, `deferredCommitFailureAfterPromotion`): because filesystem promotion precedes PostgreSQL commit outside a shared transaction, failures between promotion and commit leave PostgreSQL in `POSTPROCESSING` while writing or overwriting canonical `.npz` bytes on disk. Stage 2 must adopt a safe publication/compensation or immutable-attempt protocol before raising `maxAttempts` above `1`.

### C. Immutable attempt-specific publication vs external storage/API contracts

Direct inspection of `backend/src/main` (`web/`, `service/`, `PredictionRunEntity`, `V1`/`V3`/`V8`/`V13`) and `inference_service/somnisense_inference` confirms:
- Public REST DTOs and controllers (`backend/src/main/java/com/somnisense/advanced/web/`) do **not** expose `outputNpzUri` or filesystem storage keys.
- FastAPI `inference_engine.py` / `schemas.py` already accept and write whichever safe contained relative `.npz` path Spring provides in `output_npz_uri`.
- `V1`/`V3` schema constraints on `prediction_runs.output_npz_uri` validate any safe contained `.npz` key without `..` or scheme/drive prefixes (`V8`/`V13` keep committed runs immutable).

Therefore, **immutable attempt-specific canonical publication** (for example `sessions/{sessionId}/runs/{runId}/published/{attempt}_{generation}_{token}.npz`, pointed to by `prediction_runs.output_npz_uri`) **preserves external REST, FastAPI, and `BlobStoragePort` contracts** while eliminating overwrite/corruption of a prior attempt's committed bytes. Any internal consumer, reconciliation rule, or test assuming the fixed `sessions/{sessionId}/runs/{runId}.npz` key shape must resolve via `prediction_runs.output_npz_uri`, and unreferenced orphan attempt blobs from aborted runs must still be handled under read-only reconciliation rules (never automatic deletion).

## Important test limitations

- Tests 3–5 simulate interruption immediately after promotion using an injected Java exception (`PromotionFaultControl`) and PostgreSQL `BEFORE UPDATE` / `DEFERRABLE INITIALLY DEFERRED` test triggers. **This does NOT prove behavior under OS-level `SIGKILL` process termination, JVM abrupt crash, physical power loss, kernel/page-cache crash behavior, or POSIX `fsync` durability.**
- No production code was altered, retries remain inactive (`maxAttempts=1`), `V1`–`V13` remain frozen, no `V14` migration was added, and P2-QD remains untouched.

## Recommended P2-QC Stage 2 scope and Project Lead decisions

1. **Project Lead decision on V13 scheduling:** Select V13-only immediate bounded transient retry vs `QUEUED`-safe due-time isolation vs separately proposed/authorized `V14` `next_attempt_at`.
2. **Project Lead decision on NEW-5 protocol:** Approve immutable attempt-specific canonical publication (updating internal canonical key derivation/reconciliation inventory accordingly) before enabling `maxAttempts > 1`.
3. **Stage 2 verification scope:** Execute the selected design in isolated PostgreSQL 19 Testcontainers CI, include explicit interrupted-worker/orphan recovery tests, update reconciliation tests, and obtain independent review before activating runtime retries (`maxAttempts > 1`).

**Final verdict:** **`QUALIFIED WITH CONDITIONS`** — Stage 1 qualification harness executed and passed (`7/7`) in isolated PostgreSQL 19 CI (`Run 49133789617`); empirical V13 ownership-coupling and NEW-5 post-promotion orphan/overwrite findings plus the crash/fsync simulation boundary constrain progression to Stage 2 pending Project Lead decisions above.
