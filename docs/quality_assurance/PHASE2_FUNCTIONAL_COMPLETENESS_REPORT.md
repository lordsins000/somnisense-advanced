# SOMNISENSE ADVANCED — PHASE 2: Functional Completeness, Reliability & Demonstration Readiness Report

**Verdict:** **`PASS WITH CONDITIONS`**  
**Branch:** `phase2/functional-completeness` (branched from `origin/integration/phase1-core-remediation` @ `5a9bf39fd656d4be56d9140129be7b0e744738a6`)  
**Implementation Worktree:** `C:\Users\LORD\Downloads\Advanced_Minor\SOMNISENSE_ADVANCED_P2_WT`  
**CI-Verified Code & Workflow Commit SHA:** `e37601bfdaf3896c82c6d6baf64442bdac46ca06`  
**GitHub Actions Verification Run:** [`49862287689`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49862287689) (all 4 jobs `SUCCESS`)  
**Repository:** `lordsins000/somnisense-advanced`  
**Date:** `2026-12-16`

---

## 1. Executive Summary & Final Verdict

Phase 2 remediated the functional completeness, cross-service synchronization parity, Windows NTFS atomic storage contention (`P0-02`), Logstash observability collision (`correlation_id`), frontend BFF OIDC CSRF pre-flight handling, CI pipeline hygiene, and API/QC contract synchronization gaps across the Java, Python (`inference_service`, `simulator_service`, root `tests/`), React 19 + TypeScript, and GitHub Actions layers — without altering any frozen migrations (`V1`–`V14`), frozen M1 artifacts, `maxAttempts = 1`, `main`, `integration/phase1-core-remediation`, or canonical PostgreSQL `:5434` (`V12`).

**Verdict is `PASS WITH CONDITIONS`** because:
1. All automated multi-stack test suites (local + GitHub Actions CI run `49862287689`), the live 5-tier local-dev E2E walkthrough including frozen `P6B_Hardened6B_DualPath_PlattCal_v1` RTX 5050 CUDA inference, independent Security Auditor (`PASS` at `e37601b`), Independent Code Reviewer (`PASS` at `e37601b`), and QA & Verification Engineer (`PASS WITH CONDITIONS`, whose pre-flight abort cleanup condition was subsequently fixed and re-verified before `e37601b`) succeeded cleanly.
2. Interactive Chrome DevTools DOM automation (`DevToolsActivePort` inactive on host Chrome) and interactive Keycloak `:8180` live browser login remain explicitly **`NOT ASSESSED`** at runtime (BFF OIDC CSRF/route/error behavior is verified in Vitest + Spring security tests).
3. Seven pre-existing `P0-03` legacy integration tests remain excluded from Ubuntu CI pending M1–M3 fixture/RLS modernization, `P0 NEW-2` intra-tenant patient-ID isolation remains application-enforced within read-only `PatientPortalSummaryService` transactions under V12 tenant RLS, and `MESA` / automatic runtime inference retries (`maxAttempts = 1`) remain intentionally disabled/on-hold.

---

## 2. Verified Starting Baseline & Isolation Boundaries

| Boundary / Asset | State Before Phase 2 | State After Phase 2 | Verification Evidence |
|---|---|---|---|
| `origin/main` | `17af181e7e95d92a8fd5652b08e971d9a6bb81b` | **Untouched** (`17af181e7e95d92a8fd5652b08e971d9a6bb81b`) | `git ls-remote origin refs/heads/main` |
| `origin/integration/phase1-core-remediation` | `5a9bf39fd656d4be56d9140129be7b0e744738a6` | **Untouched** (`5a9bf39fd656d4be56d9140129be7b0e744738a6`) | `git ls-remote origin refs/heads/integration/phase1-core-remediation` |
| Primary Checkout (`SOMNISENSE_ADVANCED`) | `p2/p2-final-closure-readiness` @ `20f4fdb84e6237d49af500278bf4e27d5d7c9792` (`150` porcelain entries) | **Untouched** (`20f4fdb84e6237d49af500278bf4e27d5d7c9792`, `150` entries) | `git -C SOMNISENSE_ADVANCED status --porcelain` |
| Canonical PostgreSQL `:5434` (`somnisense-advanced-postgres`) | Flyway `V12` (`version=12`, `success=t`) | **Untouched** at `V12` | `psql -U somnisense_migrator ... ORDER BY installed_rank DESC LIMIT 3` |
| Flyway `V1`–`V14` SQL files | `14` migrations frozen | **Unchanged** (0 diff, identical SHA-256) | CI check + PowerShell `Get-FileHash` + Security Auditor check |
| `PredictionRunEntity.maxAttempts` | `1` (no auto-retry, no `@EnableScheduling`) | **Unchanged** (`1`, zero scheduling backdoors) | `PredictionRunEntity.java:129`, `git grep` |
| Frozen M1 Runtime Bundle | `P6B_Hardened6B_DualPath_PlattCal_v1` | **Verified & Unmodified** (`manifest_verified=True`) | `:8090/internal/v1/health` + inference E2E |

