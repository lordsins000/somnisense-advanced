# UX1 Product Experience Specification

**Baseline:** `runtime/r7-repeatable-demo` at `bbe542c098d7e1a25ee9f285c30899a81da602bb`
**Design reference:** SOMNISENSE Basic `feature/live-monitoring-ui` at `011fefb7c519f4cebf5b864370dc5b8180d81121` (read-only, frontend-only sparse checkout).
**Scope:** frontend-only React 19, TypeScript, Vite, Tailwind 4 and existing backend contracts.

## 1. UX1-A Audit

### Reference design principles observed in SOMNISENSE Basic

The reference frontend uses a persistent sidebar with a compact brand mark, grouped workflow navigation, active-page treatment, and a clear mobile menu. A top bar gives page context, account actions, and a theme toggle. Pages rely on shared cards, headers, status badges, tables, and empty/loading states. The dashboard gives monitoring and operational content a visible hierarchy without forcing every technical detail into the first view. These are design principles only; Advanced uses its own implementation, components, copy, palette, and API integration.

### Advanced route and component inventory

The R7 frontend is a single React Router application with `AppProviders`, a common `AppShell`, `SidebarNav`, `TopHeader`, and a responsive `MobileNavDrawer`. Existing live pages include overview, recordings/detail, patient registry, patient consent and sanitized summaries, signal quality, inference runs, event/timeline analysis, simulator playback, model registry, account settings, and system-admin governance/audit. Reusable UI primitives, API hooks, auth adapters, upload validation, eligibility rules, simulator controls, quality masking explanations, and timeline visualizations already exist. Several named modules are marked planned and must remain explicitly planned.

### Authentication and permissions found

Authentication is supplied by `AuthProvider` and the existing adapters. Local development authentication mints an in-memory bearer token through `/dev-auth/token` and is available only in development/local mode. The OIDC BFF adapter uses the backend authorization route and `/api/v1/auth/me`; this flow exists in code but is not qualified as production-ready. JWT/account roles come from backend-issued claims/account state. The client uses roles only to select navigation and supplement route restrictions; backend Spring Security and session ownership remain authoritative.

### Usability and accessibility issues found

- The public root route is an architecture/workstation overview, not a choice between staff and participant entry.
- Navigation is a single research-oriented list; ordinary-user and staff experiences are not distinct shells.
- The patient page exposes milestone labels, tenant identifiers, pseudonyms, run identifiers, and scientific status terms in its primary view.
- The overview emphasizes API topology and implementation milestones instead of task-oriented workspace summaries.
- The current design already has skip navigation, keyboard focus styles, responsive navigation, reduced-motion tokens, accessible primitives, and axe tests; these should be retained and extended.
- Patient upload, patient profile editing, separate inference-service telemetry, detailed operational queue telemetry, and a user-facing model-artifact verification endpoint are not available as patient APIs. UX1 must not imply these actions or data exist.

## 2. Product Architecture and Journeys

### Entry and authentication

1. `/` presents two clearly labeled choices: **Research and care team** for staff and **Participant portal** for participants.
2. `/admin/login` and `/user/login` explain their intended audience and use the existing authentication adapter. A portal choice never changes token roles or permissions.
3. After authentication, the application derives the workspace from authenticated authorities. A participant role routes to `/patient-portal`; staff route to `/workspace` with role-filtered navigation; unsupported role combinations receive a clear access state.
4. Local development login remains visibly marked as a local prototype and keeps the existing role picker solely within the local-dev adapter. OIDC/BFF is identified as configured/unconfigured according to the running app, not described as qualified production SSO.

### Staff/Admin portal

The staff shell uses the existing navy/blue/teal tokens, a light neutral content canvas, clear page headings, status chips, and compact account controls. The overview is task-focused; session and registry counts come from existing APIs. Technical workflows remain available through role-filtered navigation.

| Navigation item | Route | Roles from current guard | Existing data/action |
|---|---|---|---|
| Overview | `/workspace` | Any staff role | Accessible session count from `/api/v1/sessions` where allowed and model count from `/api/v1/models`; API errors remain visible |
| Recordings | `/recordings` | researcher, clinician, system admin | `/api/v1/sessions`; create, inspect, upload, finalize, assignments |
| Recording quality | `/signal-quality` | researcher, clinician, system admin | `/api/v1/sessions/{id}/quality`, quality-check mutation |
| Analysis & reports | `/inference-runs`, `/event-analysis` | researcher, clinician, system admin | Runs, events and timeline under `/api/v1/sessions/{id}/runs` |
| Simulator | `/simulator` | researcher | Existing `/api/v1/sessions/{id}/simulator/playbacks` controls/windows |
| People & access | `/patients` | researcher, clinician, system admin | Tenant-scoped `/api/v1/patients`; links and consent functions as guarded |
| Model registry | `/research` | researcher, clinician, ML operator, system admin | Read-only `/api/v1/models`; no training or artifact mutation |
| Security & audit | `/admin` | system admin only | `/api/v1/admin/**`, `/api/v1/audit-logs`, guarded by current contracts |
| Account | `/settings` | authenticated roles | `/api/v1/auth/me`; tenant context only where appropriate |
| Gateway diagnostics | `/gateway-access` | authenticated staff roles | Existing protected model-registry diagnostic query |

