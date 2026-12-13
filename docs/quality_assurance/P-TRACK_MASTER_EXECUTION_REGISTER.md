# SOMNISENSE ADVANCED — P1–P7 Master Execution Register

**Register status:** Authoritative planning baseline; no P1–P7 implementation is started or implied by this document.  
**Evidence cut-off:** 2026-12-13 (Asia/Calcutta), updated after follow-up P1 Windows verification and M4 isolation check.  
**Current gate:** P1 Windows/regression verification is **`27/27` PASS** (`READY FOR PROJECT-LEAD ACCEPTANCE`, pending M4 isolated Linux/single-JVM decision or CI run; not yet `CLOSED`). P2 engineering is not authorized to begin until P1 closes and P2-specific decisions are approved. P7 remains separately gated.

## 1. Purpose and evidence rules

This register reconciles the original P1–P7 roadmap in `docs/milestones/integration/P0_MASTER_RISK_REGISTER.md` with later P1 verification, M6 acceptance, handoff constraints and the proposed P2 queue plan. The original P0 register remains the source of P3–P7 scope; this register qualifies it with later approved safeguards and evidence, but does not replace prior milestone verdicts.

Evidence labels:

- **Verified current:** directly supported by inspected implementation or the latest recorded verification evidence at this register's cutoff.
- **Historical:** a prior test/report result that was not rerun in the latest applicable verification.
- **Proposed:** target behavior, implementation, or acceptance test that has not been authorized or completed.
- **Approved:** explicitly authorized scope or protection constraint. Approval of this register is planning approval, not implementation authorization.
- **Outstanding decision:** a design or authorization question that must be answered before dependent work.

An implementation's presence is not equivalent to passing verification. Test counts apply only to the named command, environment and date. No status below implies a database was accessed, migration executed, live service exercised, or CI job passed unless stated explicitly.

## 2. Frozen boundaries and invariant controls

These controls apply to every phase:

1. Preserve accepted M1–M6 baselines and their documented conditions; do not reopen a milestone absent concrete contradictory evidence. No claim that M1–M6 proves production, clinical, HA or multi-instance readiness.
2. Preserve frozen model `P6B_Hardened6B_DualPath_PlattCal_v1`, SQE v1.0.1, model manifests/checksums, datasets and historical research baselines. No retraining or artifact replacement in P work.
3. Keep migrations V1–V13 unchanged. Canonical PostgreSQL remains V12 at `127.0.0.1:5434`. Isolated M5/M6 local runtime is `127.0.0.1:5435`, V13, with Flyway disabled. Tests requiring PostgreSQL must use disposable isolated Testcontainers or an explicitly authorized remote database, never either shared project database.
4. Preserve tenant authorization, RLS, audit, queue ownership, GPU lease/fencing and storage integrity protections. Do not weaken tests or security to obtain a pass.
5. Preserve one backend JVM, one inference worker, and GPU concurrency of at most one on the development workstation. Never run two backend JVMs simultaneously on that workstation. Multi-instance qualification requires a separate CI/remote environment and must not increase GPU concurrency; without that environment it remains deferred/partial.
6. No long soak (including 60 minutes) until workload, duration and resource limits are justified and an isolated maintenance/CI environment is authorized.
7. Artifact reconciliation defaults to read-only. Any future deletion requires dry-run inventory, configured age thresholds, active job/lease/run checks, complete DB-reference verification, audit records, safe recovery/quarantine plan and verified ownership. Never automatically delete ambiguous artifacts or artifacts with active references/leases.

## 3. Current phase status

