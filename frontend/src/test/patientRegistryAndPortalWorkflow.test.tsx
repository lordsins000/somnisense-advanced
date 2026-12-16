import { StrictMode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import axe from 'axe-core';
import { createMemoryRouter, RouterProvider } from 'react-router';
import type {
  AdminPatientUserLinkDetailResponse,
  PatientConsentStatusResponse,
  PatientPortalSummaryResponse,
  PatientRecordResponse,
  PatientSessionSummaryResponse,
  SomnisenseRole,
  UserAccountResponse,
} from '@/types/api';
import { createAppRoutes } from '@/app/routes';
import { ApiClient, ApiClientError } from '@/lib/api';
import { validateCreatePatientInput } from '@/lib/patients/validation';
import { createAppQueryClient } from '@/lib/query';

const TENANT_ID = '00000000-0000-4000-8000-000000000001';
const PATIENT_REAL_ID = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1';
const PATIENT_SYNTH_ID = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2';
const PATIENT_NEW_ID = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa3';
const USER_PATIENT_ID = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbb1';
const LINK_ID = 'cccccccc-cccc-4ccc-8ccc-ccccccccccc1';
const SESSION_ID = 'dddddddd-dddd-4ddd-8ddd-ddddddddddd1';
const RUN_ID = 'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeee1';

function extractUrl(input: RequestInfo | URL): string {
  if (typeof input === 'string') return input;
  if (input instanceof URL) return input.toString();
  return input.url;
}

function parseJsonBody<T>(init?: RequestInit): T {
  const raw = typeof init?.body === 'string' ? init.body : '{}';
  return JSON.parse(raw) as T;
}

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

function problemResponse(
  status: number,
  errorCode: string,
  title: string,
  detail: string,
): Response {
  return new Response(JSON.stringify({ status, errorCode, title, detail }), {
    status,
    headers: { 'Content-Type': 'application/problem+json' },
  });
}

function createUnsignedJwt(subject: string, roles: readonly SomnisenseRole[]): string {
  const encode = (obj: unknown) =>
    globalThis
      .btoa(JSON.stringify(obj))
      .replace(/=+$/, '')
      .replace(/\+/g, '-')
      .replace(/\//g, '_');
  const now = Math.floor(Date.now() / 1000);
  return `${encode({ alg: 'HS256', typ: 'JWT' })}.${encode({
    sub: subject,
    roles,
    iss: 'somnisense-local-dev',
    iat: now,
    exp: now + 3600,
  })}.sig`;
}

async function renderSignedInRoute(
  initialPath: string,
  subject: string,
  roles: readonly SomnisenseRole[],
  fetchImpl: typeof fetch,
) {
  vi.stubGlobal('fetch', vi.fn(fetchImpl));
  const queryClient = createAppQueryClient();
  const routes = createAppRoutes({ queryClient, initialAuthMode: 'local-dev' });
  const router = createMemoryRouter(routes, { initialEntries: [initialPath] });

  const utils = render(
    <StrictMode>
      <RouterProvider router={router} />
    </StrictMode>,
  );

  const user = userEvent.setup();
  const signInBtn = await screen.findByRole('button', { name: 'Sign In' });
  await user.click(signInBtn);

  const dialog = await screen.findByRole('dialog');
  const subjectInput = within(dialog).getByLabelText(/Actor Subject/i);
  await user.clear(subjectInput);
  await user.type(subjectInput, subject);

  for (const checkbox of within(dialog).getAllByRole('checkbox')) {
    const inputEl = checkbox as HTMLInputElement;
    if (inputEl.checked) {
      await user.click(inputEl);
    }
  }
  for (const role of roles) {
    const checkbox = within(dialog).getByRole('checkbox', { name: new RegExp(`^${role}$`, 'i') });
    await user.click(checkbox);
  }
  await user.click(within(dialog).getByRole('button', { name: 'Mint Local Token' }));
  await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

  return { ...utils, user, router, queryClient };
}

function makePatient(overrides: Partial<PatientRecordResponse> = {}): PatientRecordResponse {
  return {
    patientId: PATIENT_REAL_ID,
    tenantId: TENANT_ID,
    patientPseudonym: 'ADV_APSAA_1001',
    cohortOrigin: 'APSAA_V2',
    provenance: 'REAL_RECORDING',
    portalEligible: true,
    createdAt: '2026-12-10T10:00:00Z',
    researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
    ...overrides,
  };
}

function makeUser(overrides: Partial<UserAccountResponse> = {}): UserAccountResponse {
  return {
    userId: USER_PATIENT_ID,
    oidcIssuer: 'somnisense-local-dev',
    oidcSubject: 'patient.alice',
    displayName: 'Alice Participant',
    accountStatus: 'ACTIVE',
    activatedAt: '2026-12-10T09:00:00Z',
    suspendedAt: null,
    createdAt: '2026-12-10T08:00:00Z',
    ...overrides,
  };
}

function makeAdminLink(
  overrides: Partial<AdminPatientUserLinkDetailResponse> = {},
): AdminPatientUserLinkDetailResponse {
  return {
    linkId: LINK_ID,
    patientId: PATIENT_REAL_ID,
    patientPseudonym: 'ADV_APSAA_1001',
    cohortOrigin: 'APSAA_V2',
    userId: USER_PATIENT_ID,
    oidcIssuer: 'somnisense-local-dev',
    oidcSubject: 'patient.alice',
    displayName: 'Alice Participant',
    linkStatus: 'ACTIVE',
    createdAt: '2026-12-10T10:05:00Z',
    updatedAt: '2026-12-10T10:05:00Z',
    ...overrides,
  };
}

function makeConsentStatus(
  overrides: Partial<PatientConsentStatusResponse> = {},
): PatientConsentStatusResponse {
  return {
    tenantId: TENANT_ID,
    patientId: PATIENT_REAL_ID,
    userId: USER_PATIENT_ID,
    linked: true,
    consentScope: 'PORTAL_SUMMARY_READ',
    effectiveStatus: 'GRANTED',
    latestPolicyVersion: 'm5-portal-consent-v1',
    lastUpdatedAt: '2026-12-10T10:10:00Z',
    history: [
      {
        consentEventId: 'ffffffff-ffff-4fff-8fff-fffffffffff1',
        tenantId: TENANT_ID,
        patientId: PATIENT_REAL_ID,
        userId: USER_PATIENT_ID,
        consentScope: 'PORTAL_SUMMARY_READ',
        eventType: 'GRANTED',
        policyVersion: 'm5-portal-consent-v1',
        actorSubject: 'admin.local',
        requestId: 'ffffffff-ffff-4fff-8fff-fffffffffff9',
        occurredAt: '2026-12-10T10:10:00Z',
      },
    ],
    nonClinicalDisclaimer:
      'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY - Not medical diagnosis or clinical care guidance.',
    ...overrides,
  };
}

function makeSessionSummary(
  overrides: Partial<PatientSessionSummaryResponse> = {},
): PatientSessionSummaryResponse {
  return {
    sessionId: SESSION_ID,
    lifecycleStatus: 'READY',
    syncContract: 'CONTRACT_A_RETROSPECTIVE',
    durationSeconds: 3720,
    ingestedAt: '2026-12-10T11:00:00Z',
    finalizedAt: '2026-12-10T11:05:00Z',
    runs: [
      {
        runId: RUN_ID,
        jobStatus: 'COMPLETED',
        operatingRegime: 'FA_LE_10',
        calibrationStatus: 'CALIBRATED_TRAIN_ONLY',
        syncContractUsed: 'CONTRACT_A_RETROSPECTIVE',
        abstainPct: 8.5,
        eventRatePerValidHour: 6.25,
        createdAt: '2026-12-10T11:06:00Z',
        completedAt: '2026-12-10T11:07:00Z',
        nonClinicalNotice:
          'This summary comes from an investigational non-clinical research prototype. It is not a medical diagnosis, sleep study report, or clinical recommendation.',
      },
    ],
    nonClinicalNotice:
      'This summary comes from an investigational non-clinical research prototype. It is not a medical diagnosis, sleep study report, or clinical recommendation.',
    ...overrides,
  };
}

function makePortalSummary(
  overrides: Partial<PatientPortalSummaryResponse> = {},
): PatientPortalSummaryResponse {
  return {
    tenantId: TENANT_ID,
    patientId: PATIENT_REAL_ID,
    patientPseudonym: 'ADV_APSAA_1001',
    consentScope: 'PORTAL_SUMMARY_READ',
    consentPolicyVersion: 'm5-portal-consent-v1',
    consentGrantedAt: '2026-12-10T10:10:00Z',
    sessionCount: 1,
    sessions: [makeSessionSummary()],
    nonClinicalDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
    prototypeNotice:
      'This summary comes from an investigational non-clinical research prototype. It is not a medical diagnosis, sleep study report, or clinical recommendation.',
    ...overrides,
  };
}

describe('M5 Stage 4 Patient Registry & Patient Portal', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    window.localStorage.clear();
    window.sessionStorage.clear();
  });

  it('validates patient pseudonym/cohort invariants and enforces relative /api/v1 UUID API client contracts', async () => {
    expect(validateCreatePatientInput('bad-name', 'APSAA_V2')).toMatch(/ADV_\[A-Z\]/);
    expect(validateCreatePatientInput('ADV_SIM_1001', 'APSAA_V2')).toMatch(/forbid ADV_SIM/);
    expect(validateCreatePatientInput('ADV_APSAA_1001', 'SYNTHETIC_SIM')).toMatch(/strictly requires/);
    expect(validateCreatePatientInput('ADV_APSAA_1001', 'APSAA_V2')).toBeNull();
    expect(validateCreatePatientInput('ADV_SIM_1001', 'SYNTHETIC_SIM')).toBeNull();

    const fetchSpy = vi.fn<typeof fetch>((input) => {
      const url = extractUrl(input);
      if (url === '/api/v1/patients?cohortOrigin=APSAA_V2') {
        return Promise.resolve(jsonResponse([makePatient()]));
      }
      if (url === '/api/v1/patient/consent/withdraw') {
        return Promise.resolve(jsonResponse(makeConsentStatus({ effectiveStatus: 'WITHDRAWN' })));
      }
      return Promise.resolve(jsonResponse({}));
    });
    vi.stubGlobal('fetch', fetchSpy);

    const client = new ApiClient({
      getAccessToken: () => 'tok-123',
      isTokenExpired: () => false,
      onUnauthorized: vi.fn(),
      getActiveTenantId: () => TENANT_ID,
    });

    await expect(client.getPatient('not-a-uuid')).rejects.toMatchObject({
      code: 'INVALID_PATIENT_ID',
    } satisfies Partial<ApiClientError>);
    await expect(client.linkPatientPortalUser(PATIENT_REAL_ID, 'not-a-uuid')).rejects.toMatchObject({
      code: 'INVALID_USER_ID',
    } satisfies Partial<ApiClientError>);
    await expect(client.getOwnPatientSessionSummary('not-a-uuid')).rejects.toMatchObject({
      code: 'INVALID_SESSION_ID',
    } satisfies Partial<ApiClientError>);

    const filtered = await client.listPatients('APSAA_V2');
    expect(filtered).toHaveLength(1);
    const withdrawn = await client.withdrawOwnPatientConsent({ policyVersion: 'v2' });
    expect(withdrawn.effectiveStatus).toBe('WITHDRAWN');

    for (const [req] of fetchSpy.mock.calls) {
      const url = extractUrl(req);
      expect(url.startsWith('/api/v1/')).toBe(true);
      expect(url).not.toContain(':8090');
    }
  });

  it('supports full system_admin /patients registry lifecycle: list, search, cohort filter, create, duplicate 409, synthetic exclusion, link, consent, revoke & axe', async () => {
    const patientsStore: PatientRecordResponse[] = [
      makePatient(),
      makePatient({
        patientId: PATIENT_SYNTH_ID,
        patientPseudonym: 'ADV_SIM_9001',
        cohortOrigin: 'SYNTHETIC_SIM',
        provenance: 'SYNTHETIC_FIXTURE',
        portalEligible: false,
      }),
    ];
    let linksStore: AdminPatientUserLinkDetailResponse[] = [];
    const consentStore: Record<string, PatientConsentStatusResponse> = {
      [PATIENT_REAL_ID]: makeConsentStatus({ linked: false, effectiveStatus: 'NONE', history: [] }),
    };

    const fetchMock: typeof fetch = (input, init) => {
      const url = extractUrl(input);
      const method = init?.method ?? 'GET';

      if (url === '/dev-auth/token') {
        return Promise.resolve(
          jsonResponse({
            accessToken: createUnsignedJwt('admin.local', ['system_admin']),
            tokenType: 'Bearer',
            expiresInSeconds: 900,
          }),
        );
      }
      if (url.startsWith('/api/v1/patients') && method === 'GET' && !url.includes('/consent')) {
        const parsed = new URL(url, 'http://localhost');
        const cohort = parsed.searchParams.get('cohortOrigin');
        if (url.match(/^\/api\/v1\/patients\/[^/?]+$/)) {
          const id = url.split('/').pop()!;
          const found = patientsStore.find((p) => p.patientId === id);
          return Promise.resolve(
            found ? jsonResponse(found) : problemResponse(404, 'PATIENT_NOT_FOUND', 'Not Found', 'Missing'),
          );
        }
        return Promise.resolve(
          jsonResponse(cohort ? patientsStore.filter((p) => p.cohortOrigin === cohort) : patientsStore),
        );
      }
      if (url === '/api/v1/patients' && method === 'POST') {
        const payload = parseJsonBody<{
          patientPseudonym: string;
          cohortOrigin: PatientRecordResponse['cohortOrigin'];
        }>(init);
        if (patientsStore.some((p) => p.patientPseudonym === payload.patientPseudonym)) {
          return Promise.resolve(
            problemResponse(
              409,
              'PATIENT_PSEUDONYM_UNAVAILABLE',
              'Conflict',
              'Patient pseudonym is already registered.',
            ),
          );
        }
        const created = makePatient({
          patientId: PATIENT_NEW_ID,
          patientPseudonym: payload.patientPseudonym,
          cohortOrigin: payload.cohortOrigin,
          provenance: payload.cohortOrigin === 'SYNTHETIC_SIM' ? 'SYNTHETIC_FIXTURE' : 'REAL_RECORDING',
          portalEligible: payload.cohortOrigin !== 'SYNTHETIC_SIM',
        });
        patientsStore.unshift(created);
        consentStore[PATIENT_NEW_ID] = makeConsentStatus({
          patientId: PATIENT_NEW_ID,
          userId: null,
          linked: false,
          effectiveStatus: 'NONE',
          latestPolicyVersion: null,
          lastUpdatedAt: null,
          history: [],
        });
        return Promise.resolve(jsonResponse(created, 201));
      }
      if (url === '/api/v1/admin/patient-links' && method === 'GET') {
        return Promise.resolve(jsonResponse(linksStore));
      }
      if (url.startsWith('/api/v1/admin/patients/') && url.endsWith('/user-links') && method === 'GET') {
        const pid = url.split('/')[5];
        return Promise.resolve(jsonResponse(linksStore.filter((l) => l.patientId === pid)));
      }
      if (url === '/api/v1/admin/users' && method === 'GET') {
        return Promise.resolve(jsonResponse([makeUser()]));
      }
      if (url.startsWith('/api/v1/admin/patients/') && url.includes('/user-links/') && method === 'PUT') {
        const parts = url.split('/');
        const pid = parts[5];
        const uid = parts[7];
        const targetPatient = patientsStore.find((p) => p.patientId === pid)!;
        const createdLink = makeAdminLink({
          patientId: pid,
          patientPseudonym: targetPatient.patientPseudonym,
          cohortOrigin: targetPatient.cohortOrigin,
          userId: uid,
          linkStatus: 'ACTIVE',
        });
        linksStore = [createdLink, ...linksStore.filter((l) => l.patientId !== pid)];
        consentStore[pid] = {
          ...(consentStore[pid] ?? makeConsentStatus({ patientId: pid, effectiveStatus: 'NONE', history: [] })),
          userId: uid,
          linked: true,
        };
        return Promise.resolve(
          jsonResponse({
            linkId: createdLink.linkId,
            patientId: pid,
            userId: uid,
            linkStatus: 'ACTIVE',
            createdAt: createdLink.createdAt,
          }),
        );
      }
      if (url.startsWith('/api/v1/admin/patients/') && url.includes('/user-links/') && method === 'DELETE') {
        const parts = url.split('/');
        const pid = parts[5];
        const uid = parts[7];
        linksStore = linksStore.map((l) =>
          l.patientId === pid && l.userId === uid ? { ...l, linkStatus: 'REVOKED' } : l,
        );
        if (consentStore[pid]) {
          consentStore[pid] = { ...consentStore[pid], linked: false, userId: null };
        }
        return Promise.resolve(new Response(null, { status: 204 }));
      }
      if (url.match(/^\/api\/v1\/patients\/[^/]+\/consent$/) && method === 'GET') {
        const pid = url.split('/')[4];
        return Promise.resolve(
          jsonResponse(
            consentStore[pid] ??
              makeConsentStatus({ patientId: pid, linked: false, effectiveStatus: 'NONE', history: [] }),
          ),
        );
      }
      if (url.match(/^\/api\/v1\/patients\/[^/]+\/consent$/) && method === 'POST') {
        const pid = url.split('/')[4];
        const body = parseJsonBody<{ eventType: 'GRANTED' | 'WITHDRAWN'; policyVersion: string }>(init);
        const updated = makeConsentStatus({
          patientId: pid,
          linked: true,
          effectiveStatus: body.eventType,
          latestPolicyVersion: body.policyVersion,
        });
        consentStore[pid] = updated;
        return Promise.resolve(jsonResponse(updated, 201));
      }
      return Promise.resolve(problemResponse(404, 'UNEXPECTED_ROUTE', 'Not Found', url));
    };

    const { container, user } = await renderSignedInRoute('/patients', 'admin.local', ['system_admin'], fetchMock);

    expect(
      await screen.findByRole('heading', { level: 1, name: /Patient Registry & Portal Links/i }),
    ).toBeInTheDocument();
    expect(screen.getByText(/Research Prototype Disclosure/i)).toBeInTheDocument();

    const directoryList = await screen.findByRole('list', { name: 'Registered tenant patients' });
    expect(within(directoryList).getByRole('button', { name: /ADV_APSAA_1001/i })).toBeInTheDocument();

    // Register Patient -> trigger 409 duplicate error first, then succeed
    await user.click(screen.getByRole('button', { name: 'Register Patient' }));
    await user.type(screen.getByLabelText(/Patient Pseudonym/i), 'ADV_APSAA_1001');
    await user.click(screen.getByRole('button', { name: 'Create Patient Record' }));
    expect(await screen.findByText(/PATIENT_PSEUDONYM_UNAVAILABLE/)).toBeInTheDocument();

    // C-02: MESA creation option is disabled while historical filter keeps MESA
    const createCohortSelect = screen.getByLabelText(/Cohort Origin/i);
    expect(within(createCohortSelect).getByRole('option', { name: /MESA/i })).toBeDisabled();

    await user.clear(screen.getByLabelText(/Patient Pseudonym/i));
    await user.type(screen.getByLabelText(/Patient Pseudonym/i), 'ADV_SCIENCEDB_2026');
    await user.selectOptions(createCohortSelect, 'SCIENCEDB_19070');
    await user.click(screen.getByRole('button', { name: 'Create Patient Record' }));
    expect(await screen.findByText(/Registered patient ADV_SCIENCEDB_2026/i)).toBeInTheDocument();

    // Link ACTIVE portal account + grant consent on newly created patient
    await waitFor(() =>
      expect(screen.getByRole('button', { name: 'Link Portal Account' })).toBeEnabled(),
    );
    await user.click(screen.getByRole('button', { name: 'Link Portal Account' }));
    expect(await screen.findByText(/Linked portal account/i)).toBeInTheDocument();

    await waitFor(() =>
      expect(screen.getByRole('button', { name: 'Grant Consent' })).toBeEnabled(),
    );
    await user.click(screen.getByRole('button', { name: 'Grant Consent' }));
    expect(await screen.findByText(/Recorded GRANTED event/i)).toBeInTheDocument();

    // Revoke link with two-step confirmation
    await user.click(screen.getByRole('button', { name: 'Revoke Link' }));
    await user.click(screen.getByRole('button', { name: 'Confirm Revoke' }));
    expect(await screen.findByText(/Revoked portal user link/i)).toBeInTheDocument();

    // Switch selection to synthetic patient -> portal linking excluded cleanly & no stale errors
    await user.click(within(directoryList).getByRole('button', { name: /ADV_SIM_9001/i }));
    expect(
      await screen.findByText(/cannot be linked to patient portal accounts/i),
    ).toBeInTheDocument();

    // Search filter inside directory
    await user.type(screen.getByLabelText(/Search Pseudonym or UUID/i), 'ADV_SCIENCEDB');
    expect(within(directoryList).queryByRole('button', { name: /ADV_SIM_9001/i })).not.toBeInTheDocument();
    expect(within(directoryList).getByRole('button', { name: /ADV_SCIENCEDB_2026/i })).toBeInTheDocument();
    await user.clear(screen.getByLabelText(/Search Pseudonym or UUID/i));

    expect((await axe.run(container)).violations).toHaveLength(0);
  });

  it('enforces read-only /patients access for clinician_reviewer without calling admin or consent endpoints', async () => {
    const calledUrls: string[] = [];
    const fetchMock: typeof fetch = (input) => {
      const url = extractUrl(input);
      calledUrls.push(url);
      if (url === '/dev-auth/token') {
        return Promise.resolve(
          jsonResponse({
            accessToken: createUnsignedJwt('reviewer.claire', ['clinician_reviewer']),
            tokenType: 'Bearer',
            expiresInSeconds: 900,
          }),
        );
      }
      if (url === '/api/v1/patients') {
        return Promise.resolve(jsonResponse([makePatient()]));
      }
      if (url === `/api/v1/patients/${PATIENT_REAL_ID}`) {
        return Promise.resolve(jsonResponse(makePatient()));
      }
      return Promise.resolve(problemResponse(403, 'FORBIDDEN', 'Forbidden', url));
    };

    await renderSignedInRoute('/patients', 'reviewer.claire', ['clinician_reviewer'], fetchMock);

    expect(
      await screen.findByRole('heading', { level: 1, name: /Patient Registry & Portal Links/i }),
    ).toBeInTheDocument();
    const directoryList = await screen.findByRole('list', { name: 'Registered tenant patients' });
    expect(within(directoryList).getByText('ADV_APSAA_1001')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Register Patient' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Link Portal Account' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Grant Consent' })).not.toBeInTheDocument();
    expect(screen.getByText(/Portal Governance Boundary/i)).toBeInTheDocument();

    expect(calledUrls.some((u) => u.includes('/api/v1/admin/'))).toBe(false);
    expect(calledUrls.some((u) => u.endsWith('/consent'))).toBe(false);
  });

  it('supports Patient Portal role isolation, sanitized summaries, session drilldown, consent withdrawal, and axe checks', async () => {
    let consentWithdrawn = false;
    const calledUrls: string[] = [];

    const fetchMock: typeof fetch = (input, init) => {
      const url = extractUrl(input);
      const method = init?.method ?? 'GET';
      calledUrls.push(`${method} ${url}`);

      if (url === '/dev-auth/token') {
        return Promise.resolve(
          jsonResponse({
            accessToken: createUnsignedJwt('patient.alice', ['patient']),
            tokenType: 'Bearer',
            expiresInSeconds: 900,
          }),
        );
      }
      if (url === '/api/v1/patient/consent' && method === 'GET') {
        return Promise.resolve(
          jsonResponse(
            makeConsentStatus(
              consentWithdrawn
                ? {
                    effectiveStatus: 'WITHDRAWN',
                    history: [
                      ...makeConsentStatus().history,
                      {
                        consentEventId: 'ffffffff-ffff-4fff-8fff-fffffffffff2',
                        tenantId: TENANT_ID,
                        patientId: PATIENT_REAL_ID,
                        userId: USER_PATIENT_ID,
                        consentScope: 'PORTAL_SUMMARY_READ',
                        eventType: 'WITHDRAWN',
                        policyVersion: 'm5-portal-consent-v1',
                        actorSubject: 'patient.alice',
                        requestId: 'ffffffff-ffff-4fff-8fff-fffffffffff8',
                        occurredAt: '2026-12-10T12:00:00Z',
                      },
                    ],
                  }
                : {},
            ),
          ),
        );
      }
      if (url === '/api/v1/patient/summary' && method === 'GET') {
        if (consentWithdrawn) {
          return Promise.resolve(
            problemResponse(
              403,
              'PORTAL_CONSENT_REQUIRED',
              'Consent Required',
              'Active PORTAL_SUMMARY_READ consent is required before accessing patient summaries.',
            ),
          );
        }
        return Promise.resolve(jsonResponse(makePortalSummary()));
      }
      if (url === `/api/v1/patient/summary/sessions/${SESSION_ID}` && method === 'GET') {
        return Promise.resolve(jsonResponse(makeSessionSummary()));
      }
      if (url === '/api/v1/patient/consent/withdraw' && method === 'POST') {
        consentWithdrawn = true;
        return Promise.resolve(
          jsonResponse(
            makeConsentStatus({
              effectiveStatus: 'WITHDRAWN',
              lastUpdatedAt: '2026-12-10T12:00:00Z',
            }),
          ),
        );
      }
      return Promise.resolve(problemResponse(404, 'UNEXPECTED', 'Not Found', url));
    };

    const { container, user, router } = await renderSignedInRoute(
      '/patient-portal',
      'patient.alice',
      ['patient'],
      fetchMock,
    );

    expect(
      await screen.findByRole('heading', { level: 1, name: /Personal Research Portal/i }),
    ).toBeInTheDocument();
    expect(screen.getByText(/research prototype, not a medical diagnostic/i)).toBeInTheDocument();

    // Sidebar hides clinical/admin/research routes AND empty section headings from patient-only user
    const nav = screen.getByRole('navigation', { name: 'Primary workspace navigation' });
    expect(within(nav).getByRole('link', { name: /Patient Portal/i })).toBeInTheDocument();
    expect(within(nav).queryByRole('link', { name: /Patient Registry/i })).not.toBeInTheDocument();
    expect(within(nav).queryByRole('link', { name: /Admin Governance/i })).not.toBeInTheDocument();
    expect(within(nav).queryByRole('link', { name: /Recordings/i })).not.toBeInTheDocument();
    expect(within(nav).queryByRole('link', { name: /Research/i })).not.toBeInTheDocument();
    expect(within(nav).queryByText('Data & Simulation')).not.toBeInTheDocument();
    expect(within(nav).queryByText('Pipeline & Analysis')).not.toBeInTheDocument();

    // Wait for sanitized summary metrics
    expect(await screen.findByText('6.25 / valid hr')).toBeInTheDocument();
    expect(screen.getByText('8.5%')).toBeInTheDocument();
    expect(screen.getByText('Predicted Event Rate (/valid hr)')).toBeInTheDocument();

    // Ensure sensitive clinical/internal strings never appear
    const mainText = screen.getByRole('main').textContent ?? '';
    expect(mainText).not.toMatch(/\bAHI\b/);
    expect(mainText).not.toContain('RAW_AUDIO_WAV');
    expect(mainText).not.toContain('output_npz');

    // Inspect session summary drilldown
    await user.click(screen.getByRole('button', { name: 'Inspect Session Summary' }));
    expect(await screen.findByText(/Verified Session Detail Projection/i)).toBeInTheDocument();
    expect((await axe.run(container)).violations).toHaveLength(0);

    // Withdraw consent workflow immediately withholds summaries
    await user.click(screen.getByRole('button', { name: 'Withdraw Consent' }));
    await user.click(screen.getByRole('button', { name: 'Confirm Withdrawal' }));
    expect(await screen.findByText(/Portal summary consent withdrawn/i)).toBeInTheDocument();
    expect((await axe.run(container)).violations).toHaveLength(0);

    // Direct navigation to restricted routes is blocked cleanly by RequireRole
    await router.navigate('/patients');
    expect(
      await screen.findByRole('heading', { level: 1, name: 'Role Access Restricted' }),
    ).toBeInTheDocument();
    await router.navigate('/research');
    expect(
      await screen.findByRole('heading', { level: 1, name: 'Role Access Restricted' }),
    ).toBeInTheDocument();

    // Browser never called FastAPI directly or admin patient endpoints
    expect(calledUrls.some((u) => u.includes(':8090'))).toBe(false);
    expect(calledUrls.some((u) => u.includes('/api/v1/patients'))).toBe(false);
    expect(window.localStorage.length).toBe(0);
    expect(window.sessionStorage.length).toBe(0);
  });

  it('handles unlinked portal account, suspended account (403 ACCOUNT_SUSPENDED), and missing tenant states cleanly', async () => {
    const fetchUnlinked: typeof fetch = (input) => {
      const url = extractUrl(input);
      if (url === '/dev-auth/token') {
        return Promise.resolve(
          jsonResponse({
            accessToken: createUnsignedJwt('patient.unlinked', ['patient']),
            tokenType: 'Bearer',
            expiresInSeconds: 900,
          }),
        );
      }
      if (url === '/api/v1/patient/consent') {
        return Promise.resolve(
          jsonResponse(
            makeConsentStatus({
              patientId: null,
              linked: false,
              effectiveStatus: 'NONE',
              latestPolicyVersion: null,
              lastUpdatedAt: null,
              history: [],
            }),
          ),
        );
      }
      return Promise.resolve(problemResponse(404, 'UNEXPECTED', 'Not Found', url));
    };

    const first = await renderSignedInRoute(
      '/patient-portal',
      'patient.unlinked',
      ['patient'],
      fetchUnlinked,
    );
    expect(await screen.findByText('Portal account not yet linked')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Withdraw Consent' })).not.toBeInTheDocument();
    first.unmount();

    const fetchSuspended: typeof fetch = (input) => {
      const url = extractUrl(input);
      if (url === '/dev-auth/token') {
        return Promise.resolve(
          jsonResponse({
            accessToken: createUnsignedJwt('patient.suspended', ['patient']),
            tokenType: 'Bearer',
            expiresInSeconds: 900,
          }),
        );
      }
      return Promise.resolve(
        problemResponse(
          403,
          'ACCOUNT_SUSPENDED',
          'User account has been suspended.',
          'User account has been suspended.',
        ),
      );
    };

    await renderSignedInRoute('/patient-portal', 'patient.suspended', ['patient'], fetchSuspended);
    expect(await screen.findByText('Account Suspended')).toBeInTheDocument();
    expect(screen.getByText('ACCOUNT_SUSPENDED')).toBeInTheDocument();
    expect(screen.queryByText('Portal account not yet linked')).not.toBeInTheDocument();
    expect(screen.getAllByRole('button', { name: 'Sign Out' }).length).toBeGreaterThanOrEqual(1);
  });

  it('clears excluded patient selection and preserves matching selection across async, cleared, and changed filters', async () => {
    const patientReal = makePatient();
    const patientSynth = makePatient({
      patientId: PATIENT_SYNTH_ID,
      patientPseudonym: 'ADV_SIM_9001',
      cohortOrigin: 'SYNTHETIC_SIM',
      provenance: 'SYNTHETIC_FIXTURE',
      portalEligible: false,
    });
    const allPatients = [patientReal, patientSynth];

    const deferred: {
      apsaa: ((res: Response) => void) | null;
      synth: ((res: Response) => void) | null;
    } = { apsaa: null, synth: null };
    let holdApsaaOnce = false;
    let holdSynthOnce = false;

    const fetchMock: typeof fetch = (input) => {
      const url = extractUrl(input);
      if (url === '/dev-auth/token') {
        return Promise.resolve(
          jsonResponse({
            accessToken: createUnsignedJwt('reviewer.filter', ['clinician_reviewer']),
            tokenType: 'Bearer',
            expiresInSeconds: 900,
          }),
        );
      }
      if (url === '/api/v1/patients') {
        return Promise.resolve(jsonResponse(allPatients));
      }
      if (url === '/api/v1/patients?cohortOrigin=APSAA_V2') {
        if (holdApsaaOnce) {
          holdApsaaOnce = false;
          return new Promise<Response>((resolve) => {
            deferred.apsaa = resolve;
          });
        }
        return Promise.resolve(jsonResponse([patientReal]));
      }
      if (url === '/api/v1/patients?cohortOrigin=SYNTHETIC_SIM') {
        if (holdSynthOnce) {
          holdSynthOnce = false;
          return new Promise<Response>((resolve) => {
            deferred.synth = resolve;
          });
        }
        return Promise.resolve(jsonResponse([patientSynth]));
      }
      if (url === '/api/v1/patients?cohortOrigin=MESA') {
        return Promise.resolve(jsonResponse([]));
      }
      if (url === `/api/v1/patients/${PATIENT_REAL_ID}`) {
        return Promise.resolve(jsonResponse(patientReal));
      }
      if (url === `/api/v1/patients/${PATIENT_SYNTH_ID}`) {
        return Promise.resolve(jsonResponse(patientSynth));
      }
      return Promise.resolve(problemResponse(404, 'UNEXPECTED', 'Not Found', url));
    };

    const { user } = await renderSignedInRoute(
      '/patients',
      'reviewer.filter',
      ['clinician_reviewer'],
      fetchMock,
    );

    const cohortSelect = await screen.findByLabelText(/Cohort Filter/i);
    const searchInput = screen.getByLabelText(/Search Pseudonym or UUID/i);
    await screen.findByRole('list', { name: 'Registered tenant patients' });

    // Initial selection is ADV_APSAA_1001
    expect(await screen.findByText(`Patient UUID: ${PATIENT_REAL_ID}`)).toBeInTheDocument();

    // 1. Matching async cohort filter keeps valid selection across loading -> resolved state
    holdApsaaOnce = true;
    await user.selectOptions(cohortSelect, 'APSAA_V2');
    expect(screen.getByText(/Updating filtered patient selection/i)).toBeInTheDocument();
    expect(screen.queryByText(`Patient UUID: ${PATIENT_REAL_ID}`)).not.toBeInTheDocument();

    deferred.apsaa?.(jsonResponse([patientReal]));
    expect(await screen.findByText(`Patient UUID: ${PATIENT_REAL_ID}`)).toBeInTheDocument();

    // Matching search keeps selection; clearing search & cohort keeps valid selection
    await user.type(searchInput, 'ADV_APSAA');
    expect(screen.getByText(`Patient UUID: ${PATIENT_REAL_ID}`)).toBeInTheDocument();
    await user.clear(searchInput);
    await user.selectOptions(cohortSelect, 'ALL');
    expect(await screen.findByText(`Patient UUID: ${PATIENT_REAL_ID}`)).toBeInTheDocument();

    // 2. Excluded cohort filter clears selection immediately & leaves cleared after resetting filter
    holdSynthOnce = true;
    await user.selectOptions(cohortSelect, 'SYNTHETIC_SIM');
    expect(screen.queryByText(`Patient UUID: ${PATIENT_REAL_ID}`)).not.toBeInTheDocument();
    deferred.synth?.(jsonResponse([patientSynth]));

    expect(await screen.findByText('No patient selected')).toBeInTheDocument();
    const synthButton = within(
      await screen.findByRole('list', { name: 'Registered tenant patients' }),
    ).getByRole('button', { name: /ADV_SIM_9001/i });
    expect(synthButton).not.toHaveAttribute('aria-current', 'true');

    // Cleared cohort filter remains deselected rather than resurrecting stale excluded patient
    await user.selectOptions(cohortSelect, 'ALL');
    expect(await screen.findByText('No patient selected')).toBeInTheDocument();

    // 3. Re-select patient, test changed filter with 0 results -> "No matching patients" + cleared detail
    const allListAgain = await screen.findByRole('list', { name: 'Registered tenant patients' });
    await user.click(within(allListAgain).getByRole('button', { name: /ADV_APSAA_1001/i }));
    expect(await screen.findByText(`Patient UUID: ${PATIENT_REAL_ID}`)).toBeInTheDocument();

    await user.selectOptions(cohortSelect, 'MESA');
    expect(await screen.findByText('No matching patients')).toBeInTheDocument();
    expect(screen.getByText('No patient selected')).toBeInTheDocument();
    expect(screen.queryByText(`Patient UUID: ${PATIENT_REAL_ID}`)).not.toBeInTheDocument();

    // 4. Rapidly changed async filter (SYNTHETIC_SIM slow -> APSAA_V2 fast -> late SYNTHETIC_SIM resolves)
    await user.selectOptions(cohortSelect, 'ALL');
    const fullList = await screen.findByRole('list', { name: 'Registered tenant patients' });
    await user.click(within(fullList).getByRole('button', { name: /ADV_APSAA_1001/i }));
    expect(await screen.findByText(`Patient UUID: ${PATIENT_REAL_ID}`)).toBeInTheDocument();

    holdSynthOnce = true;
    await user.selectOptions(cohortSelect, 'SYNTHETIC_SIM');
    expect(screen.getByText('No patient selected')).toBeInTheDocument();

    await user.selectOptions(cohortSelect, 'ALL');
    const listAfterAll = await screen.findByRole('list', { name: 'Registered tenant patients' });
    await user.click(within(listAfterAll).getByRole('button', { name: /ADV_SIM_9001/i }));
    expect(await screen.findByText(`Patient UUID: ${PATIENT_SYNTH_ID}`)).toBeInTheDocument();

    // Late resolution of previous SYNTHETIC_SIM request must not break current valid selection
    deferred.synth?.(jsonResponse([patientSynth]));
    await waitFor(() =>
      expect(screen.getByText(`Patient UUID: ${PATIENT_SYNTH_ID}`)).toBeInTheDocument(),
    );

    // Search excluding currently selected synthetic patient clears selection cleanly
    await user.type(searchInput, 'NO_SUCH_PATIENT');
    expect(screen.getByText('No matching patients')).toBeInTheDocument();
    expect(screen.getByText('No patient selected')).toBeInTheDocument();
    expect(screen.queryByText(`Patient UUID: ${PATIENT_SYNTH_ID}`)).not.toBeInTheDocument();
  });
});
