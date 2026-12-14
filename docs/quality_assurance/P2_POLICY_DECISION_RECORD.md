# P2-Q Policy Decision Record

**Project:** SOMNISENSE ADVANCED  
**Decision area:** P2-Q durable inference queue, retry and session resilience  
**Status:** P2-QA policy baseline approved. P2-QB is **COMPLETE (`PASS`)** following clean GitHub Actions verification ([`Run 49130157795`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49130157795), commit `2e8c275865e7bb2e938e9c5088b76efd206003ee`: `41/41` Windows + `41/41` Ubuntu). P2-QC Stage 1 qualification is **`QUALIFIED WITH CONDITIONS`** ([`Run 49133789617`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49133789617), `7/7` PASS on `6a6655f366b0df15d002a31099157c3e7dea30d6`); P2-QC production implementation and P2-QD remain unauthorized. See `P2_QC_STAGE1_QUALIFICATION_REPORT.md`.  
**Prerequisite:** P1 is formally `CLOSED` per `P-TRACK_MASTER_EXECUTION_REGISTER.md` and the supplied GitHub Actions Run `49122995113` evidence.  
**Compatibility boundary:** Preserve M1–M6 accepted behavior, V1–V13, tenant isolation/RLS, the frozen model and SQE, existing queue contracts, one backend JVM, one inference worker and at most one active GPU execution. V14 is not approved.

This document records the approved retry-policy baseline, source-verified behavior and remaining P2-QC/P2-QD decisions. P2-QB implementation does not activate runtime retries. P1-V publication verification is complete and is not part of P2-Q.

## 1. Retry budget and failure classification

### Existing behavior

`PredictionRunEntity` defaults `attemptCount=0` and `maxAttempts=1` (`backend/src/main/java/com/somnisense/advanced/domain/PredictionRunEntity.java:125-132`). `InferenceOrchestrationService.enqueueRun()` constructs the run without overriding that limit (`backend/src/main/java/com/somnisense/advanced/service/InferenceOrchestrationService.java:517-530`). The queue only retries a transient exception when the claimed attempt count is below the run limit (`DurableInferenceQueueService.handleRunExecutionFailure`, `:503-595`). Thus the normal newly-created run is effectively one attempt.

V13 supplies both counters and enforces `attempt_count <= max_attempts`; it defaults `max_attempts` to 1. Its trigger allows only `ROLE_system_admin` to change an existing run's limit (`V13__m5_patient_consent_durable_queue_and_gpu_leases.sql:275-308,379-381`). The normal enqueue path currently does not set the limit.

Before P2-QB, the queue used an exception-type-only classifier; HTTP read timeout was excluded because cancelling the HTTP request does not prove Python stopped executing (`InferenceOrchestrationService.java:824-828`). P2-QB replaces that classifier with `InferenceRetryPolicy` and passes the orchestration phase. Current classification and verified service codes are recorded in §11. The approved rule is conservative: after dispatch, a 5xx or transport timeout is ambiguous unless the service contract proves execution did not start.

### Approved policy

Adopt **three total attempts maximum**, counting the initial execution. Set the limit at run creation through an internal, bounded policy; never accept an arbitrary attempt limit from an untrusted request. Retain one attempt for explicitly non-retryable run classes and for ambiguous outcomes until safe re-execution is established.

Use three classification outcomes:

| Class | Approved examples | Action |
|---|---|---|
| **Transient, safe to retry** | Connection failure proven before request acceptance; `GPU_LEASE_BUSY` before inference dispatch; HTTP 503 `CUDA_INFERENCE_BUSY` or `AUDIO_CONCURRENCY_BUDGET_EXHAUSTED` only where the service proves rejection occurred before execution | Requeue only while attempts remain, after bounded backoff. A dispatch rejection before claim does not consume an inference attempt. Other statuses, including generic `INFERENCE_UNAVAILABLE`, are not presumed transient. |
| **Permanent for this run** | Invalid/corrupt input; checksum/integrity mismatch; invalid request; authorization/configuration error; incompatible model/bundle; deterministic validation failure; stale worker/GPU fencing | Fail the run without retry. Never retry a stale owner's work. |
| **Ambiguous execution** | Any 5xx or transport/read timeout after request send unless the inference service proves execution did not start; process interruption during/after dispatch; heartbeat loss while inference may still run; DB outage after a possibly committed publication | Do not immediately retry. Suppress publication from the old attempt and wait for authoritative queue and GPU lease expiry/recovery, or establish positive completion/cancellation evidence first. Then apply the approved retry budget. |

Treat database errors during claim, heartbeat, retry transition or recovery as **queue-control failures**, not as permanent inference errors. If the database is unreachable, do not attempt an unfenced state mutation. Preserve the current attempt’s fence locally, suppress result publication, and defer ownership resolution to database-time expiry and recovery.

### Alternatives and trade-offs

- **Keep one attempt:** lowest duplicate compute risk, but retains the current demonstrated availability and session-bricking behavior.
- **Three attempts for every exception:** rejected; integrity, authorization, deterministic and ambiguous failures can cause repeated unsafe or expensive work.
- **Three attempts only for positive transient classifications:** recommended; limits compute while recovering known temporary service failures.

