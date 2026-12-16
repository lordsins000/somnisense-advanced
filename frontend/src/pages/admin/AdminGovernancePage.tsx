import { useState } from 'react';
import { Link } from 'react-router';
import { Building2, ScrollText, ShieldAlert, Users } from 'lucide-react';
import { useAdminTenantsQuery } from '@/hooks';
import { useAuth } from '@/lib/auth';
import {
  AuditGovernancePanel,
  ReviewerOversightPanel,
  TenantGovernancePanel,
  UserGovernancePanel,
} from '@/components/admin';
import { Badge, Button, ErrorState, StatusBadge } from '@/components/ui';

type AdminTab = 'users' | 'tenants' | 'assignments' | 'audit';

export function AdminGovernancePage() {
  const { hasRole, session, activeTenantId } = useAuth();
  const isSystemAdmin = hasRole('system_admin');
  const [activeTab, setActiveTab] = useState<AdminTab>('users');

  const tenantsQuery = useAdminTenantsQuery(isSystemAdmin);

  if (!isSystemAdmin) {
    return (
      <div className="space-y-4">
        <h1 className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl">
          Admin Governance &amp; Audit Operations
        </h1>
        <ErrorState
          title="Administrator Role Required"
          description="Access to /api/v1/admin/* and /api/v1/audit-logs is restricted strictly to system_admin."
          code="FORBIDDEN_ROLE"
        />
      </div>
    );
  }

  return (
    <div className="space-y-6">
      <section aria-labelledby="admin-governance-heading" className="space-y-2">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div className="flex flex-wrap items-center gap-2">
            <Badge variant="info" mono>
              M4
            </Badge>
            <StatusBadge status="active" label="system_admin Only" />
            {activeTenantId ? (
              <Badge variant="success" mono>
                X-Tenant-ID: {activeTenantId.slice(0, 8)}...
              </Badge>
            ) : (
              <Badge variant="neutral" mono>
                No Active Tenant Bound (D2)
              </Badge>
            )}
          </div>
          <div className="flex flex-wrap items-center gap-2">
            <Button asChild variant="outline" size="sm">
              <Link to="/patients">Patient Registry</Link>
            </Button>
            <Button asChild variant="outline" size="sm">
              <Link to="/settings">Workspace Profile</Link>
            </Button>
          </div>
        </div>

        <h1
          id="admin-governance-heading"
          className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl"
        >
          Admin Governance &amp; Audit Operations
        </h1>
        <p className="max-w-3xl text-sm leading-relaxed text-ink-muted">
          Manage OIDC account provisioning, account activation and suspension, platform and tenant
          role memberships, active-tenant reviewer delegations, and filterable append-only audit logs.
        </p>
      </section>

      <div
        role="tablist"
        aria-label="Admin governance sections"
        className="flex flex-wrap gap-2 border-b border-border pb-3"
      >
        <Button
          type="button"
          role="tab"
          aria-selected={activeTab === 'users'}
          variant={activeTab === 'users' ? 'primary' : 'outline'}
          size="sm"
          onClick={() => setActiveTab('users')}
          leftIcon={<Users className="size-3.5" />}
        >
          Users &amp; Roles
        </Button>
        <Button
          type="button"
          role="tab"
          aria-selected={activeTab === 'tenants'}
          variant={activeTab === 'tenants' ? 'primary' : 'outline'}
          size="sm"
          onClick={() => setActiveTab('tenants')}
          leftIcon={<Building2 className="size-3.5" />}
        >
          Tenants ({tenantsQuery.data?.length ?? 0})
        </Button>
        <Button
          type="button"
          role="tab"
          aria-selected={activeTab === 'assignments'}
          variant={activeTab === 'assignments' ? 'primary' : 'outline'}
          size="sm"
          onClick={() => setActiveTab('assignments')}
          leftIcon={<ShieldAlert className="size-3.5" />}
        >
          Reviewer Oversight
        </Button>
        <Button
          type="button"
          role="tab"
          aria-selected={activeTab === 'audit'}
          variant={activeTab === 'audit' ? 'primary' : 'outline'}
          size="sm"
          onClick={() => setActiveTab('audit')}
          leftIcon={<ScrollText className="size-3.5" />}
        >
          Audit Logs
        </Button>
      </div>

      {activeTab === 'users' && (
        <UserGovernancePanel
          currentSubject={session?.subject ?? null}
          tenants={tenantsQuery.data ?? []}
        />
      )}

      {activeTab === 'tenants' && (
        <TenantGovernancePanel
          tenants={tenantsQuery.data ?? []}
          isLoading={tenantsQuery.isLoading}
          isError={tenantsQuery.isError}
          errorTitle={tenantsQuery.error?.title}
          errorMessage={tenantsQuery.error?.message}
          errorCode={tenantsQuery.error?.code}
          onRetry={() => void tenantsQuery.refetch()}
        />
      )}

      {activeTab === 'assignments' && <ReviewerOversightPanel />}

      {activeTab === 'audit' && <AuditGovernancePanel />}
    </div>
  );
}

export default AdminGovernancePage;
