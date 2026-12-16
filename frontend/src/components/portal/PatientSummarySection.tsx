import { useState } from 'react';
import { Activity, Clock, Eye, FileText, RefreshCw, ShieldAlert } from 'lucide-react';
import type {
  PatientPortalSummaryResponse,
  PatientRunSummaryResponse,
  PatientSessionSummaryResponse,
} from '@/types/api';
import type { ApiClientError } from '@/lib/api';
import { useOwnPatientSessionSummaryQuery } from '@/hooks';
import { useAuth } from '@/lib/auth';
import { formatUtcTimestamp } from '@/lib/patients/validation';
import { AccountLifecycleErrorState } from '@/components/patients';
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

export interface PatientSummarySectionProps {
  linked: boolean;
  effectiveConsentStatus: string | undefined;
  consentLoading: boolean;
  consentError: ApiClientError | null;
  summary: PatientPortalSummaryResponse | undefined;
  isLoading: boolean;
  isFetching: boolean;
  error: ApiClientError | null;
  onRetry: () => void;
}

function formatDurationSeconds(seconds: number | null | undefined): string {
  if (seconds === null || seconds === undefined || !Number.isFinite(seconds)) return '—';
  const totalSec = Math.max(0, Math.round(seconds));
  const hrs = Math.floor(totalSec / 3600);
  const mins = Math.floor((totalSec % 3600) / 60);
  const secs = totalSec % 60;
  if (hrs > 0) return `${hrs}h ${mins}m ${secs}s`;
  if (mins > 0) return `${mins}m ${secs}s`;
  return `${secs}s`;
}

function formatPercentage(value: number | null): string {
  if (value === null || !Number.isFinite(value)) return '—';
  return `${value.toFixed(1)}%`;
}

function formatEventRate(value: number | null): string {
  if (value === null || !Number.isFinite(value)) return '—';
  return `${value.toFixed(2)} / valid hr`;
}

function jobBadgeStatus(jobStatus: PatientRunSummaryResponse['jobStatus']): 'active' | 'warning' | 'error' | 'planned' {
  if (jobStatus === 'COMPLETED') return 'active';
  if (jobStatus === 'ABSTAINED_FULL') return 'warning';
  if (jobStatus === 'FAILED') return 'error';
  return 'planned';
}

function SanitizedRunCard({ run }: { run: PatientRunSummaryResponse }) {
  return (
    <div className="rounded-md border border-border bg-subtle p-3 text-xs">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex flex-wrap items-center gap-2">
          <StatusBadge status={jobBadgeStatus(run.jobStatus)} label={run.jobStatus} />
          <Badge variant="neutral" mono>
            {run.operatingRegime}
          </Badge>
          <Badge variant="info" mono>
            {run.calibrationStatus}
          </Badge>
        </div>
        <span className="font-mono text-[11px] text-ink-muted tabular-nums">
          Run {run.runId.slice(0, 8)}...
        </span>
      </div>

      <dl className="mt-3 grid gap-3 sm:grid-cols-4">
        <div>
          <dt className="text-ink-muted">Predicted Event Rate (/valid hr)</dt>
          <dd className="font-mono font-semibold text-ink tabular-nums">
            {formatEventRate(run.eventRatePerValidHour)}
          </dd>
        </div>
        <div>
          <dt className="text-ink-muted">Abstention Coverage (%)</dt>
          <dd className="font-mono font-semibold text-ink tabular-nums">
            {formatPercentage(run.abstainPct)}
          </dd>
        </div>
        <div>
          <dt className="text-ink-muted">Synchronization Contract</dt>
          <dd className="font-mono text-ink">{run.syncContractUsed}</dd>
        </div>
        <div>
          <dt className="text-ink-muted">Completed At</dt>
          <dd className="text-ink">{formatUtcTimestamp(run.completedAt ?? run.createdAt)}</dd>
        </div>
      </dl>

      <p className="mt-2.5 text-[11px] text-ink-muted">{run.nonClinicalNotice}</p>
    </div>
  );
}