### Safety, tests and approval

The retry budget must not alter frozen model outputs or queue tenant boundaries. Unit tests must cover each classification, nested causes, read-timeout ambiguity, maximum-attempt enforcement and “no retry” cases. Isolated PostgreSQL integration tests must show exactly two requeues followed by terminal failure for a three-attempt transient case, and zero requeues for a permanent case.

**Approval status:** the three-attempt bound and classification principles are approved. The implementation uses only the exact safe pre-execution service codes verified in §11; all unknown statuses remain ambiguous.

## 2. Backoff and durable scheduling

### Existing behavior

The retry transition sets `job_status='QUEUED'` and `lease_expires_at=claimed_at` (`DurableInferenceQueueService.java:511-526`). The claim query accepts an unclaimed queued row or one whose lease expiry is in the past (`:198-207`). There is no dedicated next-attempt/not-before column in V13 or in the retry statement. V13 does contain `claimed_at`, `lease_expires_at`, queue/expiry indexes, lease constraints and attempt counters (`V13…sql:275-323`).

### Approved policy

Use **exponential backoff with full jitter**, initially matching the P2 plan proposal: 2-second base, 30-second cap, and no more than three total attempts. Calculate and compare eligibility using PostgreSQL time. Inject clock and random sources for deterministic tests. A worker must never claim before the stored/derived not-before instant, and delay must not create a busy loop.

V13 has no semantically dedicated retry-schedule field. Reusing `lease_expires_at` as the retry not-before time may be possible because the claim predicate already waits for expiry and the schema permits a queued row with lease fields. However, it conflates active worker ownership/lease expiry with retry delay and interacts with V13 recovery, worker trigger checks, heartbeat and audit semantics. It is **not qualified as safe by source inspection alone**.

Before implementation, run an isolated V1–V13 Testcontainers test of that reuse option against the trigger and recovery paths. If it cannot preserve clear ownership and restart-safe eligibility, the non-migration fallback is immediate retry under V13 (with strict attempt bound); in-memory scheduling alone is not durable across restart. A dedicated durable `next_attempt_at` would require a separate V14 proposal and authorization. **Do not introduce V14 under this record.**

### Alternatives and trade-offs

- **Reuse `lease_expires_at`:** retains durable delayed eligibility without migration if validated, but has overloaded semantics and higher review risk.
- **In-process scheduler:** easy to implement, but restart loses the delay and may cause early re-dispatch unless DB state also enforces eligibility; not an equivalent durable solution by itself.
- **Immediate retry:** preserves V1–V13 and durable behavior but increases retry burst risk; acceptable only if approved and bounded.
- **V14 dedicated timestamp:** clearest schema model but outside current authorization; requires separate migration review, isolated upgrade/rollback evidence and approval.

### Safety, tests and approval

Use a fake clock/random source to verify delay is nonnegative, bounded at 30 seconds and jittered; integration tests must prove no early claim, restart persistence, no hot loop and correct recovery at the due time. Test clock skew by ensuring application wall-clock time is not the eligibility authority.

**Approval status:** full jitter, 2-second base and 30-second cap are approved. V13 delayed-eligibility implementation remains unresolved; V14 is not approved.

## 3. Run failure, session lifecycle and explicit user retry

### Existing behavior

For terminal run failures, `handleRunExecutionFailure()` marks the prediction run `FAILED` and calls `markSessionFailedIfNoRemainingWork()` (`DurableInferenceQueueService.java:541-568,730-757`). That method marks a non-ready/non-archived session `FAILED` when no queued, active or successful run remains. `InferenceOrchestrationService.checkEligibility()` rejects failed sessions (`:1505-1515`). Enqueue creates a new `PredictionRunEntity` after checking for an active run (`:488-530`). V5 enforces one active prediction run per session with a partial unique index (`V5__active_run_unique_index.sql`).

### Approved policy

Separate **run execution status** from **recording-session validity**. A terminal inference failure should fail that run, retain its error code and audit record, and not permanently mark an otherwise valid, finalized recording session failed solely because inference failed.

An explicit user retry should enqueue a **new run ID**, with a fresh attempt budget and distinct attempt staging keys. Keep prior failed run history. Continue to enforce one active run per session via both service validation and V5’s unique index. Do not mutate an existing failed run back to queued or reuse its canonical artifact identity.

Session failure should remain reserved for actual session/data integrity or lifecycle failure, not an inference execution outcome. Do not reopen or modify M1–M6 session finalization or consent contracts as part of this policy.

### Alternatives and trade-offs

- **Mark session failed on every terminal run failure:** simplest status propagation but demonstrably prevents user retry through the current eligibility check.
- **Reopen the session:** enables rerun but muddles the meaning of session finalization and lifecycle state.
- **Keep session valid and create a new run:** recommended; retains immutable run history and avoids changing finalized session data, but requires UI/API behavior to distinguish failed run from invalid session.

