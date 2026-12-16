import { useMemo, type ReactNode } from 'react';
import type { QueryClient } from '@tanstack/react-query';
import type { AuthMode } from '@/types/api';
import { AuthProvider, type AuthAdapter } from '@/lib/auth';
import { createAppQueryClient, QueryProvider } from '@/lib/query';

export interface AppProvidersProps {
  children: ReactNode;
  queryClient?: QueryClient;
  authAdapterOverride?: AuthAdapter;
  initialAuthMode?: AuthMode;
}

export function AppProviders({
  children,
  queryClient,
  authAdapterOverride,
  initialAuthMode,
}: AppProvidersProps) {
  const resolvedClient = useMemo(
    () => queryClient ?? createAppQueryClient(),
    [queryClient],
  );

  return (
    <QueryProvider client={resolvedClient}>
      <AuthProvider adapterOverride={authAdapterOverride} initialMode={initialAuthMode}>
        {children}
      </AuthProvider>
    </QueryProvider>
  );
}
