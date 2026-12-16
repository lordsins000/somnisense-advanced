import { useQuery } from '@tanstack/react-query';
import { useAuth } from '@/lib/auth';
import { queryKeys } from '@/lib/query';
import { isValidUuid } from '@/lib/recordings';

export function useQualityAssessmentsQuery(sessionId: string | undefined, enabled = true) {
  const { apiClient, status } = useAuth();
  const validId = isValidUuid(sessionId);

  return useQuery({
    queryKey: queryKeys.quality.list(validId && sessionId ? sessionId : 'invalid'),
    queryFn: ({ signal }) => {
      if (!sessionId || !isValidUuid(sessionId)) {
        return Promise.reject(new Error('Invalid session identifier'));
      }
      return apiClient.listQualityAssessments(sessionId, signal);
    },
    enabled: enabled && status === 'authenticated' && validId,
  });
}