### Safety, tests and approval

Tests must prove terminal failure leaves a valid finalized session eligible for explicit retry, retry creates a different run ID and fresh artifact keys, prior results/history remain unchanged, and concurrent enqueue still admits at most one active run. Verify tenant RLS and run-scoped result reads remain enforced.

**Approval status:** valid finalized sessions remain eligible after a run failure; explicit user retry creates a new run ID. Verify with isolated integration tests. No migration is expected if current statuses and V5 constraints suffice.

## 4. Ambiguous inference, interruption and GPU safety

### Existing behavior

On `InferenceReadTimeoutException`, orchestration marks the GPU lease for retention until expiry because HTTP cancellation does not abort Python CUDA execution (`InferenceOrchestrationService.java:819-826,920-946`). The exception is classified non-retryable. The worker heartbeat task stops renewing after any renewal exception and `leaseLost` suppresses later publication (`:729-752,828-831,900-916`). Queue recovery currently marks expired/unleased in-flight runs failed rather than retrying them (`DurableInferenceQueueService.java:609-630`).

V13's singleton GPU lease uses a unique resource key, lease token and monotonic fencing generation; release/renewal require the current token/generation (`GpuResourceLeaseService.java:90-161,164-230`; `V13…sql:672-701,729-805`).

### Approved policy

Treat a timeout or interruption after dispatch as **unknown execution state**, not ordinary transient failure. The old worker must never publish after losing its run fence. Do not release or allow reacquisition of the GPU lease while prior inference might still execute. Retry only after the old GPU lease is expired/recovered and the inference service is observed ready/not busy, using the same single GPU slot.

For process interruption, stop new queue claims, cancel work where the inference contract confirms cancellation, and otherwise let the fenced queue/GPU leases expire. A stale worker cannot renew, transition, publish, or release a newer lease. Never retry by starting a second backend JVM or increasing inference workers.

### Alternatives and trade-offs

- **Retry immediately after HTTP timeout:** faster recovery but can overlap GPU execution and exceed the one-active-execution limit; reject.
- **Fail permanently on every ambiguous outcome:** safest against duplicate execution but can strand recoverable work and make sessions unretryable; use only when safe expiry/recovery cannot be established.
- **Wait for fenced lease expiry, then retry if budget remains:** recommended; recovery is delayed by lease duration but preserves GPU ownership safety.

### Safety, tests and approval

Failure-injection tests must hold a simulated inference execution beyond the HTTP read timeout, verify no second inference starts before old GPU lease expiry, and prove stale worker output cannot publish or release a newer GPU lease. Repeat for process termination during dispatch and heartbeat loss. Assert maximum one active execution throughout.

**Project-lead approval required:** the evidence/expiry condition for ambiguous work to become retryable and the operational timeout/lease window. The non-overlap invariant is mandatory and not an approval option.

## 5. Heartbeat ownership, database outage and recovery

### Existing behavior

Queue claims, transitions and renewals are conditional on run ID, worker token, fencing generation, lease validity and status (`DurableInferenceQueueService.java:190-305`). The heartbeat scheduler renews the queue lease, then the GPU lease. Any exception sets `leaseLost`; later scheduled calls return without retrying renewal, and publication is suppressed when the worker returns (`InferenceOrchestrationService.java:729-752,828-831`).

Startup recovery is invoked once by `ApplicationReadyEvent`; an atomic guard is set before recovery work. A failure during recovery has no shown periodic retry path (`InferenceOrchestrationService.java:191-216`). Recovery transitions use database clock expiry and are idempotent in the basic row-state sense: queued leases are cleared once; in-flight expired work is moved to terminal failure. Repeated invocation behavior and audit idempotency still require tests.

### P2-QD policy proposal (not implementation-approved)

Define **authoritative ownership loss** as a rejected renewal or state transition demonstrating stale token/generation, expired DB lease, or a newer claim. A transient database connectivity error is **uncertain ownership**: stop publishing and stop issuing unguarded side effects, but do not treat the error as proof that a new owner exists. Retain local fencing and allow database-time lease expiry/recovery to resolve it.

On heartbeat DB error, perform bounded reconnect/retry only while there is enough remaining lease margin; if renewal cannot be confirmed, cancel downstream work when safe, suppress publication and preserve GPU lease safety. Do not permanently suppress all renewal attempts after one transient failure unless lease has been authoritatively lost. Any resume must use the same token/generation and a DB-verified unexpired lease.

Make startup recovery idempotent, observable, and retryable after transient DB failure. Recovery failure should not silently mark startup recovery complete. Prefer bounded recovery retry with backoff and readiness reflecting unresolved recovery only if the queue must be safe before accepting work. A periodic sweeper is optional and is not preapproved; if added, it must use DB-time expiry, tenant context, fencing and idempotent audit semantics. No multi-instance workstation testing.

### Alternatives and trade-offs

