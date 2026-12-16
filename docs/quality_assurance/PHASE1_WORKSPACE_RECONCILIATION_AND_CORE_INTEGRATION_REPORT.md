# SOMNISENSE ADVANCED — Phase 1 Workspace Reconciliation & Core Integration Remediation Report

**Report Status:** Final Phase 1 Evidence & Acceptance Report  
**Programme Scope:** Software-Only MCA Minor Project — **Non-Clinical Research Prototype (`NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY`)**  
**Branch:** `integration/phase1-core-remediation`  
**Baseline Ancestry & Verified SHAs:** `origin/main` (`17af181`, ancestor `758fc46`) -> Phase 0 baseline (`9b1d835`) -> `P1-A` (`99e8759`) -> `P1-B` (`02681e4`) -> **CI-Verified Code & Test SHA:** `fe1a2cea66ec3b9af14e39c726c0b86935ab7674` (`fe1a2ce`) -> **Documentation Reconciliation SHA:** `462cb8bebfa7d881d10f1d29be0b9cbf444fd0f6` (`462cb8b`) -> Administrative Report Closure Amendment  

---

## 1. Executive Verdict

**Phase 1 (`P1-A` through `P1-D`) Verdict: PASS WITH CONDITIONS**

Phase 1 promoted the reconciled `frontend/`, `src/somnisense_advanced/`, `tests/`, `simulator/`, `simulator_service/`, `infra/`, `docker-compose.yml`, `pyproject.toml`, `uv.lock`, and selected planning/engineering docs onto `integration/phase1-core-remediation` without disturbing the primary workspace checkout, resolved contract defects `C-01` through `C-06`, validated the full 31-suite clean-runner PostgreSQL 19 + Windows regression matrix (`49801231143` on CI-verified code SHA `fe1a2ce`, superseding `49794999699`) alongside new `P1ContractRemediation*` suites, and executed an end-to-end 5-tier live integration run against isolated PostgreSQL 19 (`V1`–`V14`) and RTX 5050 CUDA inference using real `ScienceDB 19070` Subject 32 data (`P6B_Hardened6B_DualPath_PlattCal_v1`). Documentation-only commit `462cb8b` resolved the two `880e36a7` architecture/contract catalog warnings, and interactive Chrome DevTools browser verification in `P1-D` remains **NOT ASSESSED**.

---

## 2. Preserved Frozen Boundaries & Non-Regression Invariants

| Protected Invariant | Observed Verification Result |
|---|---|
| **Primary Checkout Preservation** | The primary repository checkout (`<primary-workspace>`) is **not a clean Git working tree** (branch `p2/p2-final-closure-readiness` @ `20f4fdb`); its pre-existing `6` tracked modifications (`M`) and `144` collapsed untracked entries (`411` individual untracked files) were preserved untouched, and all Phase 1 work occurred strictly inside temporary isolated worktrees that were subsequently removed. |
| **Canonical Database (`:5434`)** | `somnisense-advanced-postgres` on `127.0.0.1:5434` remained untouched throughout (`12|12` V12 `flyway_schema_history`). All Phase 1 migrations and E2E writes targeted disposable isolated containers only. |
| **Flyway Migrations `V1`–`V14`** | `git diff 9b1d835..HEAD -- backend/src/main/resources/db/migration/` is empty. Zero V15 migration introduced. |
| **Retry Safety Policy** | `PredictionRunEntity.maxAttempts` remains `1` (`private int maxAttempts = 1;`); automatic runtime retries remain disabled (`InferenceRetryPolicy.isRetryEligible` returns `false` when `attemptsCompleted >= 1`). |
| **Frozen M1 AI Bundle (`P6B`)** | Verified read-only (`bundle_manifest.json` + `27` artifacts under `<SOMNISENSE_RUNTIME_BUNDLES_ROOT>/P6B_Hardened6B_DualPath_PlattCal_v1`); zero model retraining or weight modifications. |
| **SOMNISENSE Basic Isolation** | Running `SOMNISENSE Basic` Docker containers (`somnisense-*-1` on `:8088`) were left completely untouched; zero Basic code or weights exist in `SOMNISENSE_ADVANCED`. |
| **Mainline Branch Safety** | Zero merge or push into `main`; changes are published strictly on `integration/phase1-core-remediation`. |

