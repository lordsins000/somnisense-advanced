import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { ApiClient, CSRF_COOKIE_NAME, CSRF_HEADER_NAME } from '@/lib/api';
import { createBffOidcAuthAdapter, resolveAuthMode } from '@/lib/auth';
import { createAppRoutes } from '@/app/routes';

describe('BFF OIDC AuthAdapter and SPA CSRF protection', () => {
  afterEach(() => {
    document.cookie = `${CSRF_COOKIE_NAME}=; Path=/; Max-Age=0`;
    vi.restoreAllMocks();
  });

  it('resolves prod mode to bff-oidc without ever falling back to local-dev', () => {
    expect(resolveAuthMode(false, undefined)).toBe('bff-oidc');
    expect(resolveAuthMode(false, 'local-dev')).toBe('bff-oidc');
    expect(resolveAuthMode(false, 'oidc-unconfigured')).toBe('oidc-unconfigured');
    expect(resolveAuthMode(true, 'bff-oidc')).toBe('bff-oidc');
    expect(resolveAuthMode(true, undefined)).toBe('local-dev');
  });

  it('loads BFF session via /auth/me, attaches X-XSRF-TOKEN to unsafe fetch and XHR uploads, and clears state on logout', async () => {
    const localSetSpy = vi.spyOn(Storage.prototype, 'setItem');
    const navigateSpy = vi.fn();
    document.cookie = `${CSRF_COOKIE_NAME}=csrf-test-token-value; Path=/`;

    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      if (url === '/api/v1/auth/me') {
        return Promise.resolve(
          new Response(
            JSON.stringify({
              userId: '00000000-0000-4000-8000-000000000101',
              oidcIssuer: 'http://127.0.0.1:8180/realms/somnisense-research',
              oidcSubject: 'kc-sub-001',
              displayName: 'Keycloak Researcher',
              accountStatus: 'ACTIVE',
              platformRoles: [],
              tenantMemberships: [
                {
                  membershipId: '00000000-0000-4000-8000-000000000201',
                  tenantId: '00000000-0000-4000-8000-000000000001',
                  tenantSlug: 'default_research_tenant',
                  userId: '00000000-0000-4000-8000-000000000101',
                  tenantRole: 'researcher_analyst',
                  membershipStatus: 'ACTIVE',
                  createdAt: '2026-12-09T12:00:00Z',
                },
              ],
              activatedAt: '2026-12-09T12:00:00Z',
              suspendedAt: null,
              createdAt: '2026-12-09T12:00:00Z',
            }),
            { status: 200, headers: { 'Content-Type': 'application/json' } },
          ),
        );
      }
      if (url === '/api/v1/auth/csrf') {
        return Promise.resolve(
          new Response(
            JSON.stringify({
              headerName: CSRF_HEADER_NAME,
              parameterName: '_csrf',
              token: 'csrf-test-token-value',
            }),
            { status: 200, headers: { 'Content-Type': 'application/json' } },
          ),
        );
      }
      if (url === '/api/v1/sessions' && init?.method === 'POST') {
        return Promise.resolve(new Response('{}', { status: 201, headers: { 'Content-Type': 'application/json' } }));
      }
      if (url === '/api/v1/auth/logout' && init?.method === 'POST') {
        return Promise.resolve(
          new Response(
            JSON.stringify({
              loggedOut: true,
              idpLogoutUrl:
                'http://127.0.0.1:8180/realms/somnisense-research/protocol/openid-connect/logout?client_id=somnisense-bff-client',
            }),
            { status: 200, headers: { 'Content-Type': 'application/json' } },
          ),
        );
      }
      return Promise.resolve(new Response('{}', { status: 404 }));
    });

    const client = new ApiClient({
      getAccessToken: () => null,
      isTokenExpired: () => false,
      onUnauthorized: vi.fn(),
      shouldRefreshMissingCsrfCookie: () => true,
    });
    const adapter = createBffOidcAuthAdapter(client, navigateSpy);
    const session = await adapter.loadCurrentSession?.();
    expect(session).not.toBeNull();
    expect(session?.subject).toBe('kc-sub-001');
    expect(session?.roles).toEqual(['researcher_analyst']);
    expect(session?.authMode).toBe('bff-oidc');
    expect(localSetSpy).not.toHaveBeenCalled();

    // Unsafe fetch POST attaches X-XSRF-TOKEN without Authorization Bearer header
    await client.post('/sessions', { patientPseudonym: 'P1' });
    const postCall = fetchSpy.mock.calls.find(([u]) => u === '/api/v1/sessions');
    expect(postCall?.[1]?.headers).toMatchObject({
      [CSRF_HEADER_NAME]: 'csrf-test-token-value',
    });

    // Multipart XMLHttpRequest PUT attaches X-XSRF-TOKEN cleanly
    const recordedXhrHeaders: Record<string, string> = {};
    const OriginalXhr = globalThis.XMLHttpRequest;
    class MockXhr {
      upload: { onprogress: ((e: ProgressEvent<EventTarget>) => void) | null } = { onprogress: null };
      onload: (() => void) | null = null;
      onerror: (() => void) | null = null;
      onabort: (() => void) | null = null;
      ontimeout: (() => void) | null = null;
      status = 201;
      responseText = JSON.stringify({ assetId: '00000000-0000-4000-8000-000000000999' });
      open(): void {}
      getResponseHeader(): string | null {
        return 'application/json';
      }
      setRequestHeader(k: string, v: string): void {
        recordedXhrHeaders[k] = v;
      }
      send(): void {
        queueMicrotask(() => this.onload?.());
      }
      abort(): void {}
    }
    vi.stubGlobal('XMLHttpRequest', MockXhr);
    try {
      const form = new FormData();
      form.append('file', new Blob(['wav'], { type: 'audio/wav' }), 'test.wav');
      await client.uploadFormData('/sessions/00000000-0000-4000-8000-000000000010/streams/RAW_AUDIO_WAV', {
        method: 'PUT',
        formData: form,
      });
      expect(recordedXhrHeaders[CSRF_HEADER_NAME]).toBe('csrf-test-token-value');
      expect(recordedXhrHeaders.Authorization).toBeUndefined();
    } finally {
      vi.stubGlobal('XMLHttpRequest', OriginalXhr);
    }

    await adapter.signOut();
    const logoutCall = fetchSpy.mock.calls.find(([u]) => u === '/api/v1/auth/logout');
    expect(logoutCall?.[1]?.headers).toMatchObject({
      [CSRF_HEADER_NAME]: 'csrf-test-token-value',
    });
    expect(navigateSpy).toHaveBeenCalledWith(
      'http://127.0.0.1:8180/realms/somnisense-research/protocol/openid-connect/logout?client_id=somnisense-bff-client',
    );
  });

  it('displays Pending Activation gate for PENDING_ACTIVATION OIDC users on protected routes', async () => {
    const user = userEvent.setup();
    const navigateSpy = vi.fn();
    const client = new ApiClient({
      getAccessToken: () => null,
      isTokenExpired: () => false,
      onUnauthorized: vi.fn(),
      shouldRefreshMissingCsrfCookie: () => true,
    });
    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      if (url === '/api/v1/auth/me') {
        return Promise.resolve(
          new Response(
            JSON.stringify({
              userId: '00000000-0000-4000-8000-000000000102',
              oidcIssuer: 'http://127.0.0.1:8180/realms/somnisense-research',
              oidcSubject: 'kc-pending-001',
              displayName: 'Pending User',
              accountStatus: 'PENDING_ACTIVATION',
              platformRoles: [],
              tenantMemberships: [],
              activatedAt: null,
              suspendedAt: null,
              createdAt: '2026-12-09T12:00:00Z',
            }),
            { status: 200, headers: { 'Content-Type': 'application/json' } },
          ),
        );
      }
      if (url === '/api/v1/auth/csrf') {
        return Promise.resolve(new Response('{"token":"t"}', { status: 200 }));
      }
      if (url === '/api/v1/auth/logout') {
        return Promise.resolve(new Response('{"loggedOut":true,"idpLogoutUrl":null}', { status: 200 }));
      }
      return Promise.resolve(new Response('{}', { status: 403 }));
    });

    const adapter = createBffOidcAuthAdapter(client, navigateSpy);
    const routes = createAppRoutes({ authAdapterOverride: adapter });
    const router = createMemoryRouter(routes, { initialEntries: ['/research'] });
    render(<RouterProvider router={router} />);

    await waitFor(() => {
      expect(screen.getByRole('heading', { level: 1, name: 'Account Pending Activation' })).toBeInTheDocument();
    });
    expect(screen.getByText('ACCOUNT_PENDING_ACTIVATION')).toBeInTheDocument();

    await user.click(screen.getAllByRole('button', { name: 'Sign Out' })[0]);
    await waitFor(() => {
      expect(fetchSpy.mock.calls.some(([u]) => u === '/api/v1/auth/logout')).toBe(true);
    });
  });

  it('displays Account Suspended gate, bootstraps CSRF, and permits Sign Out on 403 ACCOUNT_SUSPENDED', async () => {
    const user = userEvent.setup();
    const navigateSpy = vi.fn();
    const client = new ApiClient({
      getAccessToken: () => null,
      isTokenExpired: () => false,
      onUnauthorized: vi.fn(),
      shouldRefreshMissingCsrfCookie: () => true,
    });
    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      if (url === '/api/v1/auth/me') {
        return Promise.resolve(
          new Response(
            JSON.stringify({
              errorCode: 'ACCOUNT_SUSPENDED',
              title: 'Account Suspended',
              detail: 'Account status SUSPENDED denies access to protected APIs.',
              status: 403,
            }),
            { status: 403, headers: { 'Content-Type': 'application/json' } },
          ),
        );
      }
      if (url === '/api/v1/auth/csrf') {
        document.cookie = 'XSRF-TOKEN=suspended-csrf-token; path=/';
        return Promise.resolve(new Response('{"token":"suspended-csrf-token"}', { status: 200 }));
      }
      if (url === '/api/v1/auth/logout') {
        return Promise.resolve(new Response('{"loggedOut":true,"idpLogoutUrl":null}', { status: 200 }));
      }
      return Promise.resolve(new Response('{}', { status: 403 }));
    });

    const adapter = createBffOidcAuthAdapter(client, navigateSpy);
    const routes = createAppRoutes({ authAdapterOverride: adapter });
    const router = createMemoryRouter(routes, { initialEntries: ['/research'] });
    render(<RouterProvider router={router} />);

    await waitFor(() => {
      expect(screen.getByRole('heading', { level: 1, name: 'Account Suspended' })).toBeInTheDocument();
    });
    expect(screen.getByText('ACCOUNT_SUSPENDED')).toBeInTheDocument();
    expect(screen.getByText('Account Suspended', { selector: 'span' })).toBeInTheDocument();
    expect(fetchSpy.mock.calls.some(([u]) => u === '/api/v1/auth/csrf')).toBe(true);

    await user.click(screen.getAllByRole('button', { name: 'Sign Out' })[0]);
    await waitFor(() => {
      const logoutCall = fetchSpy.mock.calls.find(([u]) => u === '/api/v1/auth/logout');
      expect(logoutCall).toBeDefined();
      expect(logoutCall?.[1]?.headers).toMatchObject({
        [CSRF_HEADER_NAME]: 'suspended-csrf-token',
      });
    });
  });

  it('refreshes expired CSRF cookie once before unsafe BFF requests without ever retrying mutations on 403', async () => {
    document.cookie = `${CSRF_COOKIE_NAME}=; Path=/; Max-Age=0`;
    let postCount = 0;
    let csrfRefreshCount = 0;
    let failMutationWith403 = false;

    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      if (url === '/api/v1/auth/csrf') {
        csrfRefreshCount += 1;
        const fresh = `fresh-csrf-${csrfRefreshCount}`;
        document.cookie = `${CSRF_COOKIE_NAME}=${fresh}; Path=/`;
        return Promise.resolve(
          new Response(JSON.stringify({ token: fresh }), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }
      if (url === '/api/v1/sessions' && init?.method === 'POST') {
        postCount += 1;
        if (failMutationWith403) {
          return Promise.resolve(
            new Response(
              JSON.stringify({ title: 'Access denied', detail: 'Invalid CSRF token', status: 403 }),
              { status: 403, headers: { 'Content-Type': 'application/problem+json' } },
            ),
          );
        }
        return Promise.resolve(new Response('{"sessionId":"s1"}', { status: 201 }));
      }
      return Promise.resolve(new Response('{}', { status: 404 }));
    });

    const client = new ApiClient({
      getAccessToken: () => null,
      isTokenExpired: () => false,
      onUnauthorized: vi.fn(),
      shouldRefreshMissingCsrfCookie: () => true,
    });

    await client.post('/sessions', { durationSeconds: 10 });
    expect(csrfRefreshCount).toBe(1);
    expect(postCount).toBe(1);
    const firstPost = fetchSpy.mock.calls.find(([u, init]) => u === '/api/v1/sessions' && init?.method === 'POST');
    expect(firstPost?.[1]?.headers).toMatchObject({ [CSRF_HEADER_NAME]: 'fresh-csrf-1' });

    // Expire cookie again and force backend 403 -> must NEVER blindly retry the POST mutation
    document.cookie = `${CSRF_COOKIE_NAME}=; Path=/; Max-Age=0`;
    failMutationWith403 = true;
    await expect(client.post('/sessions', { durationSeconds: 10 })).rejects.toMatchObject({ status: 403 });
    expect(csrfRefreshCount).toBe(2);
    expect(postCount).toBe(2);
  });

  it('surfaces non-401 OIDC bootstrap error and displays active tenant context when authenticated', async () => {
    const navigateSpy = vi.fn();
    const client = new ApiClient({
      getAccessToken: () => null,
      isTokenExpired: () => false,
      onUnauthorized: vi.fn(),
      shouldRefreshMissingCsrfCookie: () => true,
    });

    vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      if (url === '/api/v1/auth/me') {
        return Promise.resolve(
          new Response(
            JSON.stringify({ title: 'Service Unavailable', detail: 'DB recovering', status: 503 }),
            { status: 503, headers: { 'Content-Type': 'application/problem+json' } },
          ),
        );
      }
      return Promise.resolve(new Response('{}', { status: 404 }));
    });

    const adapter = createBffOidcAuthAdapter(client, navigateSpy);
    const routes = createAppRoutes({ authAdapterOverride: adapter });
    const router = createMemoryRouter(routes, { initialEntries: ['/research'] });
    const { unmount } = render(<RouterProvider router={router} />);

    await waitFor(() => {
      expect(screen.getByRole('heading', { level: 1, name: 'Authentication Error' })).toBeInTheDocument();
    });
    expect(screen.getByText('Auth Error')).toBeInTheDocument();
    unmount();

    // Authenticated user sees active tenant badge in header bar
    vi.restoreAllMocks();
    vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      if (url === '/api/v1/auth/me') {
        return Promise.resolve(
          new Response(
            JSON.stringify({
              userId: '00000000-0000-4000-8000-000000000101',
              oidcIssuer: 'http://127.0.0.1:8180/realms/somnisense-research',
              oidcSubject: 'kc-sub-tenant',
              displayName: 'Tenant Viewer',
              accountStatus: 'ACTIVE',
              platformRoles: [],
              tenantMemberships: [],
              activatedAt: '2026-12-09T12:00:00Z',
              suspendedAt: null,
              createdAt: '2026-12-09T12:00:00Z',
            }),
            { status: 200, headers: { 'Content-Type': 'application/json' } },
          ),
        );
      }
      if (url === '/api/v1/auth/csrf') {
        return Promise.resolve(new Response('{"token":"t"}', { status: 200 }));
      }
      return Promise.resolve(new Response('{}', { status: 200 }));
    });

    const routes2 = createAppRoutes({ authAdapterOverride: createBffOidcAuthAdapter(client, navigateSpy) });
    const router2 = createMemoryRouter(routes2, { initialEntries: ['/workspace'] });
    render(<RouterProvider router={router2} />);
    await waitFor(() => {
      expect(screen.getByText('Tenant Viewer')).toBeInTheDocument();
    });
    expect(screen.getByText('Tenant: Default')).toBeInTheDocument();
  });

  it('does not abort shared /auth/csrf refresh for concurrent mutations when one caller aborts', async () => {
    const client = new ApiClient({
      getAccessToken: () => null,
      isTokenExpired: () => false,
      onUnauthorized: vi.fn(),
      shouldRefreshMissingCsrfCookie: () => true,
    });

    let resolveCsrf: (res: Response) => void = () => {};
    const csrfGate = new Promise<Response>((resolve) => {
      resolveCsrf = resolve;
    });
    const sentHeaders: Array<string | null> = [];

    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      if (url === '/api/v1/auth/csrf') {
        expect(init?.signal).toBeUndefined();
        return csrfGate;
      }
      const headers = new Headers(init?.headers);
      sentHeaders.push(headers.get('X-XSRF-TOKEN'));
      return Promise.resolve(new Response('{"ok":true}', { status: 200 }));
    });

    const ac1 = new AbortController();
    const p1 = client.post('/patients', { patientPseudonym: 'ADV_TST_0001' }, { signal: ac1.signal });
    const p2 = client.post('/patients', { patientPseudonym: 'ADV_TST_0002' });

    ac1.abort();
    document.cookie = 'XSRF-TOKEN=shared-csrf-token; path=/';
    resolveCsrf(new Response('{"token":"shared-csrf-token"}', { status: 200 }));

    await expect(p1).rejects.toMatchObject({ kind: 'aborted', code: 'REQUEST_ABORTED' });
    await expect(p2).resolves.toEqual({ ok: true });
    expect(fetchSpy.mock.calls.filter(([u]) => u === '/api/v1/auth/csrf')).toHaveLength(1);
    expect(sentHeaders).toEqual(['shared-csrf-token']);
  });

  it('normalizes uploadFormData cancellation across pre-aborted, pre-flight CSRF abort, and in-flight XHR abort', async () => {
    const client = new ApiClient({
      getAccessToken: () => null,
      isTokenExpired: () => false,
      onUnauthorized: vi.fn(),
      shouldRefreshMissingCsrfCookie: () => true,
    });

    const sentUploads: Array<{ aborted: boolean }> = [];
    let abortActiveXhr: (() => void) | null = null;
    const OriginalXhr = globalThis.XMLHttpRequest;
    let fetchSpy: { mockRestore: () => void } | null = null;

    class MockXhr {
      upload: { onprogress: ((ev: ProgressEvent<EventTarget>) => void) | null } = { onprogress: null };
      onload: (() => void) | null = null;
      onerror: (() => void) | null = null;
      onabort: (() => void) | null = null;
      ontimeout: (() => void) | null = null;
      status = 0;
      responseText = '';
      timeout = 0;

      open() {}
      setRequestHeader() {}
      getResponseHeader() {
        return null;
      }
      send() {
        const record = { aborted: false };
        sentUploads.push(record);
        abortActiveXhr = () => {
          record.aborted = true;
          this.onabort?.();
        };
      }
      abort() {
        abortActiveXhr?.();
      }
    }

    globalThis.XMLHttpRequest = MockXhr as unknown as typeof XMLHttpRequest;
    try {
      let resolveCsrf: (res: Response) => void = () => {};
      const csrfGate = new Promise<Response>((resolve) => {
        resolveCsrf = resolve;
      });
      fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation(() => csrfGate);

      // 1. Already-aborted signal never invokes /auth/csrf or sends upload XHR
      const preAborted = new AbortController();
      preAborted.abort();
      const form1 = new FormData();
      await expect(
        client.uploadFormData('/sessions/00000000-0000-4000-8000-000000000001/streams/RAW_AUDIO_WAV', {
          formData: form1,
          signal: preAborted.signal,
        }),
      ).rejects.toMatchObject({ kind: 'aborted', code: 'REQUEST_ABORTED' });
      expect(fetchSpy).not.toHaveBeenCalled();
      expect(sentUploads).toHaveLength(0);

      // 2. Abort during pending CSRF pre-flight immediately cancels without sending upload XHR
      const midPreflight = new AbortController();
      const midRemoveSpy = vi.spyOn(midPreflight.signal, 'removeEventListener');
      const upload2 = client.uploadFormData(
        '/sessions/00000000-0000-4000-8000-000000000001/streams/RAW_AUDIO_WAV',
        { formData: new FormData(), signal: midPreflight.signal },
      );
      expect(fetchSpy).toHaveBeenCalledTimes(1);
      midPreflight.abort();
      await expect(upload2).rejects.toMatchObject({ kind: 'aborted', code: 'REQUEST_ABORTED' });
      expect(sentUploads).toHaveLength(0);

      document.cookie = `${CSRF_COOKIE_NAME}=upload-csrf-tok; Path=/`;
      resolveCsrf(new Response('{"token":"upload-csrf-tok"}', { status: 200 }));
      await csrfGate;
      expect(midRemoveSpy).toHaveBeenCalled();

      // 3. Abort after XHR dispatch cancels the active XHR cleanly with REQUEST_ABORTED & removes signal listener
      const postDispatch = new AbortController();
      const postRemoveSpy = vi.spyOn(postDispatch.signal, 'removeEventListener');
      const upload3 = client.uploadFormData(
        '/sessions/00000000-0000-4000-8000-000000000001/streams/RAW_AUDIO_WAV',
        { formData: new FormData(), signal: postDispatch.signal },
      );
      expect(sentUploads).toHaveLength(1);
      postDispatch.abort();
      await expect(upload3).rejects.toMatchObject({ kind: 'aborted', code: 'REQUEST_ABORTED' });
      expect(sentUploads[0]?.aborted).toBe(true);
      expect(postRemoveSpy).toHaveBeenCalled();
    } finally {
      document.cookie = `${CSRF_COOKIE_NAME}=; Path=/; Max-Age=0`;
      fetchSpy?.mockRestore();
      globalThis.XMLHttpRequest = OriginalXhr;
      abortActiveXhr = null;
    }
  });
});
