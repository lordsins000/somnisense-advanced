import { useCallback, useEffect, useMemo, useState, type ReactNode } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import type {
  AuthMode,
  AuthSession,
  AuthStatus,
  AuthTerminationReason,
  LocalDevTokenRequest,
  SomnisenseRole,
} from '@/types/api';
import { ApiClient, ApiClientError } from '@/lib/api';
import {
  createBffOidcAuthAdapter,
  createLocalDevAuthAdapter,
  createOidcUnconfiguredAdapter,
  resolveAuthMode,
  type AuthAdapter,
} from './authAdapter';
import { AuthContext, type AuthContextValue } from './authContext';
import { createExpiryTimerController, createInMemoryTokenStore } from './tokenStore';

export interface AuthProviderProps {
  children: ReactNode;
  adapterOverride?: AuthAdapter;
  initialMode?: AuthMode;
}

interface SignInFlightController {
  nextSignal: () => AbortSignal;
  abortCurrent: () => void;
  nextSessionId: () => string;
}

function createInMemoryTenantStore() {
  let current: string | null = null;
  return {
    get(): string | null {
      return current;
    },
    set(next: string | null): void {
      current = next;
    },
    clear(): void {
      current = null;
    },
  };
}

function createSignInFlightController(): SignInFlightController {
  let activeController: AbortController | null = null;
  let seq = 0;
  return {
    nextSignal(): AbortSignal {
      activeController?.abort();
      activeController = new AbortController();
      return activeController.signal;
    },
    abortCurrent(): void {
      activeController?.abort();
      activeController = null;
    },
    nextSessionId(): string {
      seq += 1;
      return `session-${seq}-${Date.now()}`;
    },
  };
}

