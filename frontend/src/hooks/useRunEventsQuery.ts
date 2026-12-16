import { useQuery } from '@tanstack/react-query';
import type { JobStatus } from '@/types/api';
import { useAuth } from '@/lib/auth';
import { queryKeys } from '@/lib/query';
import { isValidUuid } from '@/lib/recordings';
import { canFetchRunEvents } from '@/lib/inference';

export function useRunEventsQuery(
  sessionId: string | undefined,
  runId: string | undefined,
  jobStatus: JobStatus | undefined | null,
  enabled = true,
) {
  const { apiClient, status } = useAuth();
  const validSession = isValidUuid(sessionId);
  const validRun = isValidUuid(runId);
  const statusEligible = canFetchRunEvents(jobStatus);

  return useQuery({
    queryKey: queryKeys.runs.events(
      validSession && sessionId ? sessionId : 'invalid-session',
      validRun && runId ? runId : 'invalid-run',
    ),
    queryFn: ({ signal }) => {
      if (!sessionId || !isValidUuid(sessionId)) {
        return Promise.reject(new Error('Invalid session identifier'));
      }
      if (!runId || !isValidUuid(runId)) {
        return Promise.reject(new Error('Invalid prediction run identifier'));
      }
      return apiClient.getPredictionRunEvents(sessionId, runId, signal);
    },
    enabled: enabled && status === 'authenticated' && validSession && validRun && statusEligible,
  });
}