---

## 3. P1-A — Workspace Reconciliation & Infrastructure Hardening (`99e8759`)

1. **Deterministic Manifest Promotion (`254` files):**
   - `frontend/`: `175` files (React 19.3.1, TypeScript, Vite 8.4.1, 18 Vitest suites + `setup.ts`).
   - `src/somnisense_advanced/`: `25` files (causal readers, preprocessing, SQE `phase6b_qc_24_v1`, PyTorch models, evaluation).
   - `tests/`: `17` files.
   - `simulator/` (`12` files) + `simulator_service/` (`11` files).
   - `infra/` (`5` files), `docker-compose.yml`, `pyproject.toml`, `uv.lock`.
   - `docs/`: `6` selected/reconciled documents (`DATASET_STRATEGY_REVISION.md`, `PHASE_1_ROADMAP_AND_ACCEPTANCE_GATES.md`, `DATASET_ACCESS_AND_PROVENANCE_REGISTER.md`, `M6_A_STORAGE_DURABILITY_SPECIFICATION.md`, `KEYCLOAK_LOCAL_OIDC_RUNBOOK.md`, `PRODUCTION_READINESS_RLS_AND_OIDC_SPEC.md`). Stale `ANTIGRAVITY_EXECUTION_HANDOFF.md` and `159` non-selected untracked docs were omitted; `.env`, `.venv/`, `node_modules/`, `.kilo/`, `.vscode/`, and `*.egg-info/` were excluded.
2. **Infrastructure & Doc Hardening:**
   - Updated [`infra/postgres/admin/bootstrap_first_system_admin.sql`](../../infra/postgres/admin/bootstrap_first_system_admin.sql) and [`infra/postgres/admin/Invoke-FirstSystemAdminBootstrap.ps1`](../../infra/postgres/admin/Invoke-FirstSystemAdminBootstrap.ps1) to enforce `current_user = 'somnisense_migrator'` and case-insensitive rejection of `somnisense-local-dev`.
   - Reconciled doc links (`7` internal links checked, `0` broken) with zero leaked user paths or credentials.

---

## 4. P1-B — Contract Remediation (`C-01`..`C-06`) & Code-Review Hardening

