# P4 + P5 Security and Test Reliability Report

**Final Verdict:** **PASS WITH OBSERVED CONDITIONS** (zero Critical/High/Medium open defects)  
**Target baseline:** `e14163c4254d93c3cb217608f51ca5172dc2a3fd` (`integration/phase1-core-remediation`)  
**Work branch:** `p4-p5/security-ci-reliability`  
**Pull request:** `#4` (`OPEN`, unmerged, `MERGEABLE` / `CLEAN` on verified code SHA `2e809f8f423cc90aad95186d3e8783a764440680`)  
**Qualification commits:**
- `02b391a7d56eed29a75285a838b0b6a981233fdf` — P4 security hardening (`P4-A` through `P4-D`)
- `e2358d0cf200e794d1fa3b26173bf98af6dcc836` — Initial P5 checksum manifest and workflow baseline check
- `9c7e66f3bcaa8446ee1151c90439fd8151c4a9b0` — Initial P4/P5 local evidence report
- `7423881` — P5 canonical Git-blob LF checksum verifier (`verify-migration-checksums.py`, `test_migration_checksum_verifier.py`, `fetch-depth: 0`)
- `cf170057c311e9e7a83a190efc0ef566b6e6ff6e` — `SecurityConfigFailClosedTest` `.issuer(String)` builder compilation fix
- `995f8bb` — Remove trailing comma in `DurableInferenceQueueService.hasClaimableQueuedRuns()` SQL
- `2e809f8f423cc90aad95186d3e8783a764440680` — Preserve structured lifecycle denial `errorCode`s (`ADMIN_ROLE_REQUIRED`, `TENANT_MEMBERSHIP_REQUIRED`) and explicit `DENY` audit actions after immediate DB authority refresh (`IdentityLifecycleService`, `AccountLifecycleFilter`)

---

## 1. Executive Summary

P4 and P5 closed four defense-in-depth security/reliability gaps, reconciled legacy PG19 harness & Windows atomic-promotion status, and replaced brittle working-tree checksum checks with a fail-closed canonical Git-blob SHA-256 gate (`14/14 PASS`) in `.github/workflows/phase2-verification.yml`.

Following hosted CI qualification on earlier intermediate commits (`50048570004` / `50048703789` and `50052812490` / `50052828436`), all remaining SQL, compilation, and lifecycle denial regressions were fixed in `7423881`–`2e809f8f423cc90aad95186d3e8783a764440680`, verified locally across `68/68` Docker Desktop PostgreSQL 19 Testcontainers cases, and verified end-to-end on clean GitHub-hosted runners in both **push run `50056152437`** and **pull_request run `50056160097`** (**4/4 jobs `success`**).

---

## 2. Reconciled Findings & Remediations

1. **P4-A — Immediate Local-JWT Authority Revocation (`P0-01`)**
   - `IdentityLifecycleService.buildActiveLifecycleDecision` (`IdentityLifecycleService.java`) now always projects authorities strictly from PostgreSQL (`platform_roles` and active `tenant_memberships` in active tenants), removing the local-dev exemption that left revoked JWT roles attached to `JwtAuthenticationToken`.
   - When an active caller lacks `system_admin` on `/api/v1/admin` / `/api/v1/admin/**` / `/api/v1/audit-logs` / `/api/v1/audit-logs/**`, or omits `X-Tenant-ID` with zero resolved active tenant membership on `POST /api/v1/sessions` or non-admin `POST /api/v1/patients`, `IdentityLifecycleService` + `AccountLifecycleFilter` refresh `SecurityContextHolder` (and the `Authentication` passed to `AuditService.recordIndependent`) to DB-projected authorities and fail closed immediately with HTTP `403`, `ADMIN_ROLE_REQUIRED` / `TENANT_MEMBERSHIP_REQUIRED`, and exact `ADMIN_GOVERNANCE_ACCESS` / `SESSION_CREATE` / `PATIENT_CREATE` `DENY` audits without holding nested Hikari pool-size-1 connections.
   - Tested by `M3AIdentityTenantLifecycleIntegrationTest.localJwtAuthorityRevocationAppliesToConcurrentSubsequentRequests` (8 concurrent post-revocation requests), `remediatedSecurityGuardsEnforceFailClosedTenantAdminAndAuditRules`, and `M5PatientPortalPoolSizeOneIntegrationTest`.

