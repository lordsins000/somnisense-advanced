import { useState } from 'react';
import { Link } from 'react-router';
import { CheckCircle2, Lock, RefreshCw, Trash2, Users } from 'lucide-react';
import { useAdminAssignmentsQuery, useRevokeReviewerMutation } from '@/hooks';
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
  LoadingState,
} from '@/components/ui';

export function ReviewerOversightPanel() {
  const { activeTenantId } = useAuth();
  const assignmentsQuery = useAdminAssignmentsQuery(true);
  const revokeMutation = useRevokeReviewerMutation();
  const [feedback, setFeedback] = useState<string | null>(null);

  const assignments = assignmentsQuery.data ?? [];

  return (
    <Card>
      <CardHeader>
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div>
            <CardTitle>Reviewer Delegation Oversight</CardTitle>
            <CardDescription>
              Inspect and revoke active <code>clinician_reviewer</code> delegations scoped strictly
              to the active PostgreSQL tenant context (<code>D2</code>).
            </CardDescription>
          </div>
          <Button
            type="button"
            variant="outline"
            size="sm"
            loading={assignmentsQuery.isFetching}
            onClick={() => void assignmentsQuery.refetch()}
            leftIcon={<RefreshCw className="size-3.5" />}
          >
            Refresh Delegations
          </Button>
        </div>
      </CardHeader>
      <CardContent className="space-y-4">
        {!activeTenantId && (
          <div
            role="note"
            className="flex items-start gap-2 rounded-md border border-border bg-subtle px-4 py-3 text-xs text-ink"
          >
            <Lock className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <p>
              No active tenant is currently bound (<code>X-Tenant-ID</code> unset). Under policy
              D2, PostgreSQL RLS returns <code>0</code> delegations until you bind a tenant in the
              Tenants tab or Workspace Settings.
            </p>
          </div>
        )}

        {feedback && (
          <div
            role="status"
            className="flex items-center gap-2 rounded-md border border-border bg-subtle px-4 py-3 text-xs text-ink"
          >
            <CheckCircle2 className="size-4 shrink-0 text-success" aria-hidden="true" />
            <span>{feedback}</span>
          </div>
        )}

        {revokeMutation.error && (
          <ErrorState
            title={revokeMutation.error.title}
            description={revokeMutation.error.message}
            code={revokeMutation.error.code}
          />
        )}

        {assignmentsQuery.isLoading && <LoadingState label="Loading reviewer delegations" />}
        {assignmentsQuery.isError && (
          <ErrorState
            title={assignmentsQuery.error.title}
            description={assignmentsQuery.error.message}
            code={assignmentsQuery.error.code}
            onRetry={() => void assignmentsQuery.refetch()}
          />
        )}
        {assignmentsQuery.isSuccess && assignments.length === 0 && (
          <EmptyState
            icon={<Users className="size-8" aria-hidden="true" />}
            title="No reviewer delegations in active scope"
            description={
              activeTenantId
                ? 'Zero clinician_reviewer assignments exist in the bound tenant.'
                : 'Bind an explicit active tenant to inspect its reviewer delegations.'
            }
          />
        )}

        {assignmentsQuery.isSuccess && assignments.length > 0 && (
          <div className="overflow-x-auto">
            <table className="w-full border-collapse text-left text-xs">
              <thead>
                <tr className="border-b border-border text-ink-muted">
                  <th className="py-2 pr-3 font-medium">Pseudonym</th>
                  <th className="py-2 pr-3 font-medium">Owner</th>
                  <th className="py-2 pr-3 font-medium">Reviewer</th>
                  <th className="py-2 pr-3 font-medium">Assigned At</th>
                  <th className="py-2 pr-3 font-medium">Session</th>
                  <th className="py-2 font-medium">Action</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-border font-mono">
                {assignments.map((a) => (
                  <tr key={a.assignmentId}>
                    <td className="py-2 pr-3 text-ink">{a.patientPseudonym}</td>
                    <td className="py-2 pr-3 text-ink-muted">{a.ownerSubject}</td>
                    <td className="py-2 pr-3">
                      <Badge variant="info" mono>
                        {a.reviewerSubject}
                      </Badge>
                    </td>
                    <td className="py-2 pr-3 whitespace-nowrap text-ink-muted">
                      {new Date(a.assignedAt).toISOString()}
                    </td>
                    <td className="py-2 pr-3">
                      <Link
                        to={`/recordings/${a.sessionId}`}
                        className="text-accent underline hover:opacity-80"
                      >
                        {a.sessionId.slice(0, 8)}...
                      </Link>
                    </td>
                    <td className="py-2">
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        loading={revokeMutation.isPending}
                        onClick={() => {
                          setFeedback(null);
                          revokeMutation.mutate(
                            { sessionId: a.sessionId, reviewerSubject: a.reviewerSubject },
                            {
                              onSuccess: () => {
                                setFeedback(
                                  `Revoked reviewer ${a.reviewerSubject} from session ${a.sessionId}.`,
                                );
                                void assignmentsQuery.refetch();
                              },
                            },
                          );
                        }}
                        leftIcon={<Trash2 className="size-3.5" />}
                      >
                        Revoke
                      </Button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </CardContent>
    </Card>
  );
}
