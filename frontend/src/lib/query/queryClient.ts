import { QueryClient, type QueryKey } from '@tanstack/react-query';
import { ApiClientError } from '@/lib/api';

declare module '@tanstack/react-query' {
  interface Register {
    defaultError: ApiClientError;
  }
}

export const DEFAULT_STALE_TIME_MS = 30_000;
export const DEFAULT_GC_TIME_MS = 300_000;
export const MAX_TRANSIENT_QUERY_RETRIES = 2;

export function shouldRetryQuery(failureCount: number, error: unknown): boolean {
  if (!(error instanceof ApiClientError)) {
    return false;
  }
  if (!error.retryable) {
    return false;
  }
  return failureCount < MAX_TRANSIENT_QUERY_RETRIES;
}

export function computeRetryDelay(attemptIndex: number): number {
  return Math.min(1_000 * 2 ** attemptIndex, 8_000);
}

export function createAppQueryClient(): QueryClient {
  return new QueryClient({
    defaultOptions: {
      queries: {
        staleTime: DEFAULT_STALE_TIME_MS,
        gcTime: DEFAULT_GC_TIME_MS,
        refetchOnWindowFocus: false,
        retry: shouldRetryQuery,
        retryDelay: computeRetryDelay,
      },
      mutations: {
        retry: false,
      },
    },
  });
}

export async function invalidateQueryKeys(
  queryClient: QueryClient,
  keys: readonly QueryKey[],
): Promise<void> {
  await Promise.all(keys.map((queryKey) => queryClient.invalidateQueries({ queryKey })));
}
