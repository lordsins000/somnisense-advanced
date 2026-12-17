# SOMNISENSE ADVANCED — API Contract Catalog & Compatibility Matrix (Phase 2 Reconciled)

**Document Status:** Phase 2 Reconciled — Phase 1 Contract Decisions (`C-01`–`C-06`) Preserved
**Scope:** Public Spring Boot API (`:8081` local / `:8080` prod), Internal FastAPI Inference API (`:8090`), Internal FastAPI Simulator API (`:8091`), and Frontend React Gateway Client (`:5173` Vite Dev Proxy)
**Contract Integrity Rule:** Originally frozen in Phase 0 and remediated in Phase 1 (`C-01`–`C-06`), then reconciled in Phase 2 to record additive hardening across `IdentityLifecycleService`, `PatientPortalSummaryService`, `StreamValidator`, `TelemetryLog`, and frontend `client.ts` while preserving `V1`–`V14` migrations, `PredictionRunEntity.maxAttempts = 1`, disabled runtime retries, and V15-deferred QC schema extensions.

---

## 1. Cross-Cutting Transport, Auth, Header & Error Contracts

| Mechanism | Specification & Source Citation |
|---|---|
| **Chain 1 — Stateless Bearer API (`@Order(1)`)** | Matches `/dev-auth/token` (only when `local` profile & `local-dev-auth-enabled=true`), `/api/v1/**`, and `/actuator/metrics/**` carrying `Authorization: Bearer ...` ([`SecurityConfig.java`](../../backend/src/main/java/com/somnisense/advanced/security/SecurityConfig.java#L87-L142), lines `87-142, 319-335`). Invalid tokens fail with `401` RFC-7807 `ProblemDetail` (`no fallback` to BFF session cookies). |
| **Chain 2 — Stateful BFF Session + SPA CSRF (`@Order(2)`)** | Session policy `IF_REQUIRED`, `changeSessionId()` fixation protection, max sessions per user default `3` (`OidcBffConfiguration`), cookie `SOMNISENSE_SESSION` (`local`) / `__Host-SOMNISENSE_SESSION` (`prod`, `HttpOnly`, `SameSite=Lax`, `Secure=!local`). Unsafe methods on active session/cookie contexts require `X-XSRF-TOKEN` matching non-HttpOnly `XSRF-TOKEN` cookie ([`SecurityConfig.java`](../../backend/src/main/java/com/somnisense/advanced/security/SecurityConfig.java#L150-L272), lines `150-272, 382-413`). Terminal `.anyRequest().denyAll()`. |
| **Correlation (`X-Request-ID`)** | `RequestCorrelationFilter` (`@Order(HIGHEST_PRECEDENCE)`) validates UUID format or generates fresh UUID, binds MDC `correlation_id`, and echoes `X-Request-ID` across Java and Python services. |
| **Tenant Binding (`X-Tenant-ID`)** | Optional UUID header parsed by `AccountLifecycleFilter` -> `IdentityLifecycleService` (`400 INVALID_TENANT_ID` if malformed). Binds PostgreSQL `DbExecutionContext` RLS GUCs and restricts tenant-scoped roles. `PENDING_ACTIVATION` accounts may only call `GET /api/v1/auth/me` and `POST /api/v1/auth/logout`; `SUSPENDED` accounts may only call `POST /api/v1/auth/logout`. |
| **Pre-Multipart Upload Auth** | `StreamUploadAuthorizationFilter` enforces `sessionAccessGuard.canModifySession` on `PUT /api/v1/sessions/{sessionId}/streams/{streamKind}` before lazy multipart body parsing (`resolve-lazily: true`). |
| **Global Error Format (`GlobalExceptionHandler`)** | Maps `ApiProblemException` -> `ProblemDetail` (`title=errorCode`, `errorCode` property, `instance`); `MethodArgumentNotValidException` -> `400 VALIDATION_ERROR`; JSON/type mismatch -> `400 MALFORMED_REQUEST`; `MaxUploadSizeExceededException` -> `413 STREAM_TOO_LARGE` (`2 GiB` limit); unhandled -> `500 INTERNAL_ERROR`. |
| **Internal Service Auth** | `:8090` (`SOMNISENSE_INTERNAL_SERVICE_TOKEN`) and `:8091` (`SOMNISENSE_SIMULATOR_SERVICE_TOKEN`) require distinct `>= 16`-char `X-Internal-Service-Token` headers validated via constant-time `hmac.compare_digest`. OpenAPI/Swagger endpoints are disabled on internal services. |
| **Frontend Vite Dev Proxy** | `frontend/vite.config.ts:46-81` proxies `/api`, `/oauth2`, `/login/oauth2`, `/logout` (`changeOrigin: true, xfwd: true`), and `/dev-auth`, `/actuator/health` (`changeOrigin: true`) -> `127.0.0.1:8081`. `apiClient` sets `X-Tenant-ID`, `Authorization: Bearer` (`local-dev`), and `X-XSRF-TOKEN` automatically. |

---

## 2. Public Spring Boot Gateway API (`/api/v1/**`, `/dev-auth/**`, `/oauth2/**`, `/actuator/**`)

### 2.1 Authentication, Session & Local Dev Auth

| Method & Path | Handler (`backend/.../web`) | Auth / `@PreAuthorize` | Request / Query / Headers | Response DTO & Statuses | Frontend Client Coverage |
|---|---|---|---|---|---|
| `GET /api/v1/auth/csrf` | `AuthController.bootstrapCsrf` (`AuthController.java:66-73`) | Chain 2 `permitAll()`; exempted in `AccountLifecycleFilter` | `X-Request-ID` (opt) | `200` `CsrfBootstrapResponse(headerName, parameterName, token)` + `Set-Cookie: XSRF-TOKEN` | `authAdapter.ts` (`getCsrf`) — **Aligned** |
| `POST /api/v1/auth/logout` | `AuthController.logout` (`AuthController.java:79-105`) | Authenticated (allowed for `PENDING_ACTIVATION` & `SUSPENDED`) | `X-XSRF-TOKEN` (BFF) | `200` `LogoutResponse(loggedOut, idpLogoutUrl)` | `bff-oidc` calls; `local-dev` signs out locally without server call |
| `POST /dev-auth/token` | `LocalDevAuthController.mintLocalToken` (`LocalDevAuthController.java:50-61`) | `@Profile("local")` & `local-dev-auth-enabled=true`; `permitAll()` | `TokenRequest(@NotBlank subject, @NotEmpty roles)` (5 allowed roles, 900s TTL) | `200` `TokenResponse(accessToken, "Bearer", 900)`; `400 INVALID_DEV_ROLE` | `authAdapter.ts` (`local-dev` login) — **Aligned** |
| `GET /api/v1/auth/me` | `GovernanceAdminController.getCurrentAccount` (`GovernanceAdminController.java:41-45`) | `isAuthenticated()` (allowed for `PENDING_ACTIVATION`) | `X-Tenant-ID` (opt UUID) | `200` `UserAccountDetailResponse`; `404 USER_NOT_FOUND` | `apiClient` + `authAdapter.ts` — **Aligned** |
| `GET /oauth2/authorization/{registrationId}` | Spring Security OAuth2 (`SecurityConfig.java:205,230-245`) | `permitAll()` when `oidc.enabled=true` | Default `keycloak`, PKCE `S256` | `302` redirect to IdP | `authAdapter.ts` (`bff-oidc`) via Vite `/oauth2` proxy |
| `GET /login/oauth2/code/{registrationId}` | Spring Security OAuth2 (`OidcBffConfiguration.java:174,267-302`) | `permitAll()` when OIDC enabled | `code`, `state` query params | `302` redirect + session cookie | Browser redirect via Vite `/login/oauth2` proxy |
| `POST /logout/connect/back-channel/{registrationId}` | Spring Security OIDC Logout (`JdbcBackedOidcBackChannelLogoutHandler`) | `permitAll()`; CSRF ignored | Form param `logout_token` | `200`; revokes `SPRING_SESSION` + authorized client rows | IdP-to-BFF back-channel |
| `GET /actuator/health`, `/actuator/health/**` | Spring Boot Actuator | `permitAll()` | — | `200` `{"status":"UP"}` / `503` (`show-details: never`) | `apiClient` uses `/actuator/health` |
| `GET /actuator/metrics`, `/actuator/metrics/**` | Spring Boot Actuator | `ROLE_system_admin` (Chains 1 & 2) | — | `200` JSON metrics; `401`/`403` otherwise | Not mapped in frontend / Vite |
| `GET /actuator/info` | Not exposed (`application.yml:63` exposes `health,metrics`; `AccountLifecycleFilter` exemption removed) | Blocked by `.anyRequest().denyAll()` (`SecurityConfig.java:209`) | — | **`401` / `403`** across both Bearer & BFF chains | **Resolved (`C-04`)** |
| `GET /v3/api-docs/**`, `/swagger-ui/**` | SpringDoc | `permitAll()` strictly under `local` profile | — | `200` (`local`) / `403` (`prod`) | Not proxied in Vite |

### 2.2 Recording Lifecycle, Streams & Assignments

| Method & Path | Handler | `@PreAuthorize` | Request Contract & Validation (`ApiDtos.java`) | Response & Statuses | Frontend Client Status |
|---|---|---|---|---|---|
| `GET /api/v1/sessions` | `SessionController.listSessions` (`:52-56`) | `hasAnyRole('researcher_analyst','clinician_reviewer','system_admin')` | `X-Tenant-ID` (opt) | `200` `List<SessionResponse>` (`streams=[]`) | **Aligned** |
| `POST /api/v1/sessions` | `SessionController.createSession` (`:58-69`) | `hasRole('researcher_analyst')` | `CreateSessionRequest(@NotBlank @Pattern("^ADV_[A-Z]+_[0-9]{4,}$") patientPseudonym, @NotNull CohortOrigin, @NotNull SyncContract, Double syncSlope, Double syncInterceptS, @NotNull @DecimalMin("0.0") Double durationSeconds)` | `201` + `Location` + `SessionResponse`; `400`/`403`/`409` | **Aligned** (`C-02` rejects new `MESA` with `400 COHORT_ON_HOLD`; `C-01` defaults omitted `syncSlope`/`syncInterceptS` in worker without mutating DB `NULL`) |
| `GET /api/v1/sessions/{sessionId}` | `SessionController.getSession` (`:71-75`) | `@sessionAccessGuard.canReadSession` | Path `UUID sessionId` | `200` `SessionResponse` (with `streams`); `404` | **Aligned** |
| `PUT /api/v1/sessions/{sessionId}/streams/{streamKind}` | `SessionController.uploadStreamMultipart` (`:77-91`) & `uploadStreamOctet` (`:93-107`) | `StreamUploadAuthorizationFilter` + `canModifySession` | Multipart `@RequestPart("file")` (`multipart/form-data`) OR raw `application/octet-stream` body | `201` (new) / `200` (idempotent SHA-256 replay) `StreamAssetResponse`; `400`/`409`/`413`/`500` | Frontend uses multipart `'file'` only; octet-stream unused |
| `GET /api/v1/sessions/{sessionId}/streams` | `SessionController.listStreams` (`:109-113`) | `@sessionAccessGuard.canReadSession` | Path `UUID sessionId` | `200` `List<StreamAssetResponse>`; `404` | No `apiClient` method (reads from `GET /sessions/{id}`) |
| `GET /api/v1/sessions/{sessionId}/streams/{streamKind}` | `SessionController.getStream` (`:115-123`) | `@sessionAccessGuard.canReadSession` | Path `UUID sessionId`, `StreamKind` | `200` `StreamAssetResponse`; `404`/`500` | No `apiClient` method |
| `PUT /api/v1/sessions/{sessionId}/assignments` | `SessionController.assignReviewer` (`:125-133`) | `@sessionAccessGuard.canManageAssignments` | `AssignReviewerRequest(@NotBlank @Size(max = 255) reviewerSubject)` | `200` `ReviewerAssignmentResponse`; `400`/`404` | **Aligned (`C-03`)** (`client.ts` & `ReviewerAssignmentsCard` enforce `1..255` chars + `+` support) |
| `DELETE /api/v1/sessions/{sessionId}/assignments/{reviewerSubject}` | `SessionController.revokeReviewer` (`:135-144`) | `@sessionAccessGuard.canManageAssignments` | Path `UUID sessionId`, `String reviewerSubject` (`1..255`) | `204`; `404 ASSIGNMENT_NOT_FOUND` | **Aligned (`C-03`)** (`encodeURIComponent` + `255`-char bound) |

### 2.3 Quality Assessment, Inference Queue, Events, Timeline & Models

| Method & Path | Handler | `@PreAuthorize` | Request Contract & Validation | Response & Statuses | Frontend / Downstream Notes |
|---|---|---|---|---|---|
| `POST /api/v1/sessions/{sessionId}/quality-check` | `SessionController.runQualityCheck` (`:146-157`) | `@sessionAccessGuard.canModifySession` | Optional `QualityCheckRequest(String qcRuleProfile)` | `201` + `QualityAssessmentResponse`; `400`/`409`/`413`/`422`/`501`/`502`/`503`/`504` | Calls `:8090/internal/v1/quality-audit`; drops 18 of 23 upstream fields (`4` metrics + `qcSchemaVersion` saved) |
| `GET /api/v1/sessions/{sessionId}/quality` | `SessionController.listQuality` (`:159-166`) | `@sessionAccessGuard.canReadSession` | Path `UUID sessionId` | `200` `List<QualityAssessmentResponse>` | **Aligned** |
| `POST /api/v1/sessions/{sessionId}/runs` | `SessionController.enqueueRun` (`:168-180`) | `@sessionAccessGuard.canModifySession` | Optional `CreateRunRequest(modelTag, operatingRegime, calibrationMode, qcRuleProfile, applyQualitySafetyRules)` | `202 Accepted` + `Location` + `PredictionRunResponse`; `400`/`409`/`413`/`422`/`501`/`503` | Calls worker `:8090/internal/v1/infer` (`maxAttempts=1` default) |
| `GET /api/v1/sessions/{sessionId}/runs` | `SessionController.listRuns` (`:182-189`) | `@sessionAccessGuard.canReadSession` | Path `UUID sessionId` | `200` `List<PredictionRunResponse>` | **Aligned** (`audioActivePct` maps `effective_audio_pct`) |
| `GET /api/v1/sessions/{sessionId}/runs/{runId}` | `SessionController.getRun` (`:191-199`) | `@sessionAccessGuard.canReadSession` | Path `UUID sessionId`, `UUID runId` | `200` `PredictionRunResponse`; `404 RUN_NOT_FOUND` | `hardQualityMaskedReasons` typed loosely in TS |
| `GET /api/v1/sessions/{sessionId}/runs/{runId}/events` | `SessionController.getRunEvents` (`:201-209`) | `@sessionAccessGuard.canReadSession` | Path `UUID sessionId`, `UUID runId` | `200` `List<PredictedEventResponse>`; `404` | `usedAudioBranch` collapses 4-way `modality_mode` boolean |
| `GET /api/v1/sessions/{sessionId}/runs/{runId}/timeline` | `SessionController.getRunTimeline` (`:211-222`) | `@sessionAccessGuard.canReadSession` | Query `startS` (default `0.0`), `endS` (opt), `downsampleFactor` (default `1`, `[1..60]`) | `200` `TimelineSliceApiResponse`; `400`/`409`/`500` | Calls `:8090/internal/v1/timeline-slice`; TS permits null in `gatePhys`/`gateAudio` |
| `GET /api/v1/models` | `RegistryAndAuditController.listModels` (`:46-55`) | `isAuthenticated()` | — | `200` `List<ModelVersionResponse>` | **Aligned** |

### 2.4 Finalization & Virtual Simulator Playback (Public Gateway)

| Method & Path | Handler (`SimulatorController.java`) | `@PreAuthorize` | Request Contract & Validation | Response & Statuses | Discrepancy Notes |
|---|---|---|---|---|---|
| `POST /api/v1/sessions/{sessionId}/finalize` | `finalizeSession` (`:34-41`) | `canModifySession` | Path `UUID sessionId` | `200` `SessionFinalizeResponse`; `400`/`409`/`500` | Calls `:8091/internal/v1/inspect` when simulator enabled |
| `POST /api/v1/sessions/{sessionId}/simulator/playbacks` | `initPlayback` (`:43-54`) | `canModifySession` | Optional `InitPlaybackRequest(Double speed)` | `201` + `Location` + `PlaybackStateResponse`; `400`/`409`/`501`/`503` | `speed` range `[0.125..16.0]` validated in Python, not Bean Validation |
| `GET /api/v1/sessions/{sessionId}/simulator/playbacks/{playbackId}` | `getPlaybackState` (`:56-64`) | `canModifySession` | Path `sessionId`, `playbackId` | `200` `PlaybackStateResponse`; `403`/`404` | Owner-only (`canModifySession` denies `clinician_reviewer`) |
| `POST /api/v1/sessions/{sessionId}/simulator/playbacks/{playbackId}/control` | `controlPlayback` (`:66-75`) | `canModifySession` | `ControlPlaybackRequest(@NotBlank action, Double targetS, Double speed)` | `200` `PlaybackStateResponse`; `400`/`404`/`409` | Cross-field rules validated in Python |
| `POST /api/v1/sessions/{sessionId}/simulator/playbacks/{playbackId}/window` | `readPlaybackWindow` (`:77-86`) | `canModifySession` | `WindowReadRequest(@NotNull @DecimalMin(value="0.0", inclusive=false) windowS, @DecimalMin("0.0") startS, includeAudio, includeSpo2, @Min(1) @Max(480000) maxFrames, @Min(1) @Max(10000) maxRows)` | `200` `PlaybackWindowResponse` | `windowS <= 10.0` cap enforced in Python |
| `DELETE /api/v1/sessions/{sessionId}/simulator/playbacks/{playbackId}` | `deletePlayback` (`:88-97`) | `canModifySession` | Path `sessionId`, `playbackId` | `204`; `404` | **Aligned** |

### 2.5 Patient Registry, Consent, Patient Portal & Admin Governance

| Method & Path | Handler | `@PreAuthorize` | Request Contract / Validation | Response & Statuses | Frontend / Compatibility Notes |
|---|---|---|---|---|---|
| `GET /api/v1/patients` | `PatientController.listPatients` (`:37-45`) | `hasAnyRole('researcher_analyst','clinician_reviewer','system_admin')` | Query `CohortOrigin cohortOrigin` (opt); `X-Tenant-ID` | `200` `List<PatientRecordResponse>` | **Aligned** (`cohortOrigin` allows `MESA`) |
| `POST /api/v1/patients` | `PatientController.createPatient` (`:47-58`) | `hasAnyRole('researcher_analyst','system_admin')` | `CreatePatientRequest(@NotBlank @Pattern("^ADV_[A-Z]+_[0-9]{4,}$") patientPseudonym, @NotNull CohortOrigin)` | `201` + `Location` + `PatientRecordResponse`; `400`/`403`/`404`/`409` | **Aligned** (`MESA` accepted) |
| `GET /api/v1/patients/{patientId}` | `PatientController.getPatient` (`:60-68`) | `hasAnyRole('researcher_analyst','clinician_reviewer','system_admin')` | Path `UUID patientId` | `200` `PatientRecordResponse`; `404` | **Aligned** |
| `GET /api/v1/patients/{patientId}/consent` | `PatientController.getPatientConsent` (`:70-78`) | `hasAnyRole('researcher_analyst','system_admin')` | Path `UUID patientId` | `200` `PatientConsentStatusResponse`; `403`/`404` | **Aligned** |
| `POST /api/v1/patients/{patientId}/consent` | `PatientController.recordPatientConsent` (`:80-93`) | `hasAnyRole('researcher_analyst','system_admin')` | `RecordPatientConsentRequest(@NotNull ConsentEventType, @NotBlank @Size(max=64) policyVersion, UUID userId)` | `201` + `Location` + `PatientConsentStatusResponse`; `400`/`404`/`409` | Rejects `SYNTHETIC_SIM` patients |
| `GET /api/v1/patient/consent` | `PatientPortalController.getOwnConsent` (`:32-39`) | `hasRole('patient')` | `X-Tenant-ID` | `200` `PatientConsentStatusResponse`; `403` | **Aligned** |
| `POST /api/v1/patient/consent/withdraw` | `PatientPortalController.withdrawOwnConsent` (`:41-49`) | `hasRole('patient')` | Optional `WithdrawPatientConsentRequest(@Size(max=64) policyVersion)` | `200` `PatientConsentStatusResponse`; `403`/`409` | **Aligned** |
| `GET /api/v1/patient/summary` | `PatientPortalController.getOwnSummary` (`:51-58`) | `hasRole('patient')` | `X-Tenant-ID` | `200` `PatientPortalSummaryResponse`; `403` | Requires active 1:1 link + active `PORTAL_SUMMARY_READ` consent |
| `GET /api/v1/patient/summary/sessions/{sessionId}` | `PatientPortalController.getOwnSessionSummary` (`:60-68`) | `hasRole('patient')` | Path `UUID sessionId` | `200` `PatientSessionSummaryResponse`; `403`/`404` | Non-clinical projection only |
| `GET /api/v1/admin/users` | `GovernanceAdminController.listUsers` (`:47-53`) | `hasRole('system_admin')` | `X-Tenant-ID` (opt) | `200` `List<UserAccountResponse>` | **Aligned** |
| `POST /api/v1/admin/users` | `GovernanceAdminController.provisionUser` (`:55-69`) | `hasRole('system_admin')` | `ProvisionUserRequest(@NotBlank @Size(max=512) oidcIssuer, @NotBlank @Size(max=255) oidcSubject, @Size(max=255) displayName)` | `201` `UserAccountDetailResponse`; `400`/`409` | **Aligned** |
| `GET /api/v1/admin/users/{userId}` | `GovernanceAdminController.getUser` (`:77-81`) | `hasRole('system_admin')` | Path `UUID userId` | `200` `UserAccountDetailResponse`; `404` | **Aligned** |
| `PATCH /api/v1/admin/users/{userId}/status` | `GovernanceAdminController.updateAccountStatus` (`:83-91`) | `hasRole('system_admin')` | `AccountStatusUpdateRequest(@NotNull AccountStatus)` | `200` `UserAccountResponse`; `404`/`409` | Prevents self-suspension & last-admin lockout |
| `GET /api/v1/admin/users/{userId}/memberships` | `GovernanceAdminController.listUserMemberships` (`:93-97`) | `hasRole('system_admin')` | Path `UUID userId` | `200` `List<TenantMembershipResponse>` | **Aligned (`C-06`)**: TS `TenantMembershipSummary.membershipStatus` restricted to `'ACTIVE' \| 'SUSPENDED'` |
| `PUT /api/v1/admin/users/{userId}/platform-roles/{roleName}` | `GovernanceAdminController.grantPlatformRole` (`:140-148`) | `hasRole('system_admin')` | Path `UUID userId`, `PlatformRoleName` | `200` `UserAccountDetailResponse`; `403`/`409` | **Aligned** |
| `DELETE /api/v1/admin/users/{userId}/platform-roles/{roleName}` | `GovernanceAdminController.revokePlatformRole` (`:150-158`) | `hasRole('system_admin')` | Path `UUID userId`, `PlatformRoleName` | `200` `UserAccountDetailResponse`; `403`/`404`/`409` | **Aligned** |
| `GET /api/v1/admin/tenants` | `GovernanceAdminController.listTenants` (`:99-105`) | `hasRole('system_admin')` | `X-Tenant-ID` (opt) | `200` `List<TenantResponse>` | **Aligned** |
| `POST /api/v1/admin/tenants` | `GovernanceAdminController.createTenant` (`:107-115`) | `hasRole('system_admin')` | `CreateTenantRequest(@NotBlank @Pattern("^[a-z0-9][a-z0-9_-]{1,63}$") tenantSlug, @NotBlank displayName)` | `201` `TenantResponse`; `409` | **Aligned** |
| `PUT /api/v1/admin/tenants/{tenantId}/memberships` | `GovernanceAdminController.grantTenantMembership` (`:117-126`) | `hasRole('system_admin')` | `GrantTenantMembershipRequest(@NotNull UUID userId, @NotNull TenantRole)` | `200` `TenantMembershipResponse`; `403`/`404`/`409` | **Aligned** |
| `DELETE /api/v1/admin/tenants/{tenantId}/memberships/{userId}/{tenantRole}` | `GovernanceAdminController.revokeTenantMembership` (`:128-138`) | `hasRole('system_admin')` | Path `tenantId`, `userId`, `tenantRole` | `204`; `404` | Deletes row (never sets `REVOKED`) |
| `GET /api/v1/admin/assignments` | `GovernanceAdminController.listTenantAssignments` (`:71-75`) | `hasRole('system_admin')` | `X-Tenant-ID` (opt) | `200` `List<AdminReviewerAssignmentResponse>` | Returns empty under D2 RLS if tenant unbound |
| `GET /api/v1/admin/patient-links` | `GovernanceAdminController.listAllPatientLinks` (`:160-167`) | `hasRole('system_admin')` | `X-Tenant-ID` (opt) | `200` `List<AdminPatientUserLinkDetailResponse>` | **Aligned** |
| `GET /api/v1/admin/patients/{patientId}/user-links` | `GovernanceAdminController.listPatientLinks` (`:169-177`) | `hasRole('system_admin')` | Path `UUID patientId` | `200` `List<AdminPatientUserLinkDetailResponse>`; `404` | **Aligned** |
| `PUT /api/v1/admin/patients/{patientId}/user-links/{userId}` | `GovernanceAdminController.linkPatientUser` (`:179-188`) | `hasRole('system_admin')` | Path `patientId`, `userId` | `200` `PatientUserLinkResponse`; `400`/`404`/`409` | Rejects `SYNTHETIC_SIM`; 1:1 partial unique enforced |
| `DELETE /api/v1/admin/patients/{patientId}/user-links/{userId}` | `GovernanceAdminController.revokePatientUserLink` (`:190-200`) | `hasRole('system_admin')` | Path `patientId`, `userId` | `204`; `404` | **Aligned** |
| `GET /api/v1/audit-logs` | `RegistryAndAuditController.listAuditLogs` (`:57-105`) | `hasRole('system_admin')` | Query `limit` (`[1..500]`, default `50`), `outcome`, `actionType`, `actorSubject` | `200` `List<AuditLogResponse>` | LIKE wildcards (`\`, `%`, `_`) escaped |

---

## 3. Internal FastAPI Service Contracts

### 3.1 Backend <-> Inference Service (`127.0.0.1:8090`, `--workers 1`)

Auth: `X-Internal-Service-Token` + `X-Request-ID`. All schemas inherit `StrictBaseModel` (`extra="forbid", allow_inf_nan=False`). Sources: [`FastApiInferenceClient.java`](../../backend/src/main/java/com/somnisense/advanced/service/FastApiInferenceClient.java), [`main.py`](../../inference_service/somnisense_inference/main.py), [`schemas.py`](../../inference_service/somnisense_inference/schemas.py).

| Method & Path | Java Caller | Pydantic Schema (`schemas.py`) | Key Compatibility & Safety Rules |
|---|---|---|---|
| `GET /internal/v1/health` | *(Not called by Java)* | `HealthResponse` (`:36-46`) | Cached 30s lazy 27-file bundle verification (`status`: `UP`/`DEGRADED`) |
| `GET /internal/v1/liveness` | *(Not called by Java)* | `{"status":"UP"}` | Lightweight process check |
| `GET /internal/v1/metrics` | *(Not called by Java)* | JSON op counters + `gpu_execution` | Process-local counters & `_CUDA_EXECUTION_LOCK` busy flag |
| `GET /internal/v1/readiness` | `isInferenceServiceReady` (`:232-260`) | `200 {"status":"UP"}` / `503 {"status":"DOWN"}` | `503` if bundle unverified; Java treats `404` as `true` for minimal unit stubs |
| `GET /internal/v1/cuda-status` | `isCudaExecutionBusy` (`:262-292`) | `{"busy": bool, "active_slot": ...}` | Jackson `CudaStatusResponse(boolean busy)` ignores extra `active_slot` |
| `POST /internal/v1/quality-audit` | `qualityAudit` (`:208-210`) | `QualityAuditRequest` (8 fields) -> `QualityAuditResponse` (23 fields) | Exact snake_case match; finite sync params; `QuantileSummaryDto` finite validator |
| `POST /internal/v1/infer` | `inferWithGpuLease` (`:212-226`) | `InferRequest` (16 fields + `assets` 4 fields) -> `InferResponse` (32 fields + `hysteresis_params` + `events`) | Sends `X-GPU-Lease-Token` & `X-GPU-Fencing-Generation` (`GpuFencingTracker`); `inference_engine.py` & Java gate reject `MESA` (`COHORT_ON_HOLD`); `normalizeSyncParameters` defaults null `syncSlope`/`syncInterceptS` to `1.0`/`0.0` (`C-01`) |
| `POST /internal/v1/timeline-slice` | `timelineSlice` (`:228-230`) | `TimelineSliceRequest` (6 fields) -> `TimelineSliceResponse` (15 fields) | Exact match; `downsample_factor [1..60]`; preserves null SpO2/abstention gaps |

### 3.2 Backend <-> Virtual Simulator Service (`127.0.0.1:8091`)

Auth: Distinct `X-Internal-Service-Token` (`InternalUrlValidator` forbids reuse with inference token) + `X-Request-ID`. All Pydantic request/response schemas set `extra="forbid"`. Sources: [`FastApiSimulatorClient.java`](../../backend/src/main/java/com/somnisense/advanced/service/FastApiSimulatorClient.java), `simulator_service/somnisense_sim_service/{main,schemas,registry}.py`.

| Method & Path | Java Caller | Schema & Limits | Compatibility & Discrepancy Notes |
|---|---|---|---|
| `GET /internal/v1/health`, `/liveness`, `/readiness`, `/metrics` | *(Not called by Java)* | `HealthResponse(active_playback_slots, max_playback_slots)` | Reports volatile in-memory slot count (max `32`, `8`/actor, TTL `1800s`) |
| `POST /internal/v1/inspect` | `inspect` (`:180-182`) | `InspectRequest` -> `InspectResponse` (`wav`, `csv`) | Exact match; called during `POST .../finalize` |
| `POST /internal/v1/playbacks` | `initPlayback` (`:184-186`) | `InitPlaybackRequest` (12 fields) -> `201 PlaybackStateResponse` (15 fields) | **Aligned (`C-03`)**: `actor_subject` allows `1..255` chars across Pydantic & Spring Boot |
| `GET /internal/v1/playbacks/{playback_id}` | `getPlaybackState` (`:188-210`) | Query `session_id`, `actor_subject` (`1..255`) | Constant-time owner match; `404` after restart |
| `POST /internal/v1/playbacks/{playback_id}/control` | `controlPlayback` (`:212-214`) | `ControlPlaybackRequest` (5 fields) -> `PlaybackStateResponse` | Exact match |
| `POST /internal/v1/playbacks/{playback_id}/window` | `readPlaybackWindow` (`:216-218`) | `WindowReadRequest` (8 fields) -> `WindowReadResponse` | Half-open `[start_s, end_s)`; `pcm16_base64` audio + SpO2 rows; `csv_source` allows `<=172800.0` vs finalize/audit `172799.0` |
| `DELETE /internal/v1/playbacks/{playback_id}` | `deletePlayback` (`:220-238`) | Query `session_id`, `actor_subject` (`1..255`) -> `204` | Exact match (`C-03`) |

---

## 4. Contract Discrepancy & Phase 1 Disposition Summary

| ID | Severity | Contract Boundary | Finding | Phase 1 Resolution Status |
|---|---|---|---|---|
| **C-01** | **HIGH** | Backend Queue -> Inference | `DurableInferenceQueueService.loadClaimedRunInputs` unboxed nullable `Double` (`syncSlope`, `syncInterceptS`) to primitive `double` when omitted at session creation | **RESOLVED (`P1-B` / verified `P1-D`)** — `normalizeSyncParameters` defaults null slope/intercept to `1.0`/`0.0` in memory and preserves DB `NULL` |
| **C-02** | **POLICY** | Public + Internal Schema vs Research Governance | `MESA` hold policy needed enforcement across creation, QC, worker, and inference without breaking historical reads | **RESOLVED (`P1-B` / verified `P1-D`)** — Enforced fail-closed (`COHORT_ON_HOLD`) in Java/Python services & UI selectors while keeping historical `MESA` reads intact |
| **C-03** | **MEDIUM** | Backend <-> Simulator & Public Reviewers | `actor_subject` / reviewer limits mismatched (`128` vs `255`), missing Bean Validation & UI `+` support | **RESOLVED (`P1-B` + UI fix)** — `1..255` bounds, traversal guards, and `+` support aligned across frontend/backend/simulator, with explicit ASCII control-character defense added in frontend `client.ts` & `ReviewerAssignmentsCard` |
| **C-04** | **MEDIUM** | Public Actuator Security | `/actuator/info` was listed in `application.yml` exposure and `AccountLifecycleFilter` whitelist despite `.anyRequest().denyAll()` | **RESOLVED (`P1-B`)** — Exposure set strictly to `health,metrics`; filter exemption removed; fail-closed `401`/`403` verified |
| **C-05** | **LOW** | Backend -> Inference Persistence | `PredictionRunResponse.audioActivePct` stores `effective_audio_pct` rather than `valid_audio_pct`; 4-metric SQE subset persisted | **PRESERVED & VERIFIED (`P1-B`/`P1-D`)** — Documented explicitly and UI labeled `"Effective Audio Coverage"` |
| **C-06** | **LOW** | Frontend Types vs Backend Enums | `TenantMembershipSummary.membershipStatus` listed non-existent `'REVOKED'`; `ml_operator` scope check | **RESOLVED (`P1-B`)** — TS type aligned to `'ACTIVE' \| 'SUSPENDED'`; `ml_operator` read-only RBAC verified |

---

## 5. Phase 2 Contract Reconciliation & QC Persistence Reference (Workstreams B & F)

### 5.1 Physiological CSV, Affine Sync & Concurrent QC Rules (Phase 2 Workstream B + P3)
- **Upload vs Finalization CSV Parity (`StreamValidator.java`)**: `SPO2_1HZ_CSV` now enforces identical strict validation at both upload and finalization (`t_rel_s > prev_t_rel_s` strictly increasing, finite `t_rel_s in [0.0, 172799.0]`, non-numeric header row, complete row column parsing). Duplicate timestamps (`t_rel == prev_t_rel`) are rejected at upload for both `SPO2_1HZ_CSV` and `HR_1HZ_CSV`.
- **Canonical 1 Hz Timeline Sizing (`P3-A / NEW-8`)**:
  - When `WAV` audio is present (`sync_slope > 0.0`, `sync_intercept_s` finite), `mapped_end_s = sync_intercept_s + sync_slope * wav_duration_s` and `audio_end_1hz = max(1, floor(mapped_end_s + 1e-12))` when `mapped_end_s > 0.0` (else `0`).
  - When both `SPO2_1HZ_CSV` (`n_spo2 = max(1, ceil(last_t) + 1)`) and `RAW_AUDIO_WAV` are present, both streams must overlap positively on `[0, n_spo2)` (`422 AUDIO_TIMELINE_SPARSE_OR_DISJOINT` otherwise), and Java admission (`InferenceOrchestrationService`), Python admission (`audio_safety.resolve_canonical_target_1hz`), Python quality audit (`quality_audit.py`), and Python inference (`inference_engine.py`) all compute `n_target_1hz = max(n_spo2, audio_end_1hz)` (capped at `172_800`) without truncating audio extending past `n_spo2`. Unavailable trailing SpO₂ seconds use explicit `NaN` values, `spo2_mask = 0.0`, causal trailing `spo2_cov30` decay, and `"spo2_partial_coverage"` in `hard_quality_masked_reasons` without fabricating SpO₂ rows.
  - When audio-only (`n_spo2 == 0`), `n_target_1hz = max(1, audio_end_1hz)` (rejecting `overlap_s <= 0.0` with `422 AUDIO_TIMELINE_SPARSE_OR_DISJOINT`), honouring non-zero `sync_intercept_s` cleanly. When SpO₂-only, `n_target_1hz = n_spo2`.
- **Inference Reservation Lifetime & Concurrent Quality-Audit Isolation (`P3-B / NEW-9` & `P3-C`)**:
  - `/internal/v1/infer` holds the protected CUDA execution slot and process-wide audio memory budget (`cuda_slot_ctx` + `lease_ctx`) continuously from bundle load and feature extraction through all 4-fold model pipelines, probability aggregation, event reconstruction, and `_save_npz_atomic` publication/verification (`finally:` cleanup on error/interruption).
  - `/internal/v1/quality-audit` coordinates with `_ACTIVE_SLOT` / `_ACTIVE_QC_COUNT` under `_ACTIVE_STATE_LOCK` (`gpu_admission.acquire_quality_audit_slot`) and fails fast with `503 CUDA_INFERENCE_BUSY` whenever an active inference holds the protected reservation (and vice versa), preventing unbounded waiting, GPU concurrency `> 1`, and memory oversubscription.
- **Simulator Sync Bounds Parity**: `simulator_service` (`registry.py`) enforces `sync_slope in [0.1, 10.0]` and `sync_intercept_s in [-172800.0, 172800.0]`, matching Java and `inference_service`.

### 5.2 Quality Audit Contract & Persistence Mapping (Workstream F — Existing V1 Schema Preserved)
Flyway `V1`–`V14` remain unchanged (`signal_quality_assessments` schema preserved; `feature_quantiles` stores strictly the Phase 6B `qc6b_*` quantile summaries without overloading).

| Layer | Total Fields | Retained / Exposed Fields | Fields Not Historically Retained |
|---|---|---|---|
| **Python FastAPI `QualityAuditResponse`** (`schemas.py:83-106`) | **23** | `session_id`, `qc_schema_version`, `qc_rule_profile`, `audio_present`, `spo2_present`, `sample_rate_hz_input`, `sample_rate_hz_canonical`, `n_seconds_audio`, `n_seconds_spo2`, `n_seconds_evaluated`, `valid_audio_pct`, `effective_audio_pct`, `valid_spo2_pct`, `clipped_masked_pct`, `rule_masked_pct`, `zero_pct`, `silence_pct`, `spectral_flatness_mean`, `stream_quality_flag`, `sync_slope_used`, `sync_intercept_s_used`, `feature_quantiles`, `research_disclaimer` | — |
| **PostgreSQL `signal_quality_assessments`** (`V1:50-59` + `SignalQualityAssessmentEntity`) | **8** columns (`5` upstream metric fields) | `qc_id`, `session_id`, `qc_schema_version`, `valid_audio_pct`, `valid_spo2_pct`, `clipped_masked_pct`, `feature_quantiles` (`JSONB`), `assessed_at` | `18` upstream response fields discarded before DB insert (`InferenceOrchestrationService.java:666-673`): `qc_rule_profile`, `audio_present`, `spo2_present`, `sample_rate_hz_input`, `sample_rate_hz_canonical`, `n_seconds_audio`, `n_seconds_spo2`, `n_seconds_evaluated`, `effective_audio_pct`, `rule_masked_pct`, `zero_pct`, `silence_pct`, `spectral_flatness_mean`, `stream_quality_flag`, `sync_slope_used`, `sync_intercept_s_used`, plus runtime request/disclaimer wrapper metadata |
| **Java DTO `QualityAssessmentResponse`** (`ApiDtos.java:121-135`) & Frontend `QualityAssessmentInspector.tsx` | **12** | Persisted DB fields + derived `provenance`, `provenanceLabel`, `syncContract`, `researchDisclaimer`. Frontend displays coverage cards (`Aligned & Finite Audio Coverage`, `Valid SpO2 Coverage`, `Rail-Clipped Masked Timeline`), schema/sync badges, `qc6b_*` quantiles table, and explicit scope notice | Historical DB rows cannot reconstruct the `18` omitted scalar/flag fields without re-auditing immutable stream artifacts. **Future Recommendation (Deferred V15+):** Add nullable columns on `signal_quality_assessments` (`qc_rule_profile`, `effective_audio_pct`, `rule_masked_pct`, `zero_pct`, `silence_pct`, `spectral_flatness_mean`, `stream_quality_flag`, `n_seconds_evaluated`) rather than overloading `feature_quantiles`. |

### 5.3 Phase 2 Behavioral Hardening & Deferred V15 Items
- **Governance & Membership Fail-Closed Status (`IdentityLifecycleService.java`, `SessionService.java`)**: Both `resolveActiveTenantForSessionWrite` and `resolveActiveTenantForPatientWrite` resolve and authorize the active tenant inside non-overlapping `inReadTx` blocks prior to `writeTx`, returning `403 TENANT_MEMBERSHIP_REQUIRED` (or `409 TENANT_SUSPENDED`) with deferred `DENY` audits safely under HikariCP `maximum-pool-size = 1` instead of leaking `500 IllegalStateException` or pool-size-1 `REQUIRES_NEW` deadlocks when `default_research_tenant` is hidden under V12 FORCE RLS.
- **Patient Portal Snapshot Re-Verification (`PatientPortalSummaryService.java`)**: Portal summary reads re-verify active user status (`ACTIVE`), active tenant status (`ACTIVE`), active `patient` tenant membership (`ACTIVE`), the single active `patient_user_links` row, and the latest `GRANTED` `PORTAL_SUMMARY_READ` consent state inside the same `ISOLATION_REPEATABLE_READ` read-only projection transaction immediately prior to scalar projection queries (`P0 NEW-2`), eliminating check-then-act race windows.
- **Frontend Cancellation Normalization (`frontend/src/lib/api/client.ts`)**: `uploadFormData` and `resolveCsrfTokenForUnsafeRequest` fail closed with `ApiClientError(kind: 'aborted', status: null, code: 'REQUEST_ABORTED')` on aborted `AbortSignal` / XHR aborts without cancelling shared `/api/v1/auth/csrf` in-flight fetches, and wrap non-`Error` CSRF rejections as `ApiClientError(kind: 'network', status: null, code: 'CSRF_BOOTSTRAP_FAILED')`.
- **Structured Telemetry (`TelemetryLog.java`) & Deferred Schema Extensions (`V15+`)**: Backend operational logs emit structured sanitized fields without secret/token leakage; schema-additive QC scalar columns (`qc_rule_profile`, `effective_audio_pct`, `rule_masked_pct`, `zero_pct`, `silence_pct`, `spectral_flatness_mean`, `stream_quality_flag`, `n_seconds_evaluated`) remain explicitly deferred to a future `V15+` migration so `V1`–`V14` remain frozen.
