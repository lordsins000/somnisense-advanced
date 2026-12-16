import { StrictMode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import axe from 'axe-core';
import { createMemoryRouter, RouterProvider } from 'react-router';
import type {
  AuditLogResponse,
  ModelVersionResponse,
  ReviewerAssignmentResponse,
  SessionResponse,
  SomnisenseRole,
  UserAccountResponse,
} from '@/types/api';
import { createAppRoutes } from '@/app/routes';
import { createAppQueryClient } from '@/lib/query';

const SESSION_ID = '11111111-1111-1111-1111-111111111111';
const PATIENT_ID = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa';

function extractUrl(input: RequestInfo | URL): string {
  if (typeof input === 'string') return input;
  if (input instanceof URL) return input.toString();
  return input.url;
}

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

function createUnsignedJwt(subject: string, roles: readonly SomnisenseRole[]): string {
  const header = btoa(JSON.stringify({ alg: 'HS256', typ: 'JWT' }));
  const now = Math.floor(Date.now() / 1000);
  const payload = btoa(
    JSON.stringify({
      sub: subject,
      roles,
      iss: 'somnisense-local-dev',
      iat: now,
      exp: now + 3600,
    }),
  );
  return `${header}.${payload}.sig`;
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
  const subjectInput = within(dialog).getByLabelText(/Subject/i);
  await user.clear(subjectInput);
  await user.type(subjectInput, subject);

  for (const role of roles) {
    const checkbox = within(dialog).getByRole('checkbox', { name: new RegExp(role, 'i') });
    if (!(checkbox as HTMLInputElement).checked) {
      await user.click(checkbox);
    }
  }
  await user.click(within(dialog).getByRole('button', { name: 'Mint Local Token' }));
  await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

  return { ...utils, user, router };
}

function makeModel(overrides: Partial<ModelVersionResponse> = {}): ModelVersionResponse {
  return {
    modelVersionId: '22222222-2222-2222-2222-222222222222',
    modelTag: 'P6B_Hardened6B_DualPath_PlattCal_v1',
    architecture: 'CausalCNN1D + DualPathBoundaryFusion',
    calibrationKind: 'platt',
    bundleSha256: '8c4b01697e95153748f55a6fc8c93f3fb1b5f14b391fb24a76343fa11eda7358',
    calibratorSha256: '30c8c8a2d3e16862e33d9e3729097e08c47bf70242481c8e56aca9e29fa7fd34',
    activeForResearch: true,
    createdAt: '2026-12-01T10:00:00Z',
    ...overrides,
  };
}

function makeAuditLog(overrides: Partial<AuditLogResponse> = {}): AuditLogResponse {
  return {
    auditId: 101,
    actorSubject: 'admin.local',
    actorRole: 'system_admin',
    actionType: 'AUDIT_LOG_QUERY',
    targetResource: 'system:audit_logs',
    requestId: '33333333-3333-3333-3333-333333333333',
    outcome: 'ALLOW',
    occurredAt: '2026-12-08T10:00:00Z',
    ...overrides,
  };
}

function makeSession(ownerSubject = 'researcher.owner'): SessionResponse {
  return {
    sessionId: SESSION_ID,
    patientId: PATIENT_ID,
    patientPseudonym: 'ADV_SIM_9101',
    cohortOrigin: 'SYNTHETIC_SIM',
    ownerSubject,
    lifecycleStatus: 'READY',
    syncContract: 'CONTRACT_A_RETROSPECTIVE',
    syncSlope: 1.0,
    syncInterceptS: 0.0,
    durationSeconds: 90,
    ingestedAt: '2026-12-01T10:00:00Z',
    finalizedAt: '2026-12-01T10:05:00Z',
    researchDisclaimer: 'NON-CLINICAL RESEARCH PROTOTYPE',
    streams: [],
  };
}

afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

describe('M2-D Governance Interfaces', () => {
  it('B1: renders read-only Research Model Registry from /api/v1/models with accessibility check', async () => {
    const model = makeModel();
    const { container } = await renderSignedInRoute(
      '/research',
      'researcher.1',
      ['researcher_analyst'],
      (input) => {
        const url = extractUrl(input);
        if (url === '/dev-auth/token') {
          return Promise.resolve(
            jsonResponse({
              accessToken: createUnsignedJwt('researcher.1', ['researcher_analyst']),
              tokenType: 'Bearer',
              expiresInSeconds: 3600,
            }),
          );
        }
        if (url === '/api/v1/models') {
          return Promise.resolve(jsonResponse([model]));
        }
        return Promise.resolve(jsonResponse({}, 404));
      },
    );

    expect(
      await screen.findByRole('heading', { level: 1, name: 'Research Model Registry' }),
    ).toBeInTheDocument();
    expect(await screen.findByText(model.modelTag)).toBeInTheDocument();
    expect(screen.getByText(model.bundleSha256)).toBeInTheDocument();
    expect(screen.getByText(model.calibratorSha256 as string)).toBeInTheDocument();
    expect(screen.getByText(/Model replacement, retraining, recalibration/i)).toBeInTheDocument();
    expect(screen.queryByText(/SOMNISENSE_ADVANCED_DATA/i)).not.toBeInTheDocument();

    const results = await axe.run(container);
    expect(results.violations).toHaveLength(0);
  });

  it('B2 / M4: allows non-admin profile inspection on /settings, blocks /admin, and hides admin navigation', async () => {
    const nonAdminFetch = vi.fn((input: RequestInfo | URL) => {
      const url = extractUrl(input);
      if (url === '/dev-auth/token') {
        return Promise.resolve(
          jsonResponse({
            accessToken: createUnsignedJwt('researcher.1', ['researcher_analyst']),
            tokenType: 'Bearer',
            expiresInSeconds: 3600,
          }),
        );
      }
      return Promise.resolve(jsonResponse({}, 403));
    });
    await renderSignedInRoute(
      '/admin',
      'researcher.1',
      ['researcher_analyst'],
      nonAdminFetch,
    );
    expect(
      await screen.findByRole('heading', { level: 1, name: 'Role Access Restricted' }),
    ).toBeInTheDocument();
    const nav = screen.getByRole('navigation', { name: 'Primary workspace navigation' });
    expect(within(nav).queryByRole('link', { name: /Admin Governance/ })).not.toBeInTheDocument();
    expect(within(nav).getByRole('link', { name: /Settings/ })).toBeInTheDocument();
    expect(
      nonAdminFetch.mock.calls.some(([u]) => {
        const path = extractUrl(u);
        return path.includes('/api/v1/audit-logs') || path.includes('/api/v1/admin/');
      }),
    ).toBe(false);
  });

  it('M4: splits /settings cleanly for researcher profile and active X-Tenant-ID selection', async () => {
    const tenantHeaderCalls: string[] = [];
    const { user, container } = await renderSignedInRoute(
      '/settings',
      'researcher.1',
      ['researcher_analyst'],
      (input, init) => {
        const url = extractUrl(input);
        if (url === '/dev-auth/token') {
          return Promise.resolve(
            jsonResponse({
              accessToken: createUnsignedJwt('researcher.1', ['researcher_analyst']),
              tokenType: 'Bearer',
              expiresInSeconds: 3600,
            }),
          );
        }
        if (url === '/api/v1/auth/me') {
          const hdrs = new Headers(init?.headers);
          if (hdrs.get('X-Tenant-ID')) {
            tenantHeaderCalls.push(hdrs.get('X-Tenant-ID') as string);
          }
          return Promise.resolve(
            jsonResponse({
              userId: '44444444-4444-4444-4444-444444444444',
              oidcIssuer: 'somnisense-local-dev',
              oidcSubject: 'researcher.1',
              displayName: 'researcher.1',
              accountStatus: 'ACTIVE',
              platformRoles: [],
              tenantMemberships: [
                {
                  membershipId: '55555555-5555-5555-5555-555555555555',
                  tenantId: '00000000-0000-4000-8000-000000000001',
                  tenantSlug: 'default_research_tenant',
                  userId: '44444444-4444-4444-4444-444444444444',
                  tenantRole: 'researcher_analyst',
                  membershipStatus: 'ACTIVE',
                  createdAt: '2026-12-08T10:00:00Z',
                },
              ],
              activatedAt: '2026-12-08T10:00:00Z',
              suspendedAt: null,
              createdAt: '2026-12-08T10:00:00Z',
            }),
          );
        }
        return Promise.resolve(jsonResponse({}, 404));
      },
    );

    expect(
      await screen.findByRole('heading', { level: 1, name: /User Profile & Workspace Context/i }),
    ).toBeInTheDocument();
    expect(await screen.findByText('default_research_tenant')).toBeInTheDocument();
    expect(screen.queryByRole('link', { name: /Open Admin Governance Dashboard/i })).not.toBeInTheDocument();

    const tenantSelect = screen.getByLabelText('Member Tenant Switcher');
    await user.selectOptions(tenantSelect, '00000000-0000-4000-8000-000000000001');
    await waitFor(() => {
      expect(tenantHeaderCalls).toContain('00000000-0000-4000-8000-000000000001');
    });

    const results = await axe.run(container);
    expect(results.violations).toHaveLength(0);
  });

  it('M4: supports /admin user pre-provisioning, status activation, tenant binding, reviewer oversight & filtered /audit-logs', async () => {
    const requestedAuditUrls: string[] = [];
    const seenTenantHeadersForAssignments: (string | null)[] = [];
    let targetAccountStatus: 'PENDING_ACTIVATION' | 'ACTIVE' | 'SUSPENDED' = 'PENDING_ACTIVATION';
    const preprovUserId = '66666666-6666-6666-6666-666666666666';
    const tenantId = '00000000-0000-4000-8000-000000000001';
    let provisioned = false;

    const { user, container } = await renderSignedInRoute(
      '/admin',
      'admin.1',
      ['system_admin'],
      (input, init) => {
        const url = extractUrl(input);
        const method = init?.method ?? 'GET';
        const hdrs = new Headers(init?.headers);

        if (url === '/dev-auth/token') {
          return Promise.resolve(
            jsonResponse({
              accessToken: createUnsignedJwt('admin.1', ['system_admin']),
              tokenType: 'Bearer',
              expiresInSeconds: 3600,
            }),
          );
        }
        if (url === '/api/v1/admin/tenants' && method === 'GET') {
          return Promise.resolve(
            jsonResponse([
              {
                tenantId,
                tenantSlug: 'default_research_tenant',
                displayName: 'Default Research Tenant',
                tenantStatus: 'ACTIVE',
                createdAt: '2026-12-08T10:00:00Z',
              },
            ]),
          );
        }
        if (url === '/api/v1/admin/users' && method === 'GET') {
          const list: UserAccountResponse[] = [
            {
              userId: '77777777-7777-7777-7777-777777777777',
              oidcIssuer: 'somnisense-local-dev',
              oidcSubject: 'admin.1',
              displayName: 'admin.1',
              accountStatus: 'ACTIVE',
              activatedAt: '2026-12-08T10:00:00Z',
              suspendedAt: null,
              createdAt: '2026-12-08T10:00:00Z',
            },
          ];
          if (provisioned) {
            list.push({
              userId: preprovUserId,
              oidcIssuer: 'https://idp.example/realms/somnisense',
              oidcSubject: 'new.researcher',
              displayName: 'New Researcher',
              accountStatus: targetAccountStatus,
              activatedAt: targetAccountStatus === 'ACTIVE' ? '2026-12-10T10:00:00Z' : null,
              suspendedAt: null,
              createdAt: '2026-12-10T09:55:00Z',
            });
          }
          return Promise.resolve(jsonResponse(list));
        }
        if (url === '/api/v1/admin/users' && method === 'POST') {
          provisioned = true;
          return Promise.resolve(
            jsonResponse(
              {
                userId: preprovUserId,
                oidcIssuer: 'https://idp.example/realms/somnisense',
                oidcSubject: 'new.researcher',
                displayName: 'New Researcher',
                accountStatus: 'PENDING_ACTIVATION',
                platformRoles: [],
                tenantMemberships: [],
                activatedAt: null,
                suspendedAt: null,
                createdAt: '2026-12-10T09:55:00Z',
              },
              201,
            ),
          );
        }
        if (url.startsWith('/api/v1/admin/users/') && url.endsWith('/status') && method === 'PATCH') {
          targetAccountStatus = 'ACTIVE';
          return Promise.resolve(
            jsonResponse({
              userId: preprovUserId,
              oidcIssuer: 'https://idp.example/realms/somnisense',
              oidcSubject: 'new.researcher',
              displayName: 'New Researcher',
              accountStatus: 'ACTIVE',
              activatedAt: '2026-12-10T10:00:00Z',
              suspendedAt: null,
              createdAt: '2026-12-10T09:55:00Z',
            }),
          );
        }
        if (url.startsWith('/api/v1/admin/users/')) {
          const isPreprov = url.includes(preprovUserId);
          return Promise.resolve(
            jsonResponse({
              userId: isPreprov ? preprovUserId : '77777777-7777-7777-7777-777777777777',
              oidcIssuer: isPreprov ? 'https://idp.example/realms/somnisense' : 'somnisense-local-dev',
              oidcSubject: isPreprov ? 'new.researcher' : 'admin.1',
              displayName: isPreprov ? 'New Researcher' : 'admin.1',
              accountStatus: isPreprov ? targetAccountStatus : 'ACTIVE',
              platformRoles: isPreprov ? [] : ['system_admin'],
              tenantMemberships: [],
              activatedAt: '2026-12-08T10:00:00Z',
              suspendedAt: null,
              createdAt: '2026-12-08T10:00:00Z',
            }),
          );
        }
        if (url === '/api/v1/admin/assignments') {
          const activeTenant = hdrs.get('X-Tenant-ID');
          seenTenantHeadersForAssignments.push(activeTenant);
          return Promise.resolve(
            jsonResponse(
              activeTenant
                ? [
                    {
                      assignmentId: '88888888-8888-8888-8888-888888888888',
                      sessionId: SESSION_ID,
                      patientPseudonym: 'ADV_SIM_9101',
                      ownerSubject: 'researcher.f3',
                      reviewerSubject: 'clinician.1',
                      assignedAt: '2026-12-10T10:00:00Z',
                    },
                  ]
                : [],
            ),
          );
        }
        if (url.startsWith('/api/v1/audit-logs')) {
          requestedAuditUrls.push(url);
          return Promise.resolve(jsonResponse([makeAuditLog()]));
        }
        return Promise.resolve(jsonResponse({}, 404));
      },
    );

    expect(
      await screen.findByRole('heading', { level: 1, name: /Admin Governance & Audit Operations/i }),
    ).toBeInTheDocument();

    // 1. Pre-provision user and activate it
    await user.type(screen.getByLabelText('OIDC Issuer'), 'https://idp.example/realms/somnisense');
    await user.type(screen.getByLabelText('OIDC Subject'), 'new.researcher');
    await user.click(screen.getByRole('button', { name: 'Pre-Provision User' }));
    expect(
      await screen.findByText(/Pre-provisioned new\.researcher in PENDING_ACTIVATION state\./i),
    ).toBeInTheDocument();

    await user.click(await screen.findByRole('button', { name: 'Activate Account' }));
    expect(
      await screen.findByText(/Updated account status for new\.researcher to ACTIVE\./i),
    ).toBeInTheDocument();

    // 2. Tenants tab: bind X-Tenant-ID and check Reviewer Oversight tab sees active-tenant delegation
    await user.click(screen.getByRole('tab', { name: /Tenants/i }));
    await user.click(await screen.findByRole('button', { name: 'Bind Active Tenant' }));

    await user.click(screen.getByRole('tab', { name: /Reviewer Oversight/i }));
    expect(await screen.findByText('ADV_SIM_9101')).toBeInTheDocument();
    expect(seenTenantHeadersForAssignments).toContain(tenantId);

    // 3. Audit Logs tab: apply filters and verify zero delete controls
    await user.click(screen.getByRole('tab', { name: /Audit Logs/i }));
    expect(await screen.findByText('AUDIT_LOG_QUERY')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /delete/i })).not.toBeInTheDocument();

    await user.selectOptions(screen.getByLabelText('Fetch Limit'), '100');
    await user.selectOptions(screen.getByLabelText('Outcome'), 'DENY');
    await user.type(screen.getByLabelText('Action Contains'), 'USER');
    await user.click(screen.getByRole('button', { name: 'Apply Filters' }));

    await waitFor(() => {
      expect(
        requestedAuditUrls.some(
          (u) => u.includes('limit=100') && u.includes('outcome=DENY') && u.includes('actionType=USER'),
        ),
      ).toBe(true);
    });

    const results = await axe.run(container);
    expect(results.violations).toHaveLength(0);
  });

  it('M4: supports /settings admin view (manual X-Tenant-ID sync + axe) and /admin revocation, filtering & full-tab axe', async () => {
    const requestedAuditUrls: string[] = [];
    const seenTenantHeadersForAssignments: (string | null)[] = [];
    let targetAccountStatus: 'PENDING_ACTIVATION' | 'ACTIVE' | 'SUSPENDED' = 'PENDING_ACTIVATION';
    const preprovUserId = '66666666-6666-6666-6666-666666666666';
    const adminUserId = '77777777-7777-7777-7777-777777777777';
    const tenantId = '00000000-0000-4000-8000-000000000001';
    const suspendedTenantId = '99999999-0000-4000-8000-000000000099';
    let provisioned = false;
    let membershipRevoked = false;
    let delegationRevoked = false;
    let failNextProvision = false;

    const { user, container } = await renderSignedInRoute(
      '/settings',
      'admin.1',
      ['system_admin'],
      (input, init) => {
        const url = extractUrl(input);
        const method = init?.method ?? 'GET';
        const hdrs = new Headers(init?.headers);

        if (url === '/dev-auth/token') {
          return Promise.resolve(
            jsonResponse({
              accessToken: createUnsignedJwt('admin.1', ['system_admin']),
              tokenType: 'Bearer',
              expiresInSeconds: 3600,
            }),
          );
        }
        if (url === '/api/v1/auth/me') {
          return Promise.resolve(
            jsonResponse({
              userId: adminUserId,
              oidcIssuer: 'somnisense-local-dev',
              oidcSubject: 'admin.1',
              displayName: 'admin.1',
              accountStatus: 'ACTIVE',
              platformRoles: ['system_admin'],
              tenantMemberships: [
                {
                  membershipId: '55555555-5555-5555-5555-555555555555',
                  tenantId,
                  tenantSlug: 'default_research_tenant',
                  userId: adminUserId,
                  tenantRole: 'researcher_analyst',
                  membershipStatus: 'ACTIVE',
                  createdAt: '2026-12-08T10:00:00Z',
                },
              ],
              activatedAt: '2026-12-08T10:00:00Z',
              suspendedAt: null,
              createdAt: '2026-12-08T10:00:00Z',
            }),
          );
        }
        if (url === '/api/v1/admin/tenants' && method === 'GET') {
          return Promise.resolve(
            jsonResponse([
              {
                tenantId,
                tenantSlug: 'default_research_tenant',
                displayName: 'Default Research Tenant',
                tenantStatus: 'ACTIVE',
                createdAt: '2026-12-08T10:00:00Z',
              },
              {
                tenantId: suspendedTenantId,
                tenantSlug: 'suspended-lab',
                displayName: 'Suspended Lab',
                tenantStatus: 'SUSPENDED',
                createdAt: '2026-12-09T10:00:00Z',
              },
            ]),
          );
        }
        if (url === '/api/v1/admin/users' && method === 'GET') {
          const list: UserAccountResponse[] = [
            {
              userId: adminUserId,
              oidcIssuer: 'somnisense-local-dev',
              oidcSubject: 'admin.1',
              displayName: 'admin.1',
              accountStatus: 'ACTIVE',
              activatedAt: '2026-12-08T10:00:00Z',
              suspendedAt: null,
              createdAt: '2026-12-08T10:00:00Z',
            },
          ];
          if (provisioned) {
            list.push({
              userId: preprovUserId,
              oidcIssuer: 'https://idp.example/realms/somnisense',
              oidcSubject: 'new.researcher',
              displayName: 'New Researcher',
              accountStatus: targetAccountStatus,
              activatedAt: targetAccountStatus === 'ACTIVE' ? '2026-12-10T10:00:00Z' : null,
              suspendedAt: null,
              createdAt: '2026-12-10T09:55:00Z',
            });
          }
          return Promise.resolve(jsonResponse(list));
        }
        if (url === '/api/v1/admin/users' && method === 'POST') {
          if (failNextProvision) {
            failNextProvision = false;
            return Promise.resolve(
              jsonResponse(
                {
                  status: 409,
                  errorCode: 'USER_ALREADY_EXISTS',
                  title: 'USER_ALREADY_EXISTS',
                  detail: 'A user with this OIDC issuer and subject already exists.',
                },
                409,
              ),
            );
          }
          provisioned = true;
          return Promise.resolve(
            jsonResponse(
              {
                userId: preprovUserId,
                oidcIssuer: 'https://idp.example/realms/somnisense',
                oidcSubject: 'new.researcher',
                displayName: 'New Researcher',
                accountStatus: 'PENDING_ACTIVATION',
                platformRoles: [],
                tenantMemberships: [],
                activatedAt: null,
                suspendedAt: null,
                createdAt: '2026-12-10T09:55:00Z',
              },
              201,
            ),
          );
        }
        if (url.startsWith('/api/v1/admin/users/') && url.endsWith('/status') && method === 'PATCH') {
          targetAccountStatus = 'ACTIVE';
          return Promise.resolve(
            jsonResponse({
              userId: preprovUserId,
              oidcIssuer: 'https://idp.example/realms/somnisense',
              oidcSubject: 'new.researcher',
              displayName: 'New Researcher',
              accountStatus: 'ACTIVE',
              activatedAt: '2026-12-10T10:00:00Z',
              suspendedAt: null,
              createdAt: '2026-12-10T09:55:00Z',
            }),
          );
        }
        if (
          url ===
            `/api/v1/admin/tenants/${tenantId}/memberships/${preprovUserId}/researcher_analyst` &&
          method === 'DELETE'
        ) {
          membershipRevoked = true;
          return Promise.resolve(new Response(null, { status: 204 }));
        }
        if (url.startsWith('/api/v1/admin/users/')) {
          const isPreprov = url.includes(preprovUserId);
          return Promise.resolve(
            jsonResponse({
              userId: isPreprov ? preprovUserId : adminUserId,
              oidcIssuer: isPreprov ? 'https://idp.example/realms/somnisense' : 'somnisense-local-dev',
              oidcSubject: isPreprov ? 'new.researcher' : 'admin.1',
              displayName: isPreprov ? 'New Researcher' : 'admin.1',
              accountStatus: isPreprov ? targetAccountStatus : 'ACTIVE',
              platformRoles: isPreprov ? [] : ['system_admin'],
              tenantMemberships:
                isPreprov && !membershipRevoked
                  ? [
                      {
                        membershipId: '12121212-1212-1212-1212-121212121212',
                        tenantId,
                        tenantSlug: 'default_research_tenant',
                        userId: preprovUserId,
                        tenantRole: 'researcher_analyst',
                        membershipStatus: 'ACTIVE',
                        createdAt: '2026-12-10T10:00:00Z',
                      },
                    ]
                  : [],
              activatedAt: '2026-12-08T10:00:00Z',
              suspendedAt: null,
              createdAt: '2026-12-08T10:00:00Z',
            }),
          );
        }
        if (url === '/api/v1/admin/assignments') {
          const activeTenant = hdrs.get('X-Tenant-ID');
          seenTenantHeadersForAssignments.push(activeTenant);
          return Promise.resolve(
            jsonResponse(
              activeTenant && !delegationRevoked
                ? [
                    {
                      assignmentId: '88888888-8888-8888-8888-888888888888',
                      sessionId: SESSION_ID,
                      patientPseudonym: 'ADV_SIM_9101',
                      ownerSubject: 'researcher.f3',
                      reviewerSubject: 'clinician.1',
                      assignedAt: '2026-12-10T10:00:00Z',
                    },
                  ]
                : [],
            ),
          );
        }
        if (url === `/api/v1/sessions/${SESSION_ID}/assignments/clinician.1` && method === 'DELETE') {
          delegationRevoked = true;
          return Promise.resolve(new Response(null, { status: 204 }));
        }
        if (url.startsWith('/api/v1/audit-logs')) {
          requestedAuditUrls.push(url);
          return Promise.resolve(jsonResponse([makeAuditLog()]));
        }
        return Promise.resolve(jsonResponse({}, 404));
      },
    );

    // /settings as system_admin: sync manualTenantInput via Member Tenant Switcher + axe
    expect(
      await screen.findByRole('heading', { level: 1, name: /User Profile & Workspace Context/i }),
    ).toBeInTheDocument();
    const adminDashLink = await screen.findByRole('link', {
      name: /Open Admin Governance Dashboard/i,
    });
    await user.selectOptions(screen.getByLabelText('Member Tenant Switcher'), tenantId);
    expect(screen.getByLabelText(/Bind Explicit Tenant UUID/i)).toHaveValue(tenantId);
    expect((await axe.run(container)).violations).toHaveLength(0);

    await user.click(adminDashLink);
    expect(
      await screen.findByRole('heading', { level: 1, name: /Admin Governance & Audit Operations/i }),
    ).toBeInTheDocument();

    // 1. Users & Roles tab: pre-provision, activate, verify suspended tenant disabled, revoke membership, directory filter & error clear, axe
    expect(await screen.findByText(/Suspended tenants are disabled/i)).toBeInTheDocument();
    expect(
      screen.getByRole('option', { name: /suspended-lab.*\[SUSPENDED\]/i }),
    ).toBeDisabled();

    await user.type(screen.getByLabelText('OIDC Issuer'), 'https://idp.example/realms/somnisense');
    await user.type(screen.getByLabelText('OIDC Subject'), 'new.researcher');
    await user.click(screen.getByRole('button', { name: 'Pre-Provision User' }));
    expect(
      await screen.findByText(/Pre-provisioned new\.researcher in PENDING_ACTIVATION state\./i),
    ).toBeInTheDocument();

    await user.click(await screen.findByRole('button', { name: 'Activate Account' }));
    expect(
      await screen.findByText(/Updated account status for new\.researcher to ACTIVE\./i),
    ).toBeInTheDocument();

    // Revoke membership button on selected user
    const membershipList = screen.getByRole('list', { name: 'User tenant memberships' });
    await user.click(within(membershipList).getByRole('button', { name: 'Revoke' }));
    await waitFor(() => {
      expect(membershipRevoked).toBe(true);
    });

    // Trigger error on duplicate pre-provision, then filter directory to non-existent user -> error clears and detail panel hides excluded user
    failNextProvision = true;
    await user.type(screen.getByLabelText('OIDC Issuer'), 'https://idp.example/realms/somnisense');
    await user.type(screen.getByLabelText('OIDC Subject'), 'dup.user');
    await user.click(screen.getByRole('button', { name: 'Pre-Provision User' }));
    expect(await screen.findByText(/already exists/i)).toBeInTheDocument();

    await user.type(screen.getByLabelText('Filter Directory'), 'no-such-account');
    expect(await screen.findByText('No matching user accounts')).toBeInTheDocument();
    expect(screen.getByText('Select a user account')).toBeInTheDocument();
    expect(screen.queryByText(/already exists/i)).not.toBeInTheDocument();
    await user.clear(screen.getByLabelText('Filter Directory'));
    expect((await axe.run(container)).violations).toHaveLength(0);

    // 2. Tenants tab: verify Bound X-Tenant-ID + axe
    await user.click(screen.getByRole('tab', { name: /Tenants/i }));
    expect(await screen.findByText('Bound X-Tenant-ID')).toBeInTheDocument();
    expect((await axe.run(container)).violations).toHaveLength(0);

    // 3. Reviewer Oversight tab: revoke delegation + axe
    await user.click(screen.getByRole('tab', { name: /Reviewer Oversight/i }));
    expect(await screen.findByText('ADV_SIM_9101')).toBeInTheDocument();
    expect(seenTenantHeadersForAssignments).toContain(tenantId);
    expect((await axe.run(container)).violations).toHaveLength(0);

    await user.click(screen.getByRole('button', { name: 'Revoke' }));
    expect(
      await screen.findByText(/Revoked reviewer clinician\.1 from session/i),
    ).toBeInTheDocument();
    expect(delegationRevoked).toBe(true);

    // 4. Audit Logs tab: apply filters + verify zero delete controls + axe
    await user.click(screen.getByRole('tab', { name: /Audit Logs/i }));
    expect(await screen.findByText('AUDIT_LOG_QUERY')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /delete/i })).not.toBeInTheDocument();

    await user.selectOptions(screen.getByLabelText('Fetch Limit'), '100');
    await user.selectOptions(screen.getByLabelText('Outcome'), 'DENY');
    await user.type(screen.getByLabelText('Action Contains'), 'USER');
    await user.click(screen.getByRole('button', { name: 'Apply Filters' }));

    await waitFor(() => {
      expect(
        requestedAuditUrls.some(
          (u) => u.includes('limit=100') && u.includes('outcome=DENY') && u.includes('actionType=USER'),
        ),
      ).toBe(true);
    });

    expect((await axe.run(container)).violations).toHaveLength(0);
  });

  it('B3: supports owner/admin reviewer assignment & revocation and hides controls from clinician_reviewer', async () => {
    const assignment: ReviewerAssignmentResponse = {
      assignmentId: '99999999-9999-9999-9999-999999999999',
      sessionId: SESSION_ID,
      reviewerSubject: 'clinician.1',
      assignedAt: '2026-12-08T10:15:00Z',
    };
    const { user } = await renderSignedInRoute(
      `/recordings/${SESSION_ID}`,
      'researcher.owner',
      ['researcher_analyst'],
      (input, init) => {
        const url = extractUrl(input);
        const method = init?.method ?? 'GET';
        if (url === '/dev-auth/token') {
          return Promise.resolve(
            jsonResponse({
              accessToken: createUnsignedJwt('researcher.owner', ['researcher_analyst']),
              tokenType: 'Bearer',
              expiresInSeconds: 3600,
            }),
          );
        }
        if (url === `/api/v1/sessions/${SESSION_ID}`) {
          return Promise.resolve(jsonResponse(makeSession('researcher.owner')));
        }
        if (url === `/api/v1/sessions/${SESSION_ID}/assignments` && method === 'PUT') {
          return Promise.resolve(jsonResponse(assignment));
        }
        if (url === `/api/v1/sessions/${SESSION_ID}/assignments/clinician.1` && method === 'DELETE') {
          return Promise.resolve(new Response(null, { status: 204 }));
        }
        return Promise.resolve(jsonResponse({}, 404));
      },
    );

    expect(await screen.findByText('Reviewer Assignments')).toBeInTheDocument();

    // Validation check on blank and dot-segment input
    await user.click(screen.getByRole('button', { name: 'Assign Reviewer' }));
    expect(await screen.findByText('Reviewer subject is required.')).toBeInTheDocument();

    const input = screen.getByLabelText('Reviewer Subject');
    await user.type(input, '..');
    await user.click(screen.getByRole('button', { name: 'Assign Reviewer' }));
    expect(
      await screen.findByText('Reviewer subject must not contain dot segments (. or ..).'),
    ).toBeInTheDocument();
    await user.clear(input);

    // Valid assignment
    await user.type(input, 'clinician.1');
    await user.click(screen.getByRole('button', { name: 'Assign Reviewer' }));
    expect(
      await screen.findByText('Assigned reviewer "clinician.1" to session.'),
    ).toBeInTheDocument();

    // Revoke confirmed assignment
    const list = screen.getByRole('list', { name: 'Confirmed reviewer assignments' });
    await user.click(within(list).getByRole('button', { name: 'Revoke' }));
    expect(
      await screen.findByText('Revoked reviewer "clinician.1" from session.'),
    ).toBeInTheDocument();
  });

  it('B3: hides reviewer assignment controls from clinician_reviewer', async () => {
    await renderSignedInRoute(
      `/recordings/${SESSION_ID}`,
      'clinician.1',
      ['clinician_reviewer'],
      (input) => {
        const url = extractUrl(input);
        if (url === '/dev-auth/token') {
          return Promise.resolve(
            jsonResponse({
              accessToken: createUnsignedJwt('clinician.1', ['clinician_reviewer']),
              tokenType: 'Bearer',
              expiresInSeconds: 3600,
            }),
          );
        }
        if (url === `/api/v1/sessions/${SESSION_ID}`) {
          return Promise.resolve(jsonResponse(makeSession('researcher.owner')));
        }
        return Promise.resolve(jsonResponse({}, 404));
      },
    );

    expect(
      await screen.findByText(/Reviewer assignment management is restricted/i),
    ).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Assign Reviewer' })).not.toBeInTheDocument();
  });

  it('C-03 & C-06: validates 128-255 reviewer subjects + URL encoding and enforces read-only ml_operator scope', async () => {
    const calledUrls: string[] = [];
    const { ApiClient } = await import('@/lib/api');
    const apiClient = new ApiClient({
      getAccessToken: () => 'header.payload.sig',
      isTokenExpired: () => false,
      onUnauthorized: vi.fn(),
    });

    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = extractUrl(input);
      calledUrls.push(url);
      if (url === '/dev-auth/token') {
        return Promise.resolve(
          jsonResponse({
            accessToken: createUnsignedJwt('ml.operator', ['ml_operator']),
            tokenType: 'Bearer',
            expiresInSeconds: 3600,
          }),
        );
      }
      if (url === '/api/v1/models') {
        return Promise.resolve(jsonResponse([makeModel()]));
      }
      return Promise.resolve(new Response(null, { status: 204 }));
    });

    try {
      // C-03: 128, 129, 255 accepted & encoded; blank and 256 rejected
      for (const subject of ['x'.repeat(128), 'y'.repeat(129), 'z'.repeat(255), 'rev+one@example.org']) {
        await expect(apiClient.revokeSessionReviewer(SESSION_ID, subject)).resolves.toBeUndefined();
      }
      expect(calledUrls).toContain(
        `/api/v1/sessions/${SESSION_ID}/assignments/${encodeURIComponent('rev+one@example.org')}`,
      );
      for (const badSubject of ['   ', 'q'.repeat(256)]) {
        let caught: unknown;
        try {
          await apiClient.revokeSessionReviewer(SESSION_ID, badSubject);
        } catch (err) {
          caught = err;
        }
        expect(caught).toMatchObject({
          code: 'INVALID_REVIEWER_SUBJECT',
        });
      }

      // C-06: ml_operator accesses read-only Research Registry without researcher/admin navigation links
      await renderSignedInRoute('/research', 'ml.operator', ['ml_operator'], fetchMock);
      expect(await screen.findByText('Research Model Registry')).toBeInTheDocument();
      expect(screen.getByText('P6B_Hardened6B_DualPath_PlattCal_v1')).toBeInTheDocument();
      expect(screen.queryByRole('link', { name: /Admin Governance/i })).not.toBeInTheDocument();
      expect(screen.queryByRole('link', { name: /Patient Registry/i })).not.toBeInTheDocument();
    } finally {
      fetchMock.mockRestore();
    }
  });

  it('C-03 UI: ReviewerAssignmentsCard accepts 255-char and + subjects while rejecting 256 chars', async () => {
    const user = userEvent.setup();
    const subject130 = 'r'.repeat(130);
    const subjectPlus = 'rev+one@example.org';
    const assignedPayloads: string[] = [];

    await renderSignedInRoute(
      `/recordings/${SESSION_ID}`,
      'researcher.owner',
      ['researcher_analyst'],
      (input, init) => {
        const url = extractUrl(input);
        const method = init?.method ?? 'GET';
        if (url === '/dev-auth/token') {
          return Promise.resolve(
            jsonResponse({
              accessToken: createUnsignedJwt('researcher.owner', ['researcher_analyst']),
              tokenType: 'Bearer',
              expiresInSeconds: 3600,
            }),
          );
        }
        if (url === `/api/v1/sessions/${SESSION_ID}`) {
          return Promise.resolve(jsonResponse(makeSession('researcher.owner')));
        }
        if (url === `/api/v1/sessions/${SESSION_ID}/assignments` && method === 'PUT') {
          const rawBody = typeof init?.body === 'string' ? init.body : '{}';
          const parsed = JSON.parse(rawBody) as { reviewerSubject: string };
          assignedPayloads.push(parsed.reviewerSubject);
          return Promise.resolve(
            jsonResponse({
              assignmentId: `11111111-1111-1111-1111-11111111119${assignedPayloads.length}`,
              sessionId: SESSION_ID,
              reviewerSubject: parsed.reviewerSubject,
              assignedAt: '2026-12-16T00:00:00Z',
            }),
          );
        }
        if (
          url ===
            `/api/v1/sessions/${SESSION_ID}/assignments/${encodeURIComponent(subjectPlus)}` &&
          method === 'DELETE'
        ) {
          return Promise.resolve(new Response(null, { status: 204 }));
        }
        return Promise.resolve(jsonResponse({}, 404));
      },
    );

    const input = await screen.findByLabelText('Reviewer Subject');
    await user.click(input);
    await user.paste('x'.repeat(256));
    await user.click(screen.getByRole('button', { name: 'Assign Reviewer' }));
    expect(
      await screen.findByText('Reviewer subject must be 255 characters or fewer.'),
    ).toBeInTheDocument();

    await user.clear(input);
    await user.click(input);
    await user.paste(subject130);
    await user.click(screen.getByRole('button', { name: 'Assign Reviewer' }));
    expect(await screen.findByText(`Assigned reviewer "${subject130}" to session.`)).toBeInTheDocument();

    await user.click(input);
    await user.paste(subjectPlus);
    await user.click(screen.getByRole('button', { name: 'Assign Reviewer' }));
    expect(await screen.findByText(`Assigned reviewer "${subjectPlus}" to session.`)).toBeInTheDocument();
    expect(assignedPayloads).toEqual([subject130, subjectPlus]);

    const list = screen.getByRole('list', { name: 'Confirmed reviewer assignments' });
    const revokeButtons = within(list).getAllByRole('button', { name: 'Revoke' });
    await user.click(revokeButtons[0]);
    expect(await screen.findByText(`Revoked reviewer "${subjectPlus}" from session.`)).toBeInTheDocument();
  });
});