export function PatientSummarySection({
  linked,
  effectiveConsentStatus,
  consentLoading,
  consentError,
  summary,
  isLoading,
  isFetching,
  error,
  onRetry,
}: PatientSummarySectionProps) {
  const { signOut } = useAuth();
  const [selectedSessionId, setSelectedSessionId] = useState<string | null>(null);
  const activeDetailSessionId =
    selectedSessionId &&
    summary?.sessions.some((session) => session.sessionId === selectedSessionId)
      ? selectedSessionId
      : null;

  const sessionDetailQuery = useOwnPatientSessionSummaryQuery(
    activeDetailSessionId,
    Boolean(activeDetailSessionId) && linked && effectiveConsentStatus === 'GRANTED',
  );

  if (consentError) {
    return null;
  }

  if (consentLoading) {
    return (
      <Card>
        <CardHeader>
          <CardTitle>Personal Session Summaries</CardTitle>
        </CardHeader>
        <CardContent>
          <LoadingState label="Verifying consent before loading summaries" />
        </CardContent>
      </Card>
    );
  }

  if (error) {
    if (error.code === 'PATIENT_PORTAL_LINK_REQUIRED') {
      return (
        <Card>
          <CardHeader>
            <CardTitle>Personal Session Summaries</CardTitle>
          </CardHeader>
          <CardContent>
            <EmptyState
              icon={<FileText className="size-8" aria-hidden="true" />}
              title="No active portal account link"
              description="Your account is not currently linked to a tenant patient record. Contact your study administrator."
            />
          </CardContent>
        </Card>
      );
    }
    if (error.code === 'PORTAL_CONSENT_REQUIRED') {
      return (
        <Card>
          <CardHeader>
            <CardTitle>Personal Session Summaries</CardTitle>
          </CardHeader>
          <CardContent>
            <EmptyState
              icon={<FileText className="size-8" aria-hidden="true" />}
              title="Portal consent is required to view summaries"
              description="Personal session summaries remain withheld unless PORTAL_SUMMARY_READ consent is GRANTED."
            />
          </CardContent>
        </Card>
      );
    }
    return (
      <Card>
        <CardHeader>
          <CardTitle>Personal Session Summaries</CardTitle>
        </CardHeader>
        <CardContent>
          <AccountLifecycleErrorState error={error} onRetry={onRetry} onSignOut={signOut} />
        </CardContent>
      </Card>
    );
  }

  if (!linked) {
    return (
      <Card>
        <CardHeader>
          <CardTitle>Personal Session Summaries</CardTitle>
        </CardHeader>
        <CardContent>
          <EmptyState
            icon={<FileText className="size-8" aria-hidden="true" />}
            title="Portal account not yet linked"
            description="An administrator must create an active 1:1 link to a non-synthetic participant record before summaries appear here."
          />
        </CardContent>
      </Card>
    );
  }

  if (effectiveConsentStatus !== 'GRANTED') {
    return (
      <Card>
        <CardHeader>
          <CardTitle>Personal Session Summaries</CardTitle>
        </CardHeader>
        <CardContent>
          <EmptyState
            icon={<FileText className="size-8" aria-hidden="true" />}
            title={
              effectiveConsentStatus === 'WITHDRAWN'
                ? 'Portal summary consent withdrawn'
                : 'Portal summary consent not yet granted'
            }
            description="Personal research session summaries are withheld while PORTAL_SUMMARY_READ consent is not GRANTED."
          />
        </CardContent>
      </Card>
    );
  }

  const detailSession: PatientSessionSummaryResponse | undefined = sessionDetailQuery.data;

  return (
    <Card>
      <CardHeader>
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex items-center gap-2">
            <Activity className="size-4 text-ink" aria-hidden="true" />
            <CardTitle>Personal Session Summaries</CardTitle>
          </div>
          <Button
            type="button"
            variant="outline"
            size="sm"
            loading={isFetching}
            onClick={onRetry}
            leftIcon={<RefreshCw className="size-3.5" />}
          >
            Refresh Summaries
          </Button>
        </div>
        <CardDescription>
          Strictly sanitized participant overview from <code>/api/v1/patient/summary</code>. Raw
          waveforms, diagnostic classifications, clinical severity scores, internal QC metrics, and
          storage paths are excluded.
        </CardDescription>
      </CardHeader>

      <CardContent className="space-y-5">
        {isLoading && <LoadingState label="Loading sanitized session summaries" />}

        {summary && (
          <>
            <div className="grid gap-3 rounded-md border border-border bg-subtle p-3.5 text-xs sm:grid-cols-4">
              <div>
                <div className="text-ink-muted">Participant Pseudonym</div>
                <div className="font-mono font-semibold text-ink">{summary.patientPseudonym}</div>
              </div>
              <div>
                <div className="text-ink-muted">Consent Policy</div>
                <div className="font-mono text-ink">{summary.consentPolicyVersion}</div>
              </div>
              <div>
                <div className="text-ink-muted">Consent Granted</div>
                <div className="text-ink">{formatUtcTimestamp(summary.consentGrantedAt)}</div>
              </div>
              <div>
                <div className="text-ink-muted">Sessions Available</div>
                <div className="font-mono font-semibold text-ink tabular-nums">
                  {summary.sessionCount}
                </div>
              </div>
            </div>

            <div
              role="note"
              className="flex items-start gap-2 rounded-md border border-status-warning-border bg-status-warning-bg px-3 py-2.5 text-xs text-status-warning-fg"
            >
              <ShieldAlert className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
              <p>{summary.prototypeNotice}</p>
            </div>

            {summary.sessions.length === 0 ? (
              <EmptyState
                icon={<Clock className="size-8" aria-hidden="true" />}
                title="No recording sessions available"
                description="Once research sessions exist for your linked record, their sanitized summaries will appear here."
              />
            ) : (
              <div className="space-y-4">
                {summary.sessions.map((session) => {
                  const isInspected = selectedSessionId === session.sessionId;
                  return (
                    <article
                      key={session.sessionId}
                      className="space-y-3 rounded-lg border border-border bg-panel p-4"
                      aria-label={`Session summary ${session.sessionId}`}
                    >
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <div className="flex flex-wrap items-center gap-2">
                          <span className="font-mono text-sm font-semibold text-ink">
                            Session {session.sessionId.slice(0, 8)}...
                          </span>
                          <StatusBadge
                            status={session.lifecycleStatus === 'READY' ? 'active' : 'planned'}
                            label={session.lifecycleStatus}
                          />
                          <Badge variant="neutral" mono>
                            {session.syncContract}
                          </Badge>
                        </div>
                        <Button
                          type="button"
                          variant={isInspected ? 'secondary' : 'outline'}
                          size="sm"
                          onClick={() =>
                            setSelectedSessionId(isInspected ? null : session.sessionId)
                          }
                          leftIcon={<Eye className="size-3.5" />}
                        >
                          {isInspected ? 'Hide Session Detail' : 'Inspect Session Summary'}
                        </Button>
                      </div>

                      <dl className="grid gap-3 text-xs sm:grid-cols-3">
                        <div>
                          <dt className="text-ink-muted">Duration</dt>
                          <dd className="font-mono text-ink tabular-nums">
                            {formatDurationSeconds(session.durationSeconds)}
                          </dd>
                        </div>
                        <div>
                          <dt className="text-ink-muted">Ingested At</dt>
                          <dd className="text-ink">{formatUtcTimestamp(session.ingestedAt)}</dd>
                        </div>
                        <div>
                          <dt className="text-ink-muted">Finalized At</dt>
                          <dd className="text-ink">{formatUtcTimestamp(session.finalizedAt)}</dd>
                        </div>
                      </dl>

                      {session.runs.length === 0 ? (
                        <p className="rounded-md border border-border bg-subtle px-3 py-2 text-xs text-ink-muted">
                          No inference run summaries recorded for this session yet.
                        </p>
                      ) : (
                        <div className="space-y-2">
                          <h3 className="text-xs font-semibold tracking-wide text-ink-muted uppercase">
                            Sanitized Run Summaries ({session.runs.length})
                          </h3>
                          <div className="space-y-2">
                            {session.runs.map((run) => (
                              <SanitizedRunCard key={run.runId} run={run} />
                            ))}
                          </div>
                        </div>
                      )}
                    </article>
                  );
                })}
              </div>
            )}

            {activeDetailSessionId && (
              <section
                aria-live="polite"
                aria-label="Selected session sanitized detail"
                className="space-y-3 rounded-lg border border-accent-border bg-accent-soft/30 p-4"
              >
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <h3 className="text-sm font-semibold text-ink">
                    Verified Session Detail Projection (<code>{activeDetailSessionId}</code>)
                  </h3>
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    onClick={() => setSelectedSessionId(null)}
                  >
                    Close Detail
                  </Button>
                </div>

                {sessionDetailQuery.isLoading && (
                  <LoadingState label="Loading session summary detail" />
                )}

                {sessionDetailQuery.isError && (
                  <AccountLifecycleErrorState
                    error={sessionDetailQuery.error}
                    onRetry={() => void sessionDetailQuery.refetch()}
                    onSignOut={signOut}
                  />
                )}

                {detailSession && (
                  <div className="space-y-3 text-xs">
                    <div className="grid gap-3 rounded-md border border-border bg-panel p-3 sm:grid-cols-3">
                      <div>
                        <div className="text-ink-muted">Lifecycle Status</div>
                        <div className="font-semibold text-ink">{detailSession.lifecycleStatus}</div>
                      </div>
                      <div>
                        <div className="text-ink-muted">Recorded Duration</div>
                        <div className="font-mono text-ink tabular-nums">
                          {formatDurationSeconds(detailSession.durationSeconds)}
                        </div>
                      </div>
                      <div>
                        <div className="text-ink-muted">Summary Runs</div>
                        <div className="font-mono text-ink tabular-nums">
                          {detailSession.runs.length}
                        </div>
                      </div>
                    </div>
                    <p className="text-ink-secondary">{detailSession.nonClinicalNotice}</p>
                    {detailSession.runs.map((run) => (
                      <SanitizedRunCard key={run.runId} run={run} />
                    ))}
                  </div>
                )}
              </section>
            )}
          </>
        )}
      </CardContent>
    </Card>
  );
}
