# P2 Queue Durability Implementation and Acceptance Plan

**Status:** P1 is formally `CLOSED`. The P2-QA policy baseline is approved. P2-QB is **COMPLETE (`PASS`)** following clean GitHub Actions verification ([`Run 49130157795`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49130157795), commit `2e8c275865e7bb2e938e9c5088b76efd206003ee`, `41/41` Windows + `41/41` Ubuntu). P2-QC Stage 1 qualification is **`QUALIFIED WITH CONDITIONS`** ([`Run 49133789617`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49133789617), `7/7` PASS on `6a6655f366b0df15d002a31099157c3e7dea30d6`); P2-QC production implementation and P2-QD remain unauthorized. See `P2_QC_STAGE1_QUALIFICATION_REPORT.md`.  
**Compatibility boundary:** preserve M1–M6 accepted behavior, `BlobStoragePort`, V1–V13, queue API contracts, tenant RLS, and GPU fencing. Canonical PostgreSQL remains V12 at `:5434`; ordinary M5/M6 runtime uses isolated `:5435` with Flyway disabled. No migration is assumed in scope.

## Evidence baseline (verified source behavior)

- `PredictionRunEntity` initializes `attemptCount=0`, `maxAttempts=1` (`backend/src/main/java/com/somnisense/advanced/domain/PredictionRunEntity.java`, fields near lines 126–129). `DurableInferenceQueueService.handleRunExecutionFailure` retries only when failure is classified transient and `attemptCount < maxAttempts` (near lines 517–518). Therefore the default permits no retry after a claimed attempt.
- `InferenceRetryPolicy` classifies with execution-phase context and cause-chain inspection: verified pre-execution failures are transient, known invalid/integrity/auth/configuration/model/fencing failures are permanent, and unknown 5xx, post-dispatch timeouts, database failures and uncertain ownership are ambiguous. Verified inference 503 codes are `CUDA_INFERENCE_BUSY` and `AUDIO_CONCURRENCY_BUDGET_EXHAUSTED`; other upstream 5xx remain ambiguous. See the policy decision record for inference-contract evidence.
- Retry requeue and terminal failure updates are fenced by run ID, worker lease token, fencing generation, lease validity and current status. Retry currently writes `QUEUED` and sets expiry to `claimed_at`; no explicit next-attempt/backoff timestamp is evident in the inspected retry statement. Attempt-specific staging artifact keys include attempt count, fencing generation and worker lease token (`ClaimedRunLease.stagingOutputNpzKey`).
- Claiming, stage transitions, heartbeat renewal and publication use worker token/generation predicates. Stale operations are rejected with `StaleWorkerLeaseException`; see `claimNextQueuedRun`, `renew...`, `transition...`, and pre-publication checks in `DurableInferenceQueueService`.
- Recovery is startup-triggered by `InferenceOrchestrationService.recoverOrphanedRunsOnStartup()` (`@EventListener(ApplicationReadyEvent.class)`). It discovers active tenants, invokes `recoverTenantRuns`, recovers expired GPU lease state, and dispatches eligible tenant queues. No periodic scheduled recovery is shown in this path. Recovery requeues expired queued claims below max attempts, marks exhausted queued claims failed, and marks expired/unleased in-flight stages failed with worker lease errors/restart orphan codes. A transient DB/recovery-call failure can abort startup recovery work; an unexecuted periodic retry is not shown.
- `InferenceOrchestrationService` has a single-thread heartbeat scheduler and a bounded executor; it shuts the heartbeat scheduler down at `@PreDestroy`. The P0 register NEW-7 records heartbeat suppression/claim-hiccup behavior as a risk requiring failure injection. Inspect and preserve existing heartbeat cadence, GPU lease renewal semantics and one-worker/one-GPU concurrency during implementation.
- GPU resource leases are token- and monotonically generation-fenced in `GpuResourceLeaseService`, including renew/release and expired lease recovery. V13 defines the durable queue and GPU lease schema. No schema change is proposed absent a demonstrated contract gap.
- Unit and Testcontainers coverage exists in `M5Stage3BDurableQueueUnitTest`, `M5Stage3BDurableQueueIntegrationTest`, `M5Stage3CGpuLeaseUnitTest`, and `M5Stage3CGpuLeaseIntegrationTest`. These are baseline evidence, not proof of new retry/backoff or outage recovery cases. Migration history is V1–V13; retain all files and established checksums. Earlier P1 reports recorded Windows filesystem and M4 Testcontainers blockers; those historical blockers are superseded by the formally recorded P1 closure evidence in `P-TRACK_MASTER_EXECUTION_REGISTER.md`.

The P0 `NEW-6` and `NEW-7` entries are confirmed implementation risks, not evidence that an exploit occurred. Retry exhaustion and stuck recovery affect availability/reliability. No new security bypass is established by this plan.

