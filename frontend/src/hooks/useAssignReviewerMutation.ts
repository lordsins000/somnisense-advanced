import { useMutation, useQueryClient } from '@tanstack/react-query';
import type { ReviewerAssignmentResponse } from '@/types/api';
import type { ApiClientError } from '@/lib/api';
import { useAuth } from '@/lib/auth';
import { queryKeys } from '@/lib/query';

export interface AssignReviewerVariables {
  sessionId: string;
  reviewerSubject: string;
}

export function useAssignReviewerMutation() {
  const { apiClient } = useAuth();
  const queryClient = useQueryClient();

  return useMutation<ReviewerAssignmentResponse, ApiClientError, AssignReviewerVariables>({
    mutationFn: ({ sessionId, reviewerSubject }) =>
      apiClient.assignSessionReviewer(sessionId, { reviewerSubject }),
    onSuccess: (assigned) => {
      void queryClient.invalidateQueries({
        queryKey: queryKeys.sessions.detail(assigned.sessionId),
      });
    },
  });
}
