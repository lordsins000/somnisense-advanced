import { useEffect, useState } from 'react';
import { useMutation, useQueryClient } from '@tanstack/react-query';
import type { CreateRunRequest, PredictionRunResponse } from '@/types/api';
import { ApiClientError } from '@/lib/api';
import { useAuth } from '@/lib/auth';
import { queryKeys } from '@/lib/query';

export interface EnqueueRunVariables {
  sessionId: string;
  request: CreateRunRequest;
}

interface EnqueueFlightHandle {
  nextController: () => AbortController;
  clear: (target?: AbortController) => void;
  abortActive: () => void;
}

function createEnqueueFlightHandle(): EnqueueFlightHandle {
  let active: AbortController | null = null;
  return {
    nextController(): AbortController {
      active?.abort();
      active = new AbortController();
      return active;
    },
    clear(target?: AbortController): void {
      if (!target || active === target) {
        active = null;
      }
    },
    abortActive(): void {
      active?.abort();
      active = null;
    },
  };
}

export function useEnqueueRunMutation() {
  const { apiClient, status } = useAuth();
  const queryClient = useQueryClient();
  const [flight] = useState(createEnqueueFlightHandle);

  useEffect(() => {
    if (status !== 'authenticated') {
      flight.abortActive();
    }
  }, [flight, status]);

  useEffect(() => {
    return () => {
      flight.abortActive();
    };
  }, [flight]);

  return useMutation<PredictionRunResponse, Error, EnqueueRunVariables>({
    retry: false,
    mutationFn: async ({ sessionId, request }) => {
      const controller = flight.nextController();
      try {
        return await apiClient.enqueuePredictionRun(sessionId, request, controller.signal);
      } finally {
        flight.clear(controller);
      }
    },
    onSuccess: async (_data, variables) => {
      await queryClient.invalidateQueries({
        queryKey: queryKeys.runs.bySession(variables.sessionId),
      });
    },
    onError: async (error, variables) => {
      if (error instanceof ApiClientError && error.code === 'RUN_ALREADY_IN_PROGRESS') {
        await queryClient.invalidateQueries({
          queryKey: queryKeys.runs.bySession(variables.sessionId),
        });
      }
    },
  });
}
