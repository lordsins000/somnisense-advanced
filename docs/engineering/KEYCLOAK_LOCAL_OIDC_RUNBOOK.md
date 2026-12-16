# SOMNISENSE ADVANCED — Keycloak 26.8.2 Local OIDC & First-Admin Runbook

> **Non-Clinical Research Prototype Disclaimer:** SOMNISENSE ADVANCED is strictly a non-clinical research platform prototype and is not cleared for clinical diagnosis or patient care.  
> **Scope Boundary:** This runbook covers the local workstation `oidc-test` development profile and offline first-administrator bootstrap implemented in M3-B. It does **not** deploy hosted production infrastructure or PostgreSQL Row-Level Security (RLS / M3-C).

---

## 1. Architecture & Resource Limits (Single-Host Guardrails)

| Service | Container Name | Image / Pinned Digest | Host Bind / Port | Memory Cap | Network |
|---|---|---|---|---:|---|
| Application DB | `somnisense-advanced-postgres` | `postgres:19.0-alpine3.23` | `127.0.0.1:5434` (Canonical `V12`; `.env.example` app default targets isolated `:5435` `V13` or disposable PG19 container) | Uncapped default | `somnisense_advanced_net` |
| Keycloak DB | `somnisense-keycloak-postgres` | `postgres:18-alpine@sha256:4239b4eefbca93fc6c8acc998198c6fdccfdf74d1c05f4aebf882998bdc01411` | `expose: 5432` (no host port) | `256m` | `somnisense_keycloak_net` |
| Identity Provider | `somnisense-keycloak` | `quay.io/keycloak/keycloak:26.8.2@sha256:b12c63c23040beff917078db3d32acfefae21383dc96362cd4b47dd7a9e3ec43` | `127.0.0.1:8180` | `1024m` (`-Xms256m -Xmx512m`) | `somnisense_keycloak_net` |
| Spring Boot BFF | Host JVM (`local` profile) | Java `25` / Spring Boot `4.2.0` | `127.0.0.1:8081` | Host | Loopback |
| React 19 SPA Proxy | Vite dev server | Node + Vite `8.x` | `127.0.0.1:5173` | Host | Loopback |

- **GPU / RAM Co-Residency Guardrail:** `bootstrap-oidc-test.ps1` checks whether FastAPI GPU inference (`127.0.0.1:8090`) is listening before launching Keycloak + PostgreSQL 18 on single-host developer workstations. Stop inference (`:8090`) before launching `oidc-test` unless passing `-SkipGpuCheck` after confirming free memory.
- **Zero Impact on Default `docker compose up -d postgres`:** Both `keycloak-postgres` and `keycloak` belong strictly to `profiles: ["oidc-test"]` and validate transient secrets at container entrypoint so normal `docker compose up -d postgres` never starts Keycloak or requires `KEYCLOAK_*` variables.
- **Persistent Secret Exclusion:** `bootstrap-oidc-test.ps1` generates ephemeral `KEYCLOAK_DB_PASSWORD`, `KEYCLOAK_BOOTSTRAP_ADMIN_PASSWORD`, and `SOMNISENSE_OIDC_CLIENT_SECRET` only in memory for the active PowerShell session. Never write them into `.env`, Git, or logs.

---

## 2. Starting & Bootstrapping Local Keycloak (`oidc-test`)

Run in an **interactive PowerShell session** (dot-sourced so the exported `OIDC_*` / `SOMNISENSE_OIDC_*` variables remain available in that parent shell for Spring Boot):

```powershell
# 1. Ensure an authorized migrated PostgreSQL 19 container is running
# (Canonical Compose PG19 is :5434; Stage 5 / local profile defaults to isolated :5435 or a disposable Testcontainer)
docker compose up -d postgres

# 2. Launch PostgreSQL 18 + Keycloak 26.8.2 and configure realm 'somnisense-research'
. .\infra\keycloak\bootstrap-oidc-test.ps1
```

