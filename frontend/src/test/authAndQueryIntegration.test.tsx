import { describe, expect, it, vi } from 'vitest';
import { act, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient } from '@tanstack/react-query';
import { createMemoryRouter, MemoryRouter, RouterProvider } from 'react-router';
import { ApiClientError } from '@/lib/api';
import { createAppQueryClient, invalidateQueryKeys, queryKeys, shouldRetryQuery } from '@/lib/query';
import { createAppRoutes } from '@/app/routes';
import { RequireRole } from '@/components/auth';
import { AuthProvider, parseJwtSessionMetadata, useAuth } from '@/lib/auth';
import { QueryProvider } from '@/lib/query';

function RoleRestrictedHarness() {
  const { signInWithLocalDev } = useAuth();
  return (
    <div>
      <button
        type="button"
        onClick={() => void signInWithLocalDev({ subject: 'reviewer.jane', roles: ['clinician_reviewer'] })}
      >
        Trigger Sign In
      </button>
      <RequireRole allowedRoles={['ml_operator']}>
        <div>Operator Console</div>
      </RequireRole>
    </div>
  );
}

function createFakeJwt(subject: string, roles: readonly string[], ttlSeconds = 900): string {
  const header = btoa(JSON.stringify({ alg: 'HS256', typ: 'JWT' }))
    .replace(/\+/g, '-')
    .replace(/\//g, '_')
    .replace(/=+$/, '');
  const nowSec = Math.floor(Date.now() / 1000);
  const payload = btoa(
    JSON.stringify({
      iss: 'somnisense-local-dev',
      sub: subject,
      roles,
      iat: nowSec,
      exp: nowSec + ttlSeconds,
    }),
  )
    .replace(/\+/g, '-')
    .replace(/\//g, '_')
    .replace(/=+$/, '');
  return `${header}.${payload}.fakesig`;
}

describe('Authentication, TanStack Query cache hygiene, and authorization', () => {
  it('supports local-dev login, protects cached private data on logout and 401, and never uses localStorage', async () => {
    const user = userEvent.setup();
    const localSetItemSpy = vi.spyOn(Storage.prototype, 'setItem');
    const queryClient = createAppQueryClient();
    const jwt = createFakeJwt('researcher.alpha', ['researcher_analyst'], 900);
    let failNextModelsWith401 = false;

    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      if (url === '/dev-auth/token') {
        return Promise.resolve(
          new Response(
            JSON.stringify({ accessToken: jwt, tokenType: 'Bearer', expiresInSeconds: 900 }),
            { status: 200, headers: { 'Content-Type': 'application/json' } },
          ),
        );
      }
      if (url === '/api/v1/models') {
        if (failNextModelsWith401) {
          return Promise.resolve(
            new Response(
              JSON.stringify({ title: 'Authentication required', detail: 'Token expired', status: 401 }),
              { status: 401, headers: { 'Content-Type': 'application/problem+json' } },
            ),
          );
        }
        return Promise.resolve(
          new Response(
            JSON.stringify([
              {
                modelVersionId: '00000000-0000-0000-0000-000000000001',
                modelTag: 'P6B_Hardened6B_DualPath_PlattCal_v1',
                architecture: 'DualPathBoundaryFusion',
                calibrationKind: 'platt',
                bundleSha256: 'abc',
                calibratorSha256: 'def',
                activeForResearch: true,
                createdAt: '2026-12-05T00:00:00Z',
              },
            ]),
            { status: 200, headers: { 'Content-Type': 'application/json' } },
          ),
        );
      }
      return Promise.resolve(new Response('{}', { status: 404 }));
    });

    try {
      const routes = createAppRoutes({ queryClient, initialAuthMode: 'local-dev' });
      const router = createMemoryRouter(routes, { initialEntries: ['/'] });
      render(<RouterProvider router={router} />);

      expect(screen.getByText('No Active Auth Session')).toBeInTheDocument();

      // Open Sign In dialog
      await user.click(screen.getByRole('button', { name: 'Sign In' }));
      const dialog = await screen.findByRole('dialog');
      await user.clear(within(dialog).getByLabelText(/Actor Subject/));
      await user.type(within(dialog).getByLabelText(/Actor Subject/), 'researcher.alpha');
      await user.click(within(dialog).getByRole('button', { name: 'Mint Local Token' }));

      await waitFor(() => {
        expect(screen.getByText('researcher.alpha')).toBeInTheDocument();
      });
      expect(localSetItemSpy).not.toHaveBeenCalled();

      // Query protected /api/v1/models endpoint via Overview CTA
      await user.click(screen.getByRole('button', { name: 'Verify Protected API (/api/v1/models)' }));
      await waitFor(() => {
        expect(screen.getByText('P6B_Hardened6B_DualPath_PlattCal_v1')).toBeInTheDocument();
      });
      expect(queryClient.getQueryData(queryKeys.models.list())).toBeDefined();

      // Backend 401 clears token + purges TanStack Query cache
      failNextModelsWith401 = true;
      await user.click(screen.getByRole('button', { name: 'Verify Protected API (/api/v1/models)' }));
      await waitFor(() => {
        expect(screen.getByText('No Active Auth Session')).toBeInTheDocument();
      });
      expect(queryClient.getQueryData(queryKeys.models.list())).toBeUndefined();
      expect(screen.getByText('UNAUTHORIZED_401')).toBeInTheDocument();

      // Re-sign-in does NOT auto-fire /api/v1/models until the user explicitly clicks Verify
      failNextModelsWith401 = false;
      const callsBeforeResignIn = fetchSpy.mock.calls.filter(([u]) => u === '/api/v1/models').length;
      await user.click(screen.getByRole('button', { name: 'Sign In' }));
      const dialog2 = await screen.findByRole('dialog');
      await user.click(within(dialog2).getByRole('button', { name: 'Mint Local Token' }));
      await waitFor(() => {
        expect(screen.getByText('researcher.alpha')).toBeInTheDocument();
      });
      expect(fetchSpy.mock.calls.filter(([u]) => u === '/api/v1/models')).toHaveLength(
        callsBeforeResignIn,
      );

      await user.click(screen.getByRole('button', { name: 'Verify Protected API (/api/v1/models)' }));
      await waitFor(() => {
        expect(screen.getByText('P6B_Hardened6B_DualPath_PlattCal_v1')).toBeInTheDocument();
      });
      expect(queryClient.getQueryData(queryKeys.models.list())).toBeDefined();

      await user.click(screen.getByRole('button', { name: 'Sign Out' }));
      expect(screen.getByText('No Active Auth Session')).toBeInTheDocument();
      expect(queryClient.getQueryData(queryKeys.models.list())).toBeUndefined();
    } finally {
      fetchSpy.mockRestore();
      localSetItemSpy.mockRestore();
    }
  });

  it('handles loading auth transition, disabled local-dev backend (401/403), and oidc-unconfigured mode', async () => {
    const user = userEvent.setup();

    let resolveFetch!: (val: Response) => void;
    const deferredFetch = vi.spyOn(globalThis, 'fetch').mockImplementationOnce(
      () =>
        new Promise<Response>((resolve) => {
          resolveFetch = resolve;
        }),
    );

    const routes = createAppRoutes({ initialAuthMode: 'local-dev' });
    const router = createMemoryRouter(routes, { initialEntries: ['/'] });
    render(<RouterProvider router={router} />);

    await user.click(screen.getByRole('button', { name: 'Sign In' }));
    const dialog = await screen.findByRole('dialog');
    await user.click(within(dialog).getByRole('button', { name: 'Mint Local Token' }));

    // Loading state while token request in flight
    expect(within(dialog).getByRole('button', { name: 'Mint Local Token' })).toHaveAttribute(
      'aria-busy',
      'true',
    );

    act(() => {
      resolveFetch(new Response('{}', { status: 403, headers: { 'Content-Type': 'application/json' } }));
    });

    await waitFor(() => {
      expect(within(dialog).getByText('DEV_AUTH_DISABLED')).toBeInTheDocument();
    });
    deferredFetch.mockRestore();

    // Production oidc-unconfigured mode never displays local dev mint form
    const prodRoutes = createAppRoutes({ initialAuthMode: 'oidc-unconfigured' });
    const prodRouter = createMemoryRouter(prodRoutes, { initialEntries: ['/gateway-access'] });
    render(<RouterProvider router={prodRouter} />);

    expect(
      screen.getByText('Sign in to access protected research endpoints'),
    ).toBeInTheDocument();
  });

  it('clears session automatically when TTL timer expires', async () => {
    const queryClient = createAppQueryClient();
    const shortJwt = createFakeJwt('admin.user', ['system_admin'], 1);

    const routes = createAppRoutes({
      queryClient,
      authAdapterOverride: {
        mode: 'local-dev',
        label: 'Local Dev Test',
        signIn: () =>
          Promise.resolve({
            accessToken: shortJwt,
            expiresAtMs: Date.now() + 80,
            session: {
              subject: 'admin.user',
              roles: ['system_admin'],
              issuer: 'somnisense-local-dev',
              issuedAtIso: new Date().toISOString(),
              expiresAtIso: new Date(Date.now() + 80).toISOString(),
              authMode: 'local-dev',
            },
          }),
        signOut: () => {},
      },
    });
    const router = createMemoryRouter(routes, { initialEntries: ['/'] });
    const user = userEvent.setup();
    render(<RouterProvider router={router} />);

    await user.click(screen.getByRole('button', { name: 'Sign In' }));
    const dialog = await screen.findByRole('dialog');
    await user.click(within(dialog).getByRole('button', { name: 'Mint Local Token' }));
    await waitFor(() => {
      expect(screen.getByText('admin.user')).toBeInTheDocument();
    });

    await waitFor(
      () => {
        expect(screen.getByText('SESSION_EXPIRED')).toBeInTheDocument();
      },
      { timeout: 2000 },
    );
    expect(screen.getByText('No Active Auth Session')).toBeInTheDocument();
  });

  it('enforces ProtectedRoute, role-aware sidebar badges, RequireRole, and backend 403 handling', async () => {
    const user = userEvent.setup();
    const reviewerJwt = createFakeJwt('reviewer.jane', ['clinician_reviewer'], 900);

    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      if (url === '/dev-auth/token') {
        return Promise.resolve(
          new Response(
            JSON.stringify({ accessToken: reviewerJwt, tokenType: 'Bearer', expiresInSeconds: 900 }),
            { status: 200, headers: { 'Content-Type': 'application/json' } },
          ),
        );
      }
      if (url === '/api/v1/models') {
        return Promise.resolve(
          new Response(
            JSON.stringify({ title: 'Access denied', detail: 'Forbidden by RBAC', status: 403 }),
            { status: 403, headers: { 'Content-Type': 'application/problem+json' } },
          ),
        );
      }
      return Promise.resolve(new Response('{}', { status: 404 }));
    });

    try {
      const routes = createAppRoutes({ initialAuthMode: 'local-dev' });
      const router = createMemoryRouter(routes, { initialEntries: ['/gateway-access'] });
      render(<RouterProvider router={router} />);

      // Unauthenticated access to protected route renders h1 and Open Sign-In CTA
      expect(
        screen.getByRole('heading', { level: 1, name: 'Authentication Required' }),
      ).toBeInTheDocument();
      expect(screen.getByRole('button', { name: 'Open Sign-In' })).toBeInTheDocument();

      // Authenticate via Open Sign-In inside ProtectedRoute
      await user.click(screen.getByRole('button', { name: 'Open Sign-In' }));
      const dialog = await screen.findByRole('dialog');
      await user.click(within(dialog).getByRole('button', { name: 'Mint Local Token' }));

      await waitFor(() => {
        expect(
          screen.getByRole('heading', { level: 1, name: 'Authenticated Gateway Session' }),
        ).toBeInTheDocument();
      });

      // Role-aware UX indicator on Simulator link for clinician_reviewer
      const nav = screen.getByRole('navigation', { name: 'Primary workspace navigation' });
      const simulatorLink = within(nav).getByRole('link', { name: /Virtual Simulator/ });
      expect(within(simulatorLink).getByText('Role')).toBeInTheDocument();

      // Authoritative backend 403 on protected endpoint
      await user.click(screen.getByRole('button', { name: 'Query /api/v1/models' }));
      await waitFor(() => {
        expect(screen.getByText('FORBIDDEN')).toBeInTheDocument();
      });
    } finally {
      fetchSpy.mockRestore();
    }

    // RequireRole rejects unauthorized role while unauthenticated, then ROLE_RESTRICTED once signed in
    const qc = new QueryClient();
    const user2 = userEvent.setup();
    render(
      <MemoryRouter>
        <QueryProvider client={qc}>
          <AuthProvider
            adapterOverride={{
              mode: 'local-dev',
              label: 'Test',
              signIn: () =>
                Promise.resolve({
                  accessToken: reviewerJwt,
                  expiresAtMs: Date.now() + 60_000,
                  session: {
                    subject: 'reviewer.jane',
                    roles: ['clinician_reviewer'],
                    issuer: 'local',
                    issuedAtIso: null,
                    expiresAtIso: new Date(Date.now() + 60_000).toISOString(),
                    authMode: 'local-dev',
                  },
                }),
              signOut: () => {},
            }}
          >
            <RoleRestrictedHarness />
          </AuthProvider>
        </QueryProvider>
      </MemoryRouter>,
    );
    expect(screen.getByText('UNAUTHORIZED')).toBeInTheDocument();
    await user2.click(screen.getByRole('button', { name: 'Trigger Sign In' }));
    await waitFor(() => {
      expect(screen.getByText('ROLE_RESTRICTED')).toBeInTheDocument();
    });
  });

  it('enforces TanStack Query retry policy and mutation invalidation helper', async () => {
    expect(
      shouldRetryQuery(
        0,
        new ApiClientError({
          kind: 'http',
          status: 400,
          code: 'VALIDATION_ERROR',
          title: 'Bad',
          message: 'Bad',
          retryable: false,
        }),
      ),
    ).toBe(false);
    expect(
      shouldRetryQuery(
        0,
        new ApiClientError({
          kind: 'http',
          status: 503,
          code: 'SERVICE_UNAVAILABLE',
          title: 'Busy',
          message: 'Busy',
          retryable: true,
        }),
      ),
    ).toBe(true);
    expect(
      shouldRetryQuery(
        2,
        new ApiClientError({
          kind: 'http',
          status: 503,
          code: 'SERVICE_UNAVAILABLE',
          title: 'Busy',
          message: 'Busy',
          retryable: true,
        }),
      ),
    ).toBe(false);

    const qc = createAppQueryClient();
    const invalidateSpy = vi.spyOn(qc, 'invalidateQueries');
    await invalidateQueryKeys(qc, [queryKeys.models.list(), queryKeys.system.health()]);
    expect(invalidateSpy).toHaveBeenCalledTimes(2);
    invalidateSpy.mockRestore();

    // Invalid or already-expired JWT metadata returns null instead of throwing RangeError
    expect(parseJwtSessionMetadata(createFakeJwt('x', ['ml_operator'], 900), Number.NaN, 'local-dev')).toBeNull();
    expect(parseJwtSessionMetadata(createFakeJwt('x', ['ml_operator'], -60), 900, 'local-dev')).toBeNull();
  });
});