---

## 3. Workstream A — Telemetry & Structured Logging (`correlation_id` Fix)

- **Root Cause Reproduced:** In Spring Boot 4.2.0 (`LogstashStructuredLogFormatter`), emitting `correlation_id` simultaneously via MDC (`RequestCorrelationFilter`) and SLF4J `addKeyValue("correlation_id", ...)` in `TelemetryLog.emit(...)` threw `IllegalStateException` inside `StructuredLogEncoder("logstash")` and dropped telemetry log events (`1` output instead of `3`).
- **Fix Implemented:** `backend/src/main/java/com/somnisense/advanced/web/TelemetryLog.java` (`18-46`) checks `MDC.get(RequestCorrelation.MDC_KEY)`:
  - When absent (`null`), adds `correlation_id` once via `addKeyValue` without mutating MDC.
  - When present and equal to the normalized UUID (`RequestCorrelation.currentOrCreate()`), omits `addKeyValue` so `StructuredLogEncoder` emits `correlation_id` once from MDC.
  - When present with an unnormalized/invalid value, swaps the normalized value into MDC inside `try/finally` around `builder.log("telemetry")` and restores `prevMdc`.
- **Verification:** `TelemetryLogObservabilityTest` (`1/1`) exercises `StructuredLogEncoder` (`format="logstash"`) across request MDC, async worker MDC, empty MDC, and invalid MDC. Live Spring `:8081` startup/E2E logs showed zero `IllegalStateException` errors.

---

## 4. Workstream B — Physiological Timestamp & Cross-Service Affine Sync Parity

- **Upload vs Finalization CSV Validation Parity (`StreamValidator.java`):**
  - Enabled `strictFinalizationMode = true` at upload for `SPO2_1HZ_CSV` (`StreamValidator.java:49-65`) matching finalization (`172_799.0` max timestamp, strict finite/non-numeric checks), while keeping `HR_1HZ_CSV` at `strictFinalizationMode = false`.
  - Rejected non-increasing / duplicate timestamps (`tRel <= prevTRel`) identically for both `SPO2_1HZ_CSV` and `HR_1HZ_CSV` (`StreamValidator.java:223`).
- **Audio-Only Affine Timeline Sizing Parity:**
  - Standardized `n_target_1hz` computation (`mapped_end_s = intercept + slope * wav_dur`, `max(1, floor(mapped_end_s + 1e-12))` when `mapped_end_s > 0.0`, returning `1` when `<= 0.0` so disjoint admission rejects with `422 AUDIO_TIMELINE_SPARSE_OR_DISJOINT`) identically across:
    - `InferenceOrchestrationService.java:2144-2167`
    - `inference_service/somnisense_inference/audio_safety.py:86-119` (`resolve_audio_only_target_1hz`)
    - `inference_service/somnisense_inference/inference_engine.py:463`
    - `inference_service/somnisense_inference/quality_audit.py:346` (fixing sub-1s `< 1s` audio zero-length failure during QC).
- **Simulator Affine Sync Bounds Parity:**
  - `simulator_service/somnisense_sim_service/registry.py:98-110` (`_validate_affine_sync`) enforces `0.1 <= slope <= 10.0` and `|intercept| <= 172800.0` at inspect and playback init, matching Java and `inference_service`.
- **Verification:** `WorkstreamBTimestampSyncTest` (`2/2`), `inference_service/tests/test_timestamp_sync_and_safety.py`, updated `test_api_and_quality_audit.py` (`n_seconds_evaluated == 37`), `test_simulator_api.py` (`test_affine_sync_bounds_enforced_at_inspect_and_init`), plus live `400` rejection of duplicate SpO2 timestamps through `:5173`.

---

## 5. Workstream C — GPU Serialization, CPU QC Concurrency & Audio Memory Budgets

