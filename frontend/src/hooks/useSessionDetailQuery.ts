import { useQuery } from '@tanstack/react-query';
import { useAuth } from '@/lib/auth';
import { queryKeys } from '@/lib/query';
import { isValidUuid } from '@/lib/recordings';

export function useSessionDetailQuery(sessionId: string | undefined, enabled = true) {
  const { apiClient, status } = useAuth();
  const validId = isValidUuid(sessionId);

  return useQuery({
    queryKey: queryKeys.sessions.detail(validId && sessionId ? sessionId : 'invalid'),
    queryFn: ({ signal }) => {
      if (!sessionId || !isValidUuid(sessionId)) {
        return Promise.reject(new Error('Invalid session identifier'));
      }
      return apiClient.getSessionDetail(sessionId, signal);
    },
    enabled: enabled && status === 'authenticated' && validId,
  });
}