| Track | Current status | Basis |
|---|---|---|
| P1 configuration/startup safety | **Implemented; Windows `27/27` PASS; M4 isolated run pending decision (`READY FOR PROJECT-LEAD ACCEPTANCE`)** | Follow-up Windows verification under `LAPTOP-IG5EAR97\LORD` passed preflight, both `SecurityConfigFailClosedTest` storage methods (`1/1` each), full `SecurityConfigFailClosedTest` (`6/6`), and the 5-class targeted suite (`27/27`, 0 fail/error/skip, `-javaagent` for sandboxed Mockito). Fresh `M4AdminGovernanceIntegrationTest` remains unexecuted without GitHub due to missing Ubuntu/Linux host and active unrelated `/somnisense-backend-1` JVM container. |
| P1-V artifact-publication verification | **Prepared; not executed in CI** | A manual-only Windows/Ubuntu GitHub Actions workflow was prepared. No Actions result is in the inspected evidence. The workflow is a verification mechanism, not queue remediation and not proof of publication or test success. |
| P2-Q queue/session durability | **Proposed plan only; not implemented/authorized** | `P2_IMPLEMENTATION_AND_ACCEPTANCE_PLAN.md` documents current queue behavior and a proposed design. P1 remains a prerequisite. |
| P3–P7 | **Original P0 roadmap proposal; not demonstrated complete** | Scope is in the P0 register. No phase-specific completion reports were found that close these P tracks. |

The P0/M6/A1 and P1 documents use distinct verdict systems and dates. This register does not retroactively revise them. `M6_FINAL_ACCEPTANCE_REPORT.md` records M6 `PASS WITH CONDITIONS`; it does not supersede P1's initial `BLOCKED` result or current conditional non-`CLOSED` status.

## 4. P1 — Startup and runtime safety guardrails

**Original scope:** P0-05 startup/Flyway target protection and P0-10 actuator-info configuration/security discrepancy; no migration.  
**Current status:** implementation verified; Windows preflight and `27/27` targeted P1 regression suite **PASS**; formal `CLOSED` status awaits M4 isolated Linux/single-JVM verification or explicit Project-Lead acceptance of historical M6 `2/2` evidence (`READY FOR PROJECT-LEAD ACCEPTANCE`).

### Verified current evidence