- **Audit Confirmation:** Read-only architecture audit confirmed existing `_CUDA_EXECUTION_LOCK` (`inference_engine.py:440-631`), `acquire_audio_memory_budget` release after transient tensor deletion (`pcm16_4k`/`feat_5c`/`audio_4khz`), CPU-only `quality_audit.py` (`torch.fft.rfft` on CPU without CUDA locking), `GpuFencingTracker`, lease heartbeats, and `240s` `retainGpuLeaseOnTimeout` + `isCudaExecutionBusy()` protection remain sound without lock redesign.
- **Verification:** `inference_service/tests/test_timestamp_sync_and_safety.py` proves `/internal/v1/quality-audit` completes concurrently while `_CUDA_EXECUTION_LOCK` is held and verifies `acquire_audio_memory_budget` contention (`AUDIO_CONCURRENCY_BUDGET_EXHAUSTED`) and cleanup.

---

## 6. Workstream D — Windows NTFS Atomic Promotion Contention (`P0-02` Resolution)

- **Root Cause Reproduced:** Reproduced `P0-02` (`StorageFailureException`) in `AtomicFilesystemPromotionTest.concurrentReadersSeeOnlyWholeOldOrNewCanonicalPayload` under Windows NTFS concurrent reader contention.
- **Fix Implemented:** `backend/src/main/java/com/somnisense/advanced/storage/LocalFilesystemBlobStorageAdapter.java` (`86-104`, `322-368`):
  - Added `FileChannel.force(true)` on staged stream writes (`stageValidatedStream`) and best-effort directory sync (`syncDirectoryBestEffort`) where supported.
  - Added bounded exponential-backoff retry (max `24` attempts, `2ms`..`20ms`, ~430ms total cap) strictly for transient Windows replacement contention (`Files.exists(dst)` paired with `AccessDeniedException` or base `FileSystemException`) while always executing `StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE`.
  - Immediately fails closed on `AtomicMoveNotSupportedException`, `NoSuchFileException`, or exhausted retry budget — **never** falling back to non-atomic copy/move and preserving path traversal/symlink/SHA-256 guards.
- **Verification:** `AtomicFilesystemPromotionTest` (`4/4` including `P0-02` concurrent readers + transient-lock retry & exhaustion simulation) passed `5` consecutive local runs, Windows Maven (`113/113`), and GitHub Actions CI (`ubuntu` + `windows`).

---

## 7. Workstream E & I — Recovery Readiness & Security (`P0 NEW-2`)

- **Recovery Readiness:** Verified `/actuator/health/readiness` returns HTTP `503 OUT_OF_SERVICE` on `ReadinessState.REFUSING_TRAFFIC` and `200 UP` on `ACCEPTING_TRAFFIC`, and confirmed zero `@EnableScheduling` / automatic inference retries (`PredictionRunEntity.maxAttempts = 1`).
- **Security Assessment (`P0 NEW-2` in `PatientPortalSummaryService.java`):**
  - `verifyLinkAndActiveConsentUnderPatientRole(...)` validates active portal user, single active 1:1 `patient_user_links` row, non-synthetic patient eligibility, and active `PORTAL_SUMMARY_READ` consent **before** any DB elevation.
  - Temporary `ROLE_system_admin` DB context via `buildTenantBoundProjectionContext(...)` runs inside a non-nested (`assertNoOuterTransactionActive()`, `setNestedTransactionAllowed(false)`), `readOnly = true` transaction (`readTx`), binds transaction-local tenant GUC so V12 `RESTRICTIVE` tenant RLS policies stay enforced at the DB layer, and restores caller `ROLE_patient` context inside `DbContextHolder.runWithContext` `finally`.
  - **Accepted Residual Posture:** Within-tenant `patient_id` row scoping during that short read-only `readTx` relies on parameterized JPQL predicates (`findSanitizedSummariesByPatientId(:patientId)` / `findSanitizedRunSummariesByPatientId(:patientId)` derived server-side) rather than PostgreSQL RLS because `V1`–`V14` are frozen (`ROLE_patient` has no `patients`/`recording_sessions`/`prediction_runs` SELECT branch in V12).
- **Verification:** Added `WorkstreamEAndIRecoverySecurityTest` (`2/2`) testing `/actuator/health/readiness` state transitions, active outer-transaction rejection, happy-path `ROLE_patient` restoration, and exception-path `DbContextHolder` restoration (`ROLE_system_admin` never leaks).

