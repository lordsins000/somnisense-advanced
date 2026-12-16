import { describe, expect, it, vi } from 'vitest';
import {
  ApiClient,
  ApiClientError,
  buildRelativeEndpointUrl,
  resolveApiBaseUrl,
} from '@/lib/api';

function jsonResponse(body: unknown, status = 200, contentType = 'application/json'): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': contentType },
  });
}

describe('API client, URL safety, timeouts, and error mapping', () => {
  it('validates safe relative base URLs and rejects absolute or internal port URLs', () => {
    expect(resolveApiBaseUrl('')).toBe('/api/v1');
    expect(resolveApiBaseUrl('/api/v1/')).toBe('/api/v1');
    expect(() => resolveApiBaseUrl('http://127.0.0.1:8090/internal/v1')).toThrow(ApiClientError);
    expect(() => resolveApiBaseUrl('//evil.example/api')).toThrow(ApiClientError);
    expect(() => resolveApiBaseUrl('/\\evil.example/api')).toThrow(ApiClientError);
    expect(() => resolveApiBaseUrl('/api/../internal')).toThrow(ApiClientError);
    expect(() => buildRelativeEndpointUrl('/api/v1', 'https://other.host/x')).toThrow(
      ApiClientError,
    );
    expect(() => buildRelativeEndpointUrl('/api/v1', '/%2e%2e/secret')).toThrow(ApiClientError);
  });

  it('performs successful GET and POST requests with bearer header over relative /api/v1', async () => {
    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      if (url === '/api/v1/models') {
        return Promise.resolve(jsonResponse([{ modelTag: 'P6B_Hardened' }], 200));
      }
      return Promise.resolve(jsonResponse({ accepted: true }, 202));
    });

    try {
      const client = new ApiClient({
        getAccessToken: () => 'header.payload.sig',
        isTokenExpired: () => false,
        onUnauthorized: vi.fn(),
      });

      const models = await client.get<Array<{ modelTag: string }>>('/models');
      expect(models).toEqual([{ modelTag: 'P6B_Hardened' }]);
      const [calledUrl, calledInit] = fetchSpy.mock.calls[0] ?? [];
      expect(calledUrl).toBe('/api/v1/models');
      expect(calledInit?.method).toBe('GET');
      expect(calledInit?.credentials).toBe('same-origin');
      expect(calledInit?.headers).toEqual({
        Accept: 'application/json',
        Authorization: 'Bearer header.payload.sig',
      });

      const postResult = await client.post<{ accepted: boolean }, { test: number }>('/echo', {
        test: 1,
      });
      expect(postResult).toEqual({ accepted: true });
    } finally {
      fetchSpy.mockRestore();
    }
  });

  it('maps ProblemDetail statuses cleanly and sanitizes sensitive strings from errors', async () => {
    const statuses: Array<[number, string, boolean]> = [
      [400, 'VALIDATION_ERROR', false],
      [403, 'FORBIDDEN', false],
      [404, 'NOT_FOUND', false],
      [409, 'CONFLICT', false],
      [413, 'STREAM_TOO_LARGE', false],
      [422, 'INVALID_CONTENT', false],
      [429, 'RATE_LIMITED', true],
      [502, 'BAD_GATEWAY', true],
      [503, 'SERVICE_UNAVAILABLE', true],
      [504, 'GATEWAY_TIMEOUT', true],
    ];

    const client = new ApiClient({
      getAccessToken: () => 'tok',
      isTokenExpired: () => false,
      onUnauthorized: vi.fn(),
    });

    for (const [status, code, retryable] of statuses) {
      const fetchSpy = vi.spyOn(globalThis, 'fetch').mockResolvedValueOnce(
        jsonResponse(
          {
            title: 'Backend Error',
            detail: 'http://127.0.0.1:8090/internal failed\n\tat com.example.Foo',
            status,
            errorCode: code,
            instance: '/api/v1/sessions',
          },
          status,
          'application/problem+json',
        ),
      );

      try {
        await expect(client.get('/sessions')).rejects.toMatchObject({
          kind: 'http',
          status,
          code,
          retryable,
        });

        // Verify raw internal URL was scrubbed from error message
        const fetchSpy2 = vi.spyOn(globalThis, 'fetch').mockResolvedValueOnce(
          jsonResponse(
            { detail: 'http://127.0.0.1:8090 internal path', errorCode: code },
            status,
            'application/problem+json',
          ),
        );
        try {
          await client.get('/sessions');
        } catch (err) {
          expect(err).toBeInstanceOf(ApiClientError);
          expect((err as ApiClientError).message).not.toContain('8090');
          expect((err as ApiClientError).message).not.toContain('127.0.0.1');
        } finally {
          fetchSpy2.mockRestore();
        }
      } finally {
        fetchSpy.mockRestore();
      }
    }

    const fetch500 = vi.spyOn(globalThis, 'fetch').mockResolvedValueOnce(
      jsonResponse({ detail: 'java.lang.NullPointerException', errorCode: 'INTERNAL_ERROR' }, 500),
    );
    try {
      await expect(client.get('/sessions')).rejects.toMatchObject({
        status: 500,
        code: 'INTERNAL_ERROR',
        retryable: false,
        message: 'The backend encountered an unexpected server error.',
      });
    } finally {
      fetch500.mockRestore();
    }

    const fetch400Stack = vi.spyOn(globalThis, 'fetch').mockResolvedValueOnce(
      jsonResponse(
        {
          detail: 'Failed\n\tat com.somnisense.Service.handle(Service.java:42)',
          errorCode: 'BAD_INPUT',
        },
        400,
        'application/problem+json',
      ),
    );
    try {
      await expect(client.get('/sessions')).rejects.toMatchObject({
        status: 400,
        code: 'BAD_INPUT',
        message: 'The submitted request parameters failed backend validation.',
      });
    } finally {
      fetch400Stack.mockRestore();
    }
  });

  it('handles invalid JSON responses, network disconnects, cancellations, timeouts, and expired pre-flight tokens', async () => {
    const onUnauthorized = vi.fn();
    const client = new ApiClient({
      getAccessToken: () => 'tok',
      isTokenExpired: () => false,
      onUnauthorized,
    });

    // Invalid JSON on 200
    const badJsonSpy = vi
      .spyOn(globalThis, 'fetch')
      .mockResolvedValueOnce(new Response('{invalid-json', { status: 200 }));
    try {
      await expect(client.get('/models')).rejects.toMatchObject({
        kind: 'parse',
        code: 'INVALID_JSON_RESPONSE',
        retryable: false,
      });
    } finally {
      badJsonSpy.mockRestore();
    }

    // Network error
    const networkSpy = vi
      .spyOn(globalThis, 'fetch')
      .mockRejectedValueOnce(new TypeError('Failed to fetch'));
    try {
      await expect(client.get('/models')).rejects.toMatchObject({
        kind: 'network',
        code: 'NETWORK_ERROR',
        retryable: true,
      });
    } finally {
      networkSpy.mockRestore();
    }

    // Caller cancellation
    const controller = new AbortController();
    const abortSpy = vi.spyOn(globalThis, 'fetch').mockImplementationOnce((_url, init) => {
      return new Promise((_resolve, reject) => {
        init?.signal?.addEventListener('abort', () => {
          reject(new DOMException('Aborted', 'AbortError'));
        });
      });
    });
    const pendingAbort = client.get('/models', { signal: controller.signal });
    controller.abort();
    await expect(pendingAbort).rejects.toMatchObject({
      kind: 'aborted',
      code: 'REQUEST_ABORTED',
      retryable: false,
    });
    abortSpy.mockRestore();

    // Timeout
    const timeoutSpy = vi.spyOn(globalThis, 'fetch').mockImplementationOnce((_url, init) => {
      return new Promise((_resolve, reject) => {
        init?.signal?.addEventListener('abort', () => {
          reject(new DOMException('Timed out', 'AbortError'));
        });
      });
    });
    await expect(client.get('/models', { timeoutMs: 15 })).rejects.toMatchObject({
      kind: 'timeout',
      code: 'REQUEST_TIMEOUT',
      retryable: true,
    });
    timeoutSpy.mockRestore();

    // Pre-flight expired token does not hit fetch
    const expiredClient = new ApiClient({
      getAccessToken: () => 'expired.jwt.tok',
      isTokenExpired: () => true,
      onUnauthorized,
    });
    const noFetchSpy = vi.spyOn(globalThis, 'fetch');
    await expect(expiredClient.get('/models')).rejects.toMatchObject({
      status: 401,
      code: 'SESSION_EXPIRED',
    });
    expect(noFetchSpy).not.toHaveBeenCalled();
    expect(onUnauthorized).toHaveBeenCalledWith('SESSION_EXPIRED');
    noFetchSpy.mockRestore();

    // Body-read cancellation normalizes to ApiClientError
    const bodyAbortController = new AbortController();
    const fakeResponse = {
      ok: true,
      status: 200,
      headers: new Headers({ 'Content-Type': 'application/json' }),
      text: () => Promise.reject(new DOMException('Aborted', 'AbortError')),
    } as unknown as Response;
    const bodyAbortSpy = vi.spyOn(globalThis, 'fetch').mockResolvedValueOnce(fakeResponse);
    bodyAbortController.abort();
    await expect(client.get('/models', { signal: bodyAbortController.signal })).rejects.toMatchObject(
      {
        kind: 'aborted',
        code: 'REQUEST_ABORTED',
      },
    );
    bodyAbortSpy.mockRestore();

    // Stale-token 401 does not invalidate a newer active token
    let activeToken = 'old.jwt.token';
    const staleOnUnauthorized = vi.fn();
    const raceClient = new ApiClient({
      getAccessToken: () => activeToken,
      isTokenExpired: () => false,
      onUnauthorized: staleOnUnauthorized,
    });
    const stale401Spy = vi.spyOn(globalThis, 'fetch').mockImplementationOnce(() => {
      activeToken = 'new.jwt.token';
      return Promise.resolve(jsonResponse({ title: 'Expired', status: 401 }, 401));
    });
    await expect(raceClient.get('/models')).rejects.toMatchObject({ status: 401 });
    expect(staleOnUnauthorized).not.toHaveBeenCalled();
    stale401Spy.mockRestore();
  });
});
