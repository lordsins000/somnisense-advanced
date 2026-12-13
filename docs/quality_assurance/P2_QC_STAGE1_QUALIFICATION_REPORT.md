# P2-QC Stage 1 Qualification Report

**Project:** SOMNISENSE ADVANCED  
**Stage:** P2-QC Stage 1 technical qualification  
**Status:** `BLOCKED` — qualification tests have not executed.  
**Scope:** Test-only V13 scheduling and P0 NEW-5 publication-boundary qualification. No production implementation is authorized by this stage.

## Executive result

Source inspection confirms that V13 stores a worker lease expiry, attempt counter, and fencing generation, but has no dedicated retry `not_before` field. The existing retry transition makes a retry immediately claimable by setting `lease_expires_at = claimed_at`. A future lease expiry can gate the existing claim query, but it retains the prior worker token and remains renewable while the run is `QUEUED`; this overloads ownership and due-time semantics. V13 reuse is therefore **not qualified as safe** by source evidence.

The publication method promotes a verified staged file before flushing the completed run and committing PostgreSQL state. Those operations do not share a transaction. A failure after promotion can leave the new canonical file visible while the database still describes an unfinished run; replacing an existing per-run canonical key can also lose the prior bytes. This is a confirmed cross-resource consistency window, not evidence of corruption in a particular run.

The new qualification test class and manual-only workflow are prepared. Local Testcontainers execution was unavailable because the Docker API named pipe denied access. GitHub publication/dispatch could not proceed because the execution environment reports the `lordsins000` CLI token invalid and blocks API network access. The focused Maven test-compilation attempt was also blocked by the existing cached SLF4J JAR access exception. **No qualification test ran; no V13 or publication scenario is marked passed.**

## Environment and evidence status

| Check | Evidence | Result |
|---|---|---|
| Workstation Docker availability | `docker info --format '{{.ServerVersion}} {{.OperatingSystem}}'` | Docker API unavailable: permission denied connecting to `npipe:////./pipe/docker_engine`. No container was started. |
| GitHub CLI identity | `gh auth status` | `lordsins000` token reported invalid. |
| GitHub API reachability | `gh api user --jq .login`; `gh repo view lordsins000/somnisense-advanced ...` | Blocked by execution-environment network policy (`connectex` to `api.github.com`). No remote workflow was dispatched. |
| Local test compilation | Cached Maven 3.9.16, Java 25; see command below | Initial syntax error in the new test was corrected. The subsequent compile stopped at `Fatal error compiling` for `<user-profile>\.m2\repository\org\slf4j\jul-to-slf4j\2.0.20\jul-to-slf4j-2.0.20.jar`. Compilation is not verified. |
| Test execution | No Surefire output | **0 tests executed.** No PostgreSQL project database was accessed. |

The repository origin was read as `https://github.com/lordsins000/somnisense-advanced.git`; current branch was `p2/p2-qb-verification`. No branch was created, no files were staged/committed/pushed, and no workflow was dispatched. The existing working-tree modifications and untracked files were preserved. Docker and GitHub blocks prevent authoritative execution under this stage’s approved test design.

## Workstream A — V13 durable retry scheduling

### Verified implementation behavior

- `PredictionRunEntity` and V13 carry `attempt_count`, `max_attempts`, `worker_id`, `worker_lease_token`, `claimed_at`, `lease_expires_at`, `heartbeat_at`, and `fencing_generation`. V13 constrains a claimed row to have its lease identity and a lease expiry no earlier than `claimed_at`; it does not define retry due-time separately.
- `DurableInferenceQueueService.claimNextQueuedRun()` filters `QUEUED` rows by attempt bound and either no token or `lease_expires_at < pg_catalog.clock_timestamp()`, then uses `FOR UPDATE SKIP LOCKED`, increments attempt count and fencing generation, and replaces the worker token.
- `handleRunExecutionFailure()` requeues eligible work with `lease_expires_at = claimed_at`, so current source behavior is immediate eligibility, not durable backoff.
- `renewLease()` accepts `QUEUED` among its statuses. A future expiry retained on a retryable queued row can therefore be extended by a worker heartbeat using the same token.
- `recoverTenantRuns()` clears an expired queued lease and leaves a retryable row `QUEUED`; it also terminally fails exhausted or in-flight expired rows. Repeated recovery is row-state idempotent in these SQL transitions, but audit behavior has not been qualified here.
- V13’s trigger allows claims/reclaims to increment attempts and fencing generation, and rejects reclaim until the prior expiry is past. Database time is already used in claim, recovery, and lease comparisons.

