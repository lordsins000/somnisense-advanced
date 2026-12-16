import { useMutation, useQueryClient } from '@tanstack/react-query';
import type { CreateSessionRequest } from '@/types/api';
import { useAuth } from '@/lib/auth';
import { queryKeys } from '@/lib/query';

export function useCreateSessionMutation() {
  const { apiClient } = useAuth();
  const queryClient = useQueryClient();

  return useMutation({
    retry: false,
    mutationFn: (payload: CreateSessionRequest) => apiClient.createSession(payload),
    onSuccess: () => queryClient.invalidateQueries({ queryKey: queryKeys.sessions.all }),
  });
}