export function AuthProvider({
  children,
  adapterOverride,
  initialMode,
}: AuthProviderProps) {
  const queryClient = useQueryClient();
  const [tokenStore] = useState(createInMemoryTokenStore);
  const [tenantStore] = useState(createInMemoryTenantStore);
  const [expiryTimer] = useState(createExpiryTimerController);
  const [signInFlight] = useState(createSignInFlightController);

  const initialRequiresBootstrap = useMemo(() => {
    if (adapterOverride) {
      return Boolean(adapterOverride.loadCurrentSession);
    }
    const mode = initialMode
      ? (!import.meta.env.DEV && initialMode === 'local-dev' ? resolveAuthMode() : initialMode)
      : resolveAuthMode();
    return mode === 'bff-oidc';
  }, [adapterOverride, initialMode]);

  const [status, setStatus] = useState<AuthStatus>(() =>
    initialRequiresBootstrap ? 'loading' : 'unauthenticated',
  );
  const [session, setSession] = useState<AuthSession | null>(null);
  const [error, setError] = useState<ApiClientError | null>(null);
  const [terminationReason, setTerminationReason] = useState<AuthTerminationReason | null>(null);
  const [activeTenantId, setActiveTenantIdState] = useState<string | null>(null);

  const setActiveTenantId = useCallback(
    (nextTenantId: string | null) => {
      const normalized = nextTenantId && nextTenantId.trim().length > 0 ? nextTenantId.trim() : null;
      if (tenantStore.get() === normalized) {
        return;
      }
      tenantStore.set(normalized);
      setActiveTenantIdState(normalized);
      void queryClient.invalidateQueries();
    },
    [queryClient, tenantStore],
  );

  const invalidateSession = useCallback(
    (reason: AuthTerminationReason) => {
      const hadToken = tokenStore.getToken() !== null;
      expiryTimer.clear();
      tokenStore.clear();
      tenantStore.clear();
      setActiveTenantIdState(null);
      queryClient.clear();

      setSession(null);
      setStatus('unauthenticated');
      if (hadToken || reason !== 'SIGNED_OUT') {
        setTerminationReason(reason);
      }
      if (reason === 'SESSION_EXPIRED' || reason === 'UNAUTHORIZED_401') {
        setError(
          new ApiClientError({
            kind: 'http',
            status: 401,
            code: reason,
            title: reason === 'SESSION_EXPIRED' ? 'Session Expired' : 'Session Unauthorized',
            message:
              reason === 'SESSION_EXPIRED'
                ? 'Your session expired and cached private data was cleared.'
                : 'The backend rejected the active session (HTTP 401). Cached private data was cleared.',
            retryable: false,
          }),
        );
      }
    },
    [expiryTimer, queryClient, tenantStore, tokenStore],
  );

  const resolvedMode = useMemo(() => {
    if (adapterOverride) {
      return adapterOverride.mode;
    }
    return initialMode
      ? (!import.meta.env.DEV && initialMode === 'local-dev' ? resolveAuthMode() : initialMode)
      : resolveAuthMode();
  }, [adapterOverride, initialMode]);

  const apiClient = useMemo(
    () =>
      new ApiClient({
        getAccessToken: () => tokenStore.getToken(),
        isTokenExpired: () => tokenStore.isExpired(),
        onUnauthorized: (reason) => invalidateSession(reason),
        getActiveTenantId: () => tenantStore.get(),
        shouldRefreshMissingCsrfCookie: () => resolvedMode === 'bff-oidc',
      }),
    [invalidateSession, resolvedMode, tenantStore, tokenStore],
  );

  const adapter = useMemo<AuthAdapter>(() => {
    if (adapterOverride) {
      return adapterOverride;
    }
    if (resolvedMode === 'local-dev') {
      return createLocalDevAuthAdapter(apiClient);
    }
    if (resolvedMode === 'bff-oidc') {
      return createBffOidcAuthAdapter(apiClient);
    }
    return createOidcUnconfiguredAdapter();
  }, [adapterOverride, apiClient, resolvedMode]);

  useEffect(() => {
    if (!adapter.loadCurrentSession) {
      return undefined;
    }
    const ctrl = new AbortController();
    void adapter
      .loadCurrentSession(ctrl.signal)
      .then((loaded) => {
        if (ctrl.signal.aborted) {
          return;
        }
        if (loaded !== null) {
          setSession(loaded);
          setStatus('authenticated');
        } else {
          setSession(null);
          setStatus('unauthenticated');
        }
      })
      .catch((err: unknown) => {
        if (ctrl.signal.aborted) {
          return;
        }
        setSession(null);
        if (err instanceof ApiClientError && err.status === 401) {
          setStatus('unauthenticated');
          return;
        }
        setStatus('error');
        if (err instanceof ApiClientError) {
          setError(err);
        } else {
          setError(
            new ApiClientError({
              kind: 'network',
              status: null,
              code: 'AUTH_BOOTSTRAP_ERROR',
              title: 'Authentication Bootstrap Failed',
              message: 'Unable to verify authentication session with the backend gateway.',
              retryable: true,
            }),
          );
        }
      });
    return () => {
      ctrl.abort();
    };
  }, [adapter]);

  useEffect(() => {
    return () => {
      expiryTimer.clear();
      signInFlight.abortCurrent();
      tokenStore.clear();
    };
  }, [expiryTimer, signInFlight, tokenStore]);

  const signInWithLocalDev = useCallback(
    async (request: LocalDevTokenRequest): Promise<boolean> => {
      const signal = signInFlight.nextSignal();

      expiryTimer.clear();
      tokenStore.clear();
      queryClient.clear();

      setStatus('loading');
      setError(null);
      setTerminationReason(null);

      try {
        const result = await adapter.signIn(request, signal);
        if (signal.aborted) {
          return false;
        }
        tokenStore.setToken(result.accessToken, result.expiresAtMs);
        expiryTimer.schedule(result.expiresAtMs, () => invalidateSession('SESSION_EXPIRED'));
        setSession({
          ...result.session,
          sessionId: result.session.sessionId ?? signInFlight.nextSessionId(),
        });
        setStatus('authenticated');
        setError(null);
        return true;
      } catch (err) {
        if (signal.aborted) {
          return false;
        }
        tokenStore.clear();
        setSession(null);
        if (err instanceof ApiClientError) {
          setError(err);
        } else {
          setError(
            new ApiClientError({
              kind: 'network',
              status: null,
              code: 'AUTH_FAILED',
              title: 'Authentication Failed',
              message: 'Unable to complete authentication against the backend gateway.',
              retryable: false,
            }),
          );
        }
        setStatus('error');
        return false;
      }
    },
    [adapter, expiryTimer, invalidateSession, queryClient, signInFlight, tokenStore],
  );

  const signInWithOidc = useCallback(() => {
    signInFlight.abortCurrent();
    setError(null);
    setTerminationReason(null);
    if (adapter.startInteractiveLogin) {
      adapter.startInteractiveLogin();
    } else {
      window.location.assign('/oauth2/authorization/keycloak');
    }
  }, [adapter, signInFlight]);

  const signOut = useCallback(() => {
    const wasAuthenticated = status === 'authenticated';
    signInFlight.abortCurrent();
    void Promise.resolve(adapter.signOut()).catch(() => undefined);
    setError(null);
    invalidateSession('SIGNED_OUT');
    if (wasAuthenticated) {
      setTerminationReason('SIGNED_OUT');
    }
  }, [adapter, invalidateSession, signInFlight, status]);

  const clearError = useCallback(() => {
    setError(null);
    setStatus((prev) => (prev === 'error' ? 'unauthenticated' : prev));
  }, []);

  const hasRole = useCallback(
    (role: SomnisenseRole): boolean => {
      if (status !== 'authenticated' || session === null) {
        return false;
      }
      return session.roles.includes(role);
    },
    [session, status],
  );

  const hasAnyRole = useCallback(
    (roles: readonly SomnisenseRole[]): boolean => {
      if (status !== 'authenticated' || session === null) {
        return false;
      }
      return roles.some((role) => session.roles.includes(role));
    },
    [session, status],
  );

  const value = useMemo<AuthContextValue>(
    () => ({
      status,
      session,
      error,
      terminationReason,
      authMode: adapter.mode,
      authModeLabel: adapter.label,
      apiClient,
      activeTenantId,
      setActiveTenantId,
      signInWithLocalDev,
      signInWithOidc,
      signOut,
      clearError,
      hasRole,
      hasAnyRole,
    }),
    [
      activeTenantId,
      adapter.label,
      adapter.mode,
      apiClient,
      clearError,
      error,
      hasAnyRole,
      hasRole,
      session,
      setActiveTenantId,
      signInWithLocalDev,
      signInWithOidc,
      signOut,
      status,
      terminationReason,
    ],
  );

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}