All existing direct-route guards remain or are strengthened to match their current `RequireRole` policies. Route visibility is not treated as authorization.

### User / Patient portal

The participant shell uses plain language, large touch targets, a small navigation set, and recording-centered summaries. It consumes only `/api/v1/patient/consent`, `/api/v1/patient/summary`, `/api/v1/patient/summary/sessions/{sessionId}`, and consent withdrawal. It does not call staff session endpoints.

| Navigation item | Route/section | Current capability |
|---|---|---|
| Home | `/patient-portal` | Consent-aware personal summary and recent status |
| My recordings | patient portal section | Sanitized sessions returned by patient summary API |
| My reports | patient portal section | Sanitized reports and simplified labels derived from actual lifecycle/job states |
| Add recording | patient portal section | Honest unavailable state: patient upload API is not present; direct user to study support |
| My account | `/settings` | Session-provided display name/status; technical staff profile details are not shown |

Use plain language for recording and summary status. Keep the sanitized numeric event rate labeled as research output and preserve a clear non-clinical notice. Do not diagnose, recommend treatment, or reinterpret abstention as a medical outcome.

## 3. Shared Design System

- Extend the existing CSS variables with navy/blue/teal brand, surface, text, border, status, focus, and theme tokens; add no component library.
- Desktop: persistent sidebar and sticky context header. At tablet/mobile widths the sidebar becomes an accessible dialog/drawer; content and tables reflow or scroll within labeled regions.
- Keep light theme as default and support a per-page-session dark theme through the existing `data-theme="dark"` tokens; do not persist the preference in browser storage.
- Use visible focus indicators, keyboard-operable controls, semantic headings/landmarks, labels and descriptions, minimum 44px touch targets for primary mobile controls, and reduced-motion support.
- Every data page preserves loading, error, empty, retry, and unavailable states. Status colors are accompanied by text labels.

## 4. API and Role Mapping

| Capability | API(s) | Role boundary found in backend/frontend |
|---|---|---|
| Identity | `POST /dev-auth/token` (local only), OIDC BFF, `GET /api/v1/auth/me`, `POST /api/v1/auth/logout` | Local dev restricted by profile; backend returns account roles; no frontend role elevation |
| Recording intake | `GET/POST /api/v1/sessions`, detail/stream/upload/finalize | list: researcher/clinician/admin; create/upload/finalize: session-owner guard / researcher |
| Quality and analysis | session quality, runs, events, timeline routes | session-read guard; mutations require session modification access |
| Simulation | session simulator playback routes | researcher workspace UI; backend session modification guard |
| Registry | `GET /api/v1/models` | authenticated, read-only |
| People and governance | `/api/v1/patients`, `/api/v1/admin/**` | tenant-scoped patient routes; `/admin/**` system admin |
| Audit | `GET /api/v1/audit-logs` | system admin |
| Patient summary/consent | `/api/v1/patient/**` | patient only; summary is consent/link gated; withdrawal is supported |
| Gateway health | `GET /actuator/health` | public health endpoint; report only its actual response |
| Operational metrics | `/actuator/metrics/**` | system admin only; no patient display; do not infer separate simulator/inference service health |

No backend API, authentication configuration, database contract, model, or migration changes are in UX1 scope.

## 5. Migration Plan

1. Keep existing API hooks, route guards, page workflows, and role checks as the compatibility layer.
2. Add the public portal chooser and separate role-neutral login routes.
3. Introduce staff and patient route groups and role-filtered navigation without removing old technical route capabilities.
4. Redesign shared layout, status, page-heading, notice, and empty-state presentation.
5. Simplify patient copy only where sanitized API semantics remain unchanged; move raw identifiers and technical details behind disclosure or remove them from the primary participant view.
6. Add route/auth/a11y/regression coverage; qualify viewports at 1440, 1024, 768 and 375 CSS pixels.

## 6. Acceptance Targets

- WCAG 2.2 AA-oriented contrast, focus, keyboard, labeling, and reflow checks; axe automated checks plus manual keyboard review.
- Role-aware route tests for all five backend roles and direct unauthorized navigation.
- Existing recording, upload, SQE, inference, timeline, simulator, governance, and patient-consent tests remain green.
- No fabricated operational statistics, patient records, upload completion, or medical claims.
- Desktop and mobile screenshots are captured for both entry choices/portals after implementation. Screenshots must be from the actual Advanced UI, not generated mockups.
