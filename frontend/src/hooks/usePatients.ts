import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import type {
  AdminPatientUserLinkDetailResponse,
  CohortOrigin,
  CreatePatientRequest,
  PatientConsentStatusResponse,
  PatientRecordResponse,
  PatientUserLinkResponse,
  RecordPatientConsentRequest,
} from '@/types/api';
import type { ApiClientError } from '@/lib/api';
import { useAuth } from '@/lib/auth';
import { queryKeys } from '@/lib/query';

export function usePatientsQuery(cohortOrigin: CohortOrigin | null = null, enabled = true) {
  const { apiClient, activeTenantId, status } = useAuth();
  return useQuery<PatientRecordResponse[], ApiClientError>({
    queryKey: queryKeys.patients.list(activeTenantId, cohortOrigin),
    queryFn: ({ signal }) => apiClient.listPatients(cohortOrigin, signal),
    enabled: enabled && status === 'authenticated',
    staleTime: 10_000,
  });
}

export function usePatientDetailQuery(patientId: string | null, enabled = true) {
  const { apiClient, activeTenantId, status } = useAuth();
  return useQuery<PatientRecordResponse, ApiClientError>({
    queryKey: queryKeys.patients.detail(activeTenantId, patientId ?? ''),
    queryFn: ({ signal }) => apiClient.getPatient(patientId ?? '', signal),
    enabled: Boolean(patientId) && enabled && status === 'authenticated',
    staleTime: 10_000,
  });
}

export function useCreatePatientMutation() {
  const { apiClient, activeTenantId } = useAuth();
  const queryClient = useQueryClient();
  return useMutation<PatientRecordResponse, ApiClientError, CreatePatientRequest>({
    mutationFn: (payload) => apiClient.createPatient(payload),
    onSuccess: (created) => {
      queryClient.setQueryData(
        queryKeys.patients.detail(activeTenantId, created.patientId),
        created,
      );
      queryClient.setQueryData<PatientRecordResponse[]>(
        queryKeys.patients.list(activeTenantId, null),
        (existing) =>
          existing
            ? [created, ...existing.filter((item) => item.patientId !== created.patientId)]
            : [created],
      );
      void queryClient.invalidateQueries({ queryKey: queryKeys.patients.all });
      void queryClient.invalidateQueries({ queryKey: queryKeys.auditLogs.all });
    },
  });
}

export function usePatientConsentGovernanceQuery(patientId: string | null, enabled = true) {
  const { apiClient, activeTenantId, status } = useAuth();
  return useQuery<PatientConsentStatusResponse, ApiClientError>({
    queryKey: queryKeys.patients.consent(activeTenantId, patientId ?? ''),
    queryFn: ({ signal }) => apiClient.getPatientConsentGovernance(patientId ?? '', signal),
    enabled: Boolean(patientId) && enabled && status === 'authenticated',
    staleTime: 10_000,
  });
}

export interface RecordPatientConsentVariables {
  patientId: string;
  payload: RecordPatientConsentRequest;
}

export function useRecordPatientConsentMutation() {
  const { apiClient, activeTenantId } = useAuth();
  const queryClient = useQueryClient();
  return useMutation<PatientConsentStatusResponse, ApiClientError, RecordPatientConsentVariables>({
    mutationFn: ({ patientId, payload }) => apiClient.recordPatientConsentGovernance(patientId, payload),
    onSuccess: (updated, variables) => {
      queryClient.setQueryData(
        queryKeys.patients.consent(activeTenantId, variables.patientId),
        updated,
      );
      void queryClient.invalidateQueries({ queryKey: queryKeys.patients.all });
      void queryClient.invalidateQueries({ queryKey: queryKeys.portal.all });
      void queryClient.invalidateQueries({ queryKey: queryKeys.auditLogs.all });
    },
  });
}

export function useAllAdminPatientLinksQuery(enabled = true) {
  const { apiClient, activeTenantId, status } = useAuth();
  return useQuery<AdminPatientUserLinkDetailResponse[], ApiClientError>({
    queryKey: queryKeys.admin.allPatientLinks(activeTenantId),
    queryFn: ({ signal }) => apiClient.listAllAdminPatientLinks(signal),
    enabled: enabled && status === 'authenticated',
    staleTime: 10_000,
  });
}

export function useAdminPatientUserLinksQuery(patientId: string | null, enabled = true) {
  const { apiClient, activeTenantId, status } = useAuth();
  return useQuery<AdminPatientUserLinkDetailResponse[], ApiClientError>({
    queryKey: queryKeys.admin.patientLinks(activeTenantId, patientId ?? ''),
    queryFn: ({ signal }) => apiClient.listAdminPatientUserLinks(patientId ?? '', signal),
    enabled: Boolean(patientId) && enabled && status === 'authenticated',
    staleTime: 10_000,
  });
}

export interface LinkPatientUserVariables {
  patientId: string;
  userId: string;
}

export function useLinkPatientUserMutation() {
  const { apiClient } = useAuth();
  const queryClient = useQueryClient();
  return useMutation<PatientUserLinkResponse, ApiClientError, LinkPatientUserVariables>({
    mutationFn: ({ patientId, userId }) => apiClient.linkPatientPortalUser(patientId, userId),
    onSuccess: () => {
      void queryClient.invalidateQueries({ queryKey: queryKeys.admin.all });
      void queryClient.invalidateQueries({ queryKey: queryKeys.patients.all });
      void queryClient.invalidateQueries({ queryKey: queryKeys.portal.all });
      void queryClient.invalidateQueries({ queryKey: queryKeys.auditLogs.all });
    },
  });
}

export function useRevokePatientUserMutation() {
  const { apiClient } = useAuth();
  const queryClient = useQueryClient();
  return useMutation<void, ApiClientError, LinkPatientUserVariables>({
    mutationFn: ({ patientId, userId }) => apiClient.revokePatientPortalUser(patientId, userId),
    onSuccess: () => {
      void queryClient.invalidateQueries({ queryKey: queryKeys.admin.all });
      void queryClient.invalidateQueries({ queryKey: queryKeys.patients.all });
      void queryClient.invalidateQueries({ queryKey: queryKeys.portal.all });
      void queryClient.invalidateQueries({ queryKey: queryKeys.auditLogs.all });
    },
  });
}