- **Treat every heartbeat exception as permanent ownership loss:** fail closed but a single transient DB blip wastes the remaining lease and strands work until restart/expiry.
- **Ignore heartbeat errors and continue:** risks stale publication; reject.
- **Bounded reattempt while lease is valid, then fail closed and recover:** recommended; adds modest scheduling logic and requires precise lease-margin handling.
- **Periodic recovery:** improves recovery latency but adds DB load and concurrent-recovery complexity; defer until startup retry behavior is proven insufficient.

### Safety, tests and approval

Inject a one-off and sustained DB outage during claim, queue heartbeat, GPU heartbeat, retry transition and startup recovery. Assert no stale publication, no unauthorized lease release, bounded retry, no duplicate audit/result effects, and eventual safe recovery after DB-time expiry. Test startup recovery failure followed by recovery retry without restarting the process. Confirm tenant-scoped RLS context for every recovery transaction.

**Project-lead approval required:** startup readiness semantics and whether a periodic recovery sweeper is justified. Fencing and no-publication-after-unconfirmed-ownership are mandatory.

## 6. P0 NEW-5: filesystem promotion and database commit consistency

### Existing behavior

`DurableInferenceQueueService.publishVerifiedResultAndComplete()` performs `blobStorage.promoteVerifiedBlob(...)` before saving/flushing the completed run and session state, within the transaction callback (`DurableInferenceQueueService.java:429-500`). Filesystem promotion and PostgreSQL commit are separate resource operations; they cannot form one atomic transaction. A DB rollback or process crash after promotion can leave a canonical artifact with no committed successful DB reference. This is an orphan-publication window, not evidence of existing result corruption. P0 classifies NEW-5 as a confirmed consistency defect/risk and calls for a post-write rollback or compensation strategy (`P0_MASTER_RISK_REGISTER.md:28`, `P2_IMPLEMENTATION_AND_ACCEPTANCE_PLAN.md:30-43`).

### Recommended policy

Treat publication consistency correction and failure-injection qualification as a **hard prerequisite to enabling more than one attempt**. Preserve attempt-specific staging, SHA-256 verification, atomic filesystem promotion, tenant authorization and worker/GPU fencing.

Do not claim cross-resource atomicity. Candidate protocol for isolated qualification:

1. Verify the attempt-specific staged artifact, expected hash, run token/generation and session eligibility.
2. Persist a fenced publication intent (artifact key/hash and all result metadata) while the run remains nonterminal, if V13 columns and constraints can represent it safely.
3. Atomically promote the verified blob, then finalize the DB run/session state in a second fenced transaction. If finalization fails, preserve enough durable intent for idempotent recovery; never report success while the artifact is absent or unverified.
4. If a DB rollback occurs after promotion, compensation may remove the canonical artifact only after verifying the exact expected hash, proving no committed reference exists and proving no newer attempt owns it. If any guard is uncertain, preserve the artifact and record it for read-only reconciliation; do not automatically delete it.
5. On process crash, recover from the persisted intent when safe. If V13 cannot represent that intent/recovery transition, document the residual orphan window and use dry-run reconciliation; do not claim full crash-consistent publication or silently introduce V14.
6. Make repeated publication/recovery idempotent and prove that a stale attempt cannot replace a newer canonical result.

The exact ordering and whether V13 statuses/columns, worker triggers and recovery RLS can encode a durable publication intent must be proven in isolated tests before implementation approval. A simpler guarded rollback hook can address ordinary transaction rollback but cannot close the abrupt-crash window. If the stronger recovery protocol requires schema support not available in V13, submit a separate schema proposal; V14 is not authorized here.

### Alternatives and trade-offs

- **Current promote-then-commit:** DB never reports success before file promotion, but rollback/crash can leave an orphan canonical file.
- **Commit DB first, then promote:** can leave a committed success referencing an absent artifact after crash; reject without a durable pending/publication state and recovery protocol.
- **Persist publication intent, promote, then fenced DB finalization:** recommended candidate for qualification if V13 can support recovery; keeps the database from claiming success before verified promotion, but requires safe intent replay.
- **Promote plus guarded rollback compensation and orphan reconciliation:** fallback no-schema mitigation if durable intent cannot be supported; reduces ordinary rollback residue but cannot eliminate abrupt-crash residue.
- **Transactional outbox/publication state:** strongest explicit recovery model, but may require a schema change and is outside current authorization.

### Safety, tests and approval

Inject failure immediately before promotion, after promotion, during DB flush/commit, and after commit before response. Verify: previous canonical bytes remain intact; no committed DB row references a missing/corrupt artifact; uncommitted artifacts are classified as orphans; compensation never deletes an existing/other attempt artifact; stale fencing blocks promotion; repeated recovery is safe. Use isolated Testcontainers PG19 and synthetic temporary filesystem roots only.

**Project-lead approval required:** select the publication protocol after failure-injection evidence. Multiple attempts remain disabled until NEW-5 correction is independently reviewed and accepted. No V14 or migration is approved.

## 7. Queue dispatch coalescing (P0 NEW-9 selected P2-Q scope)

### Existing behavior