---

## 8. Workstream F — QC Contract Consistency

- **Catalog Updated (`docs/architecture/SOMNISENSE_ADVANCED_API_CONTRACT_CATALOG.md`, Section 5):** Documented the complete field mapping across all three layers without modifying V1–V14 or overloading `feature_quantiles`:
  - `QualityAuditResponse` (Python `schemas.py:83-106`): **23** fields
  - PostgreSQL `signal_quality_assessments` (`V1:50-59` + `SignalQualityAssessmentEntity`): **8** columns (`5` upstream metric/version/quantile fields retained; `18` omitted scalar/flag fields documented)
  - Java DTO `QualityAssessmentResponse` (`ApiDtos.java:121-135`) & `QualityAssessmentInspector.tsx`: **12** fields
- **Deferred Recommendation:** Recorded non-blocking schema proposal for future V15+ columns (`qc_rule_profile`, `effective_audio_pct`, `rule_masked_pct`, `zero_pct`, `silence_pct`, `spectral_flatness_mean`, `stream_quality_flag`, `n_seconds_evaluated`).

---

## 9. Workstream G — GitHub Actions CI Hardening

- **Retired Broken Workflow:** `.github/workflows/p2-qc-stage1-qualification.yml` (`workflow_dispatch`-only, `permissions: contents: read`, fails closed `exit 1` pointing to `phase2-verification.yml`).
- **Created `.github/workflows/phase2-verification.yml`:**
  - Third-party actions pinned to full 40-char commit SHAs (`checkout`, `setup-java`, `upload-artifact`, `setup-python`, `setup-node`), `persist-credentials: false`, SHA-512-verified Apache Maven `3.9.16`, `permissions: contents: read`.
  - **`ubuntu-pg19-java-regression`:** verifies `V1`–`V14` checksums, runs `36` compatible test classes (`179` tests) against PG19 Testcontainers (excluding the `7` documented `P0-03` legacy classes), scrubs secrets/runner paths from Surefire XMLs, and fails closed in Python on any non-zero failure/error/skip or report count `!= 36`.
  - **`windows-java-storage-security`:** runs `20` unit/storage/security classes (`113` tests including `AtomicFilesystemPromotionTest`), scrubs Surefire XMLs, and enforces `count == 20` & `problems == 0`.
  - **`python-pytest-regression`:** runs `uv sync --frozen` + `pytest` for `simulator_service`, `inference_service`, and root `tests/` sequentially with venv/cache cleanup for `ubuntu-latest` disk safety.
  - **`frontend-verification`:** runs `npm ci`, `npm run typecheck`, `npm run lint`, `npm run build`, and `npm test` (`vitest run`).

---

## 10. Workstream H — Frontend Functional Completeness & BFF OIDC CSRF Fixes

- **Stale Milestone Copy Removal:** Removed outdated `M1-D0` / `M1-D1` banner/guardrail strings from `OverviewPage.tsx`, `NotFoundPage.tsx`, `GatewayAccessPage.tsx`, `PlannedModulePage.tsx`, `StatusBadge.tsx`, and unused `/patients/` branch in `navigation.ts` (`navigation.ts:51` updated to `M5`); wired `OverviewPage` BFF OIDC sign-in button to `auth.signInWithOidc()`.
- **Active Tenant Visibility:** `frontend/src/components/auth/SessionStatusControl.tsx` (`71-73`) displays the active `X-Tenant-ID` badge (`Tenant <id>…` or `Tenant: Default`).
- **Auth & BFF CSRF Safety:**
  - `AuthProvider.tsx` sets `status = 'error'` on non-401 `/auth/me` bootstrap failures (preserving explicit `403 ACCOUNT_SUSPENDED` / `ACCOUNT_PENDING_ACTIVATION` gates).
  - `client.ts` performs single-flight `GET /api/v1/auth/csrf` refresh before unsafe requests **exclusively** in `bff-oidc` cookie mode when `XSRF-TOKEN` is missing, without coupling the shared refresh fetch to one caller's `AbortSignal`, keeping `try/finally` `cleanup()` around `executeFetch` pre-flight, and **never** retrying submitted mutations.
- **Verification:** `frontend` `typecheck`, `lint`, `build`, and Vitest (`18/18` test files, `101/101` tests including `bffOidcAuthAndCsrf.test.tsx` `7/7`) all passed.

---

