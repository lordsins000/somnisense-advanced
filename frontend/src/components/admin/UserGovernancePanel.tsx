import { useState, type FormEvent } from 'react';
import {
  CheckCircle2,
  ShieldAlert,
  ShieldCheck,
  ShieldOff,
  Trash2,
  UserCheck,
  UserPlus,
  UserX,
} from 'lucide-react';
import type {
  AccountLifecycleStatus,
  TenantResponse,
  TenantRole,
  UserAccountDetailResponse,
} from '@/types/api';
import {
  useAdminUserDetailQuery,
  useAdminUsersQuery,
  useGrantPlatformRoleMutation,
  useGrantTenantMembershipMutation,
  useProvisionUserMutation,
  useRevokePlatformRoleMutation,
  useRevokeTenantMembershipMutation,
  useUpdateUserStatusMutation,
} from '@/hooks';
import {
  Badge,
  Button,
  Card,
  CardContent,
  CardDescription,
  CardHeader,
  CardTitle,
  EmptyState,
  ErrorState,
  Input,
  Label,
  LoadingState,
  StatusBadge,
} from '@/components/ui';

const TENANT_ROLE_OPTIONS: readonly TenantRole[] = [
  'researcher_analyst',
  'clinician_reviewer',
  'ml_operator',
  'patient',
];

export interface UserGovernancePanelProps {
  currentSubject: string | null;
  tenants: readonly TenantResponse[];
}

function statusBadgeVariant(status: AccountLifecycleStatus): 'active' | 'warning' | 'error' {
  if (status === 'ACTIVE') return 'active';
  if (status === 'PENDING_ACTIVATION') return 'warning';
  return 'error';
}

