import { createContext, useContext } from 'react';
import type {
  AuthMode,
  AuthSession,
  AuthStatus,
  AuthTerminationReason,
  LocalDevTokenRequest,
  SomnisenseRole,
} from '@/types/api';
import type { ApiClient, ApiClientError } from '@/lib/api';

export interface AuthContextValue {
  status: AuthStatus;
  session: AuthSession | null;
  error: ApiClientError | null;
  terminationReason: AuthTerminationReason | null;
  authMode: AuthMode;
  authModeLabel: string;
  apiClient: ApiClient;
  activeTenantId: string | null;
  setActiveTenantId: (tenantId: string | null) => void;
  signInWithLocalDev: (request: LocalDevTokenRequest) => Promise<boolean>;
  signInWithOidc: () => void;
  signOut: () => void;
  clearError: () => void;
  hasRole: (role: SomnisenseRole) => boolean;
  hasAnyRole: (roles: readonly SomnisenseRole[]) => boolean;
}

export const AuthContext = createContext<AuthContextValue | null>(null);

export function useOptionalAuth(): AuthContextValue | null {
  return useContext(AuthContext);
}

export function useAuth(): AuthContextValue {
  const ctx = useContext(AuthContext);
  if (ctx === null) {
    throw new Error('useAuth must be used within an AuthProvider.');
  }
  return ctx;
}
