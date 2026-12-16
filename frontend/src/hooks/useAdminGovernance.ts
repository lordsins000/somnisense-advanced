import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import type {
  AccountLifecycleStatus,
  AdminReviewerAssignmentResponse,
  CreateTenantRequest,
  CurrentAccountResponse,
  PlatformRoleName,
  ProvisionUserRequest,
  TenantMembershipSummary,
  TenantResponse,
  TenantRole,
  UserAccountDetailResponse,
  UserAccountResponse,
} from '@/types/api';
import type { ApiClientError } from '@/lib/api';
import { useAuth } from '@/lib/auth';
import { queryKeys } from '@/lib/query';

export function useCurrentAccountQuery(enabled = true) {
  const { apiClient, status } = useAuth();
  return useQuery<CurrentAccountResponse, ApiClientError>({
    queryKey: queryKeys.account.me(),
    queryFn: ({ signal }) => apiClient.getCurrentAccount(signal),
    enabled: enabled && status === 'authenticated',
    staleTime: 15_000,
  });
}

export function useAdminUsersQuery(enabled = true) {
  const { apiClient, status } = useAuth();
  return useQuery<UserAccountResponse[], ApiClientError>({
    queryKey: queryKeys.admin.users(),
    queryFn: ({ signal }) => apiClient.listAdminUsers(signal),
    enabled: enabled && status === 'authenticated',
    staleTime: 10_000,
  });
}

export function useAdminUserDetailQuery(userId: string | null, enabled = true) {
  const { apiClient, status } = useAuth();
  return useQuery<UserAccountDetailResponse, ApiClientError>({
    queryKey: queryKeys.admin.userDetail(userId ?? ''),
    queryFn: ({ signal }) => apiClient.getAdminUser(userId ?? '', signal),
    enabled: Boolean(userId) && enabled && status === 'authenticated',
    staleTime: 10_000,
  });
}

export function useProvisionUserMutation() {
  const { apiClient } = useAuth();
  const queryClient = useQueryClient();
  return useMutation<UserAccountDetailResponse, ApiClientError, ProvisionUserRequest>({
    mutationFn: (payload) => apiClient.provisionAdminUser(payload),
    onSuccess: (created) => {
      void queryClient.invalidateQueries({ queryKey: queryKeys.admin.users() });
      queryClient.setQueryData(queryKeys.admin.userDetail(created.userId), created);
      void queryClient.invalidateQueries({ queryKey: queryKeys.auditLogs.all });
    },
  });
}

export interface UpdateUserStatusVariables {
  userId: string;
  accountStatus: AccountLifecycleStatus;
}

export function useUpdateUserStatusMutation() {
  const { apiClient } = useAuth();
  const queryClient = useQueryClient();
  return useMutation<UserAccountResponse, ApiClientError, UpdateUserStatusVariables>({
    mutationFn: ({ userId, accountStatus }) =>
      apiClient.updateUserAccountStatus(userId, { accountStatus }),
    onSuccess: (_updated, variables) => {
      void queryClient.invalidateQueries({ queryKey: queryKeys.admin.users() });
      void queryClient.invalidateQueries({ queryKey: queryKeys.admin.userDetail(variables.userId) });
      void queryClient.invalidateQueries({ queryKey: queryKeys.auditLogs.all });
    },
  });
}

export interface PlatformRoleVariables {
  userId: string;
  roleName: PlatformRoleName;
}

export function useGrantPlatformRoleMutation() {
  const { apiClient } = useAuth();
  const queryClient = useQueryClient();
  return useMutation<UserAccountDetailResponse, ApiClientError, PlatformRoleVariables>({
    mutationFn: ({ userId, roleName }) => apiClient.grantPlatformRole(userId, roleName),
    onSuccess: (detail) => {
      queryClient.setQueryData(queryKeys.admin.userDetail(detail.userId), detail);
      void queryClient.invalidateQueries({ queryKey: queryKeys.admin.users() });
      void queryClient.invalidateQueries({ queryKey: queryKeys.auditLogs.all });
    },
  });
}

export function useRevokePlatformRoleMutation() {
  const { apiClient } = useAuth();
  const queryClient = useQueryClient();
  return useMutation<UserAccountDetailResponse, ApiClientError, PlatformRoleVariables>({
    mutationFn: ({ userId, roleName }) => apiClient.revokePlatformRole(userId, roleName),
    onSuccess: (detail) => {
      queryClient.setQueryData(queryKeys.admin.userDetail(detail.userId), detail);
      void queryClient.invalidateQueries({ queryKey: queryKeys.admin.users() });
      void queryClient.invalidateQueries({ queryKey: queryKeys.auditLogs.all });
    },
  });
}

export function useAdminTenantsQuery(enabled = true) {
  const { apiClient, status } = useAuth();
  return useQuery<TenantResponse[], ApiClientError>({
    queryKey: queryKeys.admin.tenants(),
    queryFn: ({ signal }) => apiClient.listAdminTenants(signal),
    enabled: enabled && status === 'authenticated',
    staleTime: 15_000,
  });
}

export function useCreateTenantMutation() {
  const { apiClient } = useAuth();
  const queryClient = useQueryClient();
  return useMutation<TenantResponse, ApiClientError, CreateTenantRequest>({
    mutationFn: (payload) => apiClient.createAdminTenant(payload),
    onSuccess: () => {
      void queryClient.invalidateQueries({ queryKey: queryKeys.admin.tenants() });
      void queryClient.invalidateQueries({ queryKey: queryKeys.auditLogs.all });
    },
  });
}

export interface GrantTenantMembershipVariables {
  tenantId: string;
  userId: string;
  tenantRole: TenantRole;
}

export function useGrantTenantMembershipMutation() {
  const { apiClient } = useAuth();
  const queryClient = useQueryClient();
  return useMutation<TenantMembershipSummary, ApiClientError, GrantTenantMembershipVariables>({
    mutationFn: ({ tenantId, userId, tenantRole }) =>
      apiClient.grantTenantMembership(tenantId, { userId, tenantRole }),
    onSuccess: (_data, variables) => {
      void queryClient.invalidateQueries({ queryKey: queryKeys.admin.userDetail(variables.userId) });
      void queryClient.invalidateQueries({ queryKey: queryKeys.account.me() });
      void queryClient.invalidateQueries({ queryKey: queryKeys.auditLogs.all });
    },
  });
}

export interface RevokeTenantMembershipVariables {
  tenantId: string;
  userId: string;
  tenantRole: TenantRole;
}

export function useRevokeTenantMembershipMutation() {
  const { apiClient } = useAuth();
  const queryClient = useQueryClient();
  return useMutation<void, ApiClientError, RevokeTenantMembershipVariables>({
    mutationFn: ({ tenantId, userId, tenantRole }) =>
      apiClient.revokeTenantMembership(tenantId, userId, tenantRole),
    onSuccess: (_data, variables) => {
      void queryClient.invalidateQueries({ queryKey: queryKeys.admin.userDetail(variables.userId) });
      void queryClient.invalidateQueries({ queryKey: queryKeys.account.me() });
      void queryClient.invalidateQueries({ queryKey: queryKeys.auditLogs.all });
    },
  });
}

export function useAdminAssignmentsQuery(enabled = true) {
  const { apiClient, activeTenantId, status } = useAuth();
  return useQuery<AdminReviewerAssignmentResponse[], ApiClientError>({
    queryKey: queryKeys.admin.assignments(activeTenantId),
    queryFn: ({ signal }) => apiClient.listAdminAssignments(signal),
    enabled: enabled && status === 'authenticated',
    staleTime: 10_000,
  });
}
