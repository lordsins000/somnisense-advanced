# P4 + P5 Security and Test Reliability Report

**Status:** PASS WITH CONDITIONS
**Target baseline:** `e14163c4254d93c3cb217608f51ca5172dc2a3fd`
**Work branch:** `p4-p5/security-ci-reliability`
**Implementation commits:** P4 `02b391a7d56eed29a75285a838b0b6a981233fdf`; P5 `e2358d0cf200e794d1fa3b26173bf98af6dcc836`
**No push or remote merge was performed.**

## 1. Summary

P4 closes four confirmed defense-in-depth gaps: local JWT roles are refreshed from PostgreSQL on every request, the resource-server validator now requires the configured issuer, malformed matching upload paths fail closed before MVC multipart parsing, and operational queue metrics no longer retain tenant-keyed state. P5 makes the V1–V14 migration checksum gate compare against a committed baseline. The existing PG19 legacy harness modernization and Windows atomic-promotion remediation were inspected and retained because later source and CI evidence supersedes older open findings.

The implementation and targeted tests are committed separately. The P4 Java tests and the broad local verification matrix could not be executed on this workstation because Maven and test dependencies are unavailable. Accordingly, historical hosted results are reported separately and do not count as verification of these new changes.

## 2. Confirmed Initial Findings

1. **Stale local JWT authority:** `IdentityLifecycleService` refreshed authorities for OIDC and non-local principals but returned no authoritative role projection for an active local-dev JWT. A token could therefore retain a revoked role claim in its `JwtAuthenticationToken` on later requests.
2. **Issuer validation tautology:** `SecurityConfig.wrapResourceServerDecoder` passed the token’s own `iss` as the validator’s expected issuer. An attacker-controlled issuer was not compared to configured OIDC state. A blank expected issuer fell back to general JWT defaults.
3. **Unbounded tenant metric state:** `OperationalMetrics` held a `ConcurrentHashMap<UUID,long[]>` indefinitely and rescanned all retained entries for every tenant update. The map was thread-safe but unbounded and grew with tenant churn.
4. **Malformed upload identifier fallthrough:** `StreamUploadAuthorizationFilter` let a matching upload path with an invalid session UUID continue to the rest of the chain.
5. **Legacy/P5 historical notes:** The older P2 closure report still lists pre-V12 legacy harness exclusions and Windows `P0-02` as deferred. The later Phase 2 functional-completeness report records the PG19/RLS modernization and the Windows fix; current workflow selectors confirm that reconciliation. The older report remains historical evidence and was not rewritten.
6. **Migration gate evidence gap:** The Phase 2 workflow generated and archived migration hashes but did not compare them to an expected committed baseline.

## 3. P4 Implementation and Security Evidence

### P4-A — Immediate authority revocation

Active lifecycle decisions now always return the database-projected authority list, including for local-dev JWTs. `AccountLifecycleFilter` already replaces the request authentication authorities when that projection is present. This makes committed role revocation visible to subsequent requests that reuse the same token; it does not cancel a request that was already authorized before the revocation transaction committed.

Added `localJwtAuthorityRevocationAppliesToConcurrentSubsequentRequests` to `M3AIdentityTenantLifecycleIntegrationTest`. It removes a local admin role and submits eight concurrent requests with the same previously issued JWT, requiring all to be denied.

### P4-B — Configured OIDC issuer

The bearer decoder wrapper resolves the expected issuer from `somnisense.security.oidc.issuer-uri`, falling back to `spring.security.oauth2.resourceserver.jwt.issuer-uri`. Non-local claims are validated against this configured value. `buildStrictResourceServerValidator` fails closed if the expected issuer is blank. The existing local bypass remains restricted to the exact local issuer under the local profile with local-dev auth enabled.

Added validator cases for a valid configured issuer, a wrong issuer, a missing token issuer, and a missing configured issuer in `SecurityConfigFailClosedTest`.

