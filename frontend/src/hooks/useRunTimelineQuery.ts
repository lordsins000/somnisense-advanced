import { useQuery } from '@tanstack/react-query';
import type { JobStatus, TimelineSliceParams, TimelineSliceResponse } from '@/types/api';
import { ApiClientError } from '@/lib/api';
import { useAuth } from '@/lib/auth';
import { canFetchRunEvents } from '@/lib/inference';
import { queryKeys } from '@/lib/query';
import { isValidUuid } from '@/lib/recordings';

export interface UseRunTimelineQueryOptions {
  params?: TimelineSliceParams;
  enabled?: boolean;
}

export function useRunTimelineQuery(
  sessionId: string | undefined,
  runId: string | undefined,
  jobStatus: JobStatus | undefined | null,
  options: UseRunTimelineQueryOptions = {},
) {
  const { params, enabled = true } = options;
  const { apiClient, status } = useAuth();
  const validSession = isValidUuid(sessionId);
  const validRun = isValidUuid(runId);
  const statusEligible = canFetchRunEvents(jobStatus);

  const normalizedParams: TimelineSliceParams = {
    startS: params?.startS ?? 0,
    endS: params?.endS ?? null,
    downsampleFactor: params?.downsampleFactor ?? 1,
  };

  return useQuery<TimelineSliceResponse, Error>({
    queryKey: queryKeys.runs.timeline(
      validSession && sessionId ? sessionId : 'invalid-session',
      validRun && runId ? runId : 'invalid-run',
      normalizedParams,
    ),
    queryFn: ({ signal }) => {
      if (!sessionId || !isValidUuid(sessionId)) {
        return Promise.reject(new Error('Invalid session identifier'));
      }
      if (!runId || !isValidUuid(runId)) {
        return Promise.reject(new Error('Invalid prediction run identifier'));
      }
      return apiClient.getPredictionRunTimeline(sessionId, runId, normalizedParams, signal);
    },
    enabled:
      enabled && status === 'authenticated' && validSession && validRun && statusEligible,
    staleTime: 300_000,
    gcTime: 60_000,
    retry: (failureCount, error) => {
      if (error instanceof ApiClientError) {
        return error.retryable && error.kind !== 'timeout' && failureCount < 1;
      }
      return false;
    },
    placeholderData: (prev) =>
      prev && prev.runId === runId && prev.sessionId === sessionId ? prev : undefined,
  });
}
