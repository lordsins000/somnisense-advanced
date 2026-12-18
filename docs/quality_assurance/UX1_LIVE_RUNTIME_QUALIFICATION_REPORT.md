# UX1-R Live Runtime Qualification Report

**Date:** 2026-12-18
**Current verdict:** **PASS** (the dated remediation and retest below supersede the initial hold).
**Initial pre-fix verdict:** **HOLD**
**Repository:** `lordsins000/somnisense-advanced`
**Worktree:** `C:\Users\LORD\Downloads\Advanced_Minor\SOMNISENSE_ADVANCED_UX1_WT`
**Branch / HEAD:** `ux1/product-experience-redesign` / `448a23e1f354e4bb55f3eccdf942396c53d338be`

## Scope and baseline

Pre-test Git status was clean. The expected UX1 commits were present:

- `ad2a7fe` staff portal entry and workspace
- `dac2221` participant portal
- `448a23e` UX specification and browser evidence

The test used the existing local development authentication flow and Chromium 1255 through Playwright. All created identities and the one recording session were synthetic and lived only in the disposable R7 database. No source, workflow, migration, model, or runtime-control files were changed. This report is the only worktree addition.

## Runtime qualification

| Tier | Result | Evidence |
|---|---|---|
| Frontend / Vite | **PASS** | `127.0.0.1:5173`, entry and proxy health UP |
| Spring Boot | **PASS** | `127.0.0.1:8081`, health and readiness UP |
| Inference | **PASS** | `127.0.0.1:8090`, health UP; CUDA on NVIDIA GeForce RTX 5050 Laptop GPU; torch `2.11.0+cu128` |
| Simulator | **PASS** | `127.0.0.1:8091`, health UP |
| PostgreSQL | **PASS** | PostgreSQL 19 at dynamic port `32769`; V1-V14 applied; `23/23` FORCE RLS tables verified |
| Model bundle | **PASS** | `P6B_Hardened6B_DualPath_PlattCal_v1`; 27 artifacts verified |

Startup warned of 2.97 GiB free physical RAM against the 3.5 GiB preferred threshold. No user application was terminated, and the requested inference completed. An existing Vite PID from prior UX1 browser work initially held the project lock; after its executable identity was checked, that process was stopped and the documented R7 startup succeeded.

## Portal and authorization results

| Test | Result | Observation |
|---|---|---|
| Public portal chooser and both entry links | **PASS** | Staff and participant choices are distinct; both login routes render |
| Local-dev staff authentication | **PASS** | Backend-issued tokens successfully opened the workspace for all four roles |
| `system_admin` navigation and routes | **PASS** | Admin Governance available; researcher-only Simulator route restricted |
| `researcher_analyst` navigation and routes | **PASS** | Recording, Simulator, analysis, registry and settings routes available; Admin Governance restricted |
| `clinician_reviewer` navigation and routes | **PASS** | Recording, analysis, registry and settings available; Simulator and Admin Governance restricted |
| `ml_operator` navigation and routes | **PASS** | Workspace, Research and Settings only; all other tested staff routes restricted |
| Admin API role boundary | **PASS** | `GET /api/v1/admin/users`: 200 for `system_admin`, 403 for the other staff roles |
| Audit authorization | **PASS** | `GET /api/v1/audit-logs`: 200 for `system_admin`, 403 for other staff roles |
| Full reload of protected route without in-memory auth | **PASS** | Returned to the sign-in flow; direct route navigation did not bypass auth |
| Participant login and routing | **PASS** | `patient` role routed to `/patient-portal`; patient-only navigation rendered |
| Participant isolation and notices | **PASS** | No staff navigation or internal IDs displayed in the participant UI; non-clinical notice remained visible |
| Unlinked participant empty state | **PASS** | Consent returned 200 as not active/unlinked; summary returned 403 and the UI clearly explained that the account is not linked |
| Participant staff endpoint boundary | **PASS** | `GET /api/v1/sessions` returned 403 |
| Participant upload state | **PASS** | Portal clearly states participant uploads are not available and directs the user to the study team |

No fake patient link or patient record was created. Linked participant summaries therefore remain **BLOCKED / NOT ASSESSED** by design.

## Functional regression using the application APIs