| Contract | Remediation Implemented | Exact Files Modified |
|---|---|---|
| **C-01** *(High)* | Added `normalizeSyncParameters(Double, Double)` inside [`DurableInferenceQueueService.java`](../../backend/src/main/java/com/somnisense/advanced/service/DurableInferenceQueueService.java) (`loadClaimedRunInputs`), defaulting nullable `syncSlope` -> `1.0` and `syncInterceptS` -> `0.0` in worker memory while enforcing finite bounds (`[0.1, 10.0]` and `[-172800.0, 172800.0]`) and preserving PostgreSQL `NULL` history. | `DurableInferenceQueueService.java`, `P1ContractRemediationUnitTest.java`, `P1ContractRemediationIntegrationTest.java` |
| **C-02** *(Policy)* | Enforced active research hold on `CohortOrigin.MESA` across patient registration, session creation, quality assessment, queued inference claiming/eligibility, and Python `/internal/v1/infer` (`400 COHORT_ON_HOLD`), and disabled `MESA` options in creation dialogs/validators while preserving historical `MESA` reads/filters and enums. Updated existing regression test fixtures (`MESA -> APSAA_V2`). | `PatientRegistryService.java`, `SessionService.java`, `InferenceOrchestrationService.java`, `DurableInferenceQueueService.java`, `inference_engine.py`, `PatientDirectoryPanel.tsx`, `CreateSessionDialog.tsx`, `patients/validation.ts`, `recordings/validation.ts`, 8 backend integration/unit test classes, `test_inference_and_stress_matrix.py`, `recordingsWorkflow.test.tsx`, `patientRegistryAndPortalWorkflow.test.tsx` |
| **C-03** *(Medium)* | Aligned `1..255`-character bounds, whitespace trimming, traversal guards, and `+` email/subject support across Spring Boot (`@NotBlank @Size(max = 255)`), `simulator_service` Pydantic/FastAPI (`max_length=255`), and frontend (`client.ts` + `ReviewerAssignmentsCard.tsx`), with frontend ASCII control-character defense in `client.ts` & `ReviewerAssignmentsCard.tsx`. | `ApiDtos.java`, `LocalDevAuthController.java`, `IdentityLifecycleService.java`, `SessionService.java`, `simulator_service/.../{schemas,main}.py`, `frontend/src/lib/api/client.ts`, `ReviewerAssignmentsCard.tsx`, `test_simulator_api.py`, `governanceWorkflow.test.tsx` |
| **C-04** *(Medium)* | Removed `info` from `management.endpoints.web.exposure.include` (`health,metrics`) and removed `/actuator/info` from `AccountLifecycleFilter` exemption so `/actuator/info` fails closed (`401`/`403`) across both filter chains while `/actuator/metrics` stays restricted to `ROLE_system_admin`. | `application.yml`, `AccountLifecycleFilter.java`, `ActuatorHealthConfigurationTest.java` |
| **C-05** *(Low)* | Preserved and test-asserted `PredictionRunResponse.audioActivePct` mapping to `effective_audio_pct` and the 4-field `QualityAssessmentResponse` summary contract. | `P1ContractRemediationUnitTest.java`, `P1ContractRemediationIntegrationTest.java` |
| **C-06** *(Low)* | Tightened TS `TenantMembershipSummary.membershipStatus` to `'ACTIVE' \| 'SUSPENDED'` matching `DomainEnums.MembershipStatus`, and added regression tests confirming `ml_operator` strictly retains read-only access to `/api/v1/models` and `/api/v1/auth/me`. | `frontend/src/types/api/index.ts`, `governanceWorkflow.test.tsx`, `P1ContractRemediationIntegrationTest.java` |
| **Docs Sync** | Updated Phase 0 API catalog & software architecture baselines to record verified `C-01`..`C-06` status. | [`SOMNISENSE_ADVANCED_API_CONTRACT_CATALOG.md`](../architecture/SOMNISENSE_ADVANCED_API_CONTRACT_CATALOG.md), [`SOMNISENSE_ADVANCED_SOFTWARE_ARCHITECTURE.md`](../architecture/SOMNISENSE_ADVANCED_SOFTWARE_ARCHITECTURE.md) |

---

## 5. P1-C — Isolated PostgreSQL 19, Clean-Runner CI & Unit Verification

| Suite / Runner | Scope | Observed Result |
|---|---|---|
| **Python Research & Simulator Suite** (`pytest tests`) | Root DSP, causal preprocessing, readers, simulator unit tests | **`207/207` PASS** (`0` failures) |
| **Python Inference Service Suite** (`pytest inference_service/tests`) | SQE, frozen bundle integrity, GPU admission, `MESA` hold guard | **`25/25` PASS** (`0` failures) |
| **Python Simulator Service Suite** (`pytest simulator_service/tests`) | HTTP playback lifecycle, `255`-char `actor_subject`, blank/traversal guards | **`13/13` PASS** (`0` failures) |
| **Frontend Static Checks & Vitest** (`tsc_app`, `tsc_node`, `eslint`, `vite build`, `vitest run`) | All `18` UI/API/axe-core workflow suites after final review fixes | **`0` TS/lint/build errors; `18/18` files / `98/98` tests PASS** |
| **Local Focused Phase 1 Backend Suite** (Testcontainers PG19) | `P1ContractRemediationUnitTest`, `P1ContractRemediationIntegrationTest`, `ActuatorHealthConfigurationTest`, `SecurityConfigFailClosedTest`, `DatabaseStartupSafetyTest` | **`33/33` PASS** (`0` failures, `0` errors) |
| **Local Active PG19 Regression Matrix** (`33` classes, Testcontainers PG19) | `p2-qf-verification.yml` `31`-class PG19 matrix + `P1ContractRemediation*` | **`172/173` PASS**; `1` known Windows NTFS lock error in `AtomicFilesystemPromotionTest` (P0-02) |
| **GitHub Actions `p2-qf-verification.yml`** (Run `49801231143` on `fe1a2cea66ec3b9af14e39c726c0b86935ab7674`; prior Run `49794999699` on `02681e4`) | Ubuntu `ubuntu-latest` PG19 (`31` suites including `AtomicFilesystemPromotionTest` + `Verify V1-V14 migration checksums`) + Windows Unit, Storage & Security Regression | **BOTH JOBS `success`** (`COMPLETED`) |

