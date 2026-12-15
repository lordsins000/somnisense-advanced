# SOMNISENSE ADVANCED — P2 Final Closure & Integration Readiness Report

**Programme:** P1 Closure + P2 Queue Durability & Reliability (`P2-QB`, `P2-QC`, `V14`, `P2-QD`, `P0 NEW-9`, `P2-QE`, `P2-QF`)  
**Verdict:** **`PASS WITH CONDITIONS`**  
**Closure Documentation Branch:** `p2/p2-final-closure-readiness` *(branched from `p2/p2-qf-final-regression-acceptance` @ `4188079`; NOT merged into `main`)*  
**Starting Baseline (`P2-QF`):** `4188079` (`418807988bd402305eafcd2bbd086d35df8ff6ee`, report) / `718af3b` (CI-verified commit, Run [`49509519023`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49509519023))  
**Repository:** `lordsins000/somnisense-advanced` (`PRIVATE`)  
**Date:** 2026-12-15  

---

## 1. Executive Summary & Overall P2 Status

The SOMNISENSE ADVANCED **P2 Reliability & Queue Durability Programme** is **technically complete and verified with zero P2 production defects (`PASS WITH CONDITIONS`)**. Across isolated PostgreSQL `19.0-alpine3.23` (`FORCE ROW LEVEL SECURITY`, Flyway `V1`–`V14`), Windows CI unit/storage/security checks, offline Python/frontend suites, frozen M1 bundle integrity checks, and independent adversarial code and security reviews:

- **Core P2 Engineering Delivered & Qualified:** Phase-aware retry classification (`InferenceRetryPolicy`), immutable attempt-specific artifact publication (`P0 NEW-5`), additive PostgreSQL `next_attempt_at` retry scheduling (`V14`), heartbeat transient-DB-outage tolerance + authoritative fencing + readiness-gated idempotent startup recovery + read-timeout GPU retention (`P2-QD`), and race-safe per-tenant queue drain coalescing with non-failing executor saturation deferral (`P0 NEW-9`).
- **Cumulative Cross-Component & Final Regression Evidence:** P2-QE verified all 10 combined failure scenarios cleanly ([Run `49323459118`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49323459118): `27/27` Ubuntu `153/153`, `11/11` Windows `88/88`), and P2-QF expanded regression coverage to **`31/31` Ubuntu suites (`165/165` PASS)** and **`15/15` Windows suites (`100/100` PASS)** ([Run `49509519023`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49509519023)), alongside offline `inference_service` (`25/25`), `simulator_service` (`12/12`), `frontend` (`18/18` files / `95/95` + `tsc 0` + `eslint 0`), frozen M1 bundle (`27/27`, `0` mismatches), and `V1`–`V14` checksum parity (`14/14`).
- **Strict Preservation Enforced:** `PredictionRunEntity.maxAttempts = 1` (runtime auto-retries disabled), `V1`–`V14` unchanged, no `V15`, SOMNISENSE Basic & frozen M1 model untouched, canonical `:5434` (`V12`) & isolated demo `:5435` (`V13`) untouched, and `main` code untouched.
- **Why Verdict is `PASS WITH CONDITIONS` (Not Unconditional `PASS`):** All code-level P2 requirements pass, **but** promotion, cutover, and activation remain explicitly gated on documented conditions: (1) resolving the `.github/workflows/p2-qe-verification.yml` add/add conflict against `origin/main` before branch merge; (2) preserving `V13`/`V14` non-cutover & off-device DR backup gates before touching `:5434`/`:5435` and re-qualifying `M3BOidcBffSecurityIntegrationTest` before production OIDC deployment; (3) gating `maxAttempts > 1` on physical RTX 5050 CUDA + P2 telemetry verification and explicit Project Lead authorization; and (4) tracking deferred `M6-D` multi-instance, `M6-E` 60-minute soak, Windows `P0-02`, and legacy P5 test-harness modernizations without silently waiving any gap.

---

