import { useCallback, useEffect, useState } from 'react';
import { useMutation, useQueryClient } from '@tanstack/react-query';
import type { QcRuleProfile, QualityAssessmentResponse } from '@/types/api';
import { useAuth } from '@/lib/auth';
import { queryKeys } from '@/lib/query';

export interface RunQualityCheckVariables {
  sessionId: string;
  qcRuleProfile: QcRuleProfile;
}

interface QualityFlightHandle {
  nextController: () => AbortController;
  clear: (target?: AbortController) => void;
  abortActive: () => void;
}

function createQualityFlightHandle(): QualityFlightHandle {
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

export function useRunQualityCheckMutation() {
  const { apiClient, status } = useAuth();
  const queryClient = useQueryClient();
  const [flight] = useState(createQualityFlightHandle);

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

  const mutation = useMutation<QualityAssessmentResponse, Error, RunQualityCheckVariables>({
    retry: false,
    mutationFn: async ({ sessionId, qcRuleProfile }) => {
      const controller = flight.nextController();
      try {
        return await apiClient.runQualityCheck(
          sessionId,
          { qcRuleProfile },
          controller.signal,
        );
      } finally {
        flight.clear(controller);
      }
    },
    onSuccess: async (_data, variables) => {
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: queryKeys.quality.bySession(variables.sessionId) }),
        queryClient.invalidateQueries({ queryKey: queryKeys.sessions.all }),
      ]);
    },
  });

  const cancelQualityCheck = useCallback(() => {
    flight.abortActive();
  }, [flight]);

  return {
    ...mutation,
    cancelQualityCheck,
  };
}
