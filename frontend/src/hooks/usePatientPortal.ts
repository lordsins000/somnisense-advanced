import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import type {
  PatientConsentStatusResponse,
  PatientPortalSummaryResponse,
  PatientSessionSummaryResponse,
  WithdrawPatientConsentRequest,
} from '@/types/api';
import type { ApiClientError } from '@/lib/api';
import { useAuth } from '@/lib/auth';
import { queryKeys } from '@/lib/query';

export function useOwnPatientConsentQuery(enabled = true) {
  const { apiClient, activeTenantId, status } = useAuth();
  return useQuery<PatientConsentStatusResponse, ApiClientError>({
    queryKey: queryKeys.portal.consent(activeTenantId),
    queryFn: ({ signal }) => apiClient.getOwnPatientConsent(signal),
    enabled: enabled && status === 'authenticated',
    staleTime: 10_000,
  });
}

export function useOwnPatientSummaryQuery(enabled = true) {
  const { apiClient, activeTenantId, status } = useAuth();
  return useQuery<PatientPortalSummaryResponse, ApiClientError>({
    queryKey: queryKeys.portal.summary(activeTenantId),
    queryFn: ({ signal }) => apiClient.getOwnPatientSummary(signal),
    enabled: enabled && status === 'authenticated',
    staleTime: 10_000,
  });
}

export function useOwnPatientSessionSummaryQuery(sessionId: string | null, enabled = true) {
  const { apiClient, activeTenantId, status } = useAuth();
  return useQuery<PatientSessionSummaryResponse, ApiClientError>({
    queryKey: queryKeys.portal.sessionSummary(activeTenantId, sessionId ?? ''),
    queryFn: ({ signal }) => apiClient.getOwnPatientSessionSummary(sessionId ?? '', signal),
    enabled: Boolean(sessionId) && enabled && status === 'authenticated',
    staleTime: 10_000,
  });
}

export function useWithdrawOwnPatientConsentMutation() {
  const { apiClient, activeTenantId } = useAuth();
  const queryClient = useQueryClient();
  return useMutation<
    PatientConsentStatusResponse,
    ApiClientError,
    WithdrawPatientConsentRequest | undefined
  >({
    mutationFn: (payload) => apiClient.withdrawOwnPatientConsent(payload),
    onSuccess: (updated) => {
      queryClient.setQueryData(queryKeys.portal.consent(activeTenantId), updated);
      void queryClient.invalidateQueries({ queryKey: queryKeys.portal.all });
      void queryClient.invalidateQueries({ queryKey: queryKeys.patients.all });
      void queryClient.invalidateQueries({ queryKey: queryKeys.auditLogs.all });
    },
  });
}