> **Legacy Pre-V12 Test Note:** Seven older pre-M3C test classes (`M1AApplicationIntegrationTest`, `M1B2InferenceIntegrationTest`, `M1C3SimulatorIntegrationTest`, `M1C4EndToEndWorkflowIntegrationTest`, `M1C5HardeningIntegrationTest`, `M3AIdentityTenantLifecycleIntegrationTest`, `M3BOidcBffSecurityIntegrationTest`) retain pre-existing failures/errors (`P0-03`: pre-V12 RLS/privilege expectations and repo-local `.venv` path dependency) documented prior to Phase 1. Four stale `MESA` fixtures in `M3AIdentityTenantLifecycleIntegrationTest` (`lines 352, 395, 452, 482`) were updated to `APSAA_V2` during Phase 1 review remediation.

---

## 6. P1-D — Controlled Single-Host Live 5-Tier E2E Integration

Executed against disposable isolated PostgreSQL 19 container `somnisense-phase1-pg19` (`127.0.0.1:53074`, ephemeral `--rm`, `14/14` Flyway migrations applied by `somnisense_migrator`, `23` `FORCE ROW LEVEL SECURITY` tables verified, `somnisense_app` verified `NOSUPERUSER` & `NOBYPASSRLS`) and sequential host tiers under `SPRING_FLYWAY_ENABLED=false`:

| Tier | Endpoint / Command | Host RAM Free After Start | GPU VRAM (RTX 5050) |
|---|---|---|---|
| **Preflight** | Windows 11 + RTX 5050 + workspace/data drives (`>80 GB` free) | `6,596.1 MB` | `739 / 8,151 MiB` (`7,172 MiB` free) |
| **Tier 0: Isolated PG19** | `127.0.0.1:53074` (`V1`–`V14` migrated, runtime uses `somnisense_app`) | — | — |
| **Tier 1: Inference** | `127.0.0.1:8090` (`uvicorn --workers 1`, CUDA enabled) | `5,766.4 MB` | `739 / 8,151 MiB` |
| **Tier 2: Simulator** | `127.0.0.1:8091` (`uvicorn --factory --workers 1`) | `5,724.5 MB` | — |
| **Tier 3: Spring Boot** | `127.0.0.1:8081` (`-Xmx512m`, `local`, `SPRING_FLYWAY_ENABLED=false`) | `5,500.8 MB` | — |
| **Tier 4: Vite SPA Proxy** | `127.0.0.1:5173` (`-> 127.0.0.1:8081`) | `5,069.1 MB` | Post-E2E: `836 MiB` used (`7,074 MiB` free) |