2. **P4-B — Strict Configured OIDC Issuer Validation**
   - `SecurityConfig.wrapResourceServerDecoder` resolves the configured issuer (`somnisense.security.oidc.issuer-uri`, falling back to `spring.security.oauth2.resourceserver.jwt.issuer-uri`) instead of passing the incoming token's own `iss` claim.
   - `OidcBffConfiguration.buildStrictResourceServerValidator` fails closed (`OAuth2Error("invalid_token")`) when the expected issuer is null or blank rather than falling back to `JwtValidators.createDefault()`.
   - Tested in `SecurityConfigFailClosedTest` (`8/8 PASS` on Ubuntu PG19 and Windows CI).

3. **P4-C — Bounded, Lock-Free Operational Queue Metrics**
   - Replaced the unbounded `ConcurrentHashMap<UUID, long[]>` in `OperationalMetrics` with a single immutable `QueueSnapshot(depth, oldestAgeMillis)` inside an `AtomicReference` backing fixed-cardinality meters (4 meters, zero tenant tags), verified by `OperationalMetricsTest` (`2/2 PASS`).
   - Removed the stray trailing SQL comma in `DurableInferenceQueueService.hasClaimableQueuedRuns()` introduced during cleanup (`995f8bb`), restoring `100%` pass across all 8 PG19 queue and inference suites.
   - **Observed Low Observability Condition:** `DurableInferenceQueueService.discoverActiveTenants()` executes the aggregate `queued` count query under `DbExecutionContext.systemRecovery(null)` (no bound `somnisense.tenant_id`). Because V12 `prediction_runs_select` requires `internal_session_in_active_tenant(session_id)` (`false` when `current_somnisense_tenant_id() IS NULL`), the query safely **fails closed** (zero cross-tenant data leakage) and causes `somnisense.queue.depth` / `somnisense.queue.oldest.age` to report `0` at runtime until explicit per-tenant aggregation is wired in a later milestone.

4. **P4-D — Pre-Multipart Invalid/Encoded Upload Session UUID Rejection**
   - `StreamUploadAuthorizationFilter` throws `AccessDeniedException("Access denied")` immediately when a matching stream upload path contains an invalid session UUID, blocking malformed or encoded paths before `DispatcherServlet` multipart parsing.
   - Tested in `SecurityConfigFailClosedTest` (`8/8 PASS`).

5. **P5-A/B/C — Legacy PG19 Harnesses, Windows Promotion & Canonical Git-Blob Checksum Gate**
   - Retained the modernized 5 hermetic PG19 legacy classes (`M1A`, `M1B2`, `M1C3`, `M3A`, `M3B`; `M1C4` and `M1C5` remain `real-runtime` excluded from hosted CI) and bounded Windows atomic replacement retry (`AtomicFilesystemPromotionTest` `4/4 PASS`).
   - Replaced CRLF-sensitive `sha256sum --check` with `.github/scripts/verify-migration-checksums.py`, which reads raw Git blobs (`git cat-file blob`) against both baseline `e14163c4254d93c3cb217608f51ca5172dc2a3fd` and `HEAD` (`fetch-depth: 0` with `persist-credentials: false`), enforces exact count (`14`), strict format, no duplicates/extras/path traversal, and passes `14/14` in CI and offline Python tests (`tests/ci/test_migration_checksum_verifier.py`).

---

## 3. Canonical V1–V14 Migration SHA-256 Verification (`14/14 PASS`)

Recorded verbatim from hosted Ubuntu PG19 CI run `50056152437` (`migration-sha256.txt`):