The durable enqueue path persists a queued run and submits `drainTenantQueue(tenantId)` to a bounded `ThreadPoolTaskExecutor` (`InferenceOrchestrationService.java:569-603`; `InferenceClientConfig.java:16-27`). If submission is rejected, it marks that run `EXECUTOR_QUEUE_FULL`/failed. The queue drain itself has a one-per-process semaphore, and bounded per-tenant busy rescheduling exists (`InferenceOrchestrationService.java:121,613-713`), but a semaphore does not coalesce executor submissions before they occupy/reject work. The P0 roadmap and P-track register include clean coalescing in P2-Q.

### Recommended policy

For the durable queue branch, coalesce dispatch signals per tenant so at most one drain task is queued/running per tenant, while ensuring a new enqueue arriving during a drain cannot be lost. A persisted run should remain `QUEUED` if executor submission is saturated; dispatch saturation is not an inference failure. Provide a bounded retry/recovery path to submit another drain. Preserve the single backend JVM and GPU semaphore/lease behavior; this does not add workers or parallel GPU execution.

The legacy non-durable execution branch is outside this queue-specific recommendation and should not be altered without separate scope review.

### Alternatives and trade-offs

- **Submit one task per run:** simplest, but redundant drains consume bounded executor capacity and can mark durable runs failed before inference starts.
- **Coalesce by tenant with a pending/running state:** recommended; needs race-safe handoff when new work arrives as a drain is exiting.
- **Unbounded executor queue:** rejected; converts visible rejection into unbounded memory growth and weakens resource bounds.

### Safety, tests and approval

Integration/unit tests should enqueue more than ten runs concurrently, prove dispatch work is coalesced without `EXECUTOR_QUEUE_FULL` terminal failures, eventually drain all claimable work, preserve one active lease per run and at most one active GPU execution, and exercise the enqueue-at-drain-exit race. Verify shutdown and rejection leave durable queued rows recoverable.

**Status:** queue coalescing remains proposed P2-Q scope from the P0/P-track roadmap. It is outside the authorized P2-QB work; implementation requires separate P2-QC/P2-QD authorization and tests for the enqueue-at-drain-exit race. Preserve bounded executor capacity.

## 8. Operational and security invariants

These are fixed boundaries for P2-Q implementation and testing:

- One backend JVM on the development workstation; never run two backend JVMs there. Multi-instance tests, if separately needed, belong in isolated CI/remote and must not increase GPU concurrency.
- One inference worker and at most one active GPU execution. A timeout does not release the GPU slot while execution may continue.
- Keep V1–V13 unchanged; canonical database remains V12 on `:5434`; tests use isolated Testcontainers only. V14 requires a separate proposal and authorization.
- Preserve `FOR UPDATE SKIP LOCKED`, compare-and-set transitions, worker lease token/generation, GPU lease token/generation, tenant-scoped `DbExecutionContext`, RLS and current audit semantics. No retry path may use system-admin elevation to bypass tenant or worker context.
- Preserve per-attempt artifact isolation and SHA-256 validation. No automatic artifact deletion or cleanup is part of P2-Q.
- Do not log raw exception messages, physiological payloads, credentials or sensitive identifiers. Persist bounded error codes and structured, tenant-safe audit outcomes.
- Keep the frozen model, SQE, M1–M6 research contracts, deterministic playback and queue API behavior unchanged.

## 9. Required verification and phase gate

P2 implementation, after separate authorization, should proceed in this order:

1. **P2-QA policy:** approved retry classification principles, three-attempt maximum, full-jitter parameters, new-run user retry semantics and ambiguous-execution gate are recorded here. Exact upstream codes are limited to those verified in the current inference contract and implemented in P2-QB.
2. **Pure unit policy:** classification table, attempt bound, jitter/clock, retry eligibility and terminal/session decisions.
3. **V13-only integration qualification:** determine whether durable retry delay can safely reuse current fields; prove one claim/fence, due-time behavior, tenant isolation and repeatable recovery.
4. **NEW-5 publication protocol:** failure-inject filesystem/DB boundaries before enabling multiple attempts.
5. **Heartbeat/interruption/recovery:** DB outage, process stop, timeout, GPU expiry, startup retry; assert no unfenced publish and one active GPU execution.
6. **Regression and independent review:** existing M5 queue/GPU tests plus tenant/RLS, storage, M4 and P1 verification evidence. Run Testcontainers only in isolated CI/remote; preserve workstation one-JVM limit.

Acceptance evidence must include exact test counts, Surefire reports, sanitized failure-injection logs, migration checksums unchanged, and an independent review. Never report a scenario as passed without its execution evidence.

## 10. Decisions awaiting project-lead approval for P2-QC/P2-QD

1. Determine whether existing V13 fields safely support durable retry not-before eligibility or whether immediate retry is required. V14 is explicitly not approved.
2. Select the P0 NEW-5 publication/recovery protocol after isolated failure-injection evidence; until then, do not enable multiple runtime attempts.
3. Decide startup-recovery failure/readiness semantics and whether a periodic recovery sweeper is justified.
4. Approve the evidence and expiry gate for retrying ambiguous inference outcomes, preserving the invariant that no new inference starts while prior GPU work may still run.

