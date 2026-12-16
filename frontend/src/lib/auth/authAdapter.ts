import {
  SOMNISENSE_ROLES,
  type AuthLogoutResponse,
  type AuthMode,
  type AuthSession,
  type CurrentAccountResponse,
  type LocalDevTokenRequest,
  type LocalDevTokenResponse,
  type SomnisenseRole,
} from '@/types/api';
import { ApiClient, ApiClientError, readCsrfCookieToken } from '@/lib/api';
import { parseJwtSessionMetadata } from './jwtClaims';

export interface AuthTokenResult {
  accessToken: string;
  expiresAtMs: number;
  session: AuthSession;
}

export interface AuthAdapter {
  readonly mode: AuthMode;
  readonly label: string;
  signIn: (request: LocalDevTokenRequest, signal?: AbortSignal) => Promise<AuthTokenResult>;
  startInteractiveLogin?: () => void;
  loadCurrentSession?: (signal?: AbortSignal) => Promise<AuthSession | null>;
  signOut: () => Promise<void> | void;
}

export function resolveAuthMode(
  isDev: boolean = import.meta.env.DEV,
  configuredMode?: string,
): AuthMode {
  const envValue: unknown = configuredMode ?? import.meta.env.VITE_AUTH_MODE;
  const trimmed = typeof envValue === 'string' ? envValue.trim() : undefined;
  if (trimmed === 'oidc-unconfigured') {
    return 'oidc-unconfigured';
  }
  // Never permit local-dev token minting outside active dev mode
  if (!isDev) {
    return 'bff-oidc';
  }
  if (trimmed === 'bff-oidc') {
    return 'bff-oidc';
  }
  return 'local-dev';
}

export function createLocalDevAuthAdapter(apiClient: ApiClient): AuthAdapter {
  return {
    mode: 'local-dev',
    label: 'Local Dev Auth (@Profile("local") only)',
    async signIn(request: LocalDevTokenRequest, signal?: AbortSignal): Promise<AuthTokenResult> {
      const subject = request.subject.trim();
      if (subject.length === 0 || request.roles.length === 0) {
        throw new ApiClientError({
          kind: 'http',
          status: 400,
          code: 'VALIDATION_ERROR',
          title: 'Invalid Sign-In Request',
          message: 'Both subject and at least one role are required for local dev auth.',
          retryable: false,
        });
      }

      let tokenResponse: LocalDevTokenResponse;
      try {
        tokenResponse = await apiClient.requestControlPlane<LocalDevTokenResponse, LocalDevTokenRequest>(
          '/dev-auth/token',
          {
            method: 'POST',
            body: { subject, roles: request.roles },
            signal,
          },
        );
      } catch (error) {
        if (
          error instanceof ApiClientError &&
          error.kind === 'http' &&
          (error.status === 401 || error.status === 403 || error.status === 404 || error.status === 405)
        ) {
          throw new ApiClientError({
            kind: 'http',
            status: error.status,
            code: 'DEV_AUTH_DISABLED',
            title: 'Local Dev Auth Disabled',
            message:
              'Local development token minting is disabled on the backend (requires active local profile and local-dev-auth-enabled=true).',
            retryable: false,
          });
        }
        throw error;
      }

      const parsed = parseJwtSessionMetadata(
        tokenResponse.accessToken,
        tokenResponse.expiresInSeconds,
        'local-dev',
      );
      if (parsed === null) {
        throw new ApiClientError({
          kind: 'parse',
          status: null,
          code: 'INVALID_JWT_RESPONSE',
          title: 'Invalid Token Payload',
          message: 'The gateway returned an unreadable authentication token.',
          retryable: false,
        });
      }

      return {
        accessToken: tokenResponse.accessToken,
        expiresAtMs: parsed.expiresAtMs,
        session: parsed.session,
      };
    },
    signOut(): void {
      // Stateless backend JWT auth has no server-side logout revocation endpoint in local-dev mode
    },
  };
}

