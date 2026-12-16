import { useQuery } from '@tanstack/react-query';
import { useAuth } from '@/lib/auth';
import { queryKeys } from '@/lib/query';

export function useGatewayHealthQuery(enabled = false) {
  const { apiClient } = useAuth();

  return useQuery({
    queryKey: queryKeys.system.health(),
    queryFn: ({ signal }) => apiClient.getGatewayHealth(signal),
    enabled,
    retry: false,
    staleTime: 30_000,
  });
}
