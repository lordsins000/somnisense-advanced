import type { ReactNode } from 'react';
import { Link } from 'react-router';
import { RefreshCw } from 'lucide-react';
import type { SessionResponse } from '@/types/api';
import { ApiClientError } from '@/lib/api';
import {
  Button,
  Card,
  CardContent,
  CardDescription,
  CardHeader,
  CardTitle,
  EmptyState,
  ErrorState,
  Label,
  LoadingState,
} from '@/components/ui';

export interface SessionSelectorCardProps {
  headingId: string;
  selectId: string;
  subject: string | null | undefined;
  sortedSessions: readonly SessionResponse[];
  validSelectedId: string | null;
  onSelectSession: (sessionId: string) => void;
  isLoading: boolean;
  isFetching: boolean;
  isSuccess: boolean;
  error: Error | null;
  onRefresh: () => void;
  refreshLabel?: string;
  loadingLabel?: string;
  emptyIcon: ReactNode;
  emptyDescription: string;
  extraContent?: ReactNode;
  actions?: ReactNode;
}

export function SessionSelectorCard({
  headingId,
  selectId,
  subject,
  sortedSessions,
  validSelectedId,
  onSelectSession,
  isLoading,
  isFetching,
  isSuccess,
  error,
  onRefresh,
  refreshLabel = 'Refresh Sessions',
  loadingLabel = 'Loading visible recording sessions',
  emptyIcon,
  emptyDescription,
  extraContent,
  actions,
}: SessionSelectorCardProps) {
  const apiError = error instanceof ApiClientError ? error : null;
  const hasUnknownUrlSession =
    validSelectedId !== null && !sortedSessions.some((s) => s.sessionId === validSelectedId);

  return (
    <Card as="section" aria-labelledby={headingId}>
      <CardHeader>
        <div className="flex flex-wrap items-start justify-between gap-3">
          <div>
            <CardTitle id={headingId}>Select Recording Session</CardTitle>
            <CardDescription>
              Active identity:{' '}
              <code className="font-mono text-ink">{subject ?? 'unknown'}</code>
            </CardDescription>
          </div>
          <Button
            variant="outline"
            size="sm"
            loading={isFetching}
            onClick={onRefresh}
            leftIcon={<RefreshCw className="size-3.5" />}
          >
            {refreshLabel}
          </Button>
        </div>
      </CardHeader>

      <CardContent className="space-y-3">
        {isLoading && <LoadingState label={loadingLabel} />}

        {apiError && (
          <ErrorState
            title={apiError.title}
            description={apiError.message}
            code={apiError.code}
            onRetry={onRefresh}
          />
        )}

        {!apiError && error && (
          <ErrorState
            title="Failed to Load Sessions"
            description="An unexpected error occurred while loading recording sessions."
            code="SESSIONS_LOAD_ERROR"
            onRetry={onRefresh}
          />
        )}

        {extraContent}

        {isSuccess && sortedSessions.length === 0 && !hasUnknownUrlSession && (
          <EmptyState
            icon={emptyIcon}
            title="No Recording Sessions Available"
            description={emptyDescription}
            action={
              <Button asChild variant="primary" size="sm">
                <Link to="/recordings">Go to Recordings</Link>
              </Button>
            }
          />
        )}

        {isSuccess && (sortedSessions.length > 0 || hasUnknownUrlSession) && (
          <div className="grid gap-3 sm:grid-cols-[minmax(0,1fr)_auto] sm:items-end">
            <div className="space-y-1.5">
              <Label htmlFor={selectId}>Recording Session</Label>
              <select
                id={selectId}
                value={validSelectedId ?? ''}
                onChange={(e) => onSelectSession(e.target.value)}
                className="h-9 w-full rounded-md border border-border-control bg-panel px-3 text-sm text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
              >
                {hasUnknownUrlSession && (
                  <option value={validSelectedId}>{validSelectedId} (Direct URL session)</option>
                )}
                {sortedSessions.map((item) => {
                  const stateTag = item.finalizedAt ? 'Finalized' : 'Unfinalized';
                  return (
                    <option key={item.sessionId} value={item.sessionId}>
                      {item.patientPseudonym} · {item.cohortOrigin} · {stateTag} ·{' '}
                      {item.ownerSubject} ({item.sessionId.slice(0, 8)}…)
                    </option>
                  );
                })}
              </select>
            </div>
            {actions && <div className="flex flex-wrap gap-2">{actions}</div>}
          </div>
        )}
      </CardContent>
    </Card>
  );
}
