# P2 Queue Durability Implementation and Acceptance Plan

**Status:** Proposed; implementation not authorized by this plan. P1 remains formally blocked.  
**Compatibility boundary:** preserve M1–M6 accepted behavior, `BlobStoragePort`, V1–V13, queue API contracts, tenant RLS, and GPU fencing. Canonical PostgreSQL remains V12 at `:5434`; ordinary M5/M6 runtime uses isolated `:5435` with Flyway disabled. No migration is assumed in scope.

## Evidence baseline (verified source behavior)

- `PredictionRunEntity` initializes `attemptCount=0`, `maxAttempts=1` (`backend/src/main/java/com/somnisense/advanced/domain/PredictionRunEntity.java`, fields near lines 126–129). `DurableInferenceQueueService.handleRunExecutionFailure` retries only when failure is classified transient and `attemptCount < maxAttempts` (near lines 503–505). Therefore the default permits no retry after a claimed attempt.
- The failure handler does distinguish a transient case set (connect failure, inference not ready, selected 5xx, resource access and timeout) from permanent cases (stale worker/GPU fencing, checksum mismatch, invalid stream/request, missing resource, data access and invalid argument); see `isTransientFailure` and `classifyErrorCode` near lines 663–728. Current classification is exception-type/code based and has a fallback to nested causes.
- Retry requeue and terminal failure updates are fenced by run ID, worker lease token, fencing generation, lease validity and current status. Retry currently writes `QUEUED` and sets expiry to `claimed_at`; no explicit next-attempt/backoff timestamp is evident in the inspected retry statement. Attempt-specific staging artifact keys include attempt count, fencing generation and worker lease token (`ClaimedRunLease.stagingOutputNpzKey`).
- Claiming, stage transitions, heartbeat renewal and publication use worker token/generation predicates. Stale operations are rejected with `StaleWorkerLeaseException`; see `claimNextQueuedRun`, `renew...`, `transition...`, and pre-publication checks in `DurableInferenceQueueService`.
- Recovery is startup-triggered by `InferenceOrchestrationService.recoverOrphanedRunsOnStartup()` (`@EventListener(ApplicationReadyEvent.class)`). It discovers active tenants, invokes `recoverTenantRuns`, recovers expired GPU lease state, and dispatches eligible tenant queues. No periodic scheduled recovery is shown in this path. Recovery requeues expired queued claims below max attempts, marks exhausted queued claims failed, and marks expired/unleased in-flight stages failed with worker lease errors/restart orphan codes. A transient DB/recovery-call failure can abort startup recovery work; an unexecuted periodic retry is not shown.
- `InferenceOrchestrationService` has a single-thread heartbeat scheduler and a bounded executor; it shuts the heartbeat scheduler down at `@PreDestroy`. The P0 register NEW-7 records heartbeat suppression/claim-hiccup behavior as a risk requiring failure injection. Inspect and preserve existing heartbeat cadence, GPU lease renewal semantics and one-worker/one-GPU concurrency during implementation.
- GPU resource leases are token- and monotonically generation-fenced in `GpuResourceLeaseService`, including renew/release and expired lease recovery. V13 defines the durable queue and GPU lease schema. No schema change is proposed absent a demonstrated contract gap.
- Unit and Testcontainers coverage exists in `M5Stage3BDurableQueueUnitTest`, `M5Stage3BDurableQueueIntegrationTest`, `M5Stage3CGpuLeaseUnitTest`, and `M5Stage3CGpuLeaseIntegrationTest`. These are baseline evidence, not proof of new retry/backoff or outage recovery cases. Migration history is V1–V13; retain all files and established checksums. P1 report records targeted regression verification as blocked by two Windows filesystem errors and M4 Testcontainers not freshly rerun.

The P0 `NEW-6` and `NEW-7` entries are confirmed implementation risks, not evidence that an exploit occurred. Retry exhaustion and stuck recovery affect availability/reliability. No new security bypass is established by this plan.

## Proposed behavior

### Retry policy

