import { useMemo, useState } from 'react';
import { Link, useNavigate } from 'react-router';
import { ArrowRight, FileAudio, FolderPlus, Info, RefreshCw, Search } from 'lucide-react';
import type { CohortOrigin } from '@/types/api';
import { useSessionsQuery } from '@/hooks';
import { useAuth } from '@/lib/auth';
import { COHORT_ORIGINS, formatDurationSeconds } from '@/lib/recordings';
import { CreateSessionDialog, ProvenanceBadge } from '@/components/recordings';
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

type FinalizationFilter = 'ALL' | 'FINALIZED' | 'UNFINALIZED';

export function RecordingsPage() {
  const navigate = useNavigate();
  const { hasRole } = useAuth();
  const canCreateSessions = hasRole('researcher_analyst');

  const sessionsQuery = useSessionsQuery(true);
  const [createDialogOpen, setCreateDialogOpen] = useState(false);
  const [searchText, setSearchText] = useState('');
  const [cohortFilter, setCohortFilter] = useState<'ALL' | CohortOrigin>('ALL');
  const [finalizationFilter, setFinalizationFilter] = useState<FinalizationFilter>('ALL');

  const allSessions = useMemo(() => sessionsQuery.data ?? [], [sessionsQuery.data]);

  const filteredSessions = useMemo(() => {
    const query = searchText.trim().toLowerCase();
    return allSessions.filter((session) => {
      if (cohortFilter !== 'ALL' && session.cohortOrigin !== cohortFilter) {
        return false;
      }
      const isFinalized = session.finalizedAt !== null;
      if (finalizationFilter === 'FINALIZED' && !isFinalized) {
        return false;
      }
      if (finalizationFilter === 'UNFINALIZED' && isFinalized) {
        return false;
      }
      if (query.length > 0) {
        const matchesPseudonym = session.patientPseudonym.toLowerCase().includes(query);
        const matchesId = session.sessionId.toLowerCase().includes(query);
        const matchesOwner = session.ownerSubject.toLowerCase().includes(query);
        return matchesPseudonym || matchesId || matchesOwner;
      }
      return true;
    });
  }, [allSessions, cohortFilter, finalizationFilter, searchText]);

  const hasActiveFilter =
    searchText.trim().length > 0 || cohortFilter !== 'ALL' || finalizationFilter !== 'ALL';

  return (
    <div className="space-y-6">
      <section aria-labelledby="recordings-heading" className="space-y-3">
        <div className="flex flex-wrap items-start justify-between gap-4">
          <div className="space-y-1.5">
            <div className="flex flex-wrap items-center gap-2">
              <StatusBadge status="active" label="M1-D2 Module Active" />
              <Badge variant="neutral" mono>
                GET /api/v1/sessions
              </Badge>
            </div>
            <h1
              id="recordings-heading"
              className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl"
            >
              Recordings
            </h1>
            <p className="max-w-3xl text-sm text-ink-secondary">
              Inspect visible non-clinical research recording sessions, upload physiological and
              audio streams, and verify finalization integrity via the Spring Boot gateway.
            </p>
          </div>

          <div className="flex flex-wrap items-center gap-2">
            <Button
              variant="outline"
              size="sm"
              loading={sessionsQuery.isFetching}
              onClick={() => void sessionsQuery.refetch()}
              leftIcon={<RefreshCw className="size-3.5" />}
            >
              Refresh List
            </Button>

            {canCreateSessions && (
              <Button
                variant="primary"
                size="sm"
                onClick={() => setCreateDialogOpen(true)}
                leftIcon={<FolderPlus className="size-4" />}
              >
                New Session
              </Button>
            )}
          </div>
        </div>

        {!canCreateSessions && (
          <div className="flex items-start gap-2 rounded-md border border-status-info-border bg-status-info-bg px-3.5 py-2.5 text-xs text-status-info-fg">
            <Info className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <span>
              Read-only recording visibility: session creation, stream uploads, and finalization
              require an owning <code className="font-mono">researcher_analyst</code> account.
            </span>
          </div>
        )}
      </section>

      <Card as="section" aria-labelledby="filters-heading">
        <CardHeader>
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <CardTitle id="filters-heading">Visible Session Filters</CardTitle>
              <CardDescription>
                Filters operate client-side across visible sessions returned by GET /api/v1/sessions.
              </CardDescription>
            </div>
            {sessionsQuery.isSuccess && (
              <Badge variant="neutral" mono>
                Showing {filteredSessions.length} of {allSessions.length} visible
              </Badge>
            )}
          </div>
        </CardHeader>
        <CardContent>
          <div className="grid gap-4 md:grid-cols-3">
            <div className="space-y-1.5">
              <Label htmlFor="recordings-search">Search Pseudonym, Session ID, or Owner</Label>
              <div className="relative">
                <Search
                  className="pointer-events-none absolute top-2.5 left-3 size-4 text-ink-muted"
                  aria-hidden="true"
                />
                <Input
                  id="recordings-search"
                  className="pl-9"
                  value={searchText}
                  onChange={(e) => setSearchText(e.target.value)}
                  placeholder="ADV_SIM_0001 or UUID..."
                />
              </div>
            </div>

            <div className="space-y-1.5">
              <Label htmlFor="recordings-cohort-filter">Cohort Origin</Label>
              <select
                id="recordings-cohort-filter"
                value={cohortFilter}
                onChange={(e) => setCohortFilter(e.target.value as 'ALL' | CohortOrigin)}
                className="flex h-9 w-full rounded-md border border-border-control bg-panel px-3 py-1.5 text-sm text-ink shadow-xs focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
              >
                <option value="ALL">All Visible Cohorts</option>
                {COHORT_ORIGINS.map((cohort) => (
                  <option key={cohort} value={cohort}>
                    {cohort}
                  </option>
                ))}
              </select>
            </div>

            <div className="space-y-1.5">
              <Label htmlFor="recordings-finalized-filter">Finalization Status</Label>
              <select
                id="recordings-finalized-filter"
                value={finalizationFilter}
                onChange={(e) => setFinalizationFilter(e.target.value as FinalizationFilter)}
                className="flex h-9 w-full rounded-md border border-border-control bg-panel px-3 py-1.5 text-sm text-ink shadow-xs focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
              >
                <option value="ALL">All States</option>
                <option value="UNFINALIZED">Unfinalized</option>
                <option value="FINALIZED">Finalized (Locked)</option>
              </select>
            </div>
          </div>
        </CardContent>
      </Card>

      {sessionsQuery.isLoading && (
        <LoadingState
          label="Loading visible recording sessions"
          description="Querying Spring Boot /api/v1/sessions."
        />
      )}

      {sessionsQuery.isError && (
        <ErrorState
          title={sessionsQuery.error.title}
          description={sessionsQuery.error.message}
          code={sessionsQuery.error.code}
          onRetry={() => void sessionsQuery.refetch()}
        />
      )}

      {sessionsQuery.isSuccess && filteredSessions.length === 0 && (
        <EmptyState
          icon={<FileAudio className="size-5" />}
          title={
            hasActiveFilter
              ? 'No recording sessions match the current filters'
              : 'No visible recording sessions found'
          }
          description={
            hasActiveFilter
              ? 'Adjust or reset the search query, cohort filter, or finalization filter.'
              : canCreateSessions
                ? 'Create a recording session to register research metadata and upload audio/SpO2 streams.'
                : 'No owned or assigned recording sessions are currently visible to your account.'
          }
          action={
            hasActiveFilter ? (
              <Button
                variant="outline"
                size="sm"
                onClick={() => {
                  setSearchText('');
                  setCohortFilter('ALL');
                  setFinalizationFilter('ALL');
                }}
              >
                Clear Filters
              </Button>
            ) : canCreateSessions ? (
              <Button
                variant="primary"
                size="sm"
                onClick={() => setCreateDialogOpen(true)}
                leftIcon={<FolderPlus className="size-4" />}
              >
                New Session
              </Button>
            ) : undefined
          }
        />
      )}

      {sessionsQuery.isSuccess && filteredSessions.length > 0 && (
        <section aria-labelledby="sessions-list-heading" className="space-y-3">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <h2 id="sessions-list-heading" className="text-base font-semibold text-ink">
              Recording Sessions
            </h2>
            <p className="text-xs text-ink-muted">
              Stream assets load individually when opening session details.
            </p>
          </div>

          <ul role="list" className="space-y-3">
            {filteredSessions.map((session) => {
              const isFinalized = session.finalizedAt !== null;
              return (
                <li key={session.sessionId}>
                  <Card className="transition-colors hover:border-border-strong">
                    <CardContent className="flex flex-col gap-4 py-4 sm:flex-row sm:items-center sm:justify-between">
                      <div className="min-w-0 space-y-2">
                        <div className="flex flex-wrap items-center gap-2">
                          <span className="font-mono text-sm font-semibold text-ink">
                            {session.patientPseudonym}
                          </span>
                          <ProvenanceBadge cohortOrigin={session.cohortOrigin} />
                          <Badge variant={isFinalized ? 'success' : 'neutral'}>
                            {isFinalized ? 'Finalized' : 'Unfinalized'}
                          </Badge>
                          <Badge variant="neutral" mono>
                            {session.lifecycleStatus}
                          </Badge>
                        </div>

                        <dl className="flex flex-wrap gap-x-5 gap-y-1 text-xs text-ink-muted">
                          <div>
                            <dt className="inline">Session ID: </dt>
                            <dd className="inline font-mono text-ink-secondary">
                              {session.sessionId}
                            </dd>
                          </div>
                          <div>
                            <dt className="inline">Owner: </dt>
                            <dd className="inline font-mono text-ink-secondary">
                              {session.ownerSubject}
                            </dd>
                          </div>
                          <div>
                            <dt className="inline">Contract: </dt>
                            <dd className="inline font-mono text-ink-secondary">
                              {session.syncContract}
                            </dd>
                          </div>
                          <div>
                            <dt className="inline">Duration: </dt>
                            <dd className="inline font-mono text-ink-secondary tabular-nums">
                              {formatDurationSeconds(session.durationSeconds)}
                            </dd>
                          </div>
                          <div>
                            <dt className="inline">Ingested: </dt>
                            <dd className="inline font-mono text-ink-secondary tabular-nums">
                              {new Date(session.ingestedAt).toLocaleString()}
                            </dd>
                          </div>
                        </dl>
                      </div>

                      <Button asChild variant="outline" size="sm" className="shrink-0 self-start sm:self-center">
                        <Link to={`/recordings/${session.sessionId}`}>
                          <span>Inspect Session</span>
                          <ArrowRight className="size-3.5" aria-hidden="true" />
                        </Link>
                      </Button>
                    </CardContent>
                  </Card>
                </li>
              );
            })}
          </ul>
        </section>
      )}

      {canCreateSessions && (
        <CreateSessionDialog
          open={createDialogOpen}
          onOpenChange={setCreateDialogOpen}
          onCreated={(created) => {
            void navigate(`/recordings/${created.sessionId}`);
          }}
        />
      )}
    </div>
  );
}
