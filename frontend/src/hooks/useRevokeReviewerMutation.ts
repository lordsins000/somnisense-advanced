import { useMutation, useQueryClient } from '@tanstack/react-query';
import type { ApiClientError } from '@/lib/api';
import { useAuth } from '@/lib/auth';
import { queryKeys } from '@/lib/query';

export interface RevokeReviewerVariables {
  sessionId: string;
  reviewerSubject: string;
}

export function useRevokeReviewerMutation() {
  const { apiClient } = useAuth();
  const queryClient = useQueryClient();

  return useMutation<void, ApiClientError, RevokeReviewerVariables>({
    mutationFn: ({ sessionId, reviewerSubject }) =>
      apiClient.revokeSessionReviewer(sessionId, reviewerSubject),
    onSuccess: (_data, variables) => {
      void queryClient.invalidateQueries({
        queryKey: queryKeys.sessions.detail(variables.sessionId),
      });
    },
  });
}