## Approved P2-QA policy baseline and remaining proposed behavior

### Retry policy

1. **Approved:** maximum three total attempts, counting the initial execution; invalid attempt counts and limits above three fail closed. New runtime enqueues still use `maxAttempts=1`; this component does not change that default.
2. **Approved:** full-jitter exponential backoff with a 2-second base and 30-second cap. The pure component computes delay and `notBefore` with injected clock/random dependencies. Durable persistence, due-time claim eligibility and queue scheduling remain P2-QC work; P2-QB does not apply retry delays to queue transitions.
3. **Approved:** retry only failures proven safe before execution or explicit service rejection codes verified as pre-execution. Invalid input/integrity/auth/configuration/model/fencing errors are permanent. Unknown post-dispatch 5xx, timeouts, database failures and uncertain ownership are ambiguous and cannot enter ordinary retry.
4. Record bounded error codes and attempt outcomes; never persist raw exception messages, input payloads, tokens, or sensitive identifiers in telemetry. Maintain tenant-scoped audit context.

### Duplicate execution, interruption and recovery

- Preserve one authoritative claim per run, compare-and-set status transitions, worker lease token and generation fencing. Every external side effect and result publication must be conditional on the current valid worker fence. Old attempts may leave isolated staging artifacts but must never overwrite canonical output or commit a result after losing the fence.
- Recovery must be idempotent and safe under repeated invocation. Expired leases are eligible only after database-time expiry and a fenced state transition; never infer liveness from a process-local map. Reclaim attempts only under the configured attempt policy; exhausted work becomes terminal with a bounded code and explicit audit entry.
- On worker interruption or shutdown, stop claiming new work, cancel/interrupt active work safely, attempt bounded heartbeat/release, and let database lease expiry drive recovery if release cannot be confirmed. A stale worker must not release a newer owner’s GPU lease.
- Heartbeat failure is a loss-of-ownership signal, not a warning to ignore. Cancel downstream inference/publication promptly, mark local execution fenced, and do not convert uncertain database errors into immediate unguarded retries. Test slow DB, transient DB outage, scheduler delay, process stop and lease expiry.
- Startup recovery errors should be observable and retryable without making startup repeatedly mutate already-recovered rows. Proposed periodic recovery is optional only after proven need; initially add bounded retry around recovery orchestration or an operator-invoked recovery entry point if compatible. Any recurring sweeper must have distributed claim/fencing semantics before multi-instance use.

## Dependencies and implementation order

1. **P2-QA policy decision:** approved baseline is recorded in `P2_POLICY_DECISION_RECORD.md`; remaining choices concern durable scheduling, publication consistency and recovery/readiness behavior.
2. **P2-B unit-level policy:** pure failure classification, retry eligibility, backoff bounds/jitter injection, and terminal-vs-retry state decision tests.
3. **P2-C transactional queue behavior:** fenced delayed requeue/claim eligibility, attempt artifact isolation, audit outcome, and no duplicate result publication. Reuse V13 columns where sufficient; produce a migration proposal only if not.
4. **P2-D heartbeat/interruption/recovery:** ownership-loss cancellation, idempotent recovery and recovery failure handling. Keep a single backend JVM and one inference worker on workstation; any multi-instance test only in isolated CI/remote and must not increase GPU concurrency.
5. **P2-E isolated integration/failure injection:** ephemeral Testcontainers PostgreSQL initialized by existing V1–V13; inject DB outages, process/worker termination, delayed responses and lease expiry. Never use either shared project DB.
6. **P2-F regression/acceptance review:** run queue, GPU, storage, M4, security/tenant and P1 gate checks; independent review before closure.

P1 is formally closed and its verification is satisfied as an entry dependency. P2-QA is approved, P2-QB is complete, and P2-QC Stage 1 qualification is authorized. This plan does not authorize P2-QC production implementation or P2-QD. V1–V13 remain frozen; canonical V12 `:5434` must never be targeted by tests.

## P2-QB implementation and verification status