References: `backend/src/main/java/com/somnisense/advanced/domain/PredictionRunEntity.java`; `backend/src/main/java/com/somnisense/advanced/service/DurableInferenceQueueService.java` (`claimNextQueuedRun`, `renewLease`, `handleRunExecutionFailure`, `recoverTenantRuns`); `backend/src/main/resources/db/migration/V13__m5_patient_consent_durable_queue_and_gpu_leases.sql` (lease/attempt constraints and prediction-run trigger).

### Qualification harness prepared

`backend/src/test/java/com/somnisense/advanced/P2QcStage1QualificationTest.java` contains seven Testcontainers tests using PostgreSQL `19.0-alpine3.23`, a dynamically mapped container port/JDBC URL, V1–V13 Flyway initialization, synthetic tenant/run records, and a JUnit temporary filesystem root. It does not reference `:5434` or `:5435`, mount a persistent database volume, or start another backend JVM.

The V13 test exercises candidate expiry reuse, pre-due non-claimability, PostgreSQL-clock expiry, repeat recovery, concurrent claimers and fencing. It also deliberately renews the retained worker lease after requeue to characterize whether a heartbeat can move the proposed due time. These are test assertions, **not execution results**. A future-expiry row is manually constructed with test SQL because production retry scheduling must remain unchanged during Stage 1.

### Decision

**Do not activate delayed retry by repurposing `lease_expires_at` yet.** The field is technically capable of gating the existing claim predicate when populated with a future value, and the expiry/recovery machinery can make it claimable later. But the future value also means the row remains owned by its prior worker identity; the current renewal path can extend it. The qualification must run in isolated CI and its heartbeat result must be reviewed before deciding whether a narrowly scoped V13 design is viable.

Until qualified, the safest V13-compatible operational policy is immediate bounded retry only for positively safe transient failures, while keeping `maxAttempts=1` in production. If a durable delayed schedule cannot be represented without ambiguous lease ownership, a dedicated V14 field is the clearest alternative but remains unapproved. An in-memory timer is not restart durable.

## Workstream B — P0 NEW-5 publication consistency

### Verified transaction boundary

`DurableInferenceQueueService.publishVerifiedResultAndComplete()` runs its database work in a transaction, binds worker fencing, checks the active run/attempt and locks the session, verifies/promotes the staged artifact through `BlobStoragePort`, then writes event/result/session/audit state and flushes entities. Filesystem promotion is an external operation and is not enlisted in the PostgreSQL transaction.

The staging key is attempt-specific (`sessions/{session}/runs/{run}/attempts/{attempt}_{generation}_{token}.npz`), but the canonical key is shared by attempts (`sessions/{session}/runs/{run}.npz`). Consequently:

1. A failure before promotion should leave database state and old canonical bytes intact and retain the verified staging object for diagnosis/recovery.
2. A failure immediately after successful promotion, during database flush, or at database commit can roll back the database while leaving the promoted bytes visible.
3. If a previous canonical object existed, successful file replacement followed by DB rollback can leave the prior DB reference associated with changed bytes; compensation is not implemented in this method.
4. A stale worker is checked before promotion and is fenced from publishing after a newer claim, but this does not close the crash window after a valid promotion.
5. A caller that loses its response after the transaction commits should observe a completed DB row and canonical bytes on retry/read; this is an idempotency question for the API layer, not atomicity between resources.

References: `DurableInferenceQueueService.java` (`ClaimedRunLease` key methods and `publishVerifiedResultAndComplete()`); `BlobStoragePort.java`; `LocalFilesystemBlobStorageAdapter.java` (`promoteVerifiedBlob()`); `PredictionRunEntity.java` result fields; V13 fencing trigger. The current storage adapter verifies SHA-256 and atomically promotes on the supported filesystem path, but does not create a cross-resource transaction or guarantee fsync/crash durability.

### Failure-injection harness prepared

The same test class includes seven total tests covering before-promotion integrity rejection, injected exception immediately after promotion, database flush trigger failure, deferred commit trigger failure, stale-worker fencing, repeated recovery/publication, and simulated response loss after commit. Each publication scenario asserts database status and bytes read back from the synthetic filesystem. The flush/commit triggers are test-only objects created in the disposable container and removed in `finally`; no migration is changed. The “interruption” case is modeled by an exception immediately after the filesystem move, not by forcibly terminating a JVM or host process. No such test executed in this environment.

