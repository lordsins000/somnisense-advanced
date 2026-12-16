import { useQuery } from '@tanstack/react-query';
import { useAuth } from '@/lib/auth';
import { queryKeys } from '@/lib/query';

export function useSessionsQuery(enabled = true) {
  const { apiClient, status } = useAuth();

  return useQuery({
    queryKey: queryKeys.sessions.lists(),
    queryFn: ({ signal }) => apiClient.listSessions(signal),
    enabled: enabled && status === 'authenticated',
  });
}
