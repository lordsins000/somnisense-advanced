# SOMNISENSE ADVANCED — P0 Master Risk Register

**Date:** `2026-12-12`  
**Role:** Principal AI Architect & Independent Security/Quality Review Coordinator  
**Sources Reconciled:** Codex P0 Initial Assessment (`P0-01`..`P0-12`), Antigravity P0 Independent Verification (`NEW-1`..`NEW-9`), Codex P0 Second-Pass Adversarial Verification, and Direct Repository / Empirical Code Verification (`STRICTLY READ-ONLY`)  
**Non-Clinical Boundary:** `NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY` (`CONTRACT_A_RETROSPECTIVE`, `CALIBRATED_TRAIN_ONLY`)  
**Final Reconciled P0 Verdict:** **`PASS WITH CONDITIONS`** *(Qualified for controlled single-host local `A1` academic demonstration on isolated `:5435` `V13` with `SPRING_FLYWAY_ENABLED=false`; **`BLOCKED`** for canonical `:5434` `V13` cutover, automated unsupervised deployment, or multi-instance production.)*

---

## 1. Executive Summary

Independent adversarial reconciliation settled every material dispute between Codex's assessments and Antigravity's first-pass P0 audit:
- **Zero Critical (`P0-00`) or cross-tenant exploits** exist in the current single-host baseline, and frozen M1 artifacts (`P6B_Hardened6B_DualPath_PlattCal_v1`), `SQE v1.0.1`, `V1`–`V13` migrations, and `SOMNISENSE Basic` remain intact.
- **Disputed claim resolved empirically (`NEW-1` refuted):** Direct execution against Spring Boot `4.2.0` (`CheckNew1.java`, `task-12975` & `task-12980`) proved `PathContainer.parsePath` in `StreamUploadAuthorizationFilter` already percent-decodes `/api/v1/%73essions/...` and `...%2d...` (`Match=true`, `UUID_OK`), `StrictHttpFirewall` blocks `;` and `//`, and `resolve-lazily: true` prevents unintended multipart pre-buffering.
- **Disputed memory scope confirmed (`NEW-9`):** Direct inspection of [inference_engine.py](../../../inference_service/somnisense_inference/inference_engine.py#L439-L548) confirmed `with lease_ctx:` exits at line `518` *before* 4-fold CNN inference (`#L520-561`), refuting Codex's second-pass claim that audio memory reservation spans full processing.
- **Highest Confirmed Operational & Reliability Hazards:** Default `spring.flyway.enabled: true` targeting `:5434` (`P0-05`), `maxAttempts = 1` combined with permanent session `FAILED` bricking (`NEW-6`), premature `.npz` promotion before DB commit (`NEW-5`), single-boot recovery + heartbeat suppression (`NEW-7`), and audio truncation on shorter SpO₂ timelines (`NEW-8`).

---

## 2. Reconciled Findings Register (`13` Findings)

| ID | Codex Initial | Antigravity P0 | Codex 2nd-Pass | Repository Evidence | Disagreement Resolved? | Confirmed Severity | Demo Impact | Action & Code / Migration Need |
|---|---|---|---|---|---|---|---|---|
| **NEW-1** Path encoding / multipart auth | *Silent* | `HIGH` (Confirmed bypass) | `Important` (Suspected; needs container test) | [StreamUploadAuthorizationFilter.java#L40-L60](../../../backend/src/main/java/com/somnisense/advanced/security/StreamUploadAuthorizationFilter.java#L40-L60), [application.yml#L34](../../../backend/src/main/resources/application.yml#L34), `task-12975`/`12980` (`CheckNew1`: `%73essions` `Match=true`, `%2d` `UUID_OK`, `;`/`//` `RequestRejectedException`) | **Yes (Refuted)** | **Low** | **None** | Add optional embedded-Tomcat multipart test cleanly if `StreamUploadAuthorizationFilter` is touched. *Code:* Optional; *Migration:* No. |
| **NEW-2** `ROLE_system_admin` DB elevation | *Silent* | `HIGH` (Confirmed least-privilege gap) | `Low` (Confirmed broad role; no cross-tenant leak) | [M5_STAGE5F_FINAL_ACCEPTANCE_REPORT.md#L31](./M5_STAGE5F_FINAL_ACCEPTANCE_REPORT.md#L31), `PatientPortalSummaryService`, `DurableInferenceQueueService` (`V12` base tables omit `ROLE_patient`/`ROLE_system_worker` `SELECT`) | **Yes** | **Medium** | **None** (tenant GUC confined; JPQL filtered) | Defer to **`V14`** additive RLS / `SECURITY DEFINER` projection views + adversarial PG19 test. *Code + V14 Migration:* Yes (post-demo). |
| **NEW-3** Self-referential `iss` wrapper | *Silent* | `MEDIUM` (Defense-in-depth gap) | `Low` (Not exploitable under current delegate) | [SecurityConfig.java#L282-L287](../../../backend/src/main/java/com/somnisense/advanced/security/SecurityConfig.java#L282-L287) reads `jwt.getClaimAsString("iss")`; `OidcBffConfiguration` delegate enforces configured issuer | **Yes** | **Low** | **None** | Pass configured authoritative `issuerUri` instead of token `iss` claim + unit test. *Code:* Small fix; *Migration:* No. |
| **NEW-5** Canonical `.npz` promotion before DB commit | *Silent* | `HIGH` (Confirmed defect) | `Medium` (Orphan window confirmed; no corruption) | [DurableInferenceQueueService.java#L458-L500](../../../backend/src/main/java/com/somnisense/advanced/service/DurableInferenceQueueService.java#L458-L500), [InferenceOrchestrationService.java#L570,L896-L905](../../../backend/src/main/java/com/somnisense/advanced/service/InferenceOrchestrationService.java#L570) | **Yes** | **Medium** | **Low** (orphan on crash only; prior runs safe) | Write & flush DB before `promoteVerifiedBlob` (or add rollback cleanup hook) + Testcontainers rollback test. *Code:* Yes; *Migration:* No. |
| **NEW-6** `maxAttempts = 1` & session `FAILED` bricking | *Silent* | `HIGH` (No retry + permanent bricking) | `Important` (1-attempt default confirmed; needs policy decision) | [PredictionRunEntity.java#L129](../../../backend/src/main/java/com/somnisense/advanced/domain/PredictionRunEntity.java#L129), [InferenceOrchestrationService.java#L517-L530,L1507](../../../backend/src/main/java/com/somnisense/advanced/service/InferenceOrchestrationService.java#L517-L530), [DurableInferenceQueueService.java#L505,L730-L757](../../../backend/src/main/java/com/somnisense/advanced/service/DurableInferenceQueueService.java#L505) | **Yes** | **High** | **Medium-High** (single transient failure bricks session in demo!) | Set configurable `maxAttempts > 1` on `enqueueRun` & keep finalized sessions `SYNC_AUDITED`/`READY` on run failure + integration retry test. *Code:* Yes; *Migration:* No (`V13` permits `INSERT` value). |
| **NEW-7** Queue recovery sweeper & heartbeat suppression | *Silent* | `HIGH` (No `@Scheduled` sweeper + stranded `INFERRING`) | `Medium` (Partial recovery exists; claim hiccup stalls) | [InferenceOrchestrationService.java#L191-L216,L729-L752,L900-L905](../../../backend/src/main/java/com/somnisense/advanced/service/InferenceOrchestrationService.java#L191-L216) | **Yes** | **Medium** *(Demo)* / **High** *(Prod)* | **Low** (restart recovers on single node) | Add `@Scheduled` periodic recovery & distinguish `StaleWorkerLeaseException` from transient DB errors + heartbeat test. *Code:* Yes; *Migration:* No. |
| **NEW-8** Audio / SpO₂ reference timeline truncation | *Silent* | `HIGH` (Silent tail audio truncation) | `Medium` (Coverage policy question, not confirmed defect) | [RecordingFinalizationService.java#L220-L264](../../../backend/src/main/java/com/somnisense/advanced/service/RecordingFinalizationService.java#L220-L264), [inference_engine.py#L395,L450-L479](../../../inference_service/somnisense_inference/inference_engine.py#L395), [audio_safety.py#L106](../../../inference_service/somnisense_inference/audio_safety.py#L106) | **Yes** | **Medium** | **None** (if `A1` uses matched `60s` WAV/SpO₂) | Decide canonical rule: set `n_1hz = max(n_spo2, ceil(intercept + slope * wav_dur))` with `NaN`/masked SpO₂ tail + mismatch pytest. *Code:* Yes; *Migration:* No. |
| **NEW-9** Memory budget, CUDA lock, executor, maps | *Silent* | `MEDIUM` (`lease_ctx` exits `#L518`, executor flooding, unbounded maps) | `Low` (Claimed `lease_ctx` spans processing; maps unbounded) | [inference_engine.py#L439-L548](../../../inference_service/somnisense_inference/inference_engine.py#L439-L548) proves `lease_ctx` exits `#L518`; [gpu_admission.py#L144-L152](../../../inference_service/somnisense_inference/gpu_admission.py#L144-L152); [InferenceOrchestrationService.java#L122,L572-L603,L686-L713](../../../backend/src/main/java/com/somnisense/advanced/service/InferenceOrchestrationService.java#L122) | **Yes (`lease_ctx` settled)** | **Medium** | **Low** | Extend `with lease_ctx:` through `.npz` save (`#L625`), coalesce tenant drain tasks cleanly without failing `QUEUED` runs, evict/sync `OperationalMetrics` & retry maps + concurrency tests. *Code:* Yes; *Migration:* No. |
| **P0-01** Local JWT authority retention | `Important` | `MEDIUM` | `Important` (Contained to `local`) | [IdentityLifecycleService.java#L529-L536](../../../backend/src/main/java/com/somnisense/advanced/service/IdentityLifecycleService.java#L529-L536), [LocalJwtService.java#L69](../../../backend/src/main/java/com/somnisense/advanced/security/LocalJwtService.java#L69) | **Yes** | **Medium** *(Local profile)* | **Low** (documented in `ENVIRONMENT_AND_SECURITY...md` & Handoff) | Always project DB authorities in `buildActiveLifecycleDecision` + unit/MockMvc test. *Code:* Small fix; *Migration:* No. |
| **P0-02** Windows NTFS atomic promotion race | `Important` -> `Medium` | `MEDIUM` | `Medium` (Intermittent availability risk) | [AtomicFilesystemPromotionTest.java#L120-L128](../../../backend/src/test/java/com/somnisense/advanced/storage/AtomicFilesystemPromotionTest.java#L120-L128) (`task-12816` `66/67` vs `task-12795` `3/3`), [LocalFilesystemBlobStorageAdapter.java#L314](../../../backend/src/main/java/com/somnisense/advanced/storage/LocalFilesystemBlobStorageAdapter.java#L314) | **Yes** | **Medium** *(Win CI)* / **Low** *(Runtime)* | **None** | Test long-lived Windows open `InputStream` conflict & pace reader spin cleanly without relaxing bytes check. *Code:* Test-only; *Migration:* No. |
| **P0-03** 15 legacy backend test failures | `Important` -> `Low` | `HIGH` *(CI gate)* / **Test-Harness Only** | `Low` (Do not weaken RLS) | [M3_C_PRE_CUTOVER_READINESS_REPORT.md#L11-L33](../platform/M3_C_PRE_CUTOVER_READINESS_REPORT.md#L11-L33); `task-12795` (`77/92`, `6` failures, `9` errors) vs `67/67` post-V12/M6 | **Yes** | **Medium** *(CI)* / **Low** *(Product)* | **None** | Update 7 legacy pre-V12 tests to bind `DbContextHolder` & configurable bundle paths without weakening RLS. *Code:* Test-only; *Migration:* No. |
| **P0-04** Consolidated verification gap | `Important` -> `Low` | `MEDIUM` | `Low` | [M6_FINAL_ACCEPTANCE_REPORT.md#L83-L87](./M6_FINAL_ACCEPTANCE_REPORT.md#L83-L87), [A0_RECONCILIATION_REPORT.md#L47,L59](./A0_RECONCILIATION_REPORT.md#L47) (`npm run build` & `207` root tests omitted in M6-F; subprojects ran pre-M6-F backend edits) | **Yes** | **Medium** *(Docs/QA)* | **None** | Execute single clean post-fix full regression pass across `backend`, `inference`, `simulator`, `frontend` (+ `npm run build`), root `207` `tests/`, and `27/27` bundle check. *Code/Migration:* No. |
| **P0-05** DB / Flyway startup safety (`:5434` + `flyway=true`) | `Important` | `HIGH` | `Important` | [application.yml#L7-L21](../../../backend/src/main/resources/application.yml#L7-L21), [application-local.yml#L2-L5](../../../backend/src/main/resources/application-local.yml#L2-L5), [.env.example#L7,L15](../../../.env.example#L7) | **Yes** | **High** | **High** (operator slip migrates frozen `:5434`!) | Enforce `:5435` + `SPRING_FLYWAY_ENABLED=false` during A1; set `spring.flyway.enabled: false` default in `application.yml` & require explicit `prod` DB env (`P1`). *Config:* Yes; *Migration:* No. |

---

## 3. Disputed Findings & Resolutions Summary

1. **`NEW-1` (Pre-Multipart Bypass):** **Settled via empirical check (`task-12975`, `task-12980`).** `PathContainer.parsePath` percent-decodes `%73essions` and `%2d` inside `StreamUploadAuthorizationFilter`, refuting Antigravity's initial `HIGH` bypass claim. Downgraded to **`LOW`**.
2. **`NEW-9` (`lease_ctx` Memory Reservation Scope):** **Settled via direct inspection of [inference_engine.py#L439-L548](../../../inference_service/somnisense_inference/inference_engine.py#L439-L548).** `with lease_ctx:` indisputably terminates at `#L518` before 4-fold CNN & dual-fusion inference, correcting Codex's second-pass claim. Rated **`MEDIUM`**.
3. **`NEW-2` (RLS Elevation vs Tenant Leak):** Settled cleanly: tenant boundaries hold via DB GUC binding, so this is an intra-tenant **`MEDIUM`** least-privilege defect deferred to `V14+`.
4. **`NEW-5` (Orphan vs Corruption):** Settled cleanly: unique `runId` UUIDs protect prior completed `.npz` artifacts from overwrite; fails safely as an unreferenced canonical orphan (**`MEDIUM`**).
5. **`NEW-8` (Audio/SpO₂ Truncation):** Settled cleanly: `RecordingFinalizationService` admits short SpO₂ with longer WAV, so silently dropping audio beyond `n_spo2` without notice or abstention warrants explicit contract resolution + fix (**`MEDIUM`**).
6. **`NEW-6` (`maxAttempts = 1` + Session `FAILED`):** Settled cleanly: regardless of retry count preference, bricking finalized `RecordingSessionEntity` to permanent `FAILED` on a single inference error is an unintended operational trap (**`HIGH`**).

---

## 4. Confirmed Defects vs. Suspected Risks

- **Confirmed Defects:** `P0-05` (`flyway.enabled: true` + `:5434` defaults), `NEW-6` (`maxAttempts = 1` + session `FAILED` bricking), `NEW-5` (premature `.npz` promotion before commit), `NEW-7` (no `@Scheduled` recovery + transient heartbeat `leaseLost` suppression), `NEW-8` (silent tail audio clipping on short SpO₂ / shifted audio-only), `NEW-9` (early `lease_ctx` exit `#L518`, executor saturation `markRunFailed`, unbounded metrics/reschedule maps, empty telemetry `error_type`), `NEW-2` (`ROLE_system_admin` intra-tenant RLS elevation), `NEW-3` (tautological wrapper `iss`), `P0-01` (`local` JWT `@PreAuthorize` retention), `P0-02` (Windows test race), `P0-03` (15 legacy test harnesses), `P0-10` (`/actuator/info` mismatch).
- **Suspected / Unverified Risks (Missing Evidence):** Long-lived open `InputStream` `FILE_SHARE_DELETE` blocking during Windows replacement; raw `forward-headers-strategy: framework` behind an untrusted edge (`NEW-4`); embedded-Tomcat full multipart integration test coverage for encoded URIs (`NEW-1`); live non-local Keycloak cluster failover & `60`-minute soak drift (`P0-07`, `P0-08`).

---

## 5. Academic Demonstration Blockers & Guardrails (`A1`–`A4`)

- **Strict Prerequisites Before Launching `A1` Demo (Zero Code Changes Required):**
  1. Target **`127.0.0.1:5435`** (`SOMNISENSE_DB_PORT="5435"`, Stage 5 isolated `V13`) — **NEVER `:5434` (`V12`)**.
  2. Set **`SPRING_FLYWAY_ENABLED="false"`** and clear `SOMNISENSE_MIGRATOR_PASSWORD` in runtime shell (`P0-05` mitigation).
  3. Enforce `1` JVM (`-Xmx512m`, `--spring.profiles.active=local` `:8081`), `1` Uvicorn inference worker (`--workers 1` `:8090`), `>= 4–5 GiB` free host RAM, loopback `127.0.0.1` only, and matched-duration `60s` synthetic `ADV_SIM_*` audio + SpO₂ inputs (avoiding `NEW-8` truncation and `NEW-6` failure bricking).
  4. State `NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY`, `CONTRACT_A_RETROSPECTIVE`, `CALIBRATED_TRAIN_ONLY`, and `local`-profile auth caveats clearly.
- **Recommended Pre-Team-Handoff Config/Code Guardrail (`P1`):** Fix `P0-05` (`spring.flyway.enabled: false` default) and `NEW-6` (prevent permanent session `FAILED` bricking) before autonomous multi-developer usage.

---

## 6. Deferred MCA Major-Project / Separate-Track Work (`Track B`)

- **P0-06:** Multi-instance horizontal scaling (shared object/POSIX storage, distributed queue/telemetry/playback state, shared OIDC/JWT signing keys, distinct container `workerId`, multi-node CI).
- **P0-07:** Continuous `60`-minute sustained endurance soak.
- **P0-08:** Off-device disaster-recovery backup infrastructure & live multi-node Keycloak cluster failover E2E.
- **Live Clinical/Hardware Extensions:** Real-time physical sensors & `CONTRACT_B_STREAMING`, prospective clinical validation, automated orphan storage deletion (`P0-11` live GC) — all require a separate charter, architecture, and dataset/consent governance.

---

## 7. Accepted Limitations (Current Single-Host Prototype)

- `P0-09`: `SOMNISENSE_SESSION` and `CookieCsrfTokenRepository` (`XSRF-TOKEN`) use `Secure=false` strictly under loopback HTTP `local` profile (`prod` enforces `__Host-SOMNISENSE_SESSION` & `Secure=true`).
- `P0-10`: `/actuator/info` fails closed via `SecurityConfig` `anyRequest().denyAll()` (zero exposure).
- `P0-11` (`fsync` / dry-run): M6-A deliberately omits OS `fsync` power-loss guarantees and authorizes dry-run reconciliation only (zero automated deletion).
- `P0-12`: Non-clinical retrospective prototype scope, `SCIENCEDB_19070` cross-modal exclusion, APSAA `4/31 <= 10/hr` FA attainment, and synthetic `ADV_SIM_*` `0`-event output.

---

## 8. Recommended P1–P7 Roadmap *(Only After Explicit Remediation Authorization)*

| Priority | Scope & Items Covered | Migrations Needed |
|---|---|---|
| **P1 — Startup & Runtime Safety Guardrails** | Default `spring.flyway.enabled: false` & remove `:5434` fallback in `prod` (**P0-05**); fail closed on empty `prod` DB settings; keep `.env` compatible with Docker Compose; clean `/actuator/info` config (`P0-10`). | No (`V1–V13` untouched) |
| **P2 — Session & Queue Durability Fixes** | Make `maxAttempts` configurable (`> 1`), stop setting finalized `RecordingSessionEntity` to `FAILED` on single-run errors (**NEW-6**), reorder DB commit before `promoteVerifiedBlob` / add rollback cleanup (**NEW-5**), add `@Scheduled` recovery sweeper & heartbeat transient resilience (**NEW-7**), and coalesce `drainTenantQueue` cleanly (**NEW-9**). | No |
| **P3 — Inference Timeline & Memory-Budget Integrity** | Align `n_1hz` contract for asymmetric audio/SpO₂ timelines + `sync_intercept_s` (**NEW-8**); extend `with lease_ctx:` through 4-fold inference & `.npz` serialization (**NEW-9**). | No |
| **P4 — Security Defense-in-Depth & Metrics Hygiene** | Project DB authorities unconditionally for `LOCAL_DEV_ISSUER` (**P0-01**); pass configured `issuerUri` in `wrapResourceServerDecoder` (**NEW-3**); fix `OperationalMetrics` map eviction/sync (**NEW-9**); add embedded-Tomcat encoded-URI test cleanly (**NEW-1**). | No |
| **P5 — Consolidated CI & Test-Suite Remediation** | Update 7 legacy pre-V12 backend test harnesses to bind `DbContextHolder` cleanly (**P0-03**), stabilize `AtomicFilesystemPromotionTest` Windows sharing-lock test (**P0-02**), and run full all-component verification incl. `npm run build` & `207` root tests (**P0-04**). | No |
| **P6 — Least-Privilege RLS (`V14`) & Storage Lifecycle** | Additive **`V14`** migration eliminating `ROLE_system_admin` DB elevation in `PatientPortalSummaryService` & `loadClaimedRunInputs` (**NEW-2**); add `fsync`, log `deleteCommittedBlob`, and implement age+DB-guarded `.staging`/`attempts/` GC (**P0-11**). | Yes (**Additive `V14` only**) |
| **P7 — Production Cutover, HA & Endurance (`Track B`)** | Off-device backup + authorized `:5434` cutover (**P0-08**, **P0-12**), live OIDC failover (**P0-08**), 60-minute soak (**P0-07**), and multi-instance readiness (**P0-06**). | Separately approved |

---

## 9. Exact Verification Requirements (Per Remediation Stage)

- **P1:** Boot test proving `prod` and `local` fail safely without accidental `:5434` Flyway execution; explicit `--spring.flyway.enabled=true` migrator test against ephemeral PG19 (`:5436`).
- **P2:** Testcontainers PostgreSQL 19 tests (`M5Stage3BDurableQueueIntegrationTest`, `M5Stage3CGpuLeaseIntegrationTest` expanded) proving: rollback post-write deletes/avoids canonical orphan; transient upstream failure retries up to `maxAttempts` without setting session `FAILED`; `@Scheduled` recovers expired `INFERRING` lease; single transient heartbeat DB error does not strand run; >10 submissions coalesce without `EXECUTOR_QUEUE_FULL`.
- **P3:** Python `pytest` (`inference_service/tests/`) covering `60s` WAV + `10s` SpO₂ (`spo2_mask=0` tail evaluated cleanly without audio truncation), nonzero `sync_intercept_s` without SpO₂, and concurrent `/quality-audit` rejecting during active 4-fold `/infer` memory reservation.
- **P4:** Spring Boot `MockMvc`/embedded-Tomcat tests verifying `%73essions`/`%2d`/trailing-slash multipart rejection pre-buffering, local-dev DB role revocation immediacy, `wrapResourceServerDecoder` rejecting mismatched-issuer tokens, and bounded metrics cardinality.
- **P5:** `mvnw test` **`0` failures / `0` errors across all 28+ Java classes**, `inference_service` & `simulator_service` `pytest` + `uv lock --check`, root `207` `pytest` + `uv lock --check`, `frontend` `tsc`/`eslint`/`vitest`/`npm run build`, and M1 `27/27` SHA-256 verification.
- **P6:** Clean-boot & V13->V14 Testcontainers migration + adversarial PostgreSQL 19 RLS tests verifying `ROLE_patient` / `ROLE_system_worker` strict row isolation without `ROLE_system_admin`, plus `fsync` & age+lease-guarded orphan GC dry-run-then-delete tests.

---

## 10. Final P0 Verdict


**`PASS WITH CONDITIONS`**
- **Qualified (`PASS WITH CONDITIONS`):** Controlled single-host local `A1` academic demonstration (`127.0.0.1:5435` `V13`, `SPRING_FLYWAY_ENABLED=false`, `--spring.profiles.active=local`, `--workers 1`, matched `60s` synthetic streams, non-clinical disclosures).
- **`BLOCKED`:** Canonical `:5434` `V13` cutover, unsupervised automated runs, multi-instance deployment, and clinical/production use until **P1–P7** gates are explicitly authorized, implemented, and verified.

---

## 11. P1 Configuration-Safety Follow-Up (2026-12-12)

P1 implementation evidence changes the *status of the remediation*, not the historical P0 finding or the P0 verdict. The unsafe defaults recorded above were replaced: the base configuration no longer supplies a local `:5434` host, Flyway requires an explicit setting, and `DatabaseStartupSafetyValidator` rejects canonical local `:5434` targets (including a separate Flyway URL), unverifiable JNDI/custom datasource configuration, missing/malformed targets, and the local `:5435` plus Flyway-enabled combination before ordinary singleton initialization. The local profile continues to select `:5435`; normal runtime requires Flyway disabled. Docker Compose's canonical host binding now uses its own `SOMNISENSE_POSTGRES_HOST_PORT` variable, defaulting to `5434`.

Focused automated tests were added, and existing Testcontainers integration contexts explicitly enable Flyway for their disposable random-port databases. However, the focused test command did not reach test execution: Maven compilation stopped while accessing the cached `jul-to-slf4j-2.0.20.jar`. Therefore the P0-05 mitigation is **implemented but not yet verified by test evidence**, and the P0 verdict remains `PASS WITH CONDITIONS`; do not treat this addendum as a runtime or database verification. No PostgreSQL connection or migration was performed. See [P1 Configuration Safety Remediation Report](./P1_CONFIGURATION_SAFETY_REMEDIATION_REPORT.md) for exact changes, command, blocker, and limitations.