## 11. Complete Multi-Stack Test & CI Matrix

### 11.1 GitHub Actions CI Run `49862287689` (Commit `e37601bfdaf3896c82c6d6baf64442bdac46ca06`)

| CI Job | Job ID | Duration | Exact Observed Outcome |
|---|---|---|---|
| Ubuntu PG19 Java Regression & V1–V14 Checksums | `153650044860` | `3m44s` | **`SUCCESS`** — `V1`–`V14` checksums PASS; `36/36` reports; **`179/179` passed** (`0` fail/err/skip); `7` `P0-03` legacy classes excluded |
| Windows Java Unit, Storage & Security Regression | `153650045143` | `1m5s` | **`SUCCESS`** — `20/20` reports; **`113/113` passed** (`0` fail/err/skip) |
| Python Inference, Simulator & Research Tests | `153650044931` | `2m52s` | **`SUCCESS`** — `simulator_service` **`14 passed`**, `inference_service` **`29 passed`**, root `tests/` **`207 passed`** (`250/250 passed`) |
| Frontend Typecheck, Lint, Build & Vitest | `153650044452` | `1m52s` | **`SUCCESS`** — `typecheck` PASS, `lint` PASS, `vite build` (`459ms`), Vitest **`18/18` test files passed** |

### 11.2 Local Verification Matrix (Worktree `SOMNISENSE_ADVANCED_P2_WT`)

| Check | Exact Observed Result | Currency Relative to `e37601b` |
|---|---|---|
| Frontend (`typecheck`, `lint`, `build`, `npx vitest run`) | **`18/18` files, `101/101` tests PASS** | Executed directly on final code (`e37601b`) |
| Backend Windows 20-class suite (`mvnw.cmd`) | **`113/113` tests PASS** | Executed on final Java code (`e98a215`; unchanged in `e37601b`) |
| Backend PG19 36-class local suite | **`179/179` tests PASS** locally (`36/36` CI PG19 PASS on `e37601b`) | Local PG19 before minor polish; CI PG19 ran on exact `e37601b` |
| Python `pytest` + `uv lock --check` (3 projects) | **`14 + 29 + 207 = 250/250` PASS**, 3 lockfiles PASS | Local before doc/frontend polish; CI Python ran on exact `e37601b` |

---

## 12. Workstream J — Live 5-Tier Multi-Service E2E Walkthrough

Executed against disposable PG19 (`:53075`, Flyway `14/14`, `23` `FORCE RLS` tables), Inference (`:8090`, `--workers 1`, `P6B_Hardened6B_DualPath_PlattCal_v1` `manifest_verified=True`), Simulator (`:8091`, `--workers 1`), Spring Boot (`:8081`, `-Xmx512m`, `SPRING_FLYWAY_ENABLED=false`), and Vite proxy (`:5173`) using synthetic 4 kHz WAV + 1 Hz SpO2 CSV test payloads (`I:\SOMNISENSE_ADVANCED_DATA\raw\sciencedb_19070` was empty on disk):
1. **Auth & RBAC Boundaries:** Local-dev tokens (`p2_admin`, `p2_researcher`, `p2_reviewer`, `p2_patient_<id>`, `p2_mlops`); unauthenticated `GET /api/v1/sessions` -> `401`; `researcher_analyst` on `/admin/users` -> `403`; `patient` on `/patients` -> `403`; `ml_operator` on `POST /patients` -> `403`.
2. **Patient Registry, 1:1 Portal Link & Consent:** Created non-synthetic patient (`APSAA_V2`), linked portal user (`ACTIVE`), verified duplicate link rejection (`409 USER_ALREADY_LINKED_TO_PATIENT`), recorded `PORTAL_SUMMARY_READ` `GRANTED` consent.
3. **Session Upload & Validation:** Created retrospective session (`CONTRACT_A_RETROSPECTIVE`, `30.0s`); verified duplicate `t_rel_s` SpO2 CSV rejected (`400`); ingested WAV + valid SpO2 CSV; finalized session (`200`).
4. **Simulator Playback (`:5173 -> :8081 -> :8091`):** Initialized playback (`201`), issued `play` control (`200`), read 5s synchronized PCM16 + SpO2 window (`200`, `5` rows).
5. **Signal Quality Check (`:5173 -> :8081 -> :8090`):** Executed QC (`201`, `validAudioPct=100.0`, `validSpo2Pct=100.0`).
6. **Frozen M1 RTX 5050 CUDA Inference (`:5173 -> :8081 -> :8090`):** Enqueued run (`202`), completed (`COMPLETED`), persisted verified artifact SHA-256 (`b482a219ef72c769b72560569d5a7c10d5f9ae9c8e5bc5766f946f688758df94`), retrieved `30` 1 Hz timeline points and `/events`.
7. **Reviewer Assignment & Revocation:** Assigned `p2_reviewer` (`200`), verified read (`200`), revoked (`204`), verified post-revocation read denial (`403`).
8. **Patient Portal & Consent Withdrawal:** Retrieved sanitized summary (`200`, `NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY`), session summary (`200`), withdrew consent (`200`, `WITHDRAWN`), verified post-withdrawal summary denial (`403`).
9. **Governance & Audit Logs:** Provisioned disposable user (`201`), suspended user (`200`, `SUSPENDED`), queried literal underscore filter `ADMIN_USER_` returning `2` exact rows (`ADMIN_USER_PROVISION`, `ADMIN_USER_STATUS_SUSPENDED`), confirmed zero `IllegalStateException` in Spring logs.
10. **Clean Teardown Verified:** Disposable container `somnisense-phase2-live-pg19` removed, all `live_run` scratch files deleted, `0` listeners on `53075, 8090, 8091, 8081, 5173`, `RAM_FREE_MB=3871`, canonical `:5434` intact at `V12`.

