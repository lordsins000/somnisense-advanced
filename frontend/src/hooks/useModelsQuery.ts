import { useQuery } from '@tanstack/react-query';
import { useAuth } from '@/lib/auth';
import { queryKeys } from '@/lib/query';

export function useModelsQuery(enabled = false) {
  const { apiClient, status } = useAuth();

  return useQuery({
    queryKey: queryKeys.models.list(),
    queryFn: ({ signal }) => apiClient.listModels(signal),
    enabled: enabled && status === 'authenticated',
  });
}