What [`bootstrap-oidc-test.ps1`](../../infra/keycloak/bootstrap-oidc-test.ps1) configures automatically:
1. Starts `somnisense-keycloak-postgres` and synchronizes the transient `keycloak_db_user` password over local Unix socket.
2. Starts `somnisense-keycloak` (`--db=postgres --cache=local --health-enabled=true --http-enabled=true --hostname-strict=false --proxy-headers=xforwarded`, `KC_HOSTNAME=http://127.0.0.1:8180`).
3. Recovers `kc_admin` via official Keycloak CLI `kc.sh bootstrap-admin user` (creating and deleting an ephemeral temp admin user) if an earlier `somnisense_keycloak_pgdata` volume held a previous session's random admin password.
4. Imports or updates realm `somnisense-research` from [`realm-somnisense-research.json`](../../infra/keycloak/realm-somnisense-research.json):
   - Closed research enrollment (`registrationAllowed: false`, `rememberMe: false`, `resetPasswordAllowed: false`).
   - Brute-force lockout (`failureFactor: 5`, `maxFailureWaitSeconds: 900`).
   - TOTP policy (`HmacSHA256`, `6` digits, `30s` period) and WebAuthn policy (`SOMNISENSE ADVANCED`, `ES256`/`RS256`).
   - Confidential BFF client `somnisense-bff-client` (`publicClient: false`, `standardFlowEnabled: true`, `directAccessGrantsEnabled: false`, PKCE `S256`, `backchannel.logout.url = http://host.docker.internal:8081/logout/connect/back-channel/keycloak`, audience mapper `somnisense-advanced-api`).
   - Loopback dev `sslRequired=none` is set strictly on the local `127.0.0.1:8180` HTTP test realm; production realms **must** enforce `sslRequired=all` behind TLS.
5. Exports in the active shell:
   - `OIDC_ISSUER_URI=http://127.0.0.1:8180/realms/somnisense-research`
   - `SOMNISENSE_OIDC_ENABLED=true`
   - `SOMNISENSE_OIDC_CLIENT_ID=somnisense-bff-client`
   - `SOMNISENSE_OIDC_EXPECTED_AUDIENCE=somnisense-advanced-api`
   - `SOMNISENSE_OIDC_CLIENT_SECRET=<ephemeral-secret>`

Verify OIDC discovery metadata:

```powershell
Invoke-RestMethod -Uri "http://127.0.0.1:8180/realms/somnisense-research/.well-known/openid-configuration" |
  Select-Object issuer, code_challenge_methods_supported, backchannel_logout_supported, end_session_endpoint
```

---

## 3. Starting Spring Boot BFF + React Frontend in OIDC Mode

In the **same dot-sourced PowerShell session** (with `SOMNISENSE_APP_PASSWORD` supplied transiently or loaded securely, and `SOMNISENSE_DB_PORT` + `SPRING_FLYWAY_ENABLED=false` set to the authorized migrated integration target):

```powershell
# Terminal / Child process 1 — Spring Boot BFF (127.0.0.1:8081, local profile + OIDC BFF enabled)
backend\mvnw.cmd -f backend\pom.xml spring-boot:run "-Dspring-boot.run.profiles=local"

# Terminal 2 — React + Vite Dev Server (127.0.0.1:5173 proxying /oauth2, /login/oauth2, /logout, /api)
$env:VITE_AUTH_MODE = "bff-oidc"
npm --prefix frontend run dev
```

Browser flow:
1. Open `http://127.0.0.1:5173`.
2. Click **Sign In with SSO** (or **Sign In with Keycloak SSO**).
3. Browser navigates to `/oauth2/authorization/keycloak` -> Keycloak `:8180` (Authorization Code + PKCE `S256` + `state` + `nonce`).
4. On callback `/login/oauth2/code/keycloak`:
   - `HttpSession` rotates session ID (`changeSessionId()`) in PostgreSQL `spring_session`.
   - `JdbcOidcSessionRegistry` stores `client_session_id`, `oidc_issuer`, `oidc_subject`, `oidc_session_id`, `oidc_audiences_json`, and claims in `oidc_provider_sessions`.
   - `JdbcOAuth2AuthorizedClientService` persists the authorized client in `oauth2_authorized_client`.
   - Spring Security cookie serializer sets `SOMNISENSE_SESSION` (`HttpOnly`, `SameSite=Lax`; production uses `__Host-SOMNISENSE_SESSION` with `Secure=true`).