---

## 13. Browser DevTools & Keycloak OIDC Live Assessment Status

| Interactive Target | Status | Observed Evidence |
|---|---|---|
| Live Chrome DevTools DOM Walkthrough (`http://127.0.0.1:5173/`) | **`NOT ASSESSED`** | `browser` subagent `18d49ba7` failed immediately with `Could not find DevToolsActivePort for chrome at C:\Users\LORD\AppData\Local\Google\Chrome\User Data\DevToolsActivePort` (`ENOENT`). Automated accessibility/routing/workflow UI verified across `18/18` Vitest suites (`101` tests). |
| Live Interactive Keycloak `:8180` BFF OIDC Walkthrough | **`NOT ASSESSED`** | Stopped host `somnisense-keycloak` / `somnisense-keycloak-postgres` containers were left untouched to avoid modifying host container state and exceeding safe workstation RAM headroom alongside PG19 (`~3.78 GiB` free at rest). `bff-oidc` CSRF/error/tenant logic is verified via `bffOidcAuthAndCsrf.test.tsx` (`7/7`) and Spring security tests. |

---

## 14. Independent Review Summaries

| Reviewer Role | Target Commit Reviewed | Final Verdict | Key Disposition Notes |
|---|---|---|---|
| **Security Auditor** (`2e53f730`) | Initial `e0b8798` + Delta `e37601b` | **`PASS`** | Confirmed `V1`–`V14` immutable, `maxAttempts=1`, zero retry/scheduling backdoors, Windows XML regex scrubber fixed, shared `AbortSignal` poisoning & `cleanup()` fixed, exception-path `DbContextHolder` test added, residual `P0 NEW-2` documented accurately. |
| **Independent Code Reviewer** (`4ae0bde2`) | Initial `e0b8798` + Delta `e37601b` | **`PASS`** | Confirmed all prior findings resolved (including CI disk headroom cleanup & Python-side Ubuntu gate); noted 2 non-blocking observations (Windows XML scrubber over-redacting test names containing words like `Token`; `uploadFormData` pre-flight abort rejecting raw `AbortError`). |
| **QA & Verification Engineer** (`ca0b80a0`) | Pre-fix `e98a215` | **`PASS WITH CONDITIONS`** | Static worktree suite/selector/lockfile/V1–V14 audit clean; flagged `executeFetch` pre-flight `cleanup()`/abort wrapping gap, which was fixed and verified (`task-16598` + CI `49862287689`) in commit `e37601b`. |

---

## 15. Known Limitations, Accepted Conditions & Excluded Legacy Tests