| Migration | Canonical Git-Blob LF SHA-256 | Result |
|---|---|---|
| `backend/src/main/resources/db/migration/V1__initial_core_schema.sql` | `c3516804c4da69f0a312ee730c840927a859268a0e376bbca7d8c9b5b7aadfe4` | PASS |
| `backend/src/main/resources/db/migration/V2__roles_and_seed_models.sql` | `3a4293b5b649231e0354c1e3ff1ce09fa312d22ba16a63953cc733ebb06e9171` | PASS |
| `backend/src/main/resources/db/migration/V3__retention_and_timeline_constraints.sql` | `489b5457532ca50753630eda86b3052c8f66c2cd4f46c3e0eed813ef3d145a34` | PASS |
| `backend/src/main/resources/db/migration/V4__tighten_app_role_privileges.sql` | `96365765ab3cce6dae3d43ee252f05b01ab1e6faa73252393dda58a943172ac2` | PASS |
| `backend/src/main/resources/db/migration/V5__active_run_unique_index.sql` | `fc60a105f71508be080a6b22ebcaa740be8825cf22bcdefda48cb8690fb6083c` | PASS |
| `backend/src/main/resources/db/migration/V6__register_qualified_p6b_model.sql` | `669caafe12b45d4fe1e3cf1145b0e1a36a8db0535baf6d3a795d8859dc07e202` | PASS |
| `backend/src/main/resources/db/migration/V7__recording_session_finalization.sql` | `db6445fcbf5e0bb28f28c4ac57df8e3f7bc305d99321051a47f3edd98357a4d3` | PASS |
| `backend/src/main/resources/db/migration/V8__prediction_run_quality_reference.sql` | `075ff77f8acacf154b35eda5cfe37bfaac9dc917d91e0dedfb16a988727e9489` | PASS |
| `backend/src/main/resources/db/migration/V9__harden_prediction_run_lineage_immutability.sql` | `34a3cb651d5f9680d9ab9e7312f6a9d000ba548d0a8b94dbdd73b326bdc1276f` | PASS |
| `backend/src/main/resources/db/migration/V10__identity_tenant_lifecycle_foundation.sql` | `c9c18318e829fc0e2d9c11290f83bfeb6817bcad8a326ab70b07c88166a513e8` | PASS |
| `backend/src/main/resources/db/migration/V11__oidc_bff_session_and_authorized_client.sql` | `4205c2298625ac070f3923f01947539fbdf6c218df39bb395ca14ee810250dfc` | PASS |
| `backend/src/main/resources/db/migration/V12__rls_context_helpers_and_policies.sql` | `c12d1905c14051a5ac39fb2277fd4744bd155c61259e2771c28410e71dc8d2c0` | PASS |
| `backend/src/main/resources/db/migration/V13__m5_patient_consent_durable_queue_and_gpu_leases.sql` | `27b8939ebeb13483553eb55171c9569bf3aaa49cd01ba9e0ecc1eeceeba28b40` | PASS |
| `backend/src/main/resources/db/migration/V14__durable_retry_scheduling.sql` | `883e9a64e5701d3f129466d6a64f5ed342570ec7d1f4c374f4dc81b3bdb23a78` | PASS |

---

## 4. Verification Matrix

### Historical Intermediate CI Runs (Superseded by Final Fixes)
- **`50048570004` (`push`) & `50048703789` (`pull_request`)** on `9c7e66f`: Failed on Windows CRLF migration checksum mismatch and `SecurityConfigFailClosedTest` `.issuer(URI)` compilation error -> resolved in `7423881` & `cf17005`.
- **`50052812490` (`push`) & `50052828436` (`pull_request`)** on `cf17005`: Passed Windows Java (`20/20` reports), Python (`259/259`), Frontend (`18/18` files, `102/102` tests), and canonical migration checksums (`14/14 PASS`), while Ubuntu PG19 failed (`177 passed, 18 failures, 12 errors` across `42` reports) due to the `, FROM` SQL syntax error in `hasClaimableQueuedRuns()` and missing `errorCode`/`DENY` audits on revoked local-JWT `M3A`/`M5PatientPortalPoolSizeOne` paths -> resolved in `995f8bb` & `2e809f8`.

### Local Targeted Testcontainers Verification (on `2e809f8`)
- Batch 1 (`OperationalMetricsTest`, `SecurityConfigFailClosedTest`, `M3AIdentityTenantLifecycleIntegrationTest`, `M3BOidcBffSecurityIntegrationTest`, `M4AdminGovernanceIntegrationTest`, `M5PatientPortalPoolSizeOneIntegrationTest`, `M5PatientPortalAdversarialIntegrationTest`): **29/29 PASS** (0 failures, 0 errors, 0 skipped).
- Batch 2 (`M1B2InferenceIntegrationTest`, `M3CRlsSpringIntegrationTest`, `M5Stage3CGpuLeaseIntegrationTest`, `P0New9TenantDrainCoalescingIntegrationTest`, `P1ContractRemediationIntegrationTest`, `P2QdRecoveryAndFencingIntegrationTest`, `P2QeConsolidatedIntegrationFailureTest`, `P2V14DurableRetrySchedulingIntegrationTest`): **39/39 PASS** (0 failures, 0 errors, 0 skipped).

### Final Clean Hosted GitHub Actions Qualification (Commit `2e809f8f423cc90aad95186d3e8783a764440680`)
- **`push` run `50056152437`:** **4/4 jobs `success`**
- **`pull_request` run `50056160097`:** **4/4 jobs `success`**

