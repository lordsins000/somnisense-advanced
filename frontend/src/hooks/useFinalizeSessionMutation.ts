import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useAuth } from '@/lib/auth';
import { queryKeys } from '@/lib/query';

export function useFinalizeSessionMutation() {
  const { apiClient } = useAuth();
  const queryClient = useQueryClient();

  return useMutation({
    retry: false,
    mutationFn: (sessionId: string) => apiClient.finalizeSession(sessionId),
    onSuccess: () => queryClient.invalidateQueries({ queryKey: queryKeys.sessions.all }),
  });
}