## 2. Complete Milestone Acceptance Matrix (P1 through P2-QF)

| Milestone | Scope | Branch | Verdict | Primary CI / Evidence Run | Independent Reviews |
|---|---|---|---|---|---|
| **P1** | Datasource & Flyway `:5434`/`:5435` fail-closed startup & storage guards | `p1/independent-verification` *(merged to `main` via PR #1 `352b98c`)* | **PASS (CLOSED)** | [`49122995113`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49122995113) (`27/27` Windows + `2/2` Ubuntu M4) | [`P1_FINAL_VERIFICATION_REPORT.md`](P1_FINAL_VERIFICATION_REPORT.md) |
| **P2-QB** | `InferenceRetryPolicy` (phase-aware classification, `<= 3` total attempts, 2s..30s full jitter, `maxAttempts=1` default) | `p2/p2-qb-verification` | **PASS** | [`49130157795`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49130157795) (`41/41` Ubuntu & Windows) | Independent verifier `e608770c` (`PASS`) |
| **P2-QC Stage 1** | Technical qualification of V13 scheduling vs P0 NEW-5 canonical overwrite hazard | `p2/p2-qc-stage1-qualification` | **QUALIFIED WITH CONDITIONS** | [`49133789617`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49133789617) (`7/7` Ubuntu PG19) | Independent reviewer `30ac3123` |
| **P2-QC Stage 2** | Workstream A (`V13` Decision Gate triggered) & Workstream B (`P0 NEW-5` immutable attempt publication) | `p2/p2-qc-stage2` | **WS-A: `BLOCKED`** *(-> `V14`)* / **WS-B: `PASS WITH CONDITIONS`** | [`49138321026`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49138321026) (`116/116` Ubuntu 19 suites; `77/77` Windows 8 suites) | Reviewer `03cb28fe` & Security `4610177d` (`PASS WITH CONDITIONS`) |
| **V14 (P2-QC)** | Additive `V14__durable_retry_scheduling.sql` (`next_attempt_at`), PG clock claim gating, atomic 5-field ownership revocation | `p2/p2-qc-v14-implementation` | **PASS** | [`49255400150`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49255400150) (`124/124` Ubuntu 21 suites; `77/77` Windows 8 suites) | Security `82276c93` (`PASS`), Reviewer `d061f33b` (`PASS`) |
| **P2-QD** | Heartbeat transient DB outage recovery vs authoritative loss, read-timeout GPU retention, fail-closed readiness & idempotent startup recovery | `p2/p2-qd-recovery` | **PASS** | [`49266156228`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49266156228) (`139/139` Ubuntu 24 suites; `83/83` Windows 10 suites) | Security `8ae9d30d` (`PASS`), Reviewer `5df7ff86` (`PASS`) |
| **P0 NEW-9** | Tenant-level single-flight queue drain coalescing (`TenantDrainSlot`), drain-exit race fix, non-failing saturation/shutdown deferral | `p0/new-9-tenant-drain-coalescing` | **PASS** | [`49310139359`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49310139359) (`148/148` Ubuntu 26 suites; `88/88` Windows 11 suites) | Security `f30fb4e2` (`PASS`), Reviewer `3131b5ed` (`PASS`) |
| **P2-QE** | Consolidated cross-component integration & 10 failure-injection scenarios (verification-only) | `p2/p2-qe-consolidated-verification` | **PASS** | [`49323459118`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49323459118) (`153/153` Ubuntu 27 suites; `88/88` Windows 11 suites) | Security `96a1f993` (`PASS`), Reviewer `950a3b34` (`PASS`) |
| **P2-QF** | Final full compatible regression (31 Ubuntu + 15 Windows suites), offline Python/frontend/M1 bundle verification & gap reconciliation | `p2/p2-qf-final-regression-acceptance` | **PASS WITH CONDITIONS** | [`49509519023`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49509519023) (`165/165` Ubuntu 31 suites; `100/100` Windows 15 suites) | Reviewer `db0c0274` (`PASS`), Security `abc0611b` (`PASS WITH CONDITIONS`) |

---

## 3. Verified Commit, Branch & Merge-State Inventory

### 3.1 Commit Role Classification Across the P1–P2 Lineage

| Stage | Branch | Workflow Reg. (`main`) | Implementation / Test Commit | CI-Verified Commit | Final Report Commit | Ancestor of `HEAD`? |
|---|---|---|---|---|---|---|
| **P1** | `p1/independent-verification` | `352b98c` *(PR #1 merge to `main`)* | `0de40a6`, `c791acf` | `c791acf` | `f1b46ef` | **Yes** |
| **P2-QB** | `p2/p2-qb-verification` | `76e0a57` *(in `main`)* | `2e8c275` | `2e8c275` | `b3d4189` | **Yes** |
| **P2-QC Stage 1** | `p2/p2-qc-stage1-qualification` | `1cc259c` *(in `main`)* | `9dfe8e1`, `6a6655f` *(test-only)* | `6a6655f` | `34b065d` | **Yes** |
| **P2-QC Stage 2** | `p2/p2-qc-stage2` | `fc7623c`..`efabce0` *(in `main`)* | `6b2f2ff`..`af62c2b` | `af62c2b` | `33027f5` | **Yes** |
| **V14 (P2-QC)** | `p2/p2-qc-v14-implementation` | `8f80a95` *(local `main` HEAD)* | `4e05b2d`..`b9f9f91` | `b9f9f91` | `a36c3c2` | **Yes** |
| **P2-QD** | `p2/p2-qd-recovery` | `893bb45` *(`origin/main`)* | `577b1ff`..`25d2ef5` | `25d2ef5` | `fcc01fb` | **Yes** |
| **P0 NEW-9** | `p0/new-9-tenant-drain-coalescing` | `bb7e7af`, `f7afc09` *(`origin/main`)* | `5b798e2`..`3e9fdfe` | `3e9fdfe` | `16007db` | **Yes** |
| **P2-QE** | `p2/p2-qe-consolidated-verification` | `c92d745` *(`origin/main`, stale copy)* | `c76cfe5`..`c744950` *(test+CI)* | `c744950` | `7b8e3c8` | **Yes** |
| **P2-QF** | `p2/p2-qf-final-regression-acceptance` | `651b570` *(`origin/main` HEAD)* | `718af3b` *(CI workflow)* | `718af3b` | `4188079` | **Yes** |
| **P2 Closure** | `p2/p2-final-closure-readiness` | — | — | `718af3b` *(inherited)* | *(Report on this branch)* | **`HEAD`** |

> **Important State Finding (`origin/main` vs `local main` vs Feature Chain):** Every P1/P2 feature branch forms a single linear ancestor chain up to `4188079` / `p2/p2-final-closure-readiness`. Only manual `workflow_dispatch` workflow files were registered on `origin/main` (`893bb45` -> `651b570`, placing `origin/main` 5 commits ahead of local `main` `8f80a95`). **Zero P2 application code, tests, or `V14` migrations have been merged into `main` or `origin/main`.**

### 3.2 Branch & Merge Topology

```mermaid
gitGraph
    commit id: "352b98c (P1 PR #1)"
    commit id: "76e0a57 (main: p2-qb wf)"
    branch p2-chain
    checkout p2-chain
    commit id: "2e8c275..b3d4189 (P2-QB)"
    commit id: "6a6655f..34b065d (QC-S1)"
    commit id: "af62c2b..33027f5 (QC-S2)"
    commit id: "b9f9f91..a36c3c2 (V14)"
    commit id: "25d2ef5..fcc01fb (P2-QD)"
    commit id: "3e9fdfe..16007db (NEW-9)"
    commit id: "c744950..7b8e3c8 (P2-QE)"
    commit id: "718af3b..4188079 (P2-QF)"
    checkout main
    commit id: "1cc259c (qc-s1 wf)"
    commit id: "fc7623c..efabce0 (qc-s2 wf)"
    commit id: "8f80a95 (v14 wf)"
    commit id: "893bb45 (qd wf)"
    commit id: "bb7e7af..f7afc09 (new9 wf)"
    commit id: "c92d745 (stale qe wf)"
    commit id: "651b570 (qf wf / origin/main)"
```

- **Dry-Run Merge Check (`git fetch origin main` + `git merge-tree --write-tree`):**
  - `git merge-tree --write-tree main HEAD` (`8f80a95` vs `4188079`): exit **`0`** (zero conflicts against local `main`).
  - `git merge-tree --write-tree origin/main HEAD` (`651b570` vs `4188079`, after `git fetch origin main` updated local tracking ref `c92d745..651b570`): exit **`1`** — **single add/add conflict on `.github/workflows/p2-qe-verification.yml`** (`origin/main` holds initial `c92d745` blob `6b82b05`, whereas `HEAD` holds reviewer-hardened `21a470e` blob `0656168`; `.github/workflows/p2-qf-verification.yml` auto-merges cleanly). Zero conflicts exist on any Java, SQL, or QA report file!

---

## 4. Consolidated Verification Summary (`V1`–`V14`, CI & Offline Checks)

- **Cumulative CI Scope vs `main` (`git diff --stat main..4188079`):** `38` files changed (`+11,060 / -228`), comprising **`1` migration (`V14`)**, **`6` backend Java classes**, **`17` backend test/helper files** (`7` updated + `10` new), **`5` CI workflow files** added/updated post-`76e0a57`, and **`9` QA documents** (`10` with this closure report).
- **Latest Authoritative CI ([Run `49509519023`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49509519023)):**
  - **Ubuntu PG19 (`31/31` suites):** `165/165` PASS (`0` fail, `0` err, `0` skip, `unsanitized=0`, `LOG_UNSANITIZED=0`).
  - **Windows (`15/15` suites):** `100/100` PASS (`0` fail, `0` err, `0` skip, `unsanitized=0`).
  - **Flyway `V1`–`V14` Checksums (`migration-sha256.txt`):** `14/14` matched committed SQL verbatim (`V12=c12d1905c14051a5ac39fb2277fd4744bd155c61259e2771c28410e71dc8d2c0`, `V13=27b8939ebeb13483553eb55171c9569bf3aaa49cd01ba9e0ecc1eeceeba28b40`, `V14=883e9a64e5701d3f129466d6a64f5ed342570ec7d1f4c374f4dc81b3bdb23a78`).
- **Offline Workstation Suite Verification:** `inference_service/tests` (`25/25`, `uv lock --check` `91` pkgs), `simulator_service/tests` (`12/12`, `uv lock --check` `32` pkgs), `frontend` (`tsc` `0`, `eslint` `0`, `vitest` `18/18` files / `95/95` tests), and frozen M1 bundle `P6B_Hardened6B_DualPath_PlattCal_v1` `1.0.0` (`27/27` artifacts, `0` mismatches).

---

## 5. Classification of All Outstanding Acceptance Conditions & Observations

Every P2-QF condition and newly identified integration check is classified below without silent waivers:

| # | Condition / Observation | Category | Evidence & Rationale |
|---|---|---|---|
| **C0** | **Merge conflict on `.github/workflows/p2-qe-verification.yml` (`origin/main` `6b82b05` vs `HEAD` `0656168`) & pre-merge `origin/main` sync** | **1. Required before branch promotion** | `git merge-tree --write-tree origin/main HEAD` exited `1` solely on `p2-qe-verification.yml` because `origin/main` holds `c92d745` while `21a470e` hardened the Windows XML gate. Fast-forward/fetch local `main` to `origin/main`, resolve conflict taking `HEAD` (`0656168`), preserve all 6 pre-existing local modified files, and pass post-resolution CI before merging to `main`. |
| **C1** | **`M3BOidcBffSecurityIntegrationTest` excluded (`3` unbound BFF/SQL harness failures)** | **2. Required before database cutover/deployment** *(for production OIDC BFF mode; P5 harness backlog for P2 branch merge)* | Unit/frontend CSRF/BFF tests and `V12` SQL policies pass, **but** no live Spring OIDC BFF login/PKCE/back-channel logout integration suite executed under V12 `FORCE RLS` after `M3B` froze pre-V12 (`M3_C_PRE_CUTOVER_READINESS_REPORT.md`). Production OIDC BFF deployment requires modernizing and passing `M3B` (`ROLE_bff_session_store` / `ROLE_system_admin` bindings). |
| **C2** | **Other `6` excluded pre-V12 legacy integration suites (`M1A`, `M1B2`, `M1C3`, `M1C4`, `M1C5Hardening`, `M3A` — `12` pre-V12 unbound-JDBC/pre-D2 cases + local `.venv`/`I:\` bundle deps on `M1C3`/`M1C4`/`M1C5Hardening`)** | **4. Deferred operational or hardware validation** *(P5 test-harness modernization; compensating coverage active)* | All runtime contracts tested by `M1C3`/`M1C4`/`M1C5Hardening`/`M1A`/`M1B2`/`M3A` are verified under `V12`–`V14` RLS via `M3C*`, `M4*`, `M5*`, `P2Qe`, `M1C5UnitHardeningTest`, and offline `pytest` (`37/37`), plus read-only bundle verification (`27/27`). Full local `.venv` + `I:\` harness modernization under `FORCE RLS` belongs to P5. |
| **C3** | **Windows `P0-02` `AtomicFilesystemPromotionTest` exclusion** | **2. Required before database cutover/deployment** *(if deploying on Windows hosts)* / **4. Deferred** *(if Linux PG19 target; P5 track)* | Passes `3/3` on Ubuntu PG19; Windows NTFS sharing-lock contention occurs on concurrent readers replacing the same canonical key (`M6-F`, `P2-QC Stage 2`). While `NEW-5` immutable `/published/` keys avoid overwrites on normal inference runs, any same-key replacement path on Windows remains blocked until P5 resolution. |
| **C4** | **`V14` database cutover restrictions (`:5434` at `V12`, `:5435` at `V13`, `SPRING_FLYWAY_ENABLED=false`, transient `somnisense_migrator`)** | **2. Required before database cutover/deployment** | Merging P2 code to `main` puts `V14` SQL in the repository; running Spring Boot against `:5434` (`V12`) or `:5435` (`V13`) MUST keep `SPRING_FLYWAY_ENABLED=false` until separate cutover authorization executes ordered `V13` + `V14` via standalone Flyway CLI/Maven (`somnisense_migrator`). Note: `DatabaseStartupSafetyValidator` blocks `:5434` unconditionally across all profiles and blocks Flyway-enabled `:5435` inside the `local` profile (while `prod` fails closed unless `SPRING_FLYWAY_ENABLED` is explicitly set). |
| **C5** | **Single-disk backup / DR limitation (`DiskNumber 0` local `I:` exception)** | **2. Required before database cutover/deployment** | Canonical `V12`/`:5434` and Stage 5 `V13`/`:5435` backups currently reside on `DiskNumber 0`. An off-device, SHA-256 + `pg_restore --list`-verified `pg_dump -Fc` backup is mandatory before irreversible `V13`/`V14` cutover. |
| **C6** | **Runtime retry activation restrictions (`PredictionRunEntity.maxAttempts = 1`)** | **3. Required before runtime retry activation** | Automated retries stay strictly disabled (`maxAttempts=1`, zero auto-activation upon branch merge or `V14` cutover). Activation requires dedicated Project Lead approval, explicit rollback plan (`maxAttempts=1` revert), telemetry dashboard checks, and prior C7 live hardware validation. |
| **C7** | **Physical RTX 5050 CUDA validation (live PyTorch CUDA execution/OOM/kill under V14 + P2-QD + NEW-9)** | **3. Required before runtime retry activation** & **4. Deferred hardware validation** | Hosted GitHub CI runners are CPU-only; last live RTX 5050 CUDA verification ran in `M5 Stage 5D/5E` (`V13`) and `M6-E` (`159` cycles). Re-verifying live CUDA `--workers 1` execution alongside merged P2 recovery/coalescing paths on workstation (`>= 3.50` GiB free RAM; currently `2.36` GiB free of `23.64` GiB) is required before enabling retries. |
| **C8** | **Multi-instance `M6-D` validation** | **4. Deferred operational or hardware validation** *(Category 2 only if multi-instance deployment is ever proposed)* | `LocalFilesystemBlobStorageAdapter`, volatile `32`-slot simulator registry, `Semaphore(1)`, JVM-local `TenantDrainSlot`/`pendingBusyReschedules`, `OperationalMetrics`, and `InMemoryClientRegistrationRepository` restrict runtime to single-host / single-JVM (`M6-D` `DEFERRED`). |
| **C9** | **`M6-E` 60-minute continuous endurance soak** | **4. Deferred operational or hardware validation** | `181.76 s` (`159`-cycle) soak passed in `M6-E` (`0` errors, flat `836 MiB` VRAM); continuous 60-minute endurance run awaits dedicated maintenance window before sustained retry/load operation. |
| **C10** | **Pre-existing `TelemetryLog` duplicate `correlation_id` key warning (`TelemetryLog.java:25` + `InferenceOrchestrationService.java:1242`)** | **5. Historical or non-blocking observation** | Pre-existing defect drops console JSON log lines via `StructuredLogEncoder` `IllegalStateException` during `WORKER_HEARTBEAT_UNCERTAIN` on MDC-bound heartbeat threads. Zero impact on PostgreSQL state/fencing; fix in a targeted post-P2 observability cleanup PR. |
| **C11** | **Surefire 30 s post-test teardown wait (`spring-session-1` polling stopped Testcontainers PG)** | **5. Historical or non-blocking observation** | Fires only after `BUILD SUCCESS` and `165/165` completion (`compile-and-test.txt:1408`); benign Testcontainers context teardown ordering. |

---

## 6. Controlled Integration & Rollback Strategy *(Plan Only — Not Executed)*

### 6.1 What Must Land in `main` vs Verification-Only Assets

| Asset Category | Target in `main`? | Exact Scope & Disposition |
|---|---|---|
| **Core P2 Production Code & `V14` Migration (`7` files)** | **Yes (Required)** | `V14__durable_retry_scheduling.sql`, `PredictionRunEntity.java`, `InferenceRetryPolicy.java`, `DurableInferenceQueueService.java`, `InferenceOrchestrationService.java`, `FastApiInferenceClient.java`, `GpuResourceLeaseService.java`. Retains `maxAttempts = 1` default cleanly behind existing APIs. |
| **Aligned Backend Tests & Helpers (`17` files)** | **Yes (Required)** | `7` updated M5/M6/M1 tests (`M5V13`, `M5Stage3B*`, `M5Stage3C*`, `ArtifactReconciliation*`, `M1C4`) + `10` new unit/integration tests (`InferenceRetryPolicyTest`, `P2Qc*`, `P2V14*`, `P2Qd*`, `P0New9*`, `P2Qe*`) so `main`'s test suite stays green and self-verifying. |
| **CI Workflows (`.github/workflows/p2-*.yml`, `p0-new9-verification.yml`)** | **Optional / Consolidate** | Per-milestone `workflow_dispatch` files largely already exist on `origin/main` (`651b570`). During/after promotion, resolve `p2-qe-verification.yml` to `HEAD` (`0656168`) and optionally consolidate into one canonical `ci-backend-regression.yml` workflow while retaining history. |
| **QA Decision Records & Milestone Reports (`10` `docs/quality_assurance/*.md`)** | **Yes (Governance Audit Trail)** | Pure documentation preserving decisions, run IDs, checksums, and conditions alongside code in `main`. |

### 6.2 Branch Dependency & Recommended Integration Order

Because `p2/p2-qb-verification` -> `p2/p2-qc-stage1-qualification` -> `p2/p2-qc-stage2` -> `p2/p2-qc-v14-implementation` -> `p2/p2-qd-recovery` -> `p0/new-9-tenant-drain-coalescing` -> `p2/p2-qe-consolidated-verification` -> `p2/p2-qf-final-regression-acceptance` -> `p2/p2-final-closure-readiness` form a **single cumulative linear chain**:

1. **Preflight Local Workspace Safety:** Run `git fetch origin` and create an isolated clean worktree from `origin/main` (`git worktree add`) for integration so the primary working tree's **6 pre-existing modified tracked files** (`README.md`, `ANTIGRAVITY_EXECUTION_HANDOFF.md`, `PHASE_1_ROADMAP_AND_ACCEPTANCE_GATES.md`, `DATASET_ACCESS_AND_PROVENANCE_REGISTER.md`, `pyproject.toml`, `uv.lock`) are never touched or risked.
2. **Sync `main` & Resolve Single Workflow Conflict:** Sync local tracking `main` to fetched `origin/main` (`651b570`), merge `p2/p2-final-closure-readiness` (cumulative tip including P2-QB through P2-QF + this report) via `--no-ff` inside the clean integration worktree (or stage a PR), taking `HEAD`'s hardened version (`0656168`) to resolve the sole `.github/workflows/p2-qe-verification.yml` add/add conflict.
   - *(Alternative stepped PR order if reviewed commit-by-milestone instead of one cumulative PR: `p2/p2-qb-verification` -> `p2/p2-qc-stage2` -> `p2/p2-qc-v14-implementation` -> `p2/p2-qd-recovery` -> `p0/new-9-tenant-drain-coalescing` -> `p2/p2-qe-consolidated-verification` -> `p2/p2-qf-final-regression-acceptance` -> `p2/p2-final-closure-readiness`, resolving `p2-qe-verification.yml` on the `p2-qe` step.)*
3. **Required Pre-Merge Checks:**
   - Verify `git diff 718af3b..merge-candidate -- backend/src/main/ backend/src/main/resources/db/migration/` is **empty** (zero post-P2-QF production or migration drift) and `git diff origin/main..merge-candidate -- backend/src/main/` matches strictly the approved `7` files (`1` SQL `V14` + `6` Java classes), with **`V1`–`V14` SHA-256 unchanged** and **`PredictionRunEntity.maxAttempts == 1`**.
   - Execute full P2-QF Ubuntu PG19 (`31/31` suites, `165/165`) + Windows (`15/15` suites, `100/100`) CI workflows against the merged/PR candidate head before completing merge to `main`.
4. **Required Post-Integration Regressions on `main`:**
   - Trigger `p2-qf-verification.yml` on `main` after merge -> require `165/165` Ubuntu (`31/31`, `0` skips/failures) + `100/100` Windows (`15/15`, `0` skips/failures) + `14/14` `V1`–`V14` checksum parity + `unsanitized=0`.
   - Obtain fresh post-merge `security-auditor` and `independent-code-reviewer` confirmation on the resulting `main` merge commit.
5. **Rollback Strategy (Two-Tiered):**
   - **Pre-Cutover Code Rollback (`main` merged, `:5434` still `V12`, `:5435` still `V13`):** Clean `git revert -m 1 <merge-commit>` on `main` cleanly restores pre-P2 code with zero DB impact because runtime databases were not migrated.
   - **Post-Cutover Safety Rollback:** Keep **`maxAttempts = 1`** operational toggle (disables retries without schema change) as Tier-1 mitigation; **never** manually drop `V14` or reset Flyway history; restore verified off-device pre-cutover `pg_dump -Fc` backup if schema rollback is ever required under an outage.

---

## 7. Database Cutover & Runtime Retry Activation Prerequisites

### 7.1 Prerequisites Before Any `V13` / `V14` Cutover on `:5434` or `:5435`
1. Separate explicit Project Lead cutover authorization (out of P2-QF/P2-Closure scope).
2. Capture fresh `pg_dump -Fc` with all writers stopped (`:8081`, `:8090`, `:8091`, `:5173` down), verify SHA-256 + `pg_restore --list`, and store an independent off-device DR copy beyond `DiskNumber 0` (resolving **C5**).
3. Modernize and pass `M3BOidcBffSecurityIntegrationTest` under `V12+` `FORCE RLS` before production OIDC deployment (**C1**), and resolve/accept Windows `P0-02` if targeting Windows server storage (**C3**).
4. Execute Flyway migration transiently via standalone Flyway CLI/Maven under `somnisense_migrator` (`V13` then `V14`, preserving `V1`–`V12` checksums and keeping `:5435` outside `local`-profile Spring Boot auto-Flyway guard), validate `flyway_schema_history` (`14|14`) and `FORCE RLS` counts, then remove `SOMNISENSE_MIGRATOR_PASSWORD` from runtime `.env` and start Spring Boot strictly with `SPRING_FLYWAY_ENABLED=false` (`somnisense_app`).

### 7.2 Prerequisites Before Enabling Runtime Retries (`maxAttempts > 1`)
1. `V14` successfully migrated and verified on the target PostgreSQL 19 instance.
2. Separate Project Lead activation authorization (**C6**).
3. Fix `TelemetryLog` duplicate `correlation_id` key bug (**C10**) so `WORKER_HEARTBEAT_UNCERTAIN` telemetry streams cleanly without Logback drops.
4. Execute physical RTX 5050 CUDA recovery & busy-contention verification (`inference_service --workers 1`, `>= 3.50` GiB free host RAM) against the merged `P2` + `V14` stack (**C7**).
5. Establish queue/retry operational alerting (`somnisense.*` metrics) and verified single-config rollback back to `maxAttempts = 1`.

---

## 8. Recommended Next Milestones

1. **Milestone A — Controlled P2 Merge to `main` (Authorization Needed):** Sync `origin/main`, resolve `.github/workflows/p2-qe-verification.yml` conflict in a clean worktree, run full 31-suite Ubuntu + 15-suite Windows CI on `main`, and keep `maxAttempts = 1` and `:5434`/`:5435` untouched.
2. **Milestone B — Observability & Legacy Test Modernization (`P5` Track):** Fix `TelemetryLog` `correlation_id` MDC collision (`C10`), fix `spring-session-1` Surefire shutdown wait (`C11`), modernize `M3BOidcBffSecurityIntegrationTest` + remaining 6 pre-V12 harnesses (`C1`/`C2`), and resolve Windows `P0-02` (`C3`).
3. **Milestone C — Off-Device DR Backup & Controlled `:5435`/`:5434` Cutover (Authorization Needed):** Provision off-device DR media (`C5`) and execute audited `V13`/`V14` migration cutover with `SPRING_FLYWAY_ENABLED=false` (`C4`).
4. **Milestone D — Physical Hardware CUDA Validation & Retry Activation Gate (Authorization Needed):** Re-verify live RTX 5050 CUDA execution/OOM/soak (`C7`/`C9`) on `V14` before authorizing `maxAttempts > 1` (`C6`).

---

## 9. Explicit Closure Recommendation

**P2 Programme Closure Recommendation: `PASS WITH CONDITIONS` — Formally Close P2 Engineering & Verification Phases.**

All P2 development, hardening, regression, and failure-injection goals (`P1`, `P2-QB`, `P2-QC Stage 1`, `P2-QC Stage 2`, `V14`, `P2-QD`, `P0 NEW-9`, `P2-QE`, `P2-QF`) are complete with verified clean-runner CI evidence and independent security/code reviews. Stop cleanly at this documentation boundary; do **not** merge into `main`, apply database migrations, alter `maxAttempts = 1`, or begin downstream work without explicit Project Lead authorization.