function normalizeRolesFromAccount(account: CurrentAccountResponse): readonly SomnisenseRole[] {
  const validRoleSet = new Set<string>(SOMNISENSE_ROLES);
  const roles = new Set<SomnisenseRole>();
  if (account.accountStatus === 'ACTIVE') {
    for (const r of account.platformRoles) {
      if (validRoleSet.has(r)) {
        roles.add(r as SomnisenseRole);
      }
    }
    for (const membership of account.tenantMemberships) {
      if (membership.membershipStatus === 'ACTIVE' && validRoleSet.has(membership.tenantRole)) {
        roles.add(membership.tenantRole as SomnisenseRole);
      }
    }
  }
  return Array.from(roles);
}

export function createBffOidcAuthAdapter(
  apiClient: ApiClient,
  navigate: (url: string) => void = (url) => window.location.assign(url),
): AuthAdapter {
  return {
    mode: 'bff-oidc',
    label: 'OIDC BFF Session (Authorization Code + PKCE)',
    signIn(): Promise<AuthTokenResult> {
      navigate('/oauth2/authorization/keycloak');
      return Promise.reject(
        new ApiClientError({
          kind: 'config',
          status: null,
          code: 'OIDC_REDIRECT_INITIATED',
          title: 'OIDC Interactive Redirect',
          message: 'Use Sign In with Keycloak SSO to authenticate via the backend BFF.',
          retryable: false,
        }),
      );
    },
    startInteractiveLogin(): void {
      navigate('/oauth2/authorization/keycloak');
    },
    async loadCurrentSession(signal?: AbortSignal): Promise<AuthSession | null> {
      try {
        const account = await apiClient.get<CurrentAccountResponse>('/auth/me', {
          signal,
          notifyOnUnauthorized: false,
        });
        // Eagerly materialize CSRF token cookie for subsequent mutating SPA calls.
        try {
          await apiClient.get('/auth/csrf', { signal, notifyOnUnauthorized: false });
        } catch {
          // Non-fatal if already present in XSRF-TOKEN cookie
        }
        return {
          subject: account.oidcSubject,
          displayName: account.displayName ?? account.oidcSubject,
          accountStatus: account.accountStatus,
          roles: normalizeRolesFromAccount(account),
          issuer: account.oidcIssuer,
          issuedAtIso: account.activatedAt ?? account.createdAt,
          expiresAtIso: new Date(Date.now() + 30 * 60_000).toISOString(),
          authMode: 'bff-oidc',
        };
      } catch (err) {
        if (err instanceof ApiClientError && err.kind === 'http' && err.status === 401) {
          return null;
        }
        if (
          err instanceof ApiClientError &&
          err.kind === 'http' &&
          err.status === 403 &&
          err.code === 'ACCOUNT_SUSPENDED'
        ) {
          try {
            await apiClient.get('/auth/csrf', { signal, notifyOnUnauthorized: false });
          } catch {
            // Non-fatal if already present in XSRF-TOKEN cookie
          }
          return {
            subject: 'suspended-account',
            displayName: 'Suspended Account',
            accountStatus: 'SUSPENDED',
            roles: [],
            issuer: null,
            issuedAtIso: null,
            expiresAtIso: new Date(Date.now() + 30 * 60_000).toISOString(),
            authMode: 'bff-oidc',
          };
        }
        throw err;
      }
    },
    async signOut(): Promise<void> {
      if (readCsrfCookieToken() === null) {
        try {
          await apiClient.get('/auth/csrf', { notifyOnUnauthorized: false });
        } catch {
          // Best-effort CSRF bootstrap before logout
        }
      }
      try {
        const result = await apiClient.post<AuthLogoutResponse>('/auth/logout', undefined, {
          notifyOnUnauthorized: false,
        });
        if (result?.idpLogoutUrl) {
          navigate(result.idpLogoutUrl);
        }
      } catch {
        // BFF local state is always cleared even if gateway logout call failed or session already expired
      }
    },
  };
}

export function createOidcUnconfiguredAdapter(): AuthAdapter {
  return {
    mode: 'oidc-unconfigured',
    label: 'OIDC Pending Configuration',
    signIn(): Promise<AuthTokenResult> {
      return Promise.reject(
        new ApiClientError({
          kind: 'config',
          status: null,
          code: 'OIDC_NOT_CONFIGURED',
          title: 'OIDC Authentication Not Yet Integrated',
          message:
            'Production OIDC PKCE / BFF browser session integration requires enabled IdP configuration. Local development token minting is unavailable in production mode.',
          retryable: false,
        }),
      );
    },
    signOut(): void {},
  };
}