- Windows Java 25 preflight under workstation account `LAPTOP-IG5EAR97\LORD` passed across `C:\Windows`, `C:\Users\LORD`, `C:\Users\LORD\Downloads`, workspace root, newly created `backend/target` directory, and `java.io.tmpdir` (`toRealPath()`, `toRealPath(NOFOLLOW_LINKS)`, non-symlink attributes, read/write round-trips). `C:\Users\LORD\Downloads` had zero reparse points/junctions (`Attrs=ReadOnly, Directory`); the earlier `AccessDeniedException` occurred only under `LAPTOP-IG5EAR97\CodexSandboxOffline`.
- Separate offline Windows Maven runs all passed with 0 failures, 0 errors, and 0 skips (`SecurityConfigFailClosedTest#storageAdapterRejectsPathTraversalAndDrivePrefixedKeys` `1/1`, `SecurityConfigFailClosedTest#storageAdapterRejectsBlankRootAndResolvesPortableForwardSlashTempDir` `1/1`, full `SecurityConfigFailClosedTest` `6/6`).
- Follow-up 5-class targeted run in `P1_FINAL_VERIFICATION_REPORT.md` (§G2): **27 tests; 27 passed, 0 failures, 0 errors, 0 skipped** (`ActuatorHealthConfigurationTest` 3/3, `DatabaseStartupSafetyTest` 16/16, `OperationalMetricsTest` 1/1, `RequestCorrelationTest` 1/1, `SecurityConfigFailClosedTest` 6/6; cached `-javaagent:...\byte-buddy-agent-1.18.17.jar` supplied via `-DargLine` in Antigravity's Low Mandatory Level sandbox). No source or test assertions were weakened.
- `M4AdminGovernanceIntegrationTest` static config is verified isolated (`postgres:19.0-alpine3.23`, `@DynamicPropertySource` `postgres::getJdbcUrl`, `spring.flyway.enabled=true`, `@TempDir`, `@AfterAll postgres.stop()`, no fixed port or host volume). Fresh local execution was **not run** because two workstation prerequisites were unmet without GitHub: host OS is Windows 11 with no Linux/Ubuntu WSL distro (`wsl --list --verbose` lists only `docker-desktop`), and unrelated `/somnisense-backend-1` JVM container was already running concurrently (`Up 4 hours`, `4.98 GiB` free host RAM). Historical M6 `2/2` evidence exists (`M6_FINAL_ACCEPTANCE_REPORT.md`).
- A separate manual-only Actions workflow exists in `.github/workflows/p1-independent-verification.yml` for independent Windows filesystem and Ubuntu M4 verification. It has not executed. Its existence is not test evidence.
- The P1 report corrects the local configuration description: `application-local.yml` defaults Flyway to true; ordinary `:5435` runtime requires explicit Flyway false. The runbook documents this fail-closed behavior.

### Exact closure blockers and evidence required

1. **Windows filesystem path tests (CLEARED locally):** Passed preflight, both named methods (`1/1` each), full `SecurityConfigFailClosedTest` (`6/6`), and 5-class suite (`27/27`) under workstation account `LAPTOP-IG5EAR97\LORD` with zero code/assertion weakening.
2. **M4 isolation (OUTSTANDING DECISION / ENVIRONMENT PREREQUISITE):** Either run only `M4AdminGovernanceIntegrationTest` on an isolated Ubuntu/Linux host/runner with Docker/Testcontainers and zero simultaneous backend JVMs (capturing Surefire XML and start/stop lifecycle evidence without touching `:5434`/`:5435`), **or** record an explicit Project-Lead acceptance decision accepting existing historical M6 `2/2` M4 evidence.
3. Configuration/default docs and `V1`–`V13` SHA-256 baseline hashes verified consistent (`0` drift).

**P1 acceptance:** With Windows `27/27` verification complete, P1 is **READY FOR PROJECT-LEAD ACCEPTANCE** and awaits resolution of the single outstanding M4 gate (fresh isolated Ubuntu/Linux single-JVM Testcontainers run vs explicit historical `2/2` acceptance) before transitioning to `CLOSED`. P1-V completion means verification only; no GitHub Actions run is presumed here.

## 5. P1-V — Artifact-publication verification (separate verification lane)

**Purpose:** provide isolated Windows and M4 CI evidence for P1 closure. This is not P2 and makes no application change.

**Dependencies/order:** P1 workflow must be reviewed and made available in the intended personal repository by the authorized publication process; then a human manually dispatches it. No automatic dispatch, deployment or publication is authorized by this register. Windows preflight gates its Maven tests; Ubuntu Docker/container preflight and source isolation check gate M4.

**Acceptance/deliverables:** both jobs complete successfully; Windows method/class/regression reports show zero failures/errors/skips; M4 Surefire report shows successful test counts and sanitized Testcontainers lifecycle evidence; uploaded artifacts are sanitized and retained under the workflow policy; manual trigger and workflow run URL/commit SHA are recorded. A skipped job, absent report, failed preflight or unavailable remote is an incomplete result, not a pass.

**Current status:** workflow prepared in the local worktree; remote publication and GitHub execution were not verified in the evidence inspected for this register. No claim of CI pass.

## 6. P2-Q — Durable queue, retry and recovery resilience

**Source:** original P0 roadmap P2 plus current proposed `P2_IMPLEMENTATION_AND_ACCEPTANCE_PLAN.md`. P0 NEW-5/6/7 and selected NEW-9 queue/coalescing scope remain the authoritative queue work. P1-V is expressly excluded from P2-Q.

### Verified current behavior

- `PredictionRunEntity` initializes `attemptCount=0`, `maxAttempts=1`. Queue failure handling retries only if classified transient and attempts remain; with current default, a claimed transient failure has no retry allowance.
- `DurableInferenceQueueService` has exception/code-based transient and permanent categories. Retry/terminal DB updates check run ID, worker lease token, fencing generation, lease expiry and status. Per-attempt output keys encode attempt/fence/token.
- Recovery is startup-event driven in `InferenceOrchestrationService`; no periodic recovery sweeper is established by the inspected path. Expired queued claims below max attempts can be requeued; exhausted claims and expired/unleased in-flight stages can be marked failed. The P0 risk records heartbeat transient failure/claim-hiccup cases that require injection testing.
- GPU lease service uses token and generation fencing for acquire/renew/release and expired lease recovery. Existing unit and Testcontainers suites cover durable queue and GPU lease baseline behavior but do not prove all proposed retry/backoff/recovery cases.
- V13 contains the existing queue/GPU lease schema; current plan does not authorize schema change.

### Proposed P2-Q scope and implementation order

1. **P2-QA policy decision:** approve attempt count/default (current plan suggests at most 3), which failure codes are transient, backoff/clock design, terminal session lifecycle, recovery readiness policy, and whether user retry creates a new run or changes session state.
2. **P2-QB unit policy:** classification, max-attempt bounds, deterministic clock/random injection, retry eligibility and bounded exponential backoff.
3. **P2-QC transactional idempotency:** claim fencing, retry delay/claim eligibility, attempt artifact isolation, duplicate-result prevention, canonical artifact/DB consistency (NEW-5), audit outcomes. If V13 cannot support durable delay, submit a separate V14 proposal; do not edit V1–V13.
4. **P2-QD heartbeat and recovery:** lease-loss cancellation, interrupted worker/shutdown handling, idempotent startup/recovery retry and transient DB failure handling. A periodic sweeper is a design choice, not preapproved; any distributed scheduling must be fenced before multi-instance use.
5. **P2-QE isolated failure injection:** Testcontainers PG19 only; inject worker/process interruption, DB outage during claim/heartbeat/requeue/recovery, inference timeouts and stale lease completion. No shared DB.
6. **P2-QF regression and review:** queue, GPU fencing, tenant RLS, storage, M4 and P1 regression suites; independent review and exact evidence.

### Proposed acceptance criteria

- With approved max attempts, transient failures retry only to that bound; permanent failures do not retry; delays are nonnegative/capped and no early claim or busy-loop occurs.
- Concurrent claimers yield exactly one valid lease per run; stale worker attempts cannot commit DB results or canonical artifacts; repeated recovery is idempotent and creates no duplicate final result/audit effects.
- Injected heartbeat/DB failures prevent unfenced inference publication and allow recovery after authoritative lease expiry; interruption at claim, inference, staging, promotion and DB-commit boundaries preserves old canonical output and isolates incomplete attempts.
- No cross-tenant queue visibility/mutation; GPU execution/lease concurrency remains one; no secrets or sensitive payloads in telemetry.
- Existing M1–M6 contracts and tests remain valid; all reports include exact counts. No migration unless separately approved.

**Risks:** retry storms, duplicate compute, incorrect transient classification, session-state bricking, DB clock assumptions, heartbeat races and orphan accumulation. **Rollback:** return attempt policy to one while retaining fencing and audit behavior; preserve diagnostic artifacts; no destructive cleanup or migration rollback.

**Status:** proposed only; P1 closure and explicit approval of P2 decisions are prerequisites.

## 7. P3 — Inference timeline and memory-budget integrity

**Original P0 scope:** NEW-8 asymmetric audio/SpO₂ timeline and `sync_intercept_s` contract; NEW-9 GPU memory reservation lifetime through four-fold inference and `.npz` serialization. No migration.

**Status:** proposed; no P3 completion evidence found. Do not treat historical M1–M6 inference acceptance as closure of these specific edge cases.

**Dependencies:** preserve M1 model/SQE and preprocessing contracts; use isolated Python tests and resource-bounded GPU CI where available. No GPU concurrency increase.

**Acceptance:** focused `inference_service/tests/` prove 60-second WAV + 10-second SpO₂ without silent audio truncation (mask/tail semantics explicitly asserted); nonzero sync intercept is honored without SpO₂; active 4-fold inference retains memory reservation through serialization and concurrent `/quality-audit` rejects or safely queues according to documented contract. GPU active execution stays <=1. Verify parity against frozen bundle; no model artifact changes.

**Deliverables:** timeline contract decision, focused tests/failure evidence, updated technical note if contract is clarified, regression report.

**Outstanding decision:** canonical behavior for tails lacking SpO₂ and explicit user-visible quality/coverage semantics must be specified before code changes.

## 8. P4 — Security defense-in-depth and metrics hygiene

**Original P0 scope:** P0-01 local JWT role-retention behavior; NEW-3 configured issuer enforcement wrapper; NEW-9 bounded/synchronized metrics maps; NEW-1 encoded-path/multipart pre-buffer authorization integration test. No migration.

**Status:** proposed; P0 register remains the scope source. M3/M6 security and telemetry milestone evidence is not proof that these exact regression cases are closed.

**Dependencies:** P1 baseline verified; preserve auth, tenant isolation and current OIDC delegate validation; ensure HTTP test uses embedded server only, no DB unless disposable fixture is necessary.

**Acceptance:** tests prove immediate local-dev authority revocation, mismatched configured issuer rejection, encoded/normalized multipart paths rejected before body buffering, bounded metric label cardinality/map eviction under repeated tenants, and unchanged tenant security. Test under MockMvc/embedded Tomcat as specified in P0. No secret-bearing logs.

**Deliverables:** focused tests, security review, cardinality/resource measurements and regression report.

**Outstanding decisions:** identify only a demonstrated code gap; do not broaden scope into new identity infrastructure or speculative hardening.

## 9. P5 — Consolidated CI and test-suite remediation

**Original P0 scope:** remediate seven legacy pre-V12 backend test harnesses for `DbContextHolder`, stabilize Windows `AtomicFilesystemPromotionTest` sharing-lock test, and execute consolidated component verification. No migration.

**Status:** proposed; no consolidated P5 completion evidence found. The P1 Windows filesystem blockage and P1-V workflow are prerequisites/evidence inputs, not proof of P5 completion.

**Dependencies:** P1 closed; P2–P4 fixes integrated and their focused tests pass. Run full verification only in appropriately isolated CI. No broad local workstation stress or concurrent backend JVMs.

**Acceptance:** all 28+ backend Java classes (reconcile the exact current class count before setting the gate) report 0 failures/errors; inference and simulator tests plus `uv lock --check`; root suite's 207 historical tests rerun or reconciled to current count with 0 failures/errors; frontend typecheck, lint, unit tests and production build pass; frozen M1 27/27 SHA-256 evidence is revalidated without artifact changes. Preserve exact tool versions, commands, reports and test inventories.

**Deliverables:** CI definitions/results, sanitized reports, test-count inventory, migration/model checksum evidence and independent release review.

**Outstanding decision:** CI environment and source of the historical 207-root-test expected count must be confirmed; changed counts require reconciliation, not forced matching.

## 10. P6 — Least-privilege RLS and storage lifecycle

**Original P0 scope:** remove `ROLE_system_admin` DB elevation in `PatientPortalSummaryService` and `DurableInferenceQueueService.loadClaimedRunInputs` via additive V14; storage `fsync`, audit for committed-blob deletion, and age/DB-guarded staging/attempt garbage collection. Original register labels V14 as the only migration. V14 is **proposed and requires separate explicit authorization**; this register does not approve it.

**Status:** proposed; no V14 or cleanup implementation authorized. M6-A documentation/dry-run qualification is not production reconciliation or cleanup.

**Dependencies:** P1–P5 evidence and specific approval for migration/storage lifecycle work; backup/restore policy reviewed; prove tenant access projections without broad system-admin DB context. Any deletion begins in dry-run only.

**Acceptance:** isolated PG19 clean boot and V13→V14 migration tests only after authorization; adversarial RLS tests prove patient/system-worker least privilege without system-admin elevation; V1–V13 checksum baseline unchanged. Storage crash durability/fsync semantics experimentally documented per supported filesystem. Reconciliation must classify referenced, unreferenced, missing, ambiguous and unsafe entries; incomplete DB reference queries fail closed; require two stable inventories, age/grace thresholds, active run/job/lease protections, database reference checks, audit trail, recovery before deletion, race controls, repeatability and restart safety. Default remains read-only; no ambiguous or actively protected artifact is auto-deleted.

**Deliverables:** approved migration design/rollback, isolated migration and RLS evidence, storage durability evidence, reconciliation runbook/audit format, dry-run qualification, and only then separately approved deletion implementation.

**Outstanding decisions:** authorize V14 or select an approved no-schema design; exact age/grace periods, ownership proof, audit retention and recovery/quarantine approach. Do not infer these values.

## 11. P7 — Production cutover, HA and endurance (separate gate)

**Original P0 scope:** off-device backup and authorized canonical `:5434` cutover, live OIDC failover, justified 60-minute soak, and multi-instance readiness. P7 was explicitly “separately approved.” This register does not grant that authorization.

**Status:** separately gated; not ready for execution based on current evidence. M6 multi-instance and endurance limitations remain deferred/partial; controlled academic single-host readiness is not production readiness.

**Dependencies:** P1–P6 completed/accepted as applicable; off-device backup/restore evidence; change-control/rollback plan; separate CI/remote topology. Never perform destructive cutover against canonical DB from local development. No workstation multi-instance runs.

**Acceptance:** independently approved recovery-point/recovery-time objectives demonstrated using off-device backup/restore; canonical cutover rehearsed on disposable clone then separately authorized; OIDC failover tested in a representative isolated environment; workload/resource model justifies soak duration and caps RAM/CPU/disk/GPU before execution; multi-instance qualification runs only in separate CI/remote environment and proves shared storage/queue/security consistency while GPU concurrency remains <=1. If separate environment is unavailable, record multi-instance as deferred/partial. No 60-minute soak until workload and resource limits are justified.

**Deliverables:** separate P7 charter/approval, environment topology and threat model, backup/restore reports, cutover/rollback rehearsal, OIDC failover results, resource budget, soak evidence and multi-instance report.

## 12. Dependency and execution sequence

```text
P1 implementation review + P1-V publication/manual dispatch
                   │
                   ▼
       P1 closure evidence and acceptance
                   │
                   ▼
       P2-Q policy decisions and approval
                   │
                   ▼
        P2-Q unit → transactional → recovery
                   │
                   ▼
          P3 inference integrity
                   │
                   ▼
          P4 security/metrics
                   │
                   ▼
      P5 consolidated CI/regressions
                   │
                   ▼
       P6 separately authorized V14/storage lifecycle
                   │
                   ▼
        P7 separately gated qualification
```

Parallel work is permitted only where dependencies do not overlap and resource/security safeguards hold. P1-V is a verification lane under P1, not a predecessor engineering phase. P6 migration authorization may require a separate decision gate even after P5. P7 cannot be inferred from completion of earlier phases.

## 13. Outstanding decisions register

| Decision | Required before | Current disposition |
|---|---|---|
| Publish/dispatch P1-V workflow vs accept local Windows `27/27` + historical M6 M4 evidence | P1 closure | Local Windows `27/27` passed (`2026-12-13`). M4 isolated Linux/single-JVM prerequisite unmet without GitHub; P1-V prepared but unexecuted. |
| Accept M4 historical `2/2` evidence versus require isolated fresh Linux/single-JVM Testcontainers run | P1 closure | `M4AdminGovernanceIntegrationTest` source isolation verified; fresh run blocked locally by Windows host + concurrent `/somnisense-backend-1` JVM container. Awaits Project-Lead decision. |
| P2 attempt limit/default, transient error taxonomy and backoff | P2-Q implementation | Proposed max 3, 2s base/30s cap only; not approved. |
| Failed-session/user retry semantics and recovery readiness policy | P2-Q implementation | Open. |
| Durable backoff requiring V14 or compatible V13 mechanism | P2-Q implementation | Open; V1–V13 frozen. |
| P3 asymmetric timeline/tail coverage semantics | P3 implementation | Open. |
| P5 CI environment and current test inventories/counts | P5 | Open; historical counts must be reconciled. |
| V14 least-privilege/storage lifecycle authorization | P6 | Proposed only; separate explicit authorization required. |
| Artifact ownership, age/grace, audit retention, recovery before deletion | P6 cleanup design | Open; read-only default and safety invariants mandatory. |
| P7 topology, backup objectives, cutover, OIDC failover, soak resource budget | P7 | Separate charter and approval required. |

## 14. Source documents and implementation evidence

Primary planning/status sources:

- `docs/milestones/integration/P0_MASTER_RISK_REGISTER.md` — authoritative original P1–P7 scope and P0 findings.
- `docs/quality_assurance/P1_FINAL_VERIFICATION_REPORT.md` — initial `CodexSandboxOffline` Windows errors, follow-up `27/27` Windows PASS evidence, M4 isolated-environment limitation, configuration/migration evidence.
- `docs/quality_assurance/P1_WINDOWS_FILESYSTEM_ROOT_CAUSE_REPORT.md` — standalone Java path probe, environment-vs-application assessment and CI/M4 procedures.
- `docs/milestones/integration/P1_CONFIGURATION_SAFETY_REMEDIATION_REPORT.md` — P1 implementation history and addenda; historical sections retain earlier statuses.
- `docs/quality_assurance/P2_IMPLEMENTATION_AND_ACCEPTANCE_PLAN.md` — proposed queue policy and tests; not implementation approval.
- `docs/milestones/integration/M6_FINAL_ACCEPTANCE_REPORT.md` and `docs/engineering/SOMNISENSE_ADVANCED_FINAL_PROJECT_HANDOFF.md` — M1–M6 conditions and post-M6 operating constraints.
- `docs/engineering/M6_A_STORAGE_DURABILITY_SPECIFICATION.md`, `M6_A_ARTIFACT_RECONCILIATION_DESIGN.md`, `M6_A_RECONCILIATION_DRY_RUN_QUALIFICATION.md` — storage guarantees/limitations and read-only reconciliation requirements.
- `docs/engineering/LOCAL_OPERATIONS_RUNBOOK.md`, `WINDOWS_11_DEVELOPER_SETUP.md`, `ENVIRONMENT_AND_SECURITY_CONFIGURATION.md` — documented runtime configuration and safety procedures.
- `docs/architecture/ADVANCED_TARGET_ARCHITECTURE.md`, `docs/architecture/PHASE_6B_BACKEND_ARCHITECTURE_DESIGN.md` — architecture boundaries.

Implementation evidence inspected for P2 includes `backend/src/main/java/com/somnisense/advanced/domain/PredictionRunEntity.java`, `service/DurableInferenceQueueService.java`, `service/InferenceOrchestrationService.java`, and `service/GpuResourceLeaseService.java`; tests include `M5Stage3BDurableQueueUnitTest`, `M5Stage3BDurableQueueIntegrationTest`, `M5Stage3CGpuLeaseUnitTest`, `M5Stage3CGpuLeaseIntegrationTest`, and `M4AdminGovernanceIntegrationTest`. Migrations V1–V13 were identified by repository inventory; no migration was executed for this register.

## 15. Final status statement

P1 Windows filesystem & startup-safety verification is **`27/27` PASS**, leaving P1 **READY FOR PROJECT-LEAD ACCEPTANCE** conditional on resolving the single remaining M4 gate (fresh isolated Ubuntu/Linux single-JVM Testcontainers execution vs explicit Project-Lead acceptance of historical M6 `2/2` evidence). P1-V is prepared but unexecuted. P2-Q is proposed and awaits P1 closure plus policy approval. P3–P7 retain the original P0 roadmap scope, are not represented as complete, and require their stated evidence; V14 and all P7 work remain separately gated. No P1–P7 implementation is authorized by this register.