| Hosted CI Job (`50056152437`) | Status | Observed Evidence |
|---|---|---|
| Ubuntu PostgreSQL 19 Java Regression & V1-V14 Checksums (`154314778950`) | **PASS** | `42/42` Surefire reports, **`207/207` passed** (0 fail, 0 error, 0 skip); `14/14 PASS` canonical Git-blob migration checksums; sanitizer gate passed |
| Windows Java Unit, Storage & Security Regression (`154314778412`) | **PASS** | `20/20` Surefire reports, **`116/116` passed** (0 fail, 0 error, 0 skip); sanitizer gate passed |
| Python Inference, Simulator & Research Tests (`154314778810`) | **PASS** | `simulator_service`: **`14 passed`**; `inference_service`: **`33 passed`**; root research & CI verifier suites: **`212 passed`** (`259 passed` total) |
| Frontend Typecheck, Lint, Build & Vitest (`154314779119`) | **PASS** | Typecheck, ESLint, Vite production build (`built in 544ms`), and Vitest **`18/18` test files, `102/102` tests passed** |

---

## 5. Independent Final Security & Code Review

Both specialist reviewers audited `e14163c4254d93c3cb217608f51ca5172dc2a3fd..2e809f8f423cc90aad95186d3e8783a764440680` read-only after hosted CI `50056152437` passed:
- **`security-auditor` (`cb98f88d`):** **PASS WITH CONDITIONS** — Zero security vulnerabilities or bypasses found. Recorded two Low non-blocking observations (aggregate `systemRecovery(null)` metric query failing closed to `0` under V12 RLS; non-ACTIVE/invalid-tenant denial audits retaining unrefreshed claim in `audit_logs.actor_role` while still blocking access before `filterChain.doFilter`) and requested report synchronization.
- **`independent-code-reviewer` (`28388fe0`):** **PASS WITH CONDITIONS** — Zero code defects found. Confirmed full `LifecycleDecision` compatibility, SQL fix, verifier correctness, and clean invariants; requested confirmation of Python/Frontend CI totals (verified above) and synchronization of this report. Noted two minor test-coverage observations (`SecurityConfig.wrapResourceServerDecoder` fallback precedence verified by inspection rather than direct wrapper unit test; extra verifier error branches checked by inspection).

---

## 6. Invariant Verification

- **V1–V14 Migrations:** Zero edits; `14/14` canonical Git-blob LF SHA-256 verification passed.
- **M1 / Basic / MESA / Real-Data:** Frozen M1 `P6B` model, SQE v1.0.1, SOMNISENSE Basic, and real-data boundaries untouched (`real-data qualification` remains NOT ASSESSED / BLOCKED).
- **Retry / Queue Safety:** `PredictionRunEntity.maxAttempts = 1`; V14 retry scheduling remains disabled by default at runtime.
- **Protected Databases & Worktrees:** Zero writes or connections to `:5434` / `:5435`; other worktrees (`SOMNISENSE_ADVANCED`, `P2_WT`, `P3_WT`, `P2_P3_INTEGRATION_WT`, detached Kilo) and `main` remain untouched.
- **Changed Files (`e14163c..2e809f8`):**
  1. `.github/scripts/verify-migration-checksums.py`
  2. `.github/workflows/phase2-verification.yml`
  3. `backend/src/main/java/com/somnisense/advanced/security/AccountLifecycleFilter.java`
  4. `backend/src/main/java/com/somnisense/advanced/security/OidcBffConfiguration.java`
  5. `backend/src/main/java/com/somnisense/advanced/security/SecurityConfig.java`
  6. `backend/src/main/java/com/somnisense/advanced/security/StreamUploadAuthorizationFilter.java`
  7. `backend/src/main/java/com/somnisense/advanced/service/DurableInferenceQueueService.java`
  8. `backend/src/main/java/com/somnisense/advanced/service/IdentityLifecycleService.java`
  9. `backend/src/main/java/com/somnisense/advanced/service/OperationalMetrics.java`
  10. `backend/src/test/java/com/somnisense/advanced/M3AIdentityTenantLifecycleIntegrationTest.java`
  11. `backend/src/test/java/com/somnisense/advanced/OperationalMetricsTest.java`
  12. `backend/src/test/java/com/somnisense/advanced/SecurityConfigFailClosedTest.java`
  13. `docs/quality_assurance/P4_P5_SECURITY_AND_TEST_RELIABILITY_REPORT.md`
  14. `docs/quality_assurance/V1-V14_MIGRATION_SHA256SUMS.txt`
  15. `tests/ci/test_migration_checksum_verifier.py`