### P4-C — Bounded, concurrent operational metrics

Removed the per-tenant map. At active-tenant discovery, the queue service obtains a single aggregate queue depth/age snapshot under the existing `ROLE_system_recovery` context and publishes it to fixed-name, fixed-label gauges. Queue state is stored as one immutable snapshot behind an `AtomicReference`; the application retains constant-size queue metric state and does not add tenant labels. Per-tenant claimability queries no longer compute unused metric aggregates.

Extended `OperationalMetricsTest` with concurrent snapshot updates and fixed meter-cardinality assertions. Source inspection confirmed that `V12` grants the recovery context access to queued runs associated with active tenants.

### P4-D — Upload path and multipart authorization

The upload filter remains inside the Spring Security chain after request authorization and before DispatcherServlet multipart resolution. A matching path with an invalid session UUID now throws `AccessDeniedException` rather than continuing. Added adversarial checks for an invalid UUID and a percent-encoded UUID character; the tests require denial before the filter chain proceeds. The existing guard still authorizes legitimate UUID paths through `SessionAccessGuard`.

## 4. P5 Implementation and Evidence

### P5-A — Legacy PG19 harnesses

The seven historical classes remain present: `M1AApplicationIntegrationTest`, `M1B2InferenceIntegrationTest`, `M1C3SimulatorIntegrationTest`, `M1C4EndToEndWorkflowIntegrationTest`, `M1C5HardeningIntegrationTest`, `M3AIdentityTenantLifecycleIntegrationTest`, and `M3BOidcBffSecurityIntegrationTest`. The later Phase 2 report documents removal of the hard-coded `I:\` fallback and RLS/BFF transaction-context modernization. The Ubuntu PG19 selector includes the five hermetic legacy classes (M1A, M1B2, M1C3, M3A, M3B). M1C4 and M1C5 remain `real-runtime` suites because they require external frozen runtime bundles and are intentionally excluded from hosted CI. No legacy harness edits were needed in this programme.

### P5-B — Windows filesystem promotion

The existing implementation was retained. Promotion preserves `ATOMIC_MOVE + REPLACE_EXISTING`, retries only recognized Windows replacement contention, caps attempts at 24, and caps exponential backoff at 20 ms. `AtomicFilesystemPromotionTest` has four deterministic tests using injected move failures, latches, bounded waits, and canonical/staging byte comparisons; the tests do not use arbitrary sleeps. This evidence is from source inspection and historical test results; the class was not executed locally in this turn because Maven is unavailable.

### P5-C — Inventory and CI evidence

Added `docs/quality_assurance/V1-V14_MIGRATION_SHA256SUMS.txt` and changed the Ubuntu workflow to run `sha256sum --check` against that committed baseline. The workflow now also triggers for `p4-p5/**`. Existing Surefire sanitizer gates and exact report-count checks remain intact. The Ubuntu selector covers 42 hermetic PG19 test classes; Windows covers 20 Java unit, storage, and security classes; the remaining jobs cover root/simulator/inference Python tests and frontend typecheck, lint, build, and Vitest.

The repository’s Phase 2 report records historical hosted results on implementation commit `fd413b5f431d9fd20201e772d5e6951742c7c88c`: Ubuntu PG19 42/42 reports and 203/203 tests; Windows 20/20 reports and 113/113 tests; Python 253/253 tests; frontend 18/18 Vitest files and 102/102 tests, with typecheck, lint, and build passing. These runs predate the P4/P5 commits and are historical coverage evidence only, not a pass for the current branch.

## 5. Verification Matrix

| Check | Result | Evidence / limitation |
|---|---|---|
| Baseline Maven tests | **NOT RUN** | Attempted `mvn --batch-mode --no-transfer-progress -f backend/pom.xml ... test`; PowerShell reports `mvn` is not recognized. No Maven wrapper exists in the worktree. |
| New P4 Java tests | **NOT RUN** | Requires Maven; includes the eight-request Testcontainers integration case. No protected database ports were used. |
| Root Python tests | **NOT RUN** | `python -m pytest -q tests` exits because the system interpreter has no `pytest` module. |
| Simulator/inference Python tests | **NOT RUN** | No synchronized service virtualenv was present. No model bundle, weights, or inference worker was accessed. |
| Frontend checks | **NOT RUN** | `frontend/node_modules` is absent; npm PowerShell shim is blocked by execution policy. |
| Windows atomic-promotion test | **NOT RUN locally** | Maven unavailable. Four test cases and bounded production contention behavior were reviewed. |
| Migration checksum comparison | **PASS** | PowerShell SHA-256 comparison: 14 manifest entries, 14 migration files, 14 matches, 0 mismatches. |
| Patch whitespace check | **PASS** | `git diff e14163c4254d93c3cb217608f51ca5172dc2a3fd --check` returned no findings. |
| Hosted Surefire and multi-stack results | **HISTORICAL PASS** | Repository report records the counts listed above for `fd413b5`; those jobs must run again for this branch/PR. |

No local failure has been attributed to code: the two attempted test commands stopped before test discovery because their tools were not installed.

## 6. Invariant Verification

- **Migrations V1–V14:** untouched; SHA-256 manifest comparison is 14/14.
- **Models, weights, datasets, MESA, and real-data qualification:** not accessed or changed; real-data qualification remains NOT ASSESSED/BLOCKED.
- **SQE v1.0.1 and SOMNISENSE Basic:** not changed.
- **`PredictionRunEntity.maxAttempts`:** remains `1`; no retry-policy changes were made.
- **Database boundary:** no PostgreSQL `:5434` or `:5435` connection, migration, cutover, or deployment was run.
- **Runtime concurrency:** no backend JVM, inference worker, GPU workload, soak, or multi-instance runtime was launched.
- **Git isolation:** only the dedicated worktree and `p4-p5/security-ci-reliability` branch were changed. `main`, primary checkout, existing P2/P3 worktrees, and detached Kilo worktree were left untouched.

## 7. Remaining Conditions and Next Step

Run the bounded focused Maven matrix and the authoritative workflow on this branch or its integration-targeted pull request. The added tests and hosted workflow changes have not yet executed against these commits. Do not include the two real-runtime suites unless their frozen runtime-bundle prerequisites are explicitly available and within the approved test boundary. No P6/P7 or academic A0–A4 work was started.

## 8. Final Git State and Changed Files

The implementation commits are local and unpushed. The branch started at the verified baseline and contains the separate P4 and P5 commits plus this report commit. Expected final status after committing this report: clean worktree, three commits ahead of the baseline.

Changed files:

- `.github/workflows/phase2-verification.yml`
- `backend/src/main/java/com/somnisense/advanced/security/OidcBffConfiguration.java`
- `backend/src/main/java/com/somnisense/advanced/security/SecurityConfig.java`
- `backend/src/main/java/com/somnisense/advanced/security/StreamUploadAuthorizationFilter.java`
- `backend/src/main/java/com/somnisense/advanced/service/DurableInferenceQueueService.java`
- `backend/src/main/java/com/somnisense/advanced/service/IdentityLifecycleService.java`
- `backend/src/main/java/com/somnisense/advanced/service/OperationalMetrics.java`
- `backend/src/test/java/com/somnisense/advanced/M3AIdentityTenantLifecycleIntegrationTest.java`
- `backend/src/test/java/com/somnisense/advanced/OperationalMetricsTest.java`
- `backend/src/test/java/com/somnisense/advanced/SecurityConfigFailClosedTest.java`
- `docs/quality_assurance/V1-V14_MIGRATION_SHA256SUMS.txt`
- `docs/quality_assurance/P4_P5_SECURITY_AND_TEST_RELIABILITY_REPORT.md`