1. Make the attempt limit explicit in the existing enqueue/run policy; proposed default **3 total attempts**, with configuration constrained to **1–3** until workload evidence supports more. Preserve `maxAttempts=1` for explicitly non-retryable run types if such types exist; do not silently alter serialized research outputs.
2. Introduce bounded exponential backoff with full jitter: base 2 seconds, cap 30 seconds, and no more than 3 total attempts. Persist/derive a not-before eligibility time only if the current V13 schema supports it safely; otherwise use an approved application-level scheduler/backoff mechanism that does not busy-loop or requeue early. If durable delayed eligibility requires a schema change, stop for explicit V14 approval rather than altering V1–V13.
3. Retry only positively identified transient transport/service-availability/timeouts, selected retryable upstream 5xx, and recoverable worker interruption. Treat invalid input, checksum/integrity violations, authorization/configuration, incompatible model/bundle, deterministic validation, and stale worker/GPU fencing as non-retryable for that attempt. Data-access failures should not automatically be called permanent: classify database outage separately as a queue-control failure, preserving ownership until safe recovery or lease expiry.
4. Record bounded error codes and attempt outcomes; never persist raw exception messages, input payloads, tokens, or sensitive identifiers in telemetry. Maintain tenant-scoped audit context.

### Duplicate execution, interruption and recovery

- Preserve one authoritative claim per run, compare-and-set status transitions, worker lease token and generation fencing. Every external side effect and result publication must be conditional on the current valid worker fence. Old attempts may leave isolated staging artifacts but must never overwrite canonical output or commit a result after losing the fence.
- Recovery must be idempotent and safe under repeated invocation. Expired leases are eligible only after database-time expiry and a fenced state transition; never infer liveness from a process-local map. Reclaim attempts only under the configured attempt policy; exhausted work becomes terminal with a bounded code and explicit audit entry.
- On worker interruption or shutdown, stop claiming new work, cancel/interrupt active work safely, attempt bounded heartbeat/release, and let database lease expiry drive recovery if release cannot be confirmed. A stale worker must not release a newer owner’s GPU lease.
- Heartbeat failure is a loss-of-ownership signal, not a warning to ignore. Cancel downstream inference/publication promptly, mark local execution fenced, and do not convert uncertain database errors into immediate unguarded retries. Test slow DB, transient DB outage, scheduler delay, process stop and lease expiry.
- Startup recovery errors should be observable and retryable without making startup repeatedly mutate already-recovered rows. Proposed periodic recovery is optional only after proven need; initially add bounded retry around recovery orchestration or an operator-invoked recovery entry point if compatible. Any recurring sweeper must have distributed claim/fencing semantics before multi-instance use.

## Dependencies and implementation order

1. **P2-A policy and contracts:** define attempt count, classification table, backoff clock source, terminal/session lifecycle semantics, shutdown behavior and configuration limits. Resolve whether failed runs may be retried by explicit user action without bricking a finalized session. No schema change assumed.
2. **P2-B unit-level policy:** pure failure classification, retry eligibility, backoff bounds/jitter injection, and terminal-vs-retry state decision tests.
3. **P2-C transactional queue behavior:** fenced delayed requeue/claim eligibility, attempt artifact isolation, audit outcome, and no duplicate result publication. Reuse V13 columns where sufficient; produce a migration proposal only if not.
4. **P2-D heartbeat/interruption/recovery:** ownership-loss cancellation, idempotent recovery and recovery failure handling. Keep a single backend JVM and one inference worker on workstation; any multi-instance test only in isolated CI/remote and must not increase GPU concurrency.
5. **P2-E isolated integration/failure injection:** ephemeral Testcontainers PostgreSQL initialized by existing V1–V13; inject DB outages, process/worker termination, delayed responses and lease expiry. Never use either shared project DB.
6. **P2-F regression/acceptance review:** run queue, GPU, storage, M4, security/tenant and P1 gate checks; independent review before closure.

P1 verification is an entry dependency for P2 implementation. Planning can proceed, but no P2 implementation or P1 closure is implied. V1–V13 remain frozen; canonical V12 `:5434` must never be targeted by tests.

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

## Decisions requiring approval before implementation

- Whether three attempts is acceptable, and whether attempt limit is configurable or a fixed policy.
- Whether user-triggered rerun should reopen a failed session or create a new run under unchanged session lifecycle rules.
- Whether backoff requires an approved V14 migration if V13 has no suitable not-before field.
- Whether startup recovery should fail application readiness, retry in background, or expose an operator-controlled recovery action.
- Which exact transient upstream statuses/error codes merit retries, supported by service contract and tests.
