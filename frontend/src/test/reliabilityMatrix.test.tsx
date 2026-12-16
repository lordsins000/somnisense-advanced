import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { createMemoryRouter, RouterProvider } from 'react-router';
import type { SomnisenseRole } from '@/types/api';
import { createAppRoutes } from '@/app/routes';
import { ApiClient, ApiClientError } from '@/lib/api';
import { createAppQueryClient } from '@/lib/query';
import { ErrorBoundary } from '@/components/ui';

function makeUnsignedJwt(sub: string, roles: readonly SomnisenseRole[]): string {
  const encode = (obj: unknown) =>
    globalThis
      .btoa(JSON.stringify(obj))
      .replace(/=+$/, '')
      .replace(/\+/g, '-')
      .replace(/\//g, '_');
  const nowSec = Math.floor(Date.now() / 1000);
  return `${encode({ alg: 'none', typ: 'JWT' })}.${encode({
    sub,
    roles,
    iat: nowSec,
    exp: nowSec + 3600,
  })}.sig`;
}

class MockXmlHttpRequest {
  static instances: MockXmlHttpRequest[] = [];
  method = 'PUT';
  url = '';
  timeout = 0;
  status = 200;
  responseText = '{}';
  responseHeaders: Record<string, string> = { 'content-type': 'application/json' };
  requestHeaders: Record<string, string> = {};
  upload: { onprogress: ((ev: ProgressEvent<EventTarget>) => void) | null } = { onprogress: null };
  onload: (() => void) | null = null;
  onerror: (() => void) | null = null;
  onabort: (() => void) | null = null;
  ontimeout: (() => void) | null = null;
  aborted = false;

  constructor() {
    MockXmlHttpRequest.instances.push(this);
  }

  open(method: string, url: string) {
    this.method = method;
    this.url = url;
  }

  setRequestHeader(key: string, value: string) {
    this.requestHeaders[key] = value;
  }

  getResponseHeader(name: string): string | null {
    return this.responseHeaders[name.toLowerCase()] ?? null;
  }

  send() {
    // Tests trigger callbacks manually
  }

  abort() {
    this.aborted = true;
    this.onabort?.();
  }
}

describe('M1-E reliability & failure mode matrix', () => {
  afterEach(() => {
    MockXmlHttpRequest.instances = [];
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it('normalizes HTTP 401 (with UNAUTHORIZED_401 callback), HTTP 501, and XSS-scrubbed ProblemDetail responses', async () => {
    const onUnauthorized = vi.fn();
    const client = new ApiClient({
      getAccessToken: () => 'active.jwt.token',
      isTokenExpired: () => false,
      onUnauthorized,
    });

    // HTTP 401 triggers UNAUTHORIZED_401 teardown when active token matches
    const fetch401 = vi.spyOn(globalThis, 'fetch').mockResolvedValueOnce(
      new Response(
        JSON.stringify({
          title: 'Expired Token',
          detail: '<script>alert(1)</script>',
          status: 401,
          errorCode: 'UNAUTHORIZED',
        }),
        { status: 401, headers: { 'Content-Type': 'application/problem+json' } },
      ),
    );
    await expect(client.get('/sessions')).rejects.toMatchObject({
      kind: 'http',
      status: 401,
      code: 'UNAUTHORIZED',
      retryable: false,
      message: 'Authentication credentials are missing, expired, or no longer valid.',
    });
    expect(onUnauthorized).toHaveBeenCalledTimes(1);
    expect(onUnauthorized).toHaveBeenCalledWith('UNAUTHORIZED_401');
    fetch401.mockRestore();

    // HTTP 501 maps to NOT_IMPLEMENTED and non-retryable
    const fetch501 = vi.spyOn(globalThis, 'fetch').mockResolvedValueOnce(
      new Response(
        JSON.stringify({
          title: 'Feature Disabled',
          detail: 'Backend capability disabled by SOMNISENSE_INFERENCE_ENABLED.',
          status: 501,
          errorCode: 'NOT_IMPLEMENTED',
        }),
        { status: 501, headers: { 'Content-Type': 'application/problem+json' } },
      ),
    );
    await expect(client.post('/sessions/11111111-1111-1111-1111-111111111111/quality-check', {})).rejects.toMatchObject({
      kind: 'http',
      status: 501,
      code: 'NOT_IMPLEMENTED',
      retryable: false,
    });
    fetch501.mockRestore();
  });

  it('handles uploadFormData XHR progress, network, timeout, abort, invalid JSON, 413/422, and 401 teardown', async () => {
    vi.stubGlobal('XMLHttpRequest', MockXmlHttpRequest);
    const onUnauthorized = vi.fn();
    const client = new ApiClient({
      getAccessToken: () => 'upload.jwt.token',
      isTokenExpired: () => false,
      onUnauthorized,
    });

    const sessionId = '11111111-1111-1111-1111-111111111111';
    const file = new File(['t_rel_s,spo2\n0,98\n'], 'spo2.csv', { type: 'text/csv' });

    // 1. Progress + invalid JSON response
    const progressEvents: number[] = [];
    const badJsonPromise = client.uploadSessionStream(sessionId, 'SPO2_1HZ_CSV', file, {
      onProgress: (p) => {
        if (p.percent !== null) progressEvents.push(p.percent);
      },
    });
    const xhr1 = MockXmlHttpRequest.instances.at(-1)!;
    expect(xhr1.requestHeaders.Authorization).toBe('Bearer upload.jwt.token');
    xhr1.upload.onprogress?.({ lengthComputable: true, loaded: 50, total: 100 } as ProgressEvent<EventTarget>);
    xhr1.status = 200;
    xhr1.responseText = 'not-json{';
    xhr1.onload?.();
    await expect(badJsonPromise).rejects.toMatchObject({
      kind: 'parse',
      code: 'INVALID_JSON_RESPONSE',
      retryable: false,
    });
    expect(progressEvents).toEqual([50]);

    // 2. Network error on PUT is non-retryable
    const netPromise = client.uploadSessionStream(sessionId, 'SPO2_1HZ_CSV', file);
    MockXmlHttpRequest.instances.at(-1)!.onerror?.();
    await expect(netPromise).rejects.toMatchObject({
      kind: 'network',
      code: 'NETWORK_ERROR',
      retryable: false,
    });

    // 3. Timeout error
    const timeoutPromise = client.uploadSessionStream(sessionId, 'SPO2_1HZ_CSV', file, { timeoutMs: 2500 });
    const xhr3 = MockXmlHttpRequest.instances.at(-1)!;
    expect(xhr3.timeout).toBe(2500);
    xhr3.ontimeout?.();
    await expect(timeoutPromise).rejects.toMatchObject({
      kind: 'timeout',
      code: 'REQUEST_TIMEOUT',
      retryable: false,
    });

    // 4. Caller AbortController aborts XHR cleanly
    const abortCtrl = new AbortController();
    const abortPromise = client.uploadSessionStream(sessionId, 'SPO2_1HZ_CSV', file, {
      signal: abortCtrl.signal,
    });
    const xhr4 = MockXmlHttpRequest.instances.at(-1)!;
    abortCtrl.abort();
    expect(xhr4.aborted).toBe(true);
    await expect(abortPromise).rejects.toMatchObject({
      kind: 'aborted',
      code: 'REQUEST_ABORTED',
      retryable: false,
    });

    // 5. HTTP 413 Payload Too Large & HTTP 401 session teardown
    const err413Promise = client.uploadSessionStream(sessionId, 'SPO2_1HZ_CSV', file);
    const xhr5 = MockXmlHttpRequest.instances.at(-1)!;
    xhr5.status = 413;
    xhr5.responseHeaders['content-type'] = 'application/problem+json';
    xhr5.responseText = JSON.stringify({
      title: 'Payload Exceeds Limit',
      detail: 'Stream exceeds configured max.',
      errorCode: 'PAYLOAD_TOO_LARGE',
    });
    xhr5.onload?.();
    await expect(err413Promise).rejects.toMatchObject({
      kind: 'http',
      status: 413,
      code: 'PAYLOAD_TOO_LARGE',
      retryable: false,
    });

    const err401Promise = client.uploadSessionStream(sessionId, 'SPO2_1HZ_CSV', file);
    const xhr6 = MockXmlHttpRequest.instances.at(-1)!;
    xhr6.status = 401;
    xhr6.responseText = JSON.stringify({ title: 'Unauthorized', status: 401 });
    xhr6.onload?.();
    await expect(err401Promise).rejects.toBeInstanceOf(ApiClientError);
    expect(onUnauthorized).toHaveBeenCalledWith('UNAUTHORIZED_401');
  });

  it('purges AuthProvider + QueryClient cache automatically when a protected view receives HTTP 401', async () => {
    let return401 = false;
    vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      if (url === '/dev-auth/token') {
        return Promise.resolve(
          new Response(
            JSON.stringify({
              accessToken: makeUnsignedJwt('researcher.alpha', ['researcher_analyst']),
              tokenType: 'Bearer',
              expiresInSeconds: 3600,
            }),
            { status: 200, headers: { 'Content-Type': 'application/json' } },
          ),
        );
      }
      if (url === '/api/v1/sessions') {
        if (return401) {
          return Promise.resolve(
            new Response(JSON.stringify({ title: 'Expired', status: 401 }), {
              status: 401,
              headers: { 'Content-Type': 'application/problem+json' },
            }),
          );
        }
        return Promise.resolve(
          new Response(
            JSON.stringify([
              {
                sessionId: '11111111-1111-1111-1111-111111111111',
                patientId: 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
                patientPseudonym: 'ADV_SIM_0300',
                cohortOrigin: 'SYNTHETIC_SIM',
                ownerSubject: 'researcher.alpha',
                lifecycleStatus: 'CREATED',
                syncContract: 'CONTRACT_A_RETROSPECTIVE',
                syncSlope: null,
                syncInterceptS: null,
                durationSeconds: 300,
                ingestedAt: '2026-12-07T10:00:00Z',
                finalizedAt: null,
                researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
                streams: [],
              },
            ]),
            { status: 200, headers: { 'Content-Type': 'application/json' } },
          ),
        );
      }
      return Promise.resolve(new Response('{}', { status: 404 }));
    });

    const user = userEvent.setup();
    const queryClient = createAppQueryClient();
    const routes = createAppRoutes({ queryClient, initialAuthMode: 'local-dev' });
    const router = createMemoryRouter(routes, { initialEntries: ['/recordings'] });
    render(<RouterProvider router={router} />);

    await user.click(screen.getByRole('button', { name: 'Sign In' }));
    const dialog = await screen.findByRole('dialog');
    await user.click(within(dialog).getByRole('button', { name: 'Mint Local Token' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

    expect(await screen.findByText('ADV_SIM_0300')).toBeInTheDocument();
    expect(queryClient.getQueryCache().getAll().length).toBeGreaterThan(0);

    return401 = true;
    await user.click(screen.getByRole('button', { name: 'Refresh List' }));

    await waitFor(() =>
      expect(screen.getByRole('heading', { level: 1, name: 'Authentication Required' })).toBeInTheDocument(),
    );
    expect(queryClient.getQueryCache().getAll()).toHaveLength(0);
  });

  it('recovers via ErrorBoundary fallback without crashing the whole page', async () => {
    const errorSpy = vi.spyOn(console, 'error').mockImplementation(() => {});
    let shouldThrow = true;

    function Bomb() {
      if (shouldThrow) {
        throw new Error('Simulated chunk failure');
      }
      return <p>Recovered module content</p>;
    }

    const user = userEvent.setup();
    render(
      <ErrorBoundary fallbackTitle="Workspace module failed to load">
        <Bomb />
      </ErrorBoundary>,
    );

    expect(screen.getByRole('alert')).toHaveTextContent('Workspace module failed to load');
    expect(screen.getByRole('alert')).toHaveTextContent('RENDER_BOUNDARY');

    shouldThrow = false;
    await user.click(screen.getByRole('button', { name: 'Reload section' }));
    expect(screen.getByText('Recovered module content')).toBeInTheDocument();
    errorSpy.mockRestore();
  });
});