## 11. P2-QB implementation and evidence

### Verified inference-service outcome contract

- **Safe transient before dispatch:** Java may raise `GPU_LEASE_BUSY` when the GPU lease cannot be obtained before the inference call. It does not represent an HTTP status from FastAPI.
- **Safe pre-execution rejection after dispatch:** FastAPI `acquire_cuda_execution_slot()` emits HTTP 503 `CUDA_INFERENCE_BUSY` when its process-wide lock cannot be acquired, before executing inference. `acquire_audio_memory_budget()` emits HTTP 503 `AUDIO_CONCURRENCY_BUDGET_EXHAUSTED` before heavy model inference; the lock contexts unwind on rejection. Evidence: `inference_service/somnisense_inference/gpu_admission.py:105-136`, `audio_safety.py:35-65`, `inference_engine.py:425-443`, and `inference_service/tests/test_gpu_admission_and_fencing.py:108-126`, `test_audio_resource_safety.py:426-450`.
- **Permanent examples:** invalid GPU lease headers (400), stale GPU generation or bundle digest mismatch (409), unknown model tag or invalid contract (400), audio workload above the configured limit (413), request validation (422), and inactive runtime bundle (501). Internal authentication failures are mapped by `FastApiInferenceClient` to `INFERENCE_AUTH_FAILED`. These outcomes indicate invalid/security/configuration conditions rather than safe transient execution failures.
- **Ambiguous:** unknown upstream 5xx, generic 503 such as unverified `INFERENCE_UNAVAILABLE`, generic transport errors after send, HTTP read timeout, and database failures. Python's generic exception handler returns 500 without proving whether execution or artifact work began. No other upstream status is designated transient by this policy.

### Implementation

- Added `backend/src/main/java/com/somnisense/advanced/service/InferenceRetryPolicy.java`: phase-aware failure class, cause-chain classification, max-three attempt eligibility, overflow-safe exponential upper bound and full-jitter delay, injected `Clock`/random source, and computed `notBefore`.
- `InferenceOrchestrationService` now captures `BEFORE_DISPATCH`, `REQUEST_SENT`, `RESPONSE_RECEIVED` and `OWNERSHIP_UNCERTAIN`; `DurableInferenceQueueService` consults the policy for category and attempt eligibility. Permanent/ambiguous failures cannot take the ordinary retry branch. The existing retry SQL/scheduling was not changed.
- `PredictionRunEntity.maxAttempts` remains 1 and enqueue construction is unchanged. P2-QB does not increase production attempts or apply the calculated backoff to queue state. Runtime retry activation is disabled pending P2-QC.

### Test execution evidence

#### GitHub Actions Clean-Runner Verification (Authoritative — `2026-12-13`)

- **Repository / Branch:** `lordsins000/somnisense-advanced` (`PRIVATE`), `p2/p2-qb-verification`
- **Commit SHA:** `2e8c275865e7bb2e938e9c5088b76efd206003ee` (manual workflow `.github/workflows/p2-qb-verification.yml` registered on `main` at `76e0a57`)
- **Workflow Run URL:** [`49130157795`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49130157795) (`status=completed`, `conclusion=success`)
- **Tooling (both runners):** Temurin `25.0.5.1+2`, checksum-verified Apache Maven `3.9.16` (SHA-512 verified)
- **Focused Maven selector (identical on both runners):** `-Dtest=InferenceRetryPolicyTest,M5Stage3BDurableQueueUnitTest,M5Stage3CGpuLeaseUnitTest test`
- **Compilation (both runners):** `94` main source files + `30` test source files compiled cleanly (`BUILD SUCCESS`)
- **Downloaded sanitized artifacts:** `backend/target/p2-qb-artifacts-49130157795/` (`p2-qb-windows-verification/`, `p2-qb-ubuntu-verification/`)

| Runner / Job | Compile | `M5Stage3BDurableQueueUnitTest` | `M5Stage3CGpuLeaseUnitTest` | `InferenceRetryPolicyTest` | Total | Failures / Errors / Skipped |
|---|---|---:|---:|---:|---:|---:|
| `windows-latest` ([`151131137428`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49130157795/job/151131137428)) | `PASS` | `3/3` | `4/4` | `34/34` | **`41/41`** | `0 / 0 / 0` |
| `ubuntu-latest` ([`151131137152`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49130157795/job/151131137152)) | `PASS` | `3/3` | `4/4` | `34/34` | **`41/41`** | `0 / 0 / 0` |