- Implemented `InferenceRetryPolicy` with phase-aware classification, a three-total-attempt bound, full-jitter backoff calculation, injected `Clock` and bounded random source. `InferenceOrchestrationService` captures before-dispatch/request-sent/response-received/ownership-uncertain phase and passes it to queue failure classification.
- Runtime enqueue defaults remain `PredictionRunEntity.maxAttempts=1`; enqueue defaults, retry SQL/scheduling, database state transitions and recovery behavior were not changed. P2-QC must qualify durable scheduling and P0 NEW-5 before runtime attempts are increased.
- **GitHub Actions CI Verification (`2026-12-13`, `Run 49130157795`):** Executed manual workflow `.github/workflows/p2-qb-verification.yml` on `p2/p2-qb-verification` @ `2e8c275865e7bb2e938e9c5088b76efd206003ee` (`Temurin 25.0.5.1+2`, SHA-512 verified `Maven 3.9.16`). Both `windows-latest` (`151131137428`) and `ubuntu-latest` (`151131137152`) compiled `94` main + `30` test files (`BUILD SUCCESS`) and ran `-Dtest=InferenceRetryPolicyTest,M5Stage3BDurableQueueUnitTest,M5Stage3CGpuLeaseUnitTest`:
  - `M5Stage3BDurableQueueUnitTest`: `3/3` PASS (`0` failures/errors/skipped) on both Windows and Ubuntu.
  - `M5Stage3CGpuLeaseUnitTest`: `4/4` PASS (`0` failures/errors/skipped) on both Windows and Ubuntu.
  - `InferenceRetryPolicyTest`: `34/34` PASS (`0` failures/errors/skipped) on both Windows and Ubuntu.
  - **Total:** **`41/41` PASS on `windows-latest` and `41/41` PASS on `ubuntu-latest`**. Sanitized artifacts and Surefire XMLs are archived at `backend/target/p2-qb-artifacts-49130157795/`.
- *(Historical workstation note — superseded by CI `Run 49130157795`: earlier offline local Maven attempts hit Windows `AccessDeniedException` closing `jul-to-slf4j-2.0.20.jar` in `<user-profile>\.m2\repository`; cache left untouched.)*
- **P2-QB Status:** **COMPLETE (`PASS`)**. P2-QC Stage 1 is **`QUALIFIED WITH CONDITIONS`** ([`Run 49133789617`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49133789617): `7/7` PASS on isolated Ubuntu PostgreSQL 19 Testcontainers with `V1`–`V13`; empirical `renewLease()` ownership coupling and NEW-5 post-promotion orphan/overwrite windows recorded in `P2_QC_STAGE1_QUALIFICATION_REPORT.md`). Remaining prerequisites before P2-QC production implementation: (1) decide V13 `lease_expires_at` scheduling vs immediate retry vs `V14`, (2) approve immutable attempt-specific NEW-5 publication protocol, (3) finalize ambiguous-execution GPU expiry and startup-recovery contracts, and (4) complete Stage 2 CI qualification under separate approval. Runtime attempts remain at one.

## Required evidence and measurable acceptance criteria

- Policy unit tests prove all enumerated transient/permanent categories and nested-cause handling; maximum attempts never exceed 3; delay is nonnegative, capped at 30 seconds, and deterministic in tests with injected clock/random source.
- With configured 3 attempts, an injected transient failure yields exactly two requeues and then terminal failure; a permanent failure yields zero requeues. No attempt is claimable before its backoff time; no busy loop occurs during a 60-second test window.
- Concurrent claimers (at least 8 competing transactions in isolated CI) produce exactly one current lease/fence for a run; stale attempt completion and publication affect zero canonical rows/files. Repeated recovery yields the same final state and no duplicate audit/result rows.
- Database disconnect during claim, heartbeat, requeue and recovery produces bounded failures, no unfenced completion, and eventual recoverable state after lease expiration. Heartbeat failure cancels/prevents subsequent publication in 100% of injected cases.
- Process/worker interruption at each stage (claim, load, inference, stage write, promotion, DB commit) preserves prior canonical artifacts, leaves only safely isolated staging/orphan artifacts where expected, and permits bounded recovery without duplicate result effects.
- Existing tenant RLS tests demonstrate no cross-tenant queue visibility or mutation; GPU tests show at most one active GPU lease/execution and stale fencing rejects old owners.
- Existing M1–M6 focused acceptance/regression tests pass without edits to frozen behavior; all Maven/Surefire reports and failure-injection logs contain exact counts and no secrets/patient payloads.
- No migrations are added unless a separately reviewed V14 proposal is approved. If V14 is proposed, test it only in isolated CI; canonical V12/V1–V13 checksums remain unchanged.

## Risks, rollback and exclusions

Risks include retry storms, duplicate inference cost, false transient classification, non-idempotent result writes, premature session failure, lease races, DB clock dependence, artifact orphan accumulation and extra GPU occupancy. Bound retries and backoff, retain per-attempt staging isolation, and monitor bounded metrics before changing defaults. Rollback should be a feature/configuration rollback to one attempt while retaining the fenced claim/failure code path; do not delete attempt evidence or roll back migrations. Exclude queue redesign, Redis/broker adoption, multiple workstation JVMs, increased GPU concurrency, automatic artifact deletion, schema changes, changes to deterministic playback, and changes to research/model contracts.

## Remaining decisions requiring approval before P2-QC production implementation / P2-QD

- Whether current V13 fields can safely encode durable not-before eligibility; V14 remains unapproved.
- The safe-recovery condition for ambiguous outcomes and startup recovery/readiness behavior.