**Verified Live Workflow Evidence (via Vite `:5173 -> :8081`):**
- **Authorized ScienceDB 19070 Ingestion (`ADV_SDB_0032`):** Patient `b455cbd8-c80d-4ac7-a2ce-770d2e788b11`, session `33de50c5-eb0b-4464-a2e3-4458dffb2024`, uploaded `Data/32/32_recorder_2.wav` (`25,260,110` bytes, `8000 Hz`, `1578.75s`) + matched `0..1578s` `32_SpO2.csv` (`1,579` rows) -> `STREAM_VALIDATED`.
- **`C-01` & `C-05` End-to-End Proof:** Created session omitting `syncSlope` and `syncInterceptS`. Real inference run `b584a39d-346f-49eb-81d7-53a85d2445a7` transitioned `QUEUED -> INFERRING -> COMPLETED`, recorded `audioActivePct = 99.9367` (`spo2ActivePct = 100.0`, `meanGatePhys = 0.98678`, `meanGateAudio = 0.554305`), preserved PostgreSQL `recording_sessions.sync_slope IS NULL` and `sync_intercept_s IS NULL`, and produced on-disk `.npz` (`sessions/33de50c5-eb0b-4464-a2e3-4458dffb2024/runs/b584a39d-346f-49eb-81d7-53a85d2445a7/published/1_1_9cb59c1c-8240-41d7-aa06-f70067dc8943.npz`) matching `outputNpzSha256` (`0c0acb1f887358dbff007d74afdd80122d38644c2b90fcdeb96b10c70a38f221`). `/events` (`0` events) and `/timeline` (`300` points, `NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY`) served cleanly.
- **Simulator, QC & Security Gates:** Simulator `init -> play -> window(40,000 audio frames + SpO2) -> stop -> delete` passed; SQE QC audit passed (`validAudioPct = 99.9367`, `validSpo2Pct = 100.0`, `clippedMaskedPct = 0.0`); `C-02` `MESA` creation failed (`400 COHORT_ON_HOLD`); `C-03` `133`-char reviewer accepted/URL-deleted while `256`-char rejected (`400`); `C-04` `/actuator/info` denied (`401`/`403`); `C-06` `ml_operator` blocked (`403`) on mutations; cross-tenant `X-Tenant-ID` blocked (`403`); patient portal `/api/v1/patient/summary` verified sanitized without `ahi`/`storageUri`/`clippedMaskedPct`.
- **Restart & Clean Teardown:** Backend cleanly restarted (`5.973s` boot, `/actuator/health/readiness` `200 UP`), re-read persisted `COMPLETED` run (`200 OK`), and tore down all 4 host processes (`0` remaining listeners on `8081/8090/8091/5173`) and disposable PG19 container (`:5434` canonical DB verified untouched at `12|12`).
- **Browser DevTools Verification: `NOT ASSESSED`** — Google Chrome DevTools MCP could not attach during P1-D because Chrome remote debugging (`DevToolsActivePort`) was inactive on the host; interactive browser DOM/rendering verification was not performed in Chrome DevTools during P1-D and relies on the `18/18` Vitest + React Testing Library + `axe-core` suite and live Vite proxy HTTP execution.

---

## 7. Independent Reviews & Final Cleanliness

- **Initial Code & Security Reviews (`9b1d835..02681e4`):** Security Auditor (`282fcf23`) returned **PASS** (1 Low note implemented in `client.ts`); Code Reviewer (`0f278d18`) flagged `M3AIdentityTenantLifecycleIntegrationTest` MESA fixtures and `ReviewerAssignmentsCard` (`128`-char / `+` gap), both resolved and pushed in `fe1a2cea66ec3b9af14e39c726c0b86935ab7674`.
- **Fresh Closure Reviews against `fe1a2cea66ec3b9af14e39c726c0b86935ab7674`:**
  - **Security Auditor (`9ecb9ebc`):** **PASS** (verified `02681e4..fe1a2ce`, `M3AIdentityTenantLifecycleIntegrationTest` security/tenant assertions intact, `V1`–`V14` and `maxAttempts = 1` untouched, zero leaked secrets or added user paths).
  - **Independent Code & Documentation Reviewer (`880e36a7`):** **PASS WITH CONDITIONS** (zero code blockers; all C-03 UI/client/test fixes & M3A fixture updates verified; flagged 2 documentation-sync warnings across `SOMNISENSE_ADVANCED_SOFTWARE_ARCHITECTURE.md` / `SOMNISENSE_ADVANCED_API_CONTRACT_CATALOG.md` and missing post-commit CI run `49801231143` reference in the pre-CI report — resolved in documentation reconciliation SHA `462cb8b`, with primary-workspace dirty-tree wording and SHA distinctions clarified in this administrative report closure commit).
- **External Codex Review CLI:** Not available on PATH in the execution environment; independent review relied on internal `security-auditor` and `independent-code-reviewer` agents plus GitHub Actions clean-runner verification (`49801231143`).

---

## 8. Remaining Conditions for Phase 2 Entry

1. Execute interactive Chrome DevTools (or Keycloak `:8180` BFF OIDC) visual walkthrough when Chrome remote debugging is active.
2. Track `P0-02` (Windows NTFS concurrent replace contention) and `P0-03` (legacy pre-V12 tests `M1A`–`M3B`) under their existing P-track dispositions.
3. Keep `PredictionRunEntity.maxAttempts = 1` and runtime retries disabled unless explicitly authorized for later activation.
