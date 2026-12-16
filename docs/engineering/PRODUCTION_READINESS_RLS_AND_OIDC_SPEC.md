# SOMNISENSE ADVANCED — Production-Readiness Specification: PostgreSQL RLS and OIDC Audience Validation

**Status:** `IMPLEMENTED IN M3-B / M3-C / M5 / P2 (V11–V14) — CANONICAL V13/V14 CUTOVER & PRODUCTION DEPLOYMENT GATED`  
**Implementation Foundations:**
- OIDC BFF, PKCE `S256`, `aud`/`sub` validation & Spring Session JDBC (`V11`, M3-B)
- PostgreSQL 19 `FORCE RLS`, 6-GUC `SET LOCAL` transaction propagation & `TenantContextJpaTransactionManager` (`V12`, M3-C)
- M5 Patient Consent (`FORCE RLS`), Durable Queue & GPU Lease Fencing (`V13`, M5)
- P2 Durable Retry Scheduling (`V14`, `next_attempt_at` + `PredictionRunEntity.maxAttempts = 1` retained disabled at runtime): [`P2_V14_IMPLEMENTATION_AND_QUALIFICATION_REPORT.md`](../quality_assurance/P2_V14_IMPLEMENTATION_AND_QUALIFICATION_REPORT.md)

**Authoritative Constraint:** Although all core OIDC `aud`/PKCE/BFF and PostgreSQL RLS mechanisms specified below are implemented across `backend/` and `V10–V14` (with DB-aware `/actuator/health/readiness` in M6-C), multi-tenant production deployment and canonical `:5434` cutover remain **gated** until: (1) canonical `:5434` receives an authorized pre-cutover backup + `somnisense_migrator` cutover, (2) live non-`local-dev` Keycloak OIDC BFF + back-channel logout E2E is verified under production HTTPS config, and (3) scheduled non-dry-run orphan `attempts/*.npz` staging GC (`M6-A`) and `PATCH /api/v1/admin/tenants/{tenantId}/status` are addressed.

---

## 0. M3-B / M3-C / M5 Reconciliation Summary

| Spec Requirement (Sections 1–2 Below) | Implementation Status | Actual Code / Migration Anchor | Remaining Operational / Production Condition |
|---|---|---|---|
| OIDC `aud` + non-blank `sub` validation & fail-closed `prod` checks | **IMPLEMENTED** | `SecurityConfig.validateProfileAndFailClosedConfiguration()`, `OidcBffConfiguration` | Stage 5A–5E live runs used `local` profile with Keycloak stopped; Testcontainers `M3BOidcBffSecurityIntegrationTest` covers BFF/OIDC validation |
| PKCE `S256` BFF + Spring Session JDBC (`V11`) + CSRF | **IMPLEMENTED** | `V11__oidc_bff_session_and_authorized_client.sql`, `RlsTransactionConfiguration` | Needs live end-to-end non-local Keycloak + HTTPS cookie validation prior to production |
| Transaction-local 6-GUC `SET LOCAL` + fail-closed eviction | **IMPLEMENTED** | `DbContextHolder`, `TenantContextJpaTransactionManager` (`nestedTransactionAllowed=false`) | Internal `ROLE_system_admin` scalar projections in `PatientPortalSummaryService` & `DurableInferenceQueueService` |
| `ENABLE` + `FORCE ROW LEVEL SECURITY` & `REVOKE`s | **IMPLEMENTED** | `V12` (`21` tables) + `V13` (`23` total tables incl. `patient_consent_events`, `inference_resource_leases`), preserved under `V14` | Canonical `:5434` remains on `V12`; `V14` verified on Testcontainers PG19 |

*(Sections 1 and 2 below retain the original M2-era baseline specification that guided M3-B/M3-C implementation.)*

---

## 1. OIDC Audience (`aud`) Claim Validation (`IMPLEMENTED IN M3-B — Historical Baseline Spec`)

### 1.1 Current State & Risk
- `backend/src/main/resources/application.yml` configures `spring.security.oauth2.resourceserver.jwt.issuer-uri` for non-`local` profiles, and `SecurityConfig` relies on Spring Security's default issuer `JwtDecoder` when `localJwtDecoder` is absent.
- The default validator verifies `iss`, `exp`, and `nbf`, but **does not enforce `aud`**, allowing cross-application JWT reuse if another service shares the same OIDC issuer and emits overlapping `roles` claims.

### 1.2 Required Production Design
1. **Explicit Configuration Contract (fail-closed in `prod`):**
   - Add `somnisense.security.oidc.expected-audience` bound from environment variable `SOMNISENSE_OIDC_EXPECTED_AUDIENCE` (never hardcoded or invented).
   - At startup under active `prod` profile (`!environment.acceptsProfiles(Profiles.of("local"))`):
     - Abort if `OIDC_ISSUER_URI` is unset or equals the unconfigured placeholder.
     - Abort if `SOMNISENSE_OIDC_EXPECTED_AUDIENCE` is blank.
     - Verify `SOMNISENSE_LOCAL_JWT_SECRET` and `/dev-auth/token` remain strictly disabled (`local-dev-auth-enabled: false`).