1. **Excluded `P0-03` Legacy Tests (`7` classes excluded from Ubuntu CI):** `M1AApplicationIntegrationTest`, `M1B2InferenceIntegrationTest`, `M1C3SimulatorIntegrationTest`, `M1C4EndToEndWorkflowIntegrationTest`, `M1C5HardeningIntegrationTest`, `M3AIdentityTenantLifecycleIntegrationTest`, `M3BOidcBffSecurityIntegrationTest`.
2. **Residual `P0 NEW-2` DB Elevation:** `PatientPortalSummaryService` temporarily binds `ROLE_system_admin` in a short read-only `readTx` under V12 tenant RLS (`tenant_id` enforced at DB; `patient_id` enforced via server-derived JPQL).
3. **`MESA` Hold & Automatic Runtime Retries:** `MESA` (`COHORT_ON_HOLD`) remains un-reactivated; `PredictionRunEntity.maxAttempts = 1` remains enforced.
4. **Raw ScienceDB Files Absent on Host Disk:** `I:\SOMNISENSE_ADVANCED_DATA\raw\sciencedb_19070` was empty on disk during Workstream J; E2E exercised deterministic generated WAV/SpO2 inputs against the frozen `P6B` RTX 5050 model.
5. **Minor Non-Blocking Technical Debt (`e37601b`):** Windows artifact XML scrubber regex (`phase2-verification.yml:222`) can partially redact `<testcase name="...Token...">` attribute text in uploaded CI artifacts (counts unaffected); `uploadFormData` pre-flight abort in `client.ts:385-391` propagates `AbortError` rather than `ApiClientError(REQUEST_ABORTED)`.

---

## 16. Changed Files Inventory (Worktree `phase2/functional-completeness`)

- **Backend Java (`src/main`):** `TelemetryLog.java`, `StreamValidator.java`, `InferenceOrchestrationService.java`, `LocalFilesystemBlobStorageAdapter.java`
- **Backend Java (`src/test`):** `TelemetryLogObservabilityTest.java`, `WorkstreamBTimestampSyncTest.java`, `WorkstreamEAndIRecoverySecurityTest.java`, `AtomicFilesystemPromotionTest.java`
- **Python Inference (`inference_service`):** `audio_safety.py`, `inference_engine.py`, `quality_audit.py`, `tests/test_timestamp_sync_and_safety.py`, `tests/test_api_and_quality_audit.py`
- **Python Simulator (`simulator_service`):** `registry.py`, `tests/test_simulator_api.py`
- **Frontend (`frontend/src`):** `lib/api/client.ts`, `lib/auth/AuthProvider.tsx`, `components/auth/SessionStatusControl.tsx`, `components/ui/StatusBadge.tsx`, `config/navigation.ts`, `pages/{OverviewPage,GatewayAccessPage,NotFoundPage,PlannedModulePage}.tsx`, `test/bffOidcAuthAndCsrf.test.tsx`
- **CI Workflows (`.github/workflows`):** `phase2-verification.yml` (new), `p2-qc-stage1-qualification.yml` (retired fail-closed)
- **Documentation (`docs/`):** `docs/architecture/SOMNISENSE_ADVANCED_API_CONTRACT_CATALOG.md`, `docs/quality_assurance/PHASE2_FUNCTIONAL_COMPLETENESS_REPORT.md`

---

## 17. Academic Demonstration & Release Readiness Assessment

- **Demonstration Ready:** Backend + AI Inference (`:8090` `--workers 1` RTX 5050) + Simulator (`:8091`) + Vite React SPA (`:5173`) + PG19 V14 RLS (`:53075`) ran cleanly together in `2.63 GiB` remaining free RAM (`RAM_FREE_AFTER_START_MB=2693.4`), completing patient linking, upload validation, QC, GPU inference, timeline/event inspection, reviewer revocation, and patient consent withdrawal end-to-end.
- **Branch Safety:** `main` and `integration/phase1-core-remediation` remain untouched; `phase2/functional-completeness` is pushed cleanly with full green CI (`49862287689`), ready for Project Lead PR review and controlled merge when authorized.

---

## 18. Recommended Next Steps

1. Run an interactive Chrome browser session (with remote debugging or manual browser walkthrough) and optional sequential Keycloak `:8180` BFF OIDC login walkthrough if live UI visual evidence and IdP-initiated logout screenshots are needed prior to demo defense.
2. When authorized by Project Lead, open a Pull Request from `phase2/functional-completeness` to `integration/phase1-core-remediation` (or `main`) using CI run `49862287689` (`e37601b`) + this report as the acceptance package.
3. Defer future DB changes (`signal_quality_assessments` extended columns, native `ROLE_patient` projection view/RLS replacing `P0 NEW-2`, and `V15+` automatic queue retry activation) cleanly to post-Phase-2 stabilization / V15 milestone planning.
