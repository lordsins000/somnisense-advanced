import { useEffect, useRef } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import type { JobStatus } from '@/types/api';
import { useAuth } from '@/lib/auth';
import { queryKeys } from '@/lib/query';
import { isValidUuid } from '@/lib/recordings';
import { isActiveJobStatus, isTerminalJobStatus } from '@/lib/inference';

export const RUN_POLL_INTERVAL_MS = 2_500;

export interface UseRunsQueryOptions {
  enabled?: boolean;
  pollWhenActive?: boolean;
}

export function useRunsQuery(sessionId: string | undefined, options: UseRunsQueryOptions = {}) {
  const { enabled = true, pollWhenActive = true } = options;
  const { apiClient, status } = useAuth();
  const queryClient = useQueryClient();
  const validId = isValidUuid(sessionId);

  const query = useQuery({
    queryKey: queryKeys.runs.list(validId && sessionId ? sessionId : 'invalid'),
    queryFn: ({ signal }) => {
      if (!sessionId || !isValidUuid(sessionId)) {
        return Promise.reject(new Error('Invalid session identifier'));
      }
      return apiClient.listPredictionRuns(sessionId, signal);
    },
    enabled: enabled && status === 'authenticated' && validId,
    refetchInterval: (q) => {
      if (!pollWhenActive || q.state.status === 'error' || q.state.error !== null) {
        return false;
      }
      const runs = q.state.data ?? [];
      return runs.some((run) => isActiveJobStatus(run.jobStatus)) ? RUN_POLL_INTERVAL_MS : false;
    },
  });

  // Track active -> terminal transitions so session lifecycleStatus & run details refresh cleanly.
  const prevStatusMapRef = useRef<Map<string, JobStatus>>(new Map());
  useEffect(() => {
    const items = query.data;
    if (!items || !validId || !sessionId) {
      return;
    }
    const transitionedRunIds: string[] = [];
    const nextMap = new Map<string, JobStatus>();
    for (const run of items) {
      nextMap.set(run.runId, run.jobStatus);
      const prev = prevStatusMapRef.current.get(run.runId);
      if (prev && isActiveJobStatus(prev) && isTerminalJobStatus(run.jobStatus)) {
        transitionedRunIds.push(run.runId);
      }
    }
    prevStatusMapRef.current = nextMap;

    if (transitionedRunIds.length > 0) {
      void Promise.all([
        queryClient.invalidateQueries({ queryKey: queryKeys.sessions.all }),
        ...transitionedRunIds.map((runId) =>
          queryClient.invalidateQueries({ queryKey: queryKeys.runs.detail(sessionId, runId) }),
        ),
      ]);
    }
  }, [query.data, queryClient, sessionId, validId]);

  return query;
}
