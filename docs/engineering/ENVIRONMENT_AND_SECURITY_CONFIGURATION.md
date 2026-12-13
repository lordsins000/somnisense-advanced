# SOMNISENSE ADVANCED — Environment and Security Configuration Guide

This document defines environment variables, fail-closed defaults, profile boundaries, and architectural isolation constraints across SOMNISENSE ADVANCED.

> **Never commit `.env`, real database passwords, JWT signing keys, or internal service tokens to version control.** [.gitignore](../../.gitignore) excludes `.env`, `.env.*` (except `!.env.example`), `*.pem`, `*.key`, `*secret*`, `*token*`, and `*credentials*`.

---

## 1. `.env.example` vs. Workstation `.env`

| Aspect | [`.env.example`](../../.env.example) | Workstation `.env` (git-ignored) |
|---|---|---|
| **Purpose** | Tracked, portable onboarding template (`./data/*` paths, safe placeholder passwords) | Local host secrets + actual data root (`I:/SOMNISENSE_ADVANCED_DATA/...`) |
| **Secrets** | Strictly placeholder strings (`change_me_*`) and commented empty secrets | Local dev Postgres credentials only; never mirrored into documentation or Git |
| **Enablement Flags** | `SOMNISENSE_INFERENCE_ENABLED=false`, `SOMNISENSE_SIMULATOR_ENABLED=false` | Keep **unset** (or `false`) at rest; never persist `true` in `.env` |
| **Windows Path Rule** | Always use forward slashes (`/`) so Spring Boot `optional:file:.env[.properties]` does not strip single backslashes (`\`) | Same forward-slash requirement (`SOMNISENSE_STORAGE_ROOT=I:/SOMNISENSE_ADVANCED_DATA/app_storage`) |

---

## 2. Core Path & Service Environment Variables

| Variable | Default / Scope | Behavior & Safeguards |
|---|---|---|
| `SOMNISENSE_DB_HOST` | Required in `prod`; loopback default in `local` | `prod` has no implicit database host. Local runtime is loopback-only. Startup rejects missing or malformed effective PostgreSQL targets without printing the URL. |
| `SOMNISENSE_DB_PORT` | `5435` (`local` profile); `5432` standard PostgreSQL port (`prod`) | M5/M6 local runtime targets isolated `:5435` (`V13`). Canonical `:5434` (`V12`) is rejected for ordinary application startup. Docker Compose's PostgreSQL host binding uses the separate `SOMNISENSE_POSTGRES_HOST_PORT` variable and defaults to `5434`. |
| `SPRING_FLYWAY_ENABLED` | Required in `prod`; `.env.example` and the runbook set `false` for ordinary local runtime | The Stage 5 local target `:5435` is accepted only with Flyway disabled; if the setting is missing, local `:5435` startup is rejected. Production retains Flyway capability when explicitly set to `true` or `false`; missing/invalid setting fails startup. Canonical loopback `:5434` is always rejected. |
| `SOMNISENSE_STORAGE_ROOT` | `./data/app_storage` (`local` / Python) or `/var/lib/somnisense/app_storage` (`prod`) | Relative values anchor to repository root across Spring Boot (`AppProperties.resolvePortablePath`), `inference_service`, and `simulator_service`. Blank strings fail startup safely. Traversal (`..`), schemes, symlinks, and NTFS junctions are rejected. |
| `SOMNISENSE_RUNTIME_BUNDLES_ROOT` | `./data/runtime_bundles` (`local` / Python) or `/var/lib/somnisense/runtime_bundles` (`prod`) | Anchored to repository root if relative; points to directory containing verified bundle subdirectories (`P6B_Hardened6B_DualPath_PlattCal_v1/`). |
| `SOMNISENSE_ACTIVE_BUNDLE_ID` | `P6B_Hardened6B_DualPath_PlattCal_v1` | Selectable active bundle directory under `SOMNISENSE_RUNTIME_BUNDLES_ROOT`; must pass cryptographic manifest + 27-file SHA-256 verification before inference runs. |
| `SOMNISENSE_INFERENCE_ENABLED` | `false` (`application.yml` & `application-local.yml`) | Fail-closed at rest. When `false`, gateway `/quality-check`, `/runs`, and `/timeline` refuse execution (`501`). Must be set `"true"` transiently per active session only. |
| `SOMNISENSE_SIMULATOR_ENABLED` | `false` (`application.yml` & `application-local.yml`) | Fail-closed at rest. When `false`, `/simulator/playbacks*` returns `501 SIMULATOR_SERVICE_DISABLED`. |
| `SOMNISENSE_INTERNAL_SERVICE_TOKEN` | Empty (fail-closed) | Required `>= 16` chars (`X-Internal-Service-Token`) between Spring Boot and Inference `:8090`; validated with `hmac.compare_digest`. Must be provisioned **transiently** in shell env and distinct from simulator token. |
| `SOMNISENSE_SIMULATOR_SERVICE_TOKEN` | Empty (fail-closed) | Required `>= 16` chars between Spring Boot and Simulator `:8091`. Must be provisioned **transiently** and kept distinct (`simulator_service` sets `extra="ignore"` and Spring `SimulatorClientConfig` enforces distinct tokens). |
| `SOMNISENSE_OIDC_ENABLED` / `OIDC_ISSUER_URI` / `SOMNISENSE_OIDC_EXPECTED_AUDIENCE` | `false` / empty / `somnisense-advanced-api` | Enables Keycloak OIDC PKCE `S256` BFF authentication (`local` test profile or fail-closed HTTPS `prod` profile). See [`KEYCLOAK_LOCAL_OIDC_RUNBOOK.md`](./KEYCLOAK_LOCAL_OIDC_RUNBOOK.md). |
| `SOMNISENSE_SESSION_COOKIE_NAME` | `__Host-SOMNISENSE_SESSION` (`prod`) / `SOMNISENSE_SESSION` (`local`) | HttpOnly `SameSite=Lax` Spring Session JDBC cookie (`secure: true` in `prod`, `secure: false` in loopback HTTP `local`). |
| `SOMNISENSE_LOCAL_JWT_SECRET` | Empty (ephemeral per-boot HMAC key generated in `local` profile) | Optional `>= 32` byte secret for local-dev HS256 JWT continuity across backend restarts (`@Profile("local")` only). |
| `SOMNISENSE_INFERENCE_REQUEST_TIMEOUT_SECONDS` | `240` (`application.yml`) | HTTP read timeout toward `:8090`. Ambiguous mid-inference read timeouts fail non-retryably (`INFERENCE_SERVICE_UNREACHABLE_OR_TIMEOUT`) and retain the `primary_cuda_gpu` DB lease until 60s expiry. |

---

## 3. Local (`local`) vs. Production (`prod`) Profile Boundaries

### Database startup safety

- Normal M5/M6 local startup uses `127.0.0.1:5435`, the isolated Stage 5 V13 database, and `SPRING_FLYWAY_ENABLED=false`. The runbook and `.env.example` set both explicitly. If Flyway is not explicitly disabled for `:5435`, startup rejects the configuration before infrastructure initialization.
- `127.0.0.1:5434` is canonical V12 and is not an ordinary application target. Startup rejects that canonical loopback endpoint, including when Flyway is disabled. This local-profile policy avoids running M5/M6 code against the V12 schema as well as preventing accidental migration.
- The `prod` profile requires an explicitly configured database host and an explicit `SPRING_FLYWAY_ENABLED=true` or `false`; it does not fall back to a local host or Flyway default. Production Flyway remains available when explicitly enabled. A canonical local `:5434` target is rejected.
- The startup guard validates effective Spring-bound values in a bean-factory post-processor before ordinary singleton initialization. Missing/malformed datasource settings, missing Flyway binding, conflicting `local` and `prod` profiles, Flyway enabled on the Stage 5 local runtime target, and protected canonical targets fail startup with messages that omit datasource URLs and credentials. Isolated Testcontainers contexts using random noncanonical loopback ports explicitly enable Flyway in their dynamic test properties.
- Environment variables override YAML according to Spring's property precedence. Do not verify configuration by printing a complete URL; checking the non-secret port and Flyway flag is sufficient: `SOMNISENSE_DB_PORT` and `SPRING_FLYWAY_ENABLED`.
- No runtime database or migration verification is implied by this configuration guard or documentation.

| Control | `local` Profile (`application-local.yml`) | Default `prod` Profile (`application.yml`) |
|---|---|---|
| **Server Bind & Port** | `127.0.0.1:${SERVER_PORT:8081}` | `0.0.0.0:${SERVER_PORT:8080}` |
| **Local Dev JWT Auth (`/dev-auth/token`)** | Enabled (`local-dev-auth-enabled: true`) | **Strictly disabled** (`false`); `SecurityConfig` & `LocalJwtService` abort startup with `IllegalStateException` if `local-dev-auth-enabled=true` outside `local` or if `local` + `prod` co-activate |
| **Swagger / OpenAPI (`/swagger-ui`, `/v3/api-docs`)** | Enabled (`local` only) | **Disabled** (`false`); internal FastAPI services hardcode `docs_url=None, openapi_url=None` unconditionally |
| **Downstream URL Validation (`InternalUrlValidator`)** | Loopback HTTP permitted | Non-loopback plain `http://` rejected cleanly (`https://` required for remote hops) |
| **Error Payload Stacktraces** | Suppressed (`never` in `application.yml`) | Suppressed (`never`) |

---

## 4. Browser-to-Gateway & Production-Readiness Boundaries

1. **Browser Boundary Enforcement:** Browser clients (`http://127.0.0.1:5173`) communicate strictly through relative paths (`/api/v1/*`, `/dev-auth/*` in Vite dev mode only) proxied by `vite.config.ts` to Spring Boot (`:8081`). In `local-dev` mode, bearer tokens live strictly in JS closure memory (`tokenStore.ts`: zero `localStorage`, zero `sessionStorage`, zero cookies), and built production assets (`frontend/dist/`) enforce `bff-oidc` (`CookieCsrfTokenRepository`, `X-XSRF-TOKEN`, `__Host-SOMNISENSE_SESSION`). **Never** expose PostgreSQL (`:5434`/`:5435`), `:8090`, or `:8091` directly to browser origins.
2. **Implemented M3–M5 Security & Isolation Controls:**
   - As documented in [`PRODUCTION_READINESS_RLS_AND_OIDC_SPEC.md`](./PRODUCTION_READINESS_RLS_AND_OIDC_SPEC.md), [`M3_B_OIDC_BFF_IMPLEMENTATION_REPORT.md`](../milestones/platform/M3_B_OIDC_BFF_IMPLEMENTATION_REPORT.md), [`M3_C_I3_SPRING_BOOT_RLS_INTEGRATION_REPORT.md`](../milestones/platform/M3_C_I3_SPRING_BOOT_RLS_INTEGRATION_REPORT.md), and [`M5_STAGE5F_FINAL_ACCEPTANCE_REPORT.md`](../milestones/integration/M5_STAGE5F_FINAL_ACCEPTANCE_REPORT.md), **OIDC `aud`/`sub` validation, OIDC PKCE `S256` + Spring Session JDBC (`V11`), transaction-local 6-GUC `SET LOCAL` (`TenantContextJpaTransactionManager`), `ENABLE` + `FORCE ROW LEVEL SECURITY` (`V12`–`V13`, `23` tables in `V13`), 1:1 non-synthetic patient linking, append-only consent withdrawal, and GPU lease fencing are implemented and verified on Testcontainers & isolated `:5435`**.
3. **Remaining Production & Canonical Release Gates:**
   - **Canonical `:5434` remains frozen at `V12`** (`12|12`) pending an authorized pre-V13 backup and `somnisense_migrator` V13 cutover.
   - **Remaining operational/production prerequisites:** Automated/scheduled execution of M6-A orphan `attempts/*.npz` reconciliation outside dry-run qualification, `PATCH /api/v1/admin/tenants/{tenantId}/status` HTTP endpoint, live non-`local-dev` Keycloak OIDC failover validation, off-device PostgreSQL DR backups beyond `DiskNumber 0`, multi-instance shared storage/registry readiness (`M6-D` deferred), and continuous 60-minute endurance soak (`M6-E` partial). *(Note: DB-aware `/actuator/health/readiness` including `readinessState,db` with `show-details: never` was delivered in M6-C.)* Note also in `local-dev` mode only, stateless JWTs have a 900s `exp` (unless user `SUSPENDED`) and `IdentityLifecycleService` retains JWT `@PreAuthorize` roles across tenant switches when the target tenant has non-empty roles (while PostgreSQL RLS still fails closed). **Do not deploy into clinical or unapproved multi-tenant production environments.**