export function UserGovernancePanel({ currentSubject, tenants }: UserGovernancePanelProps) {
  const usersQuery = useAdminUsersQuery(true);
  const [selectedUserId, setSelectedUserId] = useState<string | null>(null);
  const [searchTerm, setSearchTerm] = useState('');

  const [oidcIssuer, setOidcIssuer] = useState('');
  const [oidcSubject, setOidcSubject] = useState('');
  const [displayName, setDisplayName] = useState('');
  const [formError, setFormError] = useState<string | null>(null);
  const [feedback, setFeedback] = useState<string | null>(null);

  const [grantTenantId, setGrantTenantId] = useState('');
  const [grantRole, setGrantRole] = useState<TenantRole>('researcher_analyst');

  const provisionMutation = useProvisionUserMutation();
  const statusMutation = useUpdateUserStatusMutation();
  const grantPlatformMutation = useGrantPlatformRoleMutation();
  const revokePlatformMutation = useRevokePlatformRoleMutation();
  const grantMembershipMutation = useGrantTenantMembershipMutation();
  const revokeMembershipMutation = useRevokeTenantMembershipMutation();

  const users = usersQuery.data ?? [];
  const filteredUsers = users.filter((u) => {
    const q = searchTerm.trim().toLowerCase();
    if (!q) return true;
    return (
      u.oidcSubject.toLowerCase().includes(q) ||
      u.oidcIssuer.toLowerCase().includes(q) ||
      (u.displayName ?? '').toLowerCase().includes(q)
    );
  });

  const activeUserId =
    selectedUserId && filteredUsers.some((u) => u.userId === selectedUserId)
      ? selectedUserId
      : (filteredUsers[0]?.userId ?? null);
  const userDetailQuery = useAdminUserDetailQuery(activeUserId, Boolean(activeUserId));
  const detail: UserAccountDetailResponse | undefined = userDetailQuery.data;

  const activeTenants = tenants.filter((t) => t.tenantStatus === 'ACTIVE');
  const hasSuspendedTenants = tenants.some((t) => t.tenantStatus !== 'ACTIVE');
  const effectiveGrantTenantId = activeTenants.some((t) => t.tenantId === grantTenantId)
    ? grantTenantId
    : (activeTenants[0]?.tenantId ?? '');
  const isSelectedSelf =
    detail !== undefined && currentSubject !== null && detail.oidcSubject === currentSubject;

  const clearTransientState = () => {
    setFormError(null);
    setFeedback(null);
    provisionMutation.reset();
    statusMutation.reset();
    grantPlatformMutation.reset();
    revokePlatformMutation.reset();
    grantMembershipMutation.reset();
    revokeMembershipMutation.reset();
  };

  const handleSelectUser = (userId: string) => {
    clearTransientState();
    setSelectedUserId(userId);
  };

  const handleProvision = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    clearTransientState();
    const issuer = oidcIssuer.trim();
    const subject = oidcSubject.trim();
    if (!issuer || !subject) {
      setFormError('Both OIDC issuer and OIDC subject are required.');
      return;
    }
    provisionMutation.mutate(
      {
        oidcIssuer: issuer,
        oidcSubject: subject,
        displayName: displayName.trim() || null,
      },
      {
        onSuccess: (created) => {
          setSearchTerm('');
          setSelectedUserId(created.userId);
          setOidcIssuer('');
          setOidcSubject('');
          setDisplayName('');
          setFeedback(`Pre-provisioned ${created.oidcSubject} in PENDING_ACTIVATION state.`);
        },
      },
    );
  };

  const handleStatusChange = (nextStatus: AccountLifecycleStatus) => {
    if (!detail) return;
    clearTransientState();
    statusMutation.mutate(
      { userId: detail.userId, accountStatus: nextStatus },
      {
        onSuccess: (updated) => {
          setFeedback(`Updated account status for ${updated.oidcSubject} to ${updated.accountStatus}.`);
        },
      },
    );
  };

  const handleGrantMembership = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!detail || !effectiveGrantTenantId) return;
    clearTransientState();
    grantMembershipMutation.mutate(
      { tenantId: effectiveGrantTenantId, userId: detail.userId, tenantRole: grantRole },
      {
        onSuccess: (membership) => {
          setFeedback(
            `Granted ${membership.tenantRole} membership in ${membership.tenantSlug} to ${detail.oidcSubject}.`,
          );
        },
      },
    );
  };

  const activeMutationError =
    provisionMutation.error ??
    statusMutation.error ??
    grantPlatformMutation.error ??
    revokePlatformMutation.error ??
    grantMembershipMutation.error ??
    revokeMembershipMutation.error ??
    null;

  return (
    <div className="space-y-6">
      {feedback && (
        <div
          role="status"
          className="flex items-center gap-2 rounded-md border border-border bg-subtle px-4 py-3 text-xs text-ink"
        >
          <CheckCircle2 className="size-4 shrink-0 text-success" aria-hidden="true" />
          <span>{feedback}</span>
        </div>
      )}

      {activeMutationError && (
        <ErrorState
          title={activeMutationError.title}
          description={activeMutationError.message}
          code={activeMutationError.code}
        />
      )}

      <Card>
        <CardHeader>
          <div className="flex items-center gap-2">
            <UserPlus className="size-4 text-ink" aria-hidden="true" />
            <CardTitle>Pre-Provision OIDC Account</CardTitle>
          </div>
          <CardDescription>
            Register an identity before first SSO sign-in. Accounts start in{' '}
            <code>PENDING_ACTIVATION</code> with zero roles until activated and granted tenant
            memberships below.
          </CardDescription>
        </CardHeader>
        <CardContent>
          <form onSubmit={handleProvision} className="grid gap-4 md:grid-cols-3">
            <div className="space-y-1.5">
              <Label htmlFor="provision-issuer">OIDC Issuer</Label>
              <Input
                id="provision-issuer"
                value={oidcIssuer}
                onChange={(e) => setOidcIssuer(e.target.value)}
                placeholder="https://idp.example/realms/somnisense"
              />
            </div>
            <div className="space-y-1.5">
              <Label htmlFor="provision-subject">OIDC Subject</Label>
              <Input
                id="provision-subject"
                value={oidcSubject}
                onChange={(e) => setOidcSubject(e.target.value)}
                placeholder="researcher.sub"
              />
            </div>
            <div className="space-y-1.5">
              <Label htmlFor="provision-display">Display Name (Optional)</Label>
              <Input
                id="provision-display"
                value={displayName}
                onChange={(e) => setDisplayName(e.target.value)}
                placeholder="Dr. Ada Lovelace"
              />
            </div>
            {formError && (
              <p role="alert" className="text-xs text-danger md:col-span-3">
                {formError}
              </p>
            )}
            <div className="md:col-span-3">
              <Button
                type="submit"
                size="sm"
                loading={provisionMutation.isPending}
                leftIcon={<UserPlus className="size-3.5" />}
              >
                Pre-Provision User
              </Button>
            </div>
          </form>
        </CardContent>
      </Card>

      <div className="grid gap-6 lg:grid-cols-5">
        <Card className="lg:col-span-2">
          <CardHeader>
            <CardTitle>Registered Users</CardTitle>
            <CardDescription>Select a user to manage lifecycle status and roles.</CardDescription>
            <div className="pt-2">
              <Label htmlFor="user-directory-search">Filter Directory</Label>
              <Input
                id="user-directory-search"
                value={searchTerm}
                onChange={(e) => {
                  clearTransientState();
                  setSearchTerm(e.target.value);
                }}
                placeholder="Search subject or issuer"
                className="mt-1"
              />
            </div>
          </CardHeader>
          <CardContent>
            {usersQuery.isLoading && <LoadingState label="Loading user directory" />}
            {usersQuery.isError && (
              <ErrorState
                title={usersQuery.error.title}
                description={usersQuery.error.message}
                code={usersQuery.error.code}
                onRetry={() => void usersQuery.refetch()}
              />
            )}
            {usersQuery.isSuccess && filteredUsers.length === 0 && (
              <EmptyState
                icon={<UserX className="size-8" aria-hidden="true" />}
                title="No matching user accounts"
                description="Adjust your search filter or pre-provision a new OIDC account."
              />
            )}
            {usersQuery.isSuccess && filteredUsers.length > 0 && (
              <ul className="divide-y divide-border" aria-label="Registered user accounts">
                {filteredUsers.map((u) => {
                  const selected = u.userId === activeUserId;
                  return (
                    <li key={u.userId} className="py-2 first:pt-0 last:pb-0">
                      <button
                        type="button"
                        onClick={() => handleSelectUser(u.userId)}
                        className={`flex w-full items-start justify-between gap-2 rounded-md px-3 py-2 text-left transition-colors ${
                          selected
                            ? 'bg-subtle ring-1 ring-accent'
                            : 'hover:bg-subtle/60'
                        }`}
                      >
                        <div className="min-w-0">
                          <div className="truncate font-mono text-xs font-medium text-ink">
                            {u.oidcSubject}
                          </div>
                          <div className="truncate text-xs text-ink-muted">{u.oidcIssuer}</div>
                        </div>
                        <StatusBadge
                          status={statusBadgeVariant(u.accountStatus)}
                          label={u.accountStatus}
                        />
                      </button>
                    </li>
                  );
                })}
              </ul>
            )}
          </CardContent>
        </Card>

        <Card className="lg:col-span-3">
          <CardHeader>
            <CardTitle>Account Lifecycle, Platform Roles &amp; Tenant Memberships</CardTitle>
            <CardDescription>
              Changes take effect deterministically on subsequent requests and write append-only
              audit entries.
            </CardDescription>
          </CardHeader>
          <CardContent className="space-y-6">
            {!activeUserId && (
              <EmptyState
                icon={<UserCheck className="size-8" aria-hidden="true" />}
                title="Select a user account"
                description="Choose an account from the directory to inspect details and manage permissions."
              />
            )}
            {activeUserId && userDetailQuery.isLoading && (
              <LoadingState label="Loading account detail" />
            )}
            {activeUserId && userDetailQuery.isError && (
              <ErrorState
                title={userDetailQuery.error.title}
                description={userDetailQuery.error.message}
                code={userDetailQuery.error.code}
                onRetry={() => void userDetailQuery.refetch()}
              />
            )}
            {detail && (
              <>
                <div className="space-y-3 rounded-md border border-border bg-subtle p-4 text-xs">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div>
                      <div className="font-mono text-sm font-semibold text-ink">
                        {detail.oidcSubject}
                      </div>
                      <div className="text-ink-muted">{detail.oidcIssuer}</div>
                    </div>
                    <StatusBadge
                      status={statusBadgeVariant(detail.accountStatus)}
                      label={detail.accountStatus}
                    />
                  </div>
                  <div className="flex flex-wrap items-center gap-2 pt-1">
                    {detail.accountStatus !== 'ACTIVE' && (
                      <Button
                        type="button"
                        size="sm"
                        loading={statusMutation.isPending}
                        onClick={() => handleStatusChange('ACTIVE')}
                        leftIcon={<UserCheck className="size-3.5" />}
                      >
                        Activate Account
                      </Button>
                    )}
                    {detail.accountStatus !== 'SUSPENDED' && (
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        disabled={isSelectedSelf}
                        loading={statusMutation.isPending}
                        onClick={() => handleStatusChange('SUSPENDED')}
                        leftIcon={<UserX className="size-3.5" />}
                      >
                        {isSelectedSelf ? 'Cannot Suspend Self' : 'Suspend Account'}
                      </Button>
                    )}
                  </div>
                </div>

                <div className="space-y-2">
                  <div className="flex items-center justify-between gap-2">
                    <h3 className="text-sm font-semibold text-ink">Platform Roles</h3>
                    {detail.platformRoles.includes('system_admin') ? (
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        disabled={isSelectedSelf}
                        loading={revokePlatformMutation.isPending}
                        onClick={() =>
                          revokePlatformMutation.mutate({
                            userId: detail.userId,
                            roleName: 'system_admin',
                          })
                        }
                        leftIcon={<ShieldOff className="size-3.5" />}
                      >
                        {isSelectedSelf ? 'Self-Revoke Blocked' : 'Revoke system_admin'}
                      </Button>
                    ) : (
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        loading={grantPlatformMutation.isPending}
                        onClick={() =>
                          grantPlatformMutation.mutate({
                            userId: detail.userId,
                            roleName: 'system_admin',
                          })
                        }
                        leftIcon={<ShieldCheck className="size-3.5" />}
                      >
                        Grant system_admin
                      </Button>
                    )}
                  </div>
                  <div className="flex flex-wrap gap-2">
                    {detail.platformRoles.length === 0 ? (
                      <span className="text-xs text-ink-muted">No platform roles assigned.</span>
                    ) : (
                      detail.platformRoles.map((r) => (
                        <Badge key={r} variant="warning" mono icon={<ShieldAlert className="size-3" />}>
                          {r}
                        </Badge>
                      ))
                    )}
                  </div>
                </div>

                <div className="space-y-3 border-t border-border pt-4">
                  <h3 className="text-sm font-semibold text-ink">Tenant Memberships</h3>
                  {detail.tenantMemberships.length === 0 ? (
                    <p className="text-xs text-ink-muted">No tenant memberships assigned.</p>
                  ) : (
                    <ul className="divide-y divide-border" aria-label="User tenant memberships">
                      {detail.tenantMemberships.map((m) => (
                        <li
                          key={m.membershipId}
                          className="flex flex-wrap items-center justify-between gap-2 py-2 text-xs"
                        >
                          <div className="flex flex-wrap items-center gap-2">
                            <Badge variant="neutral" mono>
                              {m.tenantSlug}
                            </Badge>
                            <Badge variant="info" mono>
                              {m.tenantRole}
                            </Badge>
                            <StatusBadge
                              status={m.membershipStatus === 'ACTIVE' ? 'active' : 'warning'}
                              label={m.membershipStatus}
                            />
                          </div>
                          {m.membershipStatus === 'ACTIVE' && (
                            <Button
                              type="button"
                              variant="outline"
                              size="sm"
                              loading={revokeMembershipMutation.isPending}
                              onClick={() =>
                                revokeMembershipMutation.mutate({
                                  tenantId: m.tenantId,
                                  userId: detail.userId,
                                  tenantRole: m.tenantRole as TenantRole,
                                })
                              }
                              leftIcon={<Trash2 className="size-3.5" />}
                            >
                              Revoke
                            </Button>
                          )}
                        </li>
                      ))}
                    </ul>
                  )}

                  {tenants.length > 0 && (
                    <form
                      onSubmit={handleGrantMembership}
                      className="grid gap-3 rounded-md border border-border p-3 sm:grid-cols-3"
                    >
                      <div className="space-y-1">
                        <Label htmlFor="grant-membership-tenant">Target Tenant</Label>
                        <select
                          id="grant-membership-tenant"
                          value={effectiveGrantTenantId}
                          disabled={activeTenants.length === 0}
                          onChange={(e) => setGrantTenantId(e.target.value)}
                          className="h-9 w-full rounded-md border border-border bg-surface px-2 text-xs text-ink disabled:opacity-60"
                        >
                          {activeTenants.length === 0 && (
                            <option value="">No ACTIVE tenants available</option>
                          )}
                          {tenants.map((t) => (
                            <option
                              key={t.tenantId}
                              value={t.tenantId}
                              disabled={t.tenantStatus !== 'ACTIVE'}
                            >
                              {t.tenantSlug} ({t.displayName})
                              {t.tenantStatus !== 'ACTIVE' ? ` [${t.tenantStatus}]` : ''}
                            </option>
                          ))}
                        </select>
                        {hasSuspendedTenants && (
                          <p className="text-[11px] text-ink-muted">
                            Suspended tenants are disabled and cannot receive new memberships.
                          </p>
                        )}
                      </div>
                      <div className="space-y-1">
                        <Label htmlFor="grant-membership-role">Tenant Role</Label>
                        <select
                          id="grant-membership-role"
                          value={grantRole}
                          onChange={(e) => setGrantRole(e.target.value as TenantRole)}
                          className="h-9 w-full rounded-md border border-border bg-surface px-2 text-xs text-ink"
                        >
                          {TENANT_ROLE_OPTIONS.map((role) => (
                            <option key={role} value={role}>
                              {role}
                            </option>
                          ))}
                        </select>
                      </div>
                      <div className="flex items-end">
                        <Button
                          type="submit"
                          size="sm"
                          disabled={!effectiveGrantTenantId}
                          loading={grantMembershipMutation.isPending}
                        >
                          Grant Role
                        </Button>
                      </div>
                    </form>
                  )}
                </div>
              </>
            )}
          </CardContent>
        </Card>
      </div>
    </div>
  );
}
