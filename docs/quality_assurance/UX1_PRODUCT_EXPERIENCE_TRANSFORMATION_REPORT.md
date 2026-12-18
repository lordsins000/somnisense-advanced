# UX1 Product Experience Transformation Report

**Branch:** `ux1/product-experience-redesign`
**Base:** `runtime/r7-repeatable-demo` at `bbe542c098d7e1a25ee9f285c30899a81da602bb`
**Scope:** frontend product experience, documentation, and frontend verification only.

## Delivered

- Added a public portal chooser with separate staff and participant sign-in journeys. A selected portal does not assign roles; post-login routing uses backend-authenticated roles.
- Replaced the architecture-led overview with a task-focused staff workspace. Session and model counts come from existing APIs and show unavailable/error states when requests fail.
- Added role-filtered navigation while retaining the existing route guards. Direct URLs remain protected by `ProtectedRoute` and `RequireRole`.
- Reworked the participant portal into Home, My recordings, My reports, Add a recording, and My account sections. Existing patient-only consent, summary, detail, and withdrawal APIs remain in use. Upload is clearly unavailable because the backend has no participant upload endpoint.
- Simplified participant-facing summary and consent wording, removed internal IDs and tenant details from primary views, retained research-only notices, and added a participant-friendly account view.
- Added a theme toggle using existing theme tokens. Theme state is not written to browser storage.
- Kept backend contracts, migrations, inference, simulator APIs, and auth adapter semantics unchanged.
- Added the design and API/role mapping in [UX1 specification](../ux/UX1_PRODUCT_EXPERIENCE_SPECIFICATION.md).

## Browser evidence

Captured real rendered Advanced UI screens with local Chrome at 1440 x 1000 and 390 x 844. The evidence covers the chooser and both sign-in portals. These are signed-out views; authenticated dashboards are not represented because the local backend auth/API service was not running during capture.

| Screen | Desktop | Mobile |
|---|---|---|
| Portal chooser | ![Portal chooser desktop](ux1-screenshots/portal-choice-desktop.png) | ![Portal chooser mobile](ux1-screenshots/portal-choice-mobile.png) |
| Staff sign-in | ![Staff sign-in desktop](ux1-screenshots/staff-login-desktop.png) | ![Staff sign-in mobile](ux1-screenshots/staff-login-mobile.png) |
| Participant sign-in | ![Participant sign-in desktop](ux1-screenshots/participant-login-desktop.png) | ![Participant sign-in mobile](ux1-screenshots/participant-login-mobile.png) |

## Verification

| Check | Result |
|---|---|
| `npm ci` | PASS; lockfile install completed, audit reported 0 vulnerabilities |
| `npm run typecheck` | PASS |
| `npm run lint` | PASS |
| `npm test` | PASS; 18 test files, 103 tests |
| `npm run build` | PASS |
| Chromium desktop/mobile rendering | PASS for portal chooser and both sign-in pages; all six screenshots have zero horizontal document overflow at 390px and 1440px |
| Live backend/OIDC integration | NOT RUN; local backend/auth service was unavailable |

### Test run results

The full frontend test suite passed: **18 files, 103 tests**. TypeScript, ESLint, and production build also passed. The suite emits jsdom notices that `HTMLCanvasElement.getContext()` is not implemented because the optional canvas package is not installed; these notices do not fail the tests.

After temporary Playwright screenshot capture, Windows returned `EPERM` while npm tried to replace a native CSS module in the ignored `node_modules` directory. I moved that generated directory aside, reinstalled from the unchanged lockfile (`npm ci`, 0 reported vulnerabilities), reran all checks in the UX1 worktree, and removed the temporary cache. The project manifests and lockfile were not changed.

## Limitations

- The OIDC/BFF route is wired through the existing adapter but is not production-qualified by this UX-only work.
- The screenshots show signed-out portal entry and sign-in screens, not authenticated dashboards.
- No backend, migration, security-policy, model, simulator, or deployment changes were made.

## Git boundary

This work is confined to the dedicated UX1 worktree and branch. No push or merge was performed. The primary checkout, Basic reference branch, R7 baseline, and other worktrees were left untouched.