- **Runtime safety boundary preserved:** `PredictionRunEntity.maxAttempts` remains **`1`**; enqueue construction, queue SQL, durable scheduling, and recovery transitions were not changed, and runtime retries remain disabled.
- **Remaining P2-QC prerequisites (must be satisfied/approved before P2-QC implementation):**
  1. Decide and qualify whether existing V13 `lease_expires_at` safely encodes durable `not_before` retry eligibility against V13 recovery/trigger/heartbeat semantics, or select immediate V13-bounded retry (V14 remains unapproved).
  2. Select and failure-inject the P0 `NEW-5` canonical artifact promotion / DB finalization consistency protocol (`V1`–`V13` only) before increasing runtime attempts above `1`.
  3. Define startup recovery / queue coalescing (`NEW-9`) and ambiguous-execution GPU lease expiry retry contracts (§4–§7, §10), and run `M5Stage3BDurableQueueIntegrationTest` in isolated CI/Testcontainers.

*(Historical workstation note — superseded by `Run 49130157795`: earlier offline local Maven compilation attempts against `<user-profile>\.m2\repository` failed in `javac` on Windows `AccessDeniedException` closing `org\slf4j\jul-to-slf4j\2.0.20\jul-to-slf4j-2.0.20.jar`; the local cache was left untouched.)*

**P2-QB verdict:** **COMPLETE (`PASS`)** — all P2-QB unit and classification requirements compile and pass `41/41` on clean `windows-latest` and `ubuntu-latest` GitHub-hosted runners with runtime `maxAttempts=1` unchanged. P2-QC Stage 1 qualification is **`QUALIFIED WITH CONDITIONS`** (`Run 49133789617`: `7/7` PASS); production implementation and P2-QD remain unauthorized.

## 12. P2-QC Stage 2 Decisions & Verified Outcomes (`2026-12-13`)

