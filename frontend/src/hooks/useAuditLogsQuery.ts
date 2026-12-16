import { useQuery } from '@tanstack/react-query';
import type { AuditLogFilterParams, AuditLogResponse } from '@/types/api';
import type { ApiClientError } from '@/lib/api';
import { useAuth } from '@/lib/auth';
import { queryKeys } from '@/lib/query';

export function useAuditLogsQuery(
  limitOrFilters: number | AuditLogFilterParams = 50,
  enabled = false,
) {
  const { apiClient, status } = useAuth();
  const raw: AuditLogFilterParams =
    typeof limitOrFilters === 'number' ? { limit: limitOrFilters } : limitOrFilters;
  const rawLimit = raw.limit ?? 50;
  const clamped = Number.isFinite(rawLimit) ? Math.max(1, Math.min(500, Math.trunc(rawLimit))) : 50;
  const normalized: AuditLogFilterParams = {
    limit: clamped,
    outcome: raw.outcome,
    actionType: raw.actionType?.trim() || undefined,
    actorSubject: raw.actorSubject?.trim() || undefined,
  };

  return useQuery<AuditLogResponse[], ApiClientError>({
    queryKey: queryKeys.auditLogs.list(normalized),
    queryFn: ({ signal }) => apiClient.listAuditLogs(normalized, signal),
    enabled: enabled && status === 'authenticated',
    staleTime: 15_000,
  });
}
