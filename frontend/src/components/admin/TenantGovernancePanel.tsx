import { useState, type FormEvent } from 'react';
import { Building2, CheckCircle2, Plus } from 'lucide-react';
import type { TenantResponse } from '@/types/api';
import { useCreateTenantMutation } from '@/hooks';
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
  StatusBadge,
} from '@/components/ui';

const SLUG_PATTERN = /^[a-z0-9][a-z0-9_-]{1,63}$/;

export interface TenantGovernancePanelProps {
  tenants: readonly TenantResponse[];
  isLoading: boolean;
  isError: boolean;
  errorTitle?: string;
  errorMessage?: string;
  errorCode?: string;
  onRetry: () => void;
}

export function TenantGovernancePanel({
  tenants,
  isLoading,
  isError,
  errorTitle,
  errorMessage,
  errorCode,
  onRetry,
}: TenantGovernancePanelProps) {
  const { activeTenantId, setActiveTenantId } = useAuth();
  const createTenantMutation = useCreateTenantMutation();

  const [tenantSlug, setTenantSlug] = useState('');
  const [displayName, setDisplayName] = useState('');
  const [validationError, setValidationError] = useState<string | null>(null);
  const [feedback, setFeedback] = useState<string | null>(null);

  const handleCreate = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    setValidationError(null);
    setFeedback(null);

    const slug = tenantSlug.trim();
    const name = displayName.trim();
    if (!SLUG_PATTERN.test(slug)) {
      setValidationError(
        'Tenant slug must match ^[a-z0-9][a-z0-9_-]{1,63}$ (lowercase alphanumeric, hyphen, underscore).',
      );
      return;
    }
    if (!name) {
      setValidationError('Tenant display name is required.');
      return;
    }

    createTenantMutation.mutate(
      { tenantSlug: slug, displayName: name },
      {
        onSuccess: (created) => {
          setTenantSlug('');
          setDisplayName('');
          setFeedback(`Created tenant ${created.tenantSlug} (${created.tenantId}).`);
        },
      },
    );
  };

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

      {createTenantMutation.error && (
        <ErrorState
          title={createTenantMutation.error.title}
          description={createTenantMutation.error.message}
          code={createTenantMutation.error.code}
        />
      )}

      <Card>
        <CardHeader>
          <div className="flex items-center gap-2">
            <Plus className="size-4 text-ink" aria-hidden="true" />
            <CardTitle>Create Research Tenant</CardTitle>
          </div>
          <CardDescription>
            Create a new tenant partition isolated under PostgreSQL V12 Row-Level Security.
          </CardDescription>
        </CardHeader>
        <CardContent>
          <form onSubmit={handleCreate} className="grid gap-4 sm:grid-cols-2">
            <div className="space-y-1.5">
              <Label htmlFor="create-tenant-slug">Tenant Slug</Label>
              <Input
                id="create-tenant-slug"
                value={tenantSlug}
                onChange={(e) => setTenantSlug(e.target.value)}
                placeholder="sleep-lab-north"
              />
            </div>
            <div className="space-y-1.5">
              <Label htmlFor="create-tenant-display">Display Name</Label>
              <Input
                id="create-tenant-display"
                value={displayName}
                onChange={(e) => setDisplayName(e.target.value)}
                placeholder="Sleep Lab North Cohort"
              />
            </div>
            {validationError && (
              <p role="alert" className="text-xs text-danger sm:col-span-2">
                {validationError}
              </p>
            )}
            <div className="sm:col-span-2">
              <Button type="submit" size="sm" loading={createTenantMutation.isPending}>
                Create Tenant
              </Button>
            </div>
          </form>
        </CardContent>
      </Card>

      <Card>
        <CardHeader>
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <CardTitle>Tenants &amp; Active Context Binding (D2)</CardTitle>
              <CardDescription>
                Under D2 fail-closed RLS, administrator access to clinical sessions or reviewer
                delegations requires binding an explicit <code>X-Tenant-ID</code>.
              </CardDescription>
            </div>
            {activeTenantId && (
              <Button
                type="button"
                variant="outline"
                size="sm"
                onClick={() => setActiveTenantId(null)}
              >
                Clear Active Tenant
              </Button>
            )}
          </div>
        </CardHeader>
        <CardContent>
          {isError && (
            <ErrorState
              title={errorTitle ?? 'Failed to load tenants'}
              description={errorMessage ?? 'Unable to query /api/v1/admin/tenants.'}
              code={errorCode}
              onRetry={onRetry}
            />
          )}
          {!isLoading && !isError && tenants.length === 0 && (
            <EmptyState
              icon={<Building2 className="size-8" aria-hidden="true" />}
              title="No tenants found"
              description="Create a tenant above to begin tenant membership assignment."
            />
          )}
          {tenants.length > 0 && (
            <div className="overflow-x-auto">
              <table className="w-full border-collapse text-left text-xs">
                <thead>
                  <tr className="border-b border-border text-ink-muted">
                    <th className="py-2 pr-3 font-medium">Slug</th>
                    <th className="py-2 pr-3 font-medium">Display Name</th>
                    <th className="py-2 pr-3 font-medium">Tenant ID</th>
                    <th className="py-2 pr-3 font-medium">Status</th>
                    <th className="py-2 font-medium">Active Scope</th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-border">
                  {tenants.map((t) => {
                    const isBound = activeTenantId === t.tenantId;
                    return (
                      <tr key={t.tenantId}>
                        <td className="py-2 pr-3 font-mono font-medium text-ink">{t.tenantSlug}</td>
                        <td className="py-2 pr-3 text-ink">{t.displayName}</td>
                        <td className="py-2 pr-3 font-mono text-ink-muted">{t.tenantId}</td>
                        <td className="py-2 pr-3">
                          <StatusBadge
                            status={t.tenantStatus === 'ACTIVE' ? 'active' : 'error'}
                            label={t.tenantStatus}
                          />
                        </td>
                        <td className="py-2">
                          {isBound ? (
                            <Badge variant="success" mono>
                              Bound X-Tenant-ID
                            </Badge>
                          ) : (
                            <Button
                              type="button"
                              variant="outline"
                              size="sm"
                              onClick={() => setActiveTenantId(t.tenantId)}
                            >
                              Bind Active Tenant
                            </Button>
                          )}
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
          )}
        </CardContent>
      </Card>
    </div>
  );
}