### Recorded Project Lead & Architectural Decisions
1. **Workstream A V13 Decision Gate Triggered (`BLOCKED` — `V14` Proposal Delivered):**
   - Verified empirically on PostgreSQL `19.0` (`V1`–`V13`) in [`Run 49138321026`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49138321026) (`P2QcStage2QualificationTest`, `SQLSTATE 42501` in `enforce_prediction_run_worker_fencing()`, `SQLSTATE 23514` in `chk_prediction_runs_lease_window`, `renewedWhileQueued=true`) that `V13` couples `lease_expires_at` with active worker ownership (`worker_lease_token`, `worker_id`).
   - Per the Decision Gate rule, Workstream A stopped cleanly without overloading V13 ownership, substituting immediate retries, or enabling `maxAttempts > 1`. A separate **`V14` `next_attempt_at` technical proposal** is documented in [P2_QC_STAGE2_QUALIFICATION_REPORT.md](P2_QC_STAGE2_QUALIFICATION_REPORT.md#4-technical-proposal-additive-v14-next_attempt_at-migration-not-implemented--not-created) for separate authorization (no `.sql` migration created; `V1`–`V13` unchanged).
2. **Workstream B (`NEW-5`) Approved & Implemented (`PASS WITH CONDITIONS`):**
   - `DurableInferenceQueueService.ClaimedRunLease.canonicalOutputNpzKey()` now issues immutable attempt-specific canonical paths (`sessions/{sessionId}/runs/{runId}/published/{attemptCount}_{fencingGeneration}_{workerLeaseToken}.npz`) stored in `prediction_runs.output_npz_uri`.
   - `publishVerifiedResultAndComplete()` enforces `stagingOutputNpzKey`/`canonicalOutputNpzKey` lease match, `FOR UPDATE` fencing, and collision refusal (`run.getOutputNpzKey() != null || blobStorage.exists(...)`) while preserving REST, FastAPI, and `BlobStoragePort` contracts and strictly read-only orphan reconciliation (`ArtifactReconciliationDryRunQualificationTest`, `8/8` PASS, zero deletion).
   - Verified on `p2/p2-qc-stage2` (`af62c2b`, NOT merged into `main`) in GitHub Actions [`Run 49138321026`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49138321026): **`116/116` PASS** on `ubuntu-latest` PG19 (`19` suites including `AtomicFilesystemPromotionTest` `3/3` and real child `SIGKILL` tests) and **`77/77` PASS** on `windows-latest` (`8` Windows-compatible suites; sanitized XMLs verified). `P0-02` Windows NTFS sharing-lock behavior on fixed-key `AtomicFilesystemPromotionTest` (`Run 49136919120`: `1` error) remains explicitly open for P5.
   - Runtime retries remain inactive (`PredictionRunEntity.maxAttempts = 1`); P2-QD remains unstarted.

## 13. P2-QC V14 Implementation and CI Qualification Evidence (`2026-12-14`)

- **Authorization & Branch:** Additive `V14__durable_retry_scheduling.sql` (`SHA-256: 883e9a64e5701d3f129466d6a64f5ed342570ec7d1f4c374f4dc81b3bdb23a78`) implemented on isolated branch `p2/p2-qc-v14-implementation` (commit `b9f9f91828e1c3e4987f0b17dcb1307a2d7e834f`, NOT merged into `main`).
- **Implemented Design:** Adds nullable `next_attempt_at TIMESTAMPTZ` to `prediction_runs`, enforces `chk_prediction_runs_retry_eligibility`, adds partial index `idx_prediction_runs_queued_retry_eligibility`, and updates `enforce_prediction_run_worker_fencing()` (`REVOKE ALL ... FROM PUBLIC`) so delayed retries revoke all five worker ownership columns atomically and remain governed by PostgreSQL `clock_timestamp()` (`hasClaimableQueuedRuns()`, `claimNextQueuedRun()`, `findNextDelayedRetryWait()`), paired with single-shot delayed wakeup preemption and `AtomicReference` superseded-callback isolation in `InferenceOrchestrationService`.
- **Clean-Runner CI Qualification ([`Run 49255400150`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49255400150)):** **`124/124` PASS** on `ubuntu-latest` PG19 (`21` suites, including `P2V14MigrationAndUpgradeTest` `2/2` and `P2V14DurableRetrySchedulingIntegrationTest` `6/6`) and **`77/77` PASS** on `windows-latest` (`8` suites), with zero `V1`–`V13` checksum drift and `29/29` sanitized XML artifacts (`backend/target/p2-v14-artifacts-49255400150/`).
- **Independent Reviews & Preserved Guardrails:** Security Auditor (`82276c93`) = **`PASS`**; Independent Code Reviewer (`d061f33b`) = **`PASS`**. `PredictionRunEntity.maxAttempts` remains **`1`** pending P2-QD and `NEW-9` approval; canonical `:5434` (`V12`) and `:5435` (`V13`) remain untouched. See [`P2_V14_IMPLEMENTATION_AND_QUALIFICATION_REPORT.md`](P2_V14_IMPLEMENTATION_AND_QUALIFICATION_REPORT.md).

## 14. P2-QD Implementation and CI Qualification Evidence (`2026-12-14`)

- **Authorization & Branch:** Implemented P2-QD Workstreams A, B, and C on isolated branch `p2/p2-qd-recovery` (commit `25d2ef54761db6aaeafd867d4b5a21d6d92ed4ae`, NOT merged into `main`) with workflow `.github/workflows/p2-qd-verification.yml` registered on `main` at `893bb45a5d1ecd6ec81f59b2573471fa17be500b`.
- **Implemented Design & Readiness Decision:**
  - **Workstream A (`HeartbeatOwnershipState`):** Distinguishes authoritative loss (`StaleWorkerLeaseException`, `StaleGpuLeaseException`, mismatch) from transient DB connectivity failures (`UNCERTAIN`), performs bounded renewal retries within conservative `effectiveBaselineNanos` deadline margin, cancels downstream HTTP wait under `httpWaitLock` + `Thread.interrupted()` reset on loss/exhaustion, resumes only after DB verification of the exact token/generation & unexpired lease, blocks publication/failure persistence when unconfirmed, and avoids stale `releaseLeaseSafely()` against newer GPU owners (also catching `TransactionException` in `releaseLeaseSafely`).
  - **Workstream B (Timeout & GPU Safety):** Post-dispatch `InferenceReadTimeoutException` (`REQUEST_SENT`) never retries immediately, retains DB GPU lease until authoritative expiry/recovery, and subsequent queue dispatch requires `FastApiInferenceClient.isInferenceServiceReady()` (`/internal/v1/readiness`) + `isCudaExecutionBusy()` (`/internal/v1/cuda-status`) after GPU lease acquisition.
  - **Workstream C (Recovery & Readiness Gate):** Compatible fail-closed readiness implemented natively via `AvailabilityChangeEvent<ReadinessState>` (`REFUSING_TRAFFIC` -> `503 OUT_OF_SERVICE` on `/actuator/health/readiness`, keeping `application.yml` `readinessState,db`, `show-details: never`, and `/actuator/health/liveness` `200 UP` intact). Startup recovery runs bounded backoff retries on transient DB outage without restarting the JVM; `executeIdempotentRecoveryPass()` supports safe repeated invocation without duplicate audits or post-completion readiness mutation while preserving the single-shot post-completion `IllegalStateException` guard on `recoverOrphanedRunsOnStartup()`. No periodic sweeper was added.
- **Clean-Runner CI Qualification ([`Run 49266156228`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49266156228)):** **`139/139` PASS** on `ubuntu-latest` PG19 (`24` suites, including `P2QdRecoveryAndFencingIntegrationTest` `9/9`, `P2QdReadinessAndRecoveryUnitTest` `3/3`, `ActuatorHealthConfigurationTest` `3/3`) and **`83/83` PASS** on `windows-latest` (`10` suites), with `14/14` unchanged `V1`–`V14` SHA-256 checksums and `34/34` sanitized Surefire XMLs (`UNSANITIZED_XMLS=0`).
- **Independent Reviews & `NEW-9` Dependency:** Security Auditor (`8ae9d30d`) = **`PASS`**; Independent Code Reviewer (`5df7ff86`) = **`PASS`**. `PredictionRunEntity.maxAttempts` remains **`1`**; P0 `NEW-9` queue coalescing remains separate future work required prior to retry activation. See [`P2_QD_IMPLEMENTATION_AND_QUALIFICATION_REPORT.md`](P2_QD_IMPLEMENTATION_AND_QUALIFICATION_REPORT.md).