| Workflow | Result | Observation |
|---|---|---|
| Synthetic session creation | **PASS** | Supported `POST /api/v1/sessions` created a `SYNTHETIC_SIM` session |
| WAV and SpO2 CSV uploads | **PASS** | Both supported stream types were accepted; SHA-256 verification succeeded |
| Session finalization and detail | **PASS** | Finalized lifecycle reached `READY`; both assets were present and checksum-verified |
| SQE v1.0.1 | **PASS** | Assessment persisted with schema `phase6b_qc_24_v1` |
| Frozen model inference | **PASS** | `P6B_Hardened6B_DualPath_PlattCal_v1` completed and produced a hashed output artifact; no retry was activated |
| Event and timeline APIs | **PASS** | Both returned 200; the normal synthetic fixture produced zero predicted events, and the timeline carried the research disclaimer |
| Simulator playback | **PASS** | Playback initialized with WAV and SpO2; a 10-second window returned 40,000 audio frames and 10 SpO2 rows; play/pause succeeded; temporary playback was deleted |
| Recording, quality, simulator, inference and event screens | **PASS** | Each rendered in the browser with the synthetic fixture available |

The initial test harness used an invalid pause transition while playback was still `READY` and returned 409. It was corrected to play then pause; both controls then returned 200. This was a test-harness correction, not an application failure.

## Responsive and accessibility results

| View / behavior | Result | Observation |
|---|---|---|
| Public chooser at 1440, 1024, 768, 390 and 375px | **PASS** | No horizontal overflow |
| Staff authenticated shell at 1440px | **PASS** | No horizontal overflow |
| Staff authenticated shell at 1024px | **FAIL** | Document width 1166px |
| Staff authenticated shell at 768px | **FAIL** | Document width 910px |
| Staff authenticated shell at 390px | **FAIL** | Document width 512px; pointer target at the navigation button center is the theme button |
| Staff authenticated shell at 375px | **FAIL** | Document width 512px; pointer target at the navigation button center is the theme button |
| Default `researcher.local` subject retest | **FAIL** | Confirmed the staff-header overflow and mobile hit-target issue are not caused only by the longer synthetic QA subject |
| Participant portal at all five requested widths | **PASS** | No horizontal overflow |
| Staff login and sign-in dialog at 390/375px | **PASS** | No horizontal overflow; dialog fits the viewport |
| Drawer via keyboard; Escape, route navigation and desktop resize close | **PASS** | Drawer opened with Enter; each close behavior worked |
| Visible keyboard focus | **PASS** | 2px solid focus outline observed on a role checkbox |
| Reduced-motion preference | **PASS** | `prefers-reduced-motion: reduce` was respected |
| Automated axe checks | **PASS** | Zero reported violations across chooser, login, staff workspaces, participant tabs and mobile drawer |
| Manual contrast / full WCAG conformance | **NOT RUN** | Axe reported one incomplete color-contrast review; no full WCAG 2.2 AA claim is made |

### Defect UX1R-01 — authenticated staff header overflows and blocks the mobile navigation button

**Severity:** High UX defect.
**Reproduction:** Sign in as `researcher.local` or another staff role, open `/recordings`, set the viewport to 390px, then try to click **Open navigation**.
**Actual:** The authenticated header overflows horizontally; its right-side session controls cover the center hit target of the navigation button. Playwright recorded the theme control as the hit target and a pointer-click interception. At 375px, 768px and 1024px the staff page also exceeds the viewport width.
**Expected:** The staff page fits the viewport and the navigation button remains independently pointer-accessible.
**Recommendation:** At narrow breakpoints collapse or truncate the nonessential session/status identity controls and reserve a non-overlapping header region for the menu button; keep the identity available through an accessible compact account control. No fix was applied during this qualification.

## Console and network observations

- No JavaScript page errors were recorded.
- One generic resource 404 console message occurred on the public entry page; the browser event did not surface a request path, so its source remains unresolved.
- 403 responses for restricted admin/audit routes and for the unlinked participant summary were expected authorization outcomes. Some in-flight list requests were aborted during route changes; these were navigation cancellations.
- Tokens and request headers were not written to evidence files. Browser test subjects were synthetic. The short disposable session reference in the workflow JSON was redacted.

## Evidence locations

Screenshots and sanitized result files are under:

`I:\SOMNISENSE_ADVANCED_DATA\runtime_validation\ux1_live_qualification\`

Evidence includes the portal chooser, login screens, all four role workspaces, participant home/recordings/reports/add/account screens, recording detail, SQE, simulator, inference and event screens, mobile recordings and open navigation, and participant mobile. JSON evidence files include `browser-results.json`, `role-matrix-final.json`, `workflow-results.json`, `responsive-results.json`, `responsive-default-subject.json`, `simulator-controls.json`, and `keyboard-focus.json`. R7 logs remain under `I:\SOMNISENSE_ADVANCED_DATA\runtime_r7\logs\`.

## Shutdown, protected invariants and final status

- The documented R7 stop control stopped only PID-verified R7 processes and removed only the disposable PostgreSQL 19 container on port 32769. Transient R7 secrets were cleaned; logs and evidence were preserved.
- Final runtime status: inactive. No listeners remained on 5173, 8090, 8091, 8081 or 32769.
- Docker Desktop remained running. Containers that were already present when Docker was started were left running and untouched.
- PostgreSQL ports 5434 and 5435 were not accessed. No public exposure occurred.
- SOMNISENSE Basic, M1 model/weights, SQE source, V1-V14 migration files, retry settings, MESA hold, ScienceDB 19070 and other worktrees were not modified. No V15 was created.
- No push or merge occurred; `main` was not changed. A0-A4 were not started. Real-data qualification remains **NOT ASSESSED / BLOCKED**.
- Maven, pytest, frontend build and full Vitest suites were **NOT RUN** in this live-runtime assignment.
- Final Git branch and HEAD remain `ux1/product-experience-redesign` / `448a23e1f354e4bb55f3eccdf942396c53d338be`. Final status is clean except for this requested untracked report: `?? docs/quality_assurance/UX1_LIVE_RUNTIME_QUALIFICATION_REPORT.md`.

**Historical conclusion before remediation:** The runtime and requested synthetic workflows qualified, but the authenticated staff header/mobile navigation defect prevented acceptance. The UX1R-01 remediation and full retest below resolve that hold.

## UX1R-01 remediation and final retest — 2026-12-18

### Root cause and correction

The original `TopHeader` placed the navigation and breadcrumb on one side of a persistent, non-shrinking group of theme, status, identity, tenant, role, and sign-out controls. The breadcrumb could not take the remaining width, so the authenticated header widened beyond the viewport. On phone widths, that persistent group covered the mobile navigation button's pointer target. The 1024px breakpoint intentionally uses the desktop sidebar; the mobile menu button is shown below it.

`TopHeader` now allows the left side and breadcrumb to shrink and clips only the breadcrumb title. At widths below 1440px it renders one compact group containing the theme button and an account disclosure. The account disclosure keeps session status, full identity, roles, active tenant, error, and sign-in/sign-out actions available. At 1440px and above, the existing desktop control layout remains in place; a long identity is constrained in the badge while its full value remains in the accessible text and title. The control group switches from `matchMedia`, so only one control set appears in the accessibility tree. The header and account controls retain their accessible names and focus styles.

The prior browser run also exposed the application's undeclared favicon request. A local SVG favicon is now declared in `frontend/index.html`, removing that 404 from the browser console.

### Before and after responsive results

Before remediation, the preserved measurements above showed staff document widths of 1166px at 1024px, 910px at 768px, and 512px at both 390px and 375px. The theme control was the hit target at the center of the mobile menu button. After remediation, the actual authenticated `researcher.local` workspace measured equal document and body widths at each viewport:

| Viewport | Before | After | Navigation and theme |
|---:|---|---|---|
| 1440px | PASS | **PASS — 1440 / 1440px** | Desktop sidebar; existing full header controls; theme toggled |
| 1024px | FAIL — 1166px | **PASS — 1024 / 1024px** | Desktop sidebar; compact account and independently operable theme |
| 768px | FAIL — 910px | **PASS — 768 / 768px** | Mobile menu visible; compact account and independently operable theme |
| 390px | FAIL — 512px | **PASS — 390 / 390px** | 36×36px menu button received pointer click; theme toggled |
| 375px | FAIL — 512px | **PASS — 375 / 375px** | 36×36px menu button received pointer click; theme toggled |

At 390px and 375px, `document.elementFromPoint()` at the menu button center returned its SVG child inside the button. Ordinary Playwright clicks opened the drawer without `force`; the visible close control, Escape key, and drawer route navigation each closed it. A touchscreen-style tap opened the drawer at 390px. The drawer screenshots show the actual open state at both widths. The account disclosure was expanded at each compact viewport; identity and assigned role remained readable and its panel stayed within the viewport. The theme was toggled in both directions at every tested staff viewport. At 1440px and 1024px, the existing desktop sidebar is the navigation control and the mobile menu button is not shown.

A second synthetic staff identity (`UX1R QA Reviewer With A Deliberately Long Display Name 2026-12-18`, `clinician_reviewer`) was tested at all five widths. Document and body width matched the viewport at every width, and the complete identity remained available through the compact account control where used.

### Role and portal regression

Live local-dev authentication confirmed role-filtered navigation and direct-route protection:

| Role | Navigation | Restricted direct routes | Admin users / audit APIs |
|---|---|---|---|
| `system_admin` | Expected admin, recordings, analysis, registry, research, and settings links | Simulator and patient portal denied | 200 / 200 |
| `researcher_analyst` | Expected simulator and research workspace links | Admin and patient portal denied | 403 / 403 |
| `clinician_reviewer` | Expected recording, analysis, registry, research, and settings links | Simulator, admin, and patient portal denied | 403 / 403 |
| `ml_operator` | Workspace, research, and settings only | All other tested staff and patient routes denied | 403 / 403 |
| `patient` | Patient portal only in the mobile drawer | Staff recordings route denied | Not applicable |

The participant dashboard remained usable without horizontal overflow at 1440, 1024, 768, 390, and 375px. Both `/admin/login` and `/user/login`, plus the public portal chooser, rendered without overflow at 390px. The required mobile participant dashboard and public chooser screenshots were captured.

### Frontend verification

- `npm run typecheck`: **PASS**.
- `npm run lint`: **PASS**.
- `npm test -- --reporter=dot`: **PASS**, 19 test files and 105 tests passed, 0 failed, 0 skipped. The run emitted 13 non-failing JSDOM warnings because `HTMLCanvasElement.getContext()` is not implemented without the optional canvas package.
- `npm run build`: **PASS**, Vite production build completed.
- Live browser errors: **0** console errors and **0** page errors after the favicon correction. Fifty requests were canceled while the qualification intentionally navigated between role routes; these were navigation cancellations, not failed server responses.

### Runtime, evidence, and invariants

The R7 loopback runtime completed startup and health checks: Spring Boot, inference, simulator, and Vite were UP; PostgreSQL 19 ran in its disposable container on dynamic port 32770; V1–V14 applied; all 23 expected tables retained `FORCE ROW LEVEL SECURITY`; and all 27 artifacts for `P6B_Hardened6B_DualPath_PlattCal_v1` verified. Inference detected the NVIDIA GeForce RTX 5050 Laptop GPU. No protected PostgreSQL port was accessed.

Ten screenshots and sanitized metrics are preserved under `I:\SOMNISENSE_ADVANCED_DATA\runtime_validation\ux1_live_qualification_final\`: staff dashboards at all five widths, the open navigation drawer at 390px and 375px, mobile theme state, participant dashboard at 390px, public portal chooser at 390px, and `ux1r01-final-qualification.json`. The JSON contains responsive dimensions, pointer hit-test results, role navigation and route denials, portal checks, and console/network observations; it contains no bearer token.

The documented stop control stopped only this R7 run's processes and removed only its labeled disposable PostgreSQL 19 container. The 5173, 8090, 8091, 8081, and 32770 listener checks were all clear afterward. The six pre-existing Docker containers remained running and untouched. No backend, migration, auth implementation, authorization policy, model artifact, simulator/inference implementation, runtime control, Basic project, or other worktree was modified. No push or merge occurred, and `main` was not changed.

### Final verdict

**PASS.** UX1R-01 no longer overflows at the required staff viewports; mobile pointer and touch navigation and the independent theme control passed; all four staff roles and the patient role retained their route boundaries; the participant portal remained responsive; the full frontend checks passed; and the live evidence is preserved. The 13 JSDOM canvas warnings and intentional in-flight navigation cancellations are recorded above.

**Final Git status after the three commits:** clean on `ux1/product-experience-redesign`; no push or merge occurred.
