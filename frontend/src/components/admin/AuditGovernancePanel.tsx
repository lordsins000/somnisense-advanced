import { useState, type FormEvent } from 'react';
import { Lock, RefreshCw, ScrollText, ShieldAlert } from 'lucide-react';
import type { AuditLogFilterParams, AuditOutcome } from '@/types/api';
import { useAuditLogsQuery } from '@/hooks';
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
} from '@/components/ui';

const AUDIT_LIMIT_OPTIONS = [25, 50, 100, 250, 500] as const;

export function AuditGovernancePanel() {
  const [limit, setLimit] = useState<number>(50);
  const [outcomeInput, setOutcomeInput] = useState<AuditOutcome | 'ALL'>('ALL');
  const [actionTypeInput, setActionTypeInput] = useState('');
  const [actorInput, setActorInput] = useState('');

  const [appliedFilters, setAppliedFilters] = useState<AuditLogFilterParams>({ limit: 50 });

  const auditLogsQuery = useAuditLogsQuery(
    { ...appliedFilters, limit },
    true,
  );
  const logs = auditLogsQuery.data ?? [];

  const handleApplyFilters = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    setAppliedFilters({
      limit,
      outcome: outcomeInput === 'ALL' ? undefined : outcomeInput,
      actionType: actionTypeInput.trim() || undefined,
      actorSubject: actorInput.trim() || undefined,
    });
  };

  const handleResetFilters = () => {
    setOutcomeInput('ALL');
    setActionTypeInput('');
    setActorInput('');
    setLimit(50);
    setAppliedFilters({ limit: 50 });
  };

  return (
    <div className="space-y-4">
      <div
        role="note"
        className="flex items-start gap-2 rounded-md border border-border bg-subtle px-4 py-3 text-xs text-ink-muted"
      >
        <Lock className="mt-0.5 size-4 shrink-0 text-ink" aria-hidden="true" />
        <p>
          Audit log entries are ordered newest-first (<code>occurred_at DESC</code>) and clamped
          by <code>/api/v1/audit-logs</code> to <code>limit</code> (<code>1..500</code>).
        </p>
      </div>

      <Card>
        <CardHeader>
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <CardTitle>Filterable Append-Only Audit Logs</CardTitle>
              <CardDescription>
                Filter immutable PostgreSQL audit records by outcome, action type, or actor subject.
              </CardDescription>
            </div>
            <Button
              type="button"
              variant="outline"
              size="sm"
              loading={auditLogsQuery.isFetching}
              onClick={() => void auditLogsQuery.refetch()}
              leftIcon={<RefreshCw className="size-3.5" />}
            >
              Refresh Logs
            </Button>
          </div>
        </CardHeader>
        <CardContent className="space-y-4">
          <form onSubmit={handleApplyFilters} className="grid gap-3 md:grid-cols-4">
            <div className="space-y-1.5">
              <Label htmlFor="audit-limit-select">Fetch Limit</Label>
              <select
                id="audit-limit-select"
                value={limit}
                onChange={(e) => {
                  const next = Number(e.target.value);
                  setLimit(next);
                  setAppliedFilters((prev) => ({ ...prev, limit: next }));
                }}
                className="h-9 w-full rounded-md border border-border bg-surface px-3 text-sm text-ink focus:outline-none focus:ring-2 focus:ring-accent"
              >
                {AUDIT_LIMIT_OPTIONS.map((opt) => (
                  <option key={opt} value={opt}>
                    {opt} entries
                  </option>
                ))}
              </select>
            </div>

            <div className="space-y-1.5">
              <Label htmlFor="audit-outcome-select">Outcome</Label>
              <select
                id="audit-outcome-select"
                value={outcomeInput}
                onChange={(e) => setOutcomeInput(e.target.value as AuditOutcome | 'ALL')}
                className="h-9 w-full rounded-md border border-border bg-surface px-3 text-sm text-ink focus:outline-none focus:ring-2 focus:ring-accent"
              >
                <option value="ALL">All Outcomes</option>
                <option value="ALLOW">ALLOW</option>
                <option value="DENY">DENY</option>
                <option value="ERROR">ERROR</option>
              </select>
            </div>

            <div className="space-y-1.5">
              <Label htmlFor="audit-action-input">Action Contains</Label>
              <Input
                id="audit-action-input"
                value={actionTypeInput}
                onChange={(e) => setActionTypeInput(e.target.value)}
                placeholder="USER_PROVISION"
              />
            </div>

            <div className="space-y-1.5">
              <Label htmlFor="audit-actor-input">Actor Contains</Label>
              <Input
                id="audit-actor-input"
                value={actorInput}
                onChange={(e) => setActorInput(e.target.value)}
                placeholder="admin.subject"
              />
            </div>

            <div className="flex flex-wrap items-center gap-2 md:col-span-4">
              <Button type="submit" size="sm">
                Apply Filters
              </Button>
              <Button type="button" variant="outline" size="sm" onClick={handleResetFilters}>
                Reset Filters
              </Button>
            </div>
          </form>

          {auditLogsQuery.isLoading && <LoadingState label="Loading append-only audit logs" />}

          {auditLogsQuery.isError && (
            <ErrorState
              title={
                auditLogsQuery.error.status === 403
                  ? 'Unauthorized Audit Log Access'
                  : auditLogsQuery.error.title
              }
              description={auditLogsQuery.error.message}
              code={auditLogsQuery.error.code}
              onRetry={
                auditLogsQuery.error.status === 403
                  ? undefined
                  : () => void auditLogsQuery.refetch()
              }
            />
          )}

          {auditLogsQuery.isSuccess && logs.length === 0 && (
            <EmptyState
              icon={<ScrollText className="size-8" aria-hidden="true" />}
              title="No audit log entries returned"
              description="The audit_logs table returned zero rows for the active filters and limit."
            />
          )}

          {auditLogsQuery.isSuccess && logs.length > 0 && (
            <div className="overflow-x-auto">
              <table className="w-full border-collapse text-left text-xs">
                <thead>
                  <tr className="border-b border-border text-ink-muted">
                    <th className="py-2 pr-3 font-medium">ID</th>
                    <th className="py-2 pr-3 font-medium">Occurred At</th>
                    <th className="py-2 pr-3 font-medium">Actor</th>
                    <th className="py-2 pr-3 font-medium">Role</th>
                    <th className="py-2 pr-3 font-medium">Action</th>
                    <th className="py-2 pr-3 font-medium">Target</th>
                    <th className="py-2 pr-3 font-medium">Outcome</th>
                    <th className="py-2 font-medium">Request ID</th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-border font-mono">
                  {logs.map((entry) => (
                    <tr key={entry.auditId} className="align-top">
                      <td className="py-2 pr-3 text-ink-muted">{entry.auditId}</td>
                      <td className="py-2 pr-3 whitespace-nowrap text-ink">
                        {new Date(entry.occurredAt).toISOString()}
                      </td>
                      <td className="py-2 pr-3 text-ink">{entry.actorSubject}</td>
                      <td className="py-2 pr-3 text-ink-muted">{entry.actorRole}</td>
                      <td className="py-2 pr-3 text-ink">{entry.actionType}</td>
                      <td className="py-2 pr-3 break-all text-ink-muted">{entry.targetResource}</td>
                      <td className="py-2 pr-3">
                        <Badge
                          variant={
                            entry.outcome === 'ALLOW'
                              ? 'success'
                              : entry.outcome === 'DENY'
                                ? 'warning'
                                : 'danger'
                          }
                          mono
                        >
                          {entry.outcome}
                        </Badge>
                      </td>
                      <td className="py-2 break-all text-ink-muted">{entry.requestId}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </CardContent>
      </Card>

      <div className="flex items-start gap-2 rounded-md border border-border bg-subtle px-4 py-3 text-xs text-ink-muted">
        <ShieldAlert className="mt-0.5 size-4 shrink-0 text-ink" aria-hidden="true" />
        <p>
          Audit records cannot be edited or deleted through this interface. All queries to{' '}
          <code>/api/v1/audit-logs</code> are themselves recorded in PostgreSQL.
        </p>
      </div>
    </div>
  );
}