5. First-time OIDC logins create a `PENDING_ACTIVATION` row in `users` with **zero privileges** (any IdP/JWT role claims are ignored).

---

## 4. Offline First `system_admin` Bootstrap Procedure (I4)

**CRITICAL:**
- SOMNISENSE ADVANCED provides **no** public HTTP admin-bootstrap endpoint.
- The first `system_admin` must be provisioned **offline** using restricted migrator credentials (`somnisense_migrator`), **never** the runtime role `somnisense_app`.
- The operator must inspect and explicitly confirm the exact `oidc_issuer` and Keycloak `sub` UUID (`users.id` in Keycloak) before running the script.

```powershell
# Confirm the user's exact Keycloak sub UUID in Keycloak first (without printing credentials):
docker exec somnisense-keycloak /usr/bin/bash -c '<kcadm lookup for exact user id>'

# Execute offline first-admin bootstrap (prompts for exact confirmation and migrator password if not in env):
.\infra\postgres\admin\Invoke-FirstSystemAdminBootstrap.ps1 `
  -OidcIssuer "http://127.0.0.1:8180/realms/somnisense-research" `
  -OidcSubject "<exact-keycloak-sub-uuid>" `
  -DisplayName "Initial System Administrator" `
  -OperatorActor "<operator-name>"
```

Safeguards enforced inside [`bootstrap_first_system_admin.sql`](../../infra/postgres/admin/bootstrap_first_system_admin.sql):
- Enforces `current_user = 'somnisense_migrator'` (rejects `somnisense_app`, superusers, and non-migrator roles).
- Rejects missing explicit `YES_CONFIRMED` acknowledgement.
- Rejects `somnisense-local-dev` issuer (case-insensitive).
- Acquires `pg_advisory_xact_lock` and aborts if any `ACTIVE` `system_admin` already exists.
- Inserts or activates `(oidc_issuer, oidc_subject)` as `ACTIVE`, grants `system_admin` in `platform_roles`, and writes an immutable `ALLOW` record (`OFFLINE_FIRST_SYSTEM_ADMIN_BOOTSTRAP`) to `audit_logs`.

Once one `ACTIVE` `system_admin` exists, all subsequent user activations, suspensions, tenant role grants, and additional admin promotions happen through the authenticated Governance API (`IdentityLifecycleService`), with suspension immediately purging `spring_session`, `oidc_provider_sessions`, and `oauth2_authorized_client`.

---

## 5. Safe Shutdown (Never Destroy Volumes)

```powershell
# Stop only the Keycloak OIDC test containers (preserves volumes somnisense_keycloak_pgdata and somnisense_advanced_pgdata)
docker stop somnisense-keycloak somnisense-keycloak-postgres
```

**WARNING:** Never run `docker compose down -v`. That destroys persistent PostgreSQL data volumes.

---

## 6. Future Production & Keycloak 26.8.2 Upgrade Notes

Per the M3-B-G2 OIDC architecture specifications:
1. **Non-Rolling Upgrade Requirement:** Upgrading across Keycloak `26.8.2` requires upgrading all cluster nodes together / recreate update (do not mix old and new versions during upgrade due to client-registration policy provider changes).
2. **Admin REST API Client Scope:** Dedicated Admin REST API service-account clients in Keycloak `26.8.2` must include the `kc-admin-api` client scope (never disable audience verification).
3. **Production Profile Fail-Closed Requirements:** Production (`prod`) requires `SOMNISENSE_OIDC_ENABLED=true` with an `https://` `OIDC_ISSUER_URI`, non-blank `SOMNISENSE_OIDC_CLIENT_ID`, `SOMNISENSE_OIDC_CLIENT_SECRET` (`>= 16` chars), non-blank `SOMNISENSE_OIDC_EXPECTED_AUDIENCE`, TLS termination, and `__Host-SOMNISENSE_SESSION` (`Secure=true`, `HttpOnly=true`, `SameSite=Lax`).