2. **Composite `JwtDecoder` Validator:**
   - Replace the auto-configured default decoder under `prod` with `NimbusJwtDecoder` configured using `DelegatingOAuth2TokenValidator<Jwt>`:
     1. `JwtValidators.createDefaultWithIssuer(issuerUri)` (timestamp + exact issuer verification).
     2. Enforce `aud` containment via `jwt.getAudience()` (`Collection<String>`, handling both string and array `aud` claims) against `SOMNISENSE_OIDC_EXPECTED_AUDIENCE`.
     3. Subject non-blank validator (`JwtClaimValidator<String>("sub", s -> s != null && !s.isBlank())`).
3. **Required Verification Gate:**
   - Tests using signed RS256 JWK keys verifying: matching `iss` + matching `aud` -> `200`, matching `iss` + wrong/missing `aud` -> `401`, blank `sub` -> `401`, missing `SOMNISENSE_OIDC_EXPECTED_AUDIENCE` under `prod` -> startup failure.

---

## 2. PostgreSQL Row-Level Security (RLS) (`IMPLEMENTED IN M3-C V12 & M5 V13 — Historical Baseline Spec`)

### 2.1 Current State & Risk
- Schema migrations `V1`–`V9` use role separation (`somnisense_migrator` owns DDL; `somnisense_app` runs DML) plus `REVOKE DELETE` (`V4`) and session/run immutability triggers (`V7`, `V9`).
- Cross-tenant isolation is currently enforced at the Spring Security (`@PreAuthorize` + `SessionAccessGuard`) and Spring Data JPA query layers. PostgreSQL tables do **not** enable `ROW LEVEL SECURITY`, because database transactions currently share the `somnisense_app` role without an authenticated tenant/subject transaction context (`somnisense.actor_subject`).

### 2.2 Required Context Propagation Model
Before enabling PostgreSQL RLS, every DB transaction executed on behalf of HTTP requests and background workers MUST establish transaction-scoped session variables using `is_local = true`:
1. **HTTP Request Transactions (Spring `PlatformTransactionManager` / `DataSource` decorator):**
   - Immediately upon beginning a JDBC transaction, bind:
     - `SELECT set_config('somnisense.actor_subject', ?, true);`
     - `SELECT set_config('somnisense.actor_roles', ?, true);`
   - Strictly `is_local = true` (`SET LOCAL`) guarantees HikariCP pooled connections automatically clear context at `COMMIT`/`ROLLBACK` and never bleed identity across pooled requests.
2. **System / Background Worker Context (`somni-infer-*`, `recoverOrphanedRunsOnStartup`):**
   - Explicitly bind a narrow worker identity (`somnisense.actor_subject = 'system_worker'`, `somnisense.actor_roles = 'ROLE_system_worker'`) only for system lifecycle transitions (run stage progression, orphan recovery, retention purge), avoiding `BYPASSRLS` on `somnisense_app`.

### 2.3 Target RLS Policies & Least-Privilege Grants
1. **`recording_sessions` (RLS + `FORCE ROW LEVEL SECURITY`):**
   - `SELECT`: allowed when `string_to_array(current_setting('somnisense.actor_roles', true), ',') @> ARRAY['ROLE_system_admin']`, `ROLE_system_worker`, `owner_subject = current_setting('somnisense.actor_subject', true)`, or assigned `clinician_reviewer` via `session_reviewer_assignments`.
   - `INSERT`: `ROLE_researcher_analyst` only with `WITH CHECK (owner_subject = current_setting('somnisense.actor_subject', true))`.
   - `UPDATE`: owner or `system_worker` only (never `clinician_reviewer`).
2. **Dependent Session Tables (`stream_assets`, `signal_quality_assessments`, `prediction_runs`, `predicted_event_intervals`, `session_reviewer_assignments`):**
   - Inherit `EXISTS` visibility/modification predicates referencing `recording_sessions` (backed by indexes on `(owner_subject)` and `(session_id, reviewer_subject)`).
3. **`audit_logs`:**
   - `INSERT` permitted for active request/worker actors AND unauthenticated gateway deny records (`actor_subject = 'anonymous'` from `SecurityConfig` authentication entry point); `SELECT` restricted to `ROLE_system_admin` (and session owner audit read endpoints if explicitly scoped); `UPDATE`/`DELETE` unconditionally denied.
4. **Role Privilege Tightening (`V10+` prerequisite):**
   - `REVOKE INSERT, UPDATE ON model_versions FROM somnisense_app;` (catalog seeded strictly by `somnisense_migrator`).
   - `REVOKE UPDATE, DELETE ON predicted_event_intervals FROM somnisense_app;`
   - `REVOKE UPDATE ON stream_assets, signal_quality_assessments FROM somnisense_app;`

### 2.4 Historical Baseline Note (Superseded by M3-B / M3-C / M5 Implementation)
Both OIDC `aud` claim validation and PostgreSQL RLS have now been implemented across `V11` (OIDC BFF session storage), `V12` (`21` `FORCE RLS` tables + `TenantContextJpaTransactionManager`), `V13` (`patient_consent_events`, `inference_resource_leases`, `23` total `FORCE RLS` tables), and `V14` (`next_attempt_at` retry scheduling). Canonical `:5434` cutover, scheduled non-dry-run orphan `attempts/` staging GC, `PATCH /api/v1/admin/tenants/{tenantId}/status`, and live non-local OIDC validation remain prerequisites before production release.
