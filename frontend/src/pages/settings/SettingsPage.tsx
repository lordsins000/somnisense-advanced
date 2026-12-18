import { useState, type FormEvent } from 'react';
import { Link } from 'react-router';
import { Building2, RefreshCw, ShieldCheck, UserCheck } from 'lucide-react';
import { useCurrentAccountQuery } from '@/hooks';
import { useAuth } from '@/lib/auth';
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

const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export function SettingsPage() {
  const { session, authModeLabel, hasRole, activeTenantId, setActiveTenantId } = useAuth();
  const isSystemAdmin = hasRole('system_admin');
  const accountQuery = useCurrentAccountQuery(true);

  const [manualTenantDraft, setManualTenantDraft] = useState<{
    baseTenantId: string | null;
    value: string;
  } | null>(null);
  const [tenantInputError, setTenantInputError] = useState<string | null>(null);

  const manualTenantInput =
    manualTenantDraft && manualTenantDraft.baseTenantId === activeTenantId
      ? manualTenantDraft.value
      : (activeTenantId ?? '');

  const account = accountQuery.data;
  const activeMemberships = (account?.tenantMemberships ?? []).filter(
    (m) => m.membershipStatus === 'ACTIVE',
  );
  const uniqueMemberTenants = Array.from(
    new Map(activeMemberships.map((m) => [m.tenantId, m])).values(),
  );

  if (hasRole('patient') && !hasRole('system_admin') && !hasRole('researcher_analyst') && !hasRole('clinician_reviewer') && !hasRole('ml_operator')) {
    return <div className="mx-auto max-w-2xl space-y-5"><section><Badge variant="info">Participant portal</Badge><h1 className="mt-3 text-2xl font-semibold">My account</h1><p className="mt-2 text-sm text-ink-secondary">Account details are managed by your organization.</p></section><Card><CardHeader><CardTitle>Signed-in account</CardTitle><CardDescription>Contact your study team if these details need to be updated.</CardDescription></CardHeader><CardContent className="space-y-3 text-sm"><div><p className="text-xs text-ink-muted">Name</p><p className="font-medium">{session?.displayName ?? 'Not provided by your sign-in service'}</p></div><div><p className="text-xs text-ink-muted">Account status</p><StatusBadge status={session?.accountStatus === 'ACTIVE' || !session?.accountStatus ? 'active' : 'warning'} label={session?.accountStatus === 'ACTIVE' || !session?.accountStatus ? 'Active' : session.accountStatus === 'PENDING_ACTIVATION' ? 'Pending' : 'Suspended'} /></div><Button asChild variant="outline" size="sm"><Link to="/patient-portal">Return to your portal</Link></Button></CardContent></Card></div>;
  }

  const handleManualTenantBind = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    setTenantInputError(null);
    const trimmed = manualTenantInput.trim();
    if (!trimmed) {
      setManualTenantDraft(null);
      setActiveTenantId(null);
      return;
    }
    if (!UUID_PATTERN.test(trimmed)) {
      setTenantInputError('Tenant ID must be a valid UUID.');
      return;
    }
    setManualTenantDraft(null);
    setActiveTenantId(trimmed);
  };

  return (
    <div className="space-y-6">
      <section aria-labelledby="settings-heading" className="space-y-2">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div className="flex flex-wrap items-center gap-2">
            <Badge variant="info" mono>
              M4
            </Badge>
            <StatusBadge status="active" label="Authenticated User Profile" />
            <Badge variant="neutral" mono>
              GET /api/v1/auth/me
            </Badge>
          </div>
          <Button
            type="button"
            variant="outline"
            size="sm"
            loading={accountQuery.isFetching}
            onClick={() => void accountQuery.refetch()}
            leftIcon={<RefreshCw className="size-3.5" />}
          >
            Refresh Profile
          </Button>
        </div>

        <h1
          id="settings-heading"
          className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl"
        >
          User Profile &amp; Workspace Context
        </h1>
        <p className="max-w-3xl text-sm leading-relaxed text-ink-muted">
          Inspect your PostgreSQL-resolved account status, tenant memberships, and active tenant
          header context (<code>X-Tenant-ID</code>).
        </p>
      </section>

      <Card>
        <CardHeader>
          <div className="flex items-center gap-2">
            <UserCheck className="size-4 text-ink" aria-hidden="true" />
            <CardTitle>Account Lifecycle &amp; Role Profile</CardTitle>
          </div>
          <CardDescription>{authModeLabel}</CardDescription>
        </CardHeader>
        <CardContent className="space-y-4 text-sm">
          {accountQuery.isLoading && <LoadingState label="Loading account profile" />}

          {accountQuery.isError && (
            <ErrorState
              title={accountQuery.error.title}
              description={accountQuery.error.message}
              code={accountQuery.error.code}
              onRetry={() => void accountQuery.refetch()}
            />
          )}

          {account && (
            <div className="space-y-4">
              <div className="grid gap-3 rounded-md border border-border bg-subtle p-4 text-xs sm:grid-cols-2">
                <div>
                  <div className="text-ink-muted">Subject</div>
                  <div className="font-mono font-semibold text-ink">{account.oidcSubject}</div>
                </div>
                <div>
                  <div className="text-ink-muted">Account Status</div>
                  <div className="pt-1">
                    <StatusBadge
                      status={
                        account.accountStatus === 'ACTIVE'
                          ? 'active'
                          : account.accountStatus === 'PENDING_ACTIVATION'
                            ? 'warning'
                            : 'error'
                      }
                      label={account.accountStatus}
                    />
                  </div>
                </div>
                <div>
                  <div className="text-ink-muted">OIDC Issuer</div>
                  <div className="font-mono break-all text-ink">{account.oidcIssuer}</div>
                </div>
                <div>
                  <div className="text-ink-muted">User UUID</div>
                  <div className="font-mono text-ink-muted">{account.userId}</div>
                </div>
              </div>

              <div className="space-y-2">
                <div className="text-xs font-medium text-ink-muted">Platform Roles</div>
                <div className="flex flex-wrap gap-2">
                  {account.platformRoles.length === 0 ? (
                    <span className="text-xs text-ink-muted">None</span>
                  ) : (
                    account.platformRoles.map((r) => (
                      <Badge key={r} variant="warning" mono>
                        {r}
                      </Badge>
                    ))
                  )}
                </div>
              </div>

              <div className="space-y-2">
                <div className="text-xs font-medium text-ink-muted">Tenant Memberships</div>
                {account.tenantMemberships.length === 0 ? (
                  <EmptyState
                    icon={<Building2 className="size-8" aria-hidden="true" />}
                    title="No tenant memberships assigned"
                    description="An administrator must grant tenant membership before clinical session access is enabled."
                  />
                ) : (
                  <ul className="divide-y divide-border" aria-label="Account tenant memberships">
                    {account.tenantMemberships.map((m) => (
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
                        <span className="font-mono text-ink-muted">{m.tenantId}</span>
                      </li>
                    ))}
                  </ul>
                )}
              </div>
            </div>
          )}

          {!account && session && !accountQuery.isLoading && (
            <div className="text-xs text-ink-muted">
              Active session subject: <code className="text-ink">{session.subject}</code>
            </div>
          )}
        </CardContent>
      </Card>

      <Card>
        <CardHeader>
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <CardTitle>Active Tenant Workspace (`X-Tenant-ID`)</CardTitle>
              <CardDescription>
                Select an explicit tenant context for multi-tenant research and{' '}
                <code>system_admin</code> D2 inspection. Unset defaults to PostgreSQL resolution rules.
              </CardDescription>
            </div>
            {activeTenantId ? (
              <Badge variant="success" mono>
                Active: {activeTenantId}
              </Badge>
            ) : (
              <Badge variant="neutral" mono>
                Default Resolution
              </Badge>
            )}
          </div>
        </CardHeader>
        <CardContent className="space-y-4">
          {uniqueMemberTenants.length > 0 && (
            <div className="space-y-1.5">
              <Label htmlFor="settings-tenant-select">Member Tenant Switcher</Label>
              <select
                id="settings-tenant-select"
                value={activeTenantId ?? ''}
                onChange={(e) => {
                  const next = e.target.value || null;
                  setManualTenantDraft(null);
                  setActiveTenantId(next);
                  setTenantInputError(null);
                }}
                className="h-9 w-full max-w-md rounded-md border border-border bg-surface px-3 text-sm text-ink focus:outline-none focus:ring-2 focus:ring-accent"
              >
                <option value="">Default Resolution (No X-Tenant-ID Header)</option>
                {uniqueMemberTenants.map((m) => (
                  <option key={m.tenantId} value={m.tenantId}>
                    {m.tenantSlug} ({m.tenantId})
                  </option>
                ))}
              </select>
            </div>
          )}

          {isSystemAdmin && (
            <form onSubmit={handleManualTenantBind} className="space-y-2 border-t border-border pt-4">
              <Label htmlFor="settings-manual-tenant-id">
                Bind Explicit Tenant UUID (D2 Administrator Scope)
              </Label>
              <div className="flex flex-wrap items-center gap-2">
                <Input
                  id="settings-manual-tenant-id"
                  value={manualTenantInput}
                  onChange={(e) =>
                    setManualTenantDraft({ baseTenantId: activeTenantId, value: e.target.value })
                  }
                  placeholder="00000000-0000-4000-8000-000000000001"
                  className="max-w-md font-mono text-xs"
                />
                <Button type="submit" size="sm">
                  Apply Tenant Scope
                </Button>
                {activeTenantId && (
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    onClick={() => {
                      setManualTenantDraft(null);
                      setActiveTenantId(null);
                      setTenantInputError(null);
                    }}
                  >
                    Clear Scope
                  </Button>
                )}
              </div>
              {tenantInputError && (
                <p role="alert" className="text-xs text-danger">
                  {tenantInputError}
                </p>
              )}
            </form>
          )}
        </CardContent>
      </Card>

      {isSystemAdmin && (
        <Card>
          <CardHeader>
            <div className="flex items-center gap-2">
              <ShieldCheck className="size-4 text-ink" aria-hidden="true" />
              <CardTitle>Administrator Operations</CardTitle>
            </div>
            <CardDescription>
              User lifecycle provisioning, tenant management, reviewer delegation oversight, and
              filterable audit logs live in the dedicated Admin Governance workspace.
            </CardDescription>
          </CardHeader>
          <CardContent>
            <Button asChild size="sm">
              <Link to="/admin">Open Admin Governance Dashboard</Link>
            </Button>
          </CardContent>
        </Card>
      )}
    </div>
  );
}

export default SettingsPage;
