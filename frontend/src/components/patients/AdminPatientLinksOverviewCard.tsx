import { useState } from 'react';
import { Link2, RefreshCw } from 'lucide-react';
import {
  useAllAdminPatientLinksQuery,
  useRevokePatientUserMutation,
} from '@/hooks';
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
  LoadingState,
  StatusBadge,
} from '@/components/ui';
import { AccountLifecycleErrorState } from './AccountLifecycleErrorState';

export interface AdminPatientLinksOverviewCardProps {
  onSelectPatientId: (patientId: string) => void;
}

export function AdminPatientLinksOverviewCard({
  onSelectPatientId,
}: AdminPatientLinksOverviewCardProps) {
  const { signOut } = useAuth();
  const linksQuery = useAllAdminPatientLinksQuery(true);
  const revokeMutation = useRevokePatientUserMutation();
  const [confirmKey, setConfirmKey] = useState<string | null>(null);
  const [feedback, setFeedback] = useState<string | null>(null);

  const links = linksQuery.data ?? [];

  return (
    <Card>
      <CardHeader>
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex items-center gap-2">
            <Link2 className="size-4 text-ink" aria-hidden="true" />
            <CardTitle>Tenant Portal-User Links Overview</CardTitle>
          </div>
          <Button
            type="button"
            variant="outline"
            size="sm"
            loading={linksQuery.isFetching}
            onClick={() => void linksQuery.refetch()}
            leftIcon={<RefreshCw className="size-3.5" />}
          >
            Refresh Links
          </Button>
        </div>
        <CardDescription>
          Cross-patient portal bindings inside the active tenant via{' '}
          <code>GET /api/v1/admin/patient-links</code>.
        </CardDescription>
      </CardHeader>
      <CardContent className="space-y-3">
        {feedback && (
          <div
            role="status"
            className="rounded-md border border-status-success-border bg-status-success-bg px-3 py-2 text-xs font-medium text-status-success-fg"
          >
            {feedback}
          </div>
        )}

        {revokeMutation.isError && (
          <AccountLifecycleErrorState error={revokeMutation.error} onSignOut={signOut} />
        )}

        {linksQuery.isLoading && <LoadingState label="Loading tenant portal links" />}
        {linksQuery.isError && (
          <AccountLifecycleErrorState
            error={linksQuery.error}
            onRetry={() => void linksQuery.refetch()}
            onSignOut={signOut}
          />
        )}

        {!linksQuery.isLoading && !linksQuery.isError && links.length === 0 && (
          <EmptyState
            icon={<Link2 className="size-7" aria-hidden="true" />}
            title="No portal-user links recorded in active tenant"
            description="Select a portal-eligible patient record to establish an ACTIVE 1:1 portal link."
          />
        )}

        {!linksQuery.isLoading && !linksQuery.isError && links.length > 0 && (
          <div className="overflow-x-auto rounded-md border border-border">
            <table className="w-full border-collapse text-left text-xs">
              <thead className="bg-subtle text-ink-muted">
                <tr>
                  <th className="px-3 py-2 font-semibold">Patient</th>
                  <th className="px-3 py-2 font-semibold">Cohort</th>
                  <th className="px-3 py-2 font-semibold">Portal Account</th>
                  <th className="px-3 py-2 font-semibold">Status</th>
                  <th className="px-3 py-2 text-right font-semibold">Actions</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-border bg-panel">
                {links.map((link) => {
                  const key = `${link.patientId}:${link.userId}`;
                  const isActive = link.linkStatus === 'ACTIVE';
                  return (
                    <tr key={link.linkId}>
                      <td className="px-3 py-2 font-mono font-semibold text-ink">
                        <button
                          type="button"
                          onClick={() => onSelectPatientId(link.patientId)}
                          className="underline decoration-border-strong underline-offset-2 hover:text-accent focus-visible:outline-2 focus-visible:outline-focus"
                        >
                          {link.patientPseudonym}
                        </button>
                      </td>
                      <td className="px-3 py-2">
                        <Badge variant="neutral" mono>
                          {link.cohortOrigin}
                        </Badge>
                      </td>
                      <td className="px-3 py-2 font-mono text-ink-secondary">
                        {link.oidcSubject}
                      </td>
                      <td className="px-3 py-2">
                        <StatusBadge
                          status={isActive ? 'active' : 'unconnected'}
                          label={link.linkStatus}
                        />
                      </td>
                      <td className="px-3 py-2 text-right">
                        {isActive ? (
                          confirmKey === key ? (
                            <span className="inline-flex items-center gap-1.5">
                              <Button
                                type="button"
                                variant="danger"
                                size="sm"
                                loading={revokeMutation.isPending}
                                onClick={() => {
                                  setFeedback(null);
                                  revokeMutation.mutate(
                                    { patientId: link.patientId, userId: link.userId },
                                    {
                                      onSuccess: () => {
                                        setConfirmKey(null);
                                        setFeedback(
                                          `Revoked portal link for ${link.patientPseudonym} (${link.oidcSubject}).`,
                                        );
                                      },
                                    },
                                  );
                                }}
                              >
                                Confirm
                              </Button>
                              <Button
                                type="button"
                                variant="outline"
                                size="sm"
                                onClick={() => {
                                  setConfirmKey(null);
                                  revokeMutation.reset();
                                }}
                              >
                                Cancel
                              </Button>
                            </span>
                          ) : (
                            <Button
                              type="button"
                              variant="outline"
                              size="sm"
                              onClick={() => setConfirmKey(key)}
                            >
                              Revoke
                            </Button>
                          )
                        ) : (
                          <span className="text-ink-muted">—</span>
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
  );
}