### Protocol recommendation and V14 implications

Do not describe promotion plus DB commit as atomic. Stage 2 should compare:

- **V13-only guarded compensation:** preserve prior canonical bytes before replacement, record enough intent using existing fields, and prove recovery/compensation is fenced and idempotent. A process crash between any two steps must be explicitly covered. Source inspection has not established that existing fields safely express intent or preserve a prior canonical object.
- **Immutable attempt-specific publication:** promote to a unique immutable attempt key and commit the database pointer only after hash verification. A crash can leave an unreferenced object but cannot overwrite a previous attempt’s bytes; a read-only reconciliation process can identify candidates. It still needs a deliberate recovery policy and does not create filesystem fsync guarantees.
- **Dedicated V14 publication-intent state:** clearest durable state machine if V13 fields cannot represent intent and recovery safely. This needs a separate migration proposal and approval; it is not authorized here.

Prefer the immutable attempt-specific approach if it preserves all external storage/API contracts. Do not automatically delete an orphan or ambiguous artifact. Reconciliation must remain dry-run/read-only by default, verify ownership and database references, check active jobs/leases and grace periods, record an audit trail, and offer recovery before any separately approved deletion.

## Test command and count

Configured manual CI command:

```bash
mvn --batch-mode --no-transfer-progress \
  '-Dsurefire.reportNameSuffix=p2qc-stage1' \
  '-Dtest=P2QcStage1QualificationTest' \
  -f backend/pom.xml test
```

Expected class count is **7 tests**, based on the seven `@Test` methods. This is a test inventory, not a result. The command is configured in `.github/workflows/p2-qc-stage1-qualification.yml`, which has only `workflow_dispatch` and runs one Ubuntu job; it captures sanitized Surefire XML and summary, uses Testcontainers-managed ephemeral PostgreSQL, and does not deploy or publish artifacts other than the short-retention sanitized evidence artifact.

Local compile-only diagnostic command:

```powershell
& '<user-profile>\.m2\wrapper\dists\apache-maven-3.9.16\...\bin\mvn.cmd' --batch-mode --offline '-Dmaven.repo.local=<user-profile>\.m2\repository' -f backend/pom.xml -DskipTests test-compile
```

After one test-source syntax correction, the compiler stopped on `Fatal error compiling` at the cached `jul-to-slf4j-2.0.20.jar`. No test class ran and no Surefire XML was generated. No cache repair or dependency download was attempted.

## Remaining risks and prerequisites

1. **CI execution blocker:** restore valid GitHub CLI authentication and enable API access for this environment, or have the project lead manually publish/dispatch the dedicated branch workflow. No branch, commit, or dispatch occurred.
2. **V13 decision:** the expiry field can be a due-time gate, but the prior lease identity and renewal behavior must be resolved; no V13 strategy is accepted yet.
3. **NEW-5:** failure injection must confirm the documented orphan/overwrite windows on actual PostgreSQL 19 + filesystem bytes. A safe recovery/publication protocol must be selected before runtime attempts increase.
4. **Process-crash scope:** current harness models exceptions and transaction rollback; true forced process termination and physical power-loss/fsync durability remain outside this test and cannot be claimed.
5. **Recovery:** current startup recovery fails expired in-flight work rather than resuming a publication intent. A read-only artifact reconciliation design is not a durable publication recovery protocol.
6. **V14:** no migration is added or approved. Determine V13 sufficiency from the executed failure-injection results before proposing V14.

## Recommended P2-QC Stage 2 scope and Project Lead decisions

Stage 2 should, in order: (1) run this class on isolated Ubuntu Testcontainers CI and review every Surefire row/log; (2) decide either safe immediate bounded retries under V13 or what additional persisted due-time state is needed; (3) select immutable attempt-specific publication versus a fenced intent/compensation protocol; (4) implement only the selected NEW-5 protocol after separate approval; (5) repeat the full failure matrix, including process termination boundaries, before enabling any runtime retry; and (6) keep `maxAttempts=1` until independent review and acceptance.

Project Lead approval is required for the V13 schedule-versus-immediate-retry choice, publication protocol, whether a V14 proposal is warranted, and the point at which runtime attempts may be raised above one. P2-QD heartbeat/recovery implementation and queue dispatch coalescing remain outside this stage.

**Final verdict: `BLOCKED`.** Qualification evidence and CI execution are unavailable; no scenario is passed or approved for production implementation.
