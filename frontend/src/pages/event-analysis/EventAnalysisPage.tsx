import { useMemo, useState } from 'react';
import { Link } from 'react-router';
import {
  Activity,
  AlertTriangle,
  ArrowRight,
  Cpu,
  Info,
  ShieldCheck,
  XCircle,
} from 'lucide-react';
import type {
  AuthSession,
  PredictedEventResponse,
  PredictionRunResponse,
  QualityAssessmentResponse,
  SessionResponse,
} from '@/types/api';
import {
  useQualityAssessmentsQuery,
  useRunEventsQuery,
  useRunTimelineQuery,
  useRunsQuery,
  useSessionDetailQuery,
  useSessionSelection,
} from '@/hooks';
import { useAuth } from '@/lib/auth';
import { canFetchRunEvents, describeRunFailureCode, isActiveJobStatus } from '@/lib/inference';
import {
  computeEventJumpWindow,
  evaluateTimelineSynchronization,
  quantizeTimelineWindow,
  type QuantizedTimelineWindow,
} from '@/lib/timeline';
import {
  EventDetailPanel,
  EventIntervalsTable,
  EventTimelineViewer,
} from '@/components/event-analysis';
import { ProvenanceBadge, SessionSelectorCard } from '@/components/recordings';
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
  StatusBadge,
} from '@/components/ui';

interface EventRunWorkspaceProps {
  session: SessionResponse;
  run: PredictionRunResponse;
  qualityAssessments: readonly QualityAssessmentResponse[];
  authSession: AuthSession | null;
  onRefreshRuns: () => void;
}

function EventRunWorkspace({
  session,
  run,
  qualityAssessments,
  authSession,
  onRefreshRuns,
}: EventRunWorkspaceProps) {
  const [customWindow, setCustomWindow] = useState<QuantizedTimelineWindow | null>(null);
  const [selectedIntervalId, setSelectedIntervalId] = useState<string | null>(null);

  const syncEval = useMemo(
    () => evaluateTimelineSynchronization(session, run),
    [run, session],
  );

  const maxSessionDuration = Math.max(1, session.durationSeconds || 1);
  const fullWindow = useMemo(
    () => quantizeTimelineWindow(0, maxSessionDuration, maxSessionDuration),
    [maxSessionDuration],
  );
  const activeWindow = customWindow ?? fullWindow;

  const isTerminalAnalyzable = canFetchRunEvents(run.jobStatus);
  const eventsQuery = useRunEventsQuery(
    session.sessionId,
    run.runId,
    run.jobStatus,
    isTerminalAnalyzable,
  );
  const timelineQuery = useRunTimelineQuery(
    session.sessionId,
    run.runId,
    run.jobStatus,
    {
      enabled: syncEval.isSyncVerified && isTerminalAnalyzable,
      params: activeWindow,
    },
  );

  const events = useMemo(() => eventsQuery.data ?? [], [eventsQuery.data]);
  const selectedEvent = useMemo<PredictedEventResponse | null>(() => {
    if (events.length === 0) return null;
    if (selectedIntervalId) {
      return events.find((ev) => ev.intervalId === selectedIntervalId) ?? events[0];
    }
    return events[0];
  }, [events, selectedIntervalId]);

  const effectiveTotalDuration = useMemo(() => {
    if (timelineQuery.data && Number.isFinite(timelineQuery.data.endS)) {
      return Math.max(maxSessionDuration, timelineQuery.data.endS);
    }
    return maxSessionDuration;
  }, [maxSessionDuration, timelineQuery.data]);

  const authorizingQc = useMemo(() => {
    if (run.qualityAssessmentId) {
      const matched = qualityAssessments.find((q) => q.qcId === run.qualityAssessmentId);
      if (matched) return matched;
    }
    return qualityAssessments[0] ?? null;
  }, [qualityAssessments, run.qualityAssessmentId]);

  const isAbstainedFull = run.jobStatus === 'ABSTAINED_FULL';
  const isActive = isActiveJobStatus(run.jobStatus);
  const isFailed = run.jobStatus === 'FAILED';
  const failureInfo = isFailed ? describeRunFailureCode(run.errorCode) : null;
  const canNavigateTimeline = isTerminalAnalyzable && !(syncEval.isSyncVerified && timelineQuery.error);

  const handleZoomIn = () => {
    const span = Math.max(1, activeWindow.endS - activeWindow.startS);
    const nextSpan = Math.max(Math.min(10, effectiveTotalDuration), Math.floor(span / 2));
    const mid = (activeWindow.startS + activeWindow.endS) / 2;
    setCustomWindow(
      quantizeTimelineWindow(mid - nextSpan / 2, mid + nextSpan / 2, effectiveTotalDuration),
    );
  };

  const handleZoomOut = () => {
    const span = Math.max(1, activeWindow.endS - activeWindow.startS);
    const nextSpan = Math.min(effectiveTotalDuration, span * 2);
    const mid = (activeWindow.startS + activeWindow.endS) / 2;
    if (nextSpan >= effectiveTotalDuration - 1) {
      setCustomWindow(null);
      return;
    }
    setCustomWindow(
      quantizeTimelineWindow(mid - nextSpan / 2, mid + nextSpan / 2, effectiveTotalDuration),
    );
  };

  const handlePan = (direction: -1 | 1) => {
    const span = Math.max(1, activeWindow.endS - activeWindow.startS);
    const delta = Math.max(5, Math.round(span * 0.5)) * direction;
    let nextStart = activeWindow.startS + delta;
    if (nextStart < 0) nextStart = 0;
    if (nextStart + span > effectiveTotalDuration) {
      nextStart = Math.max(0, effectiveTotalDuration - span);
    }
    setCustomWindow(
      quantizeTimelineWindow(nextStart, nextStart + span, effectiveTotalDuration),
    );
  };

  const handleScrub = (nextStartS: number) => {
    const span = Math.max(1, activeWindow.endS - activeWindow.startS);
    const clampedStart = Math.min(Math.max(0, nextStartS), Math.max(0, effectiveTotalDuration - span));
    setCustomWindow(
      quantizeTimelineWindow(clampedStart, clampedStart + span, effectiveTotalDuration),
    );
  };

  const handleJumpToEvent = (ev: PredictedEventResponse) => {
    setSelectedIntervalId(ev.intervalId);
    setCustomWindow(computeEventJumpWindow(ev, effectiveTotalDuration));
  };

  return (
    <div className="space-y-6">
      {/* Run Context, Provenance, Cohort Caveats & Quality Linkage */}
      <Card as="section" aria-labelledby="event-run-context-heading">
        <CardHeader>
          <div className="flex flex-wrap items-start justify-between gap-3">
            <div className="space-y-1">
              <div className="flex flex-wrap items-center gap-2">
                <ProvenanceBadge cohortOrigin={session.cohortOrigin} />
                <StatusBadge
                  status={
                    run.jobStatus === 'COMPLETED'
                      ? 'active'
                      : run.jobStatus === 'FAILED'
                        ? 'error'
                        : 'planned'
                  }
                  label={run.jobStatus}
                />
                <Badge variant="neutral" mono>
                  {run.calibrationStatus}
                </Badge>
                <Badge variant="warning" mono>
                  {run.researchDisclaimer}
                </Badge>
              </div>
              <CardTitle id="event-run-context-heading" className="pt-1 font-mono text-base">
                Run {run.runId} · {session.patientPseudonym}
              </CardTitle>
              <CardDescription className="tabular-nums">
                Model <code className="font-mono text-ink">{run.modelTag}</code> · Regime{' '}
                <code className="font-mono text-ink">{run.operatingRegime}</code> · Created{' '}
                {new Date(run.createdAt).toLocaleString()}
              </CardDescription>
            </div>
            <div className="flex flex-wrap items-center gap-2">
              <Button asChild variant="outline" size="sm">
                <Link
                  to={`/inference-runs?sessionId=${encodeURIComponent(session.sessionId)}&runId=${encodeURIComponent(run.runId)}`}
                >
                  <Cpu className="size-3.5" aria-hidden="true" />
                  <span>Open Run Detail</span>
                </Link>
              </Button>
              <Button asChild variant="outline" size="sm">
                <Link to={`/signal-quality?sessionId=${encodeURIComponent(session.sessionId)}`}>
                  <ShieldCheck className="size-3.5" aria-hidden="true" />
                  <span>Signal Quality</span>
                </Link>
              </Button>
            </div>
          </div>
        </CardHeader>

        <CardContent className="space-y-4">
          {isActive && (
            <div
              role="status"
              aria-live="polite"
              className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-status-info-border bg-status-info-bg px-3.5 py-2.5 text-xs text-status-info-fg"
            >
              <span>
                Run is currently in stage <strong className="font-mono">{run.jobStatus}</strong>.
                Event intervals and timeline traces unlock automatically once terminal (
                <code className="font-mono">COMPLETED</code> or{' '}
                <code className="font-mono">ABSTAINED_FULL</code>).
              </span>
              <Button type="button" variant="outline" size="sm" onClick={onRefreshRuns}>
                Refresh Status
              </Button>
            </div>
          )}

          {isFailed && failureInfo && (
            <div
              role="alert"
              className="flex items-start gap-2.5 rounded-md border border-status-danger-border bg-status-danger-bg px-3.5 py-3 text-xs text-status-danger-fg"
            >
              <XCircle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
              <div className="space-y-1">
                <div className="flex flex-wrap items-center gap-2">
                  <Badge variant="danger">{failureInfo.category}</Badge>
                  <span className="font-semibold">{failureInfo.title}</span>
                  {run.errorCode && (
                    <Badge variant="danger" mono>
                      {run.errorCode}
                    </Badge>
                  )}
                </div>
                <p>{failureInfo.explanation}</p>
              </div>
            </div>
          )}

          {isAbstainedFull && (
            <div
              role="status"
              className="flex items-start gap-2.5 rounded-md border border-status-warning-border bg-status-warning-bg px-3.5 py-3 text-xs text-status-warning-fg"
            >
              <AlertTriangle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
              <span>
                <strong>ABSTAINED_FULL (100% Abstained):</strong> Every timeline second lacked valid
                SpO2 and quality-passing audio. <strong>Abstention is NOT a negative finding</strong>
                ; inspect the abstention track below (where enabled) to verify missingness and safety
                masking.
              </span>
            </div>
          )}

          <dl className="grid gap-3 text-xs sm:grid-cols-2 lg:grid-cols-4">
            <div className="rounded-md border border-border bg-subtle p-3">
              <dt className="text-ink-muted">Predicted Event Rate (/valid hr)</dt>
              <dd className="mt-1 font-mono text-sm font-semibold text-ink tabular-nums">
                {isAbstainedFull
                  ? 'N/A — Full Abstention'
                  : run.eventRatePerValidHour !== null
                    ? `${run.eventRatePerValidHour.toFixed(2)} / valid hr`
                    : '—'}
              </dd>
              <dd className="mt-0.5 text-[11px] text-ink-muted">Not polysomnographic AHI</dd>
            </div>

            <div className="rounded-md border border-border bg-subtle p-3">
              <dt className="text-ink-muted">Abstained / Audio / SpO2 Coverage</dt>
              <dd className="mt-1 font-mono text-xs font-semibold text-ink tabular-nums">
                {run.abstainPct !== null ? `${run.abstainPct.toFixed(1)}% abst` : '—'} ·{' '}
                {run.audioActivePct !== null ? `${run.audioActivePct.toFixed(1)}% aud` : '—'} ·{' '}
                {run.spo2ActivePct !== null ? `${run.spo2ActivePct.toFixed(1)}% SpO2` : '—'}
              </dd>
              <dd className="mt-0.5 text-[11px] text-ink-muted">
                Audio gate mean {run.meanGateAudio?.toFixed(3) ?? '—'} (0–2 logit)
              </dd>
            </div>

            <div className="rounded-md border border-border bg-subtle p-3">
              <dt className="text-ink-muted">Authorizing Quality Assessment</dt>
              <dd className="mt-1 font-mono text-xs text-ink">
                {authorizingQc
                  ? `${authorizingQc.validAudioPct.toFixed(1)}% aligned aud · ${authorizingQc.clippedMaskedPct.toFixed(1)}% clipped`
                  : (run.qualityAssessmentId ?? 'None recorded')}
              </dd>
              <dd className="mt-0.5 text-[11px] text-ink-muted">
                Rule profile: <code className="font-mono">{run.qcRuleProfile}</code>
              </dd>
            </div>

            <div className="rounded-md border border-border bg-subtle p-3">
              <dt className="text-ink-muted">Bundle &amp; Calibrator Lineage</dt>
              <dd className="mt-1 font-mono text-xs text-ink" title={run.bundleSha256}>
                Bundle {run.bundleSha256.slice(0, 12)}…
              </dd>
              <dd className="mt-0.5 font-mono text-[11px] text-ink-muted">
                {run.calibratorSha256
                  ? `Calibrator ${run.calibratorSha256.slice(0, 12)}…`
                  : run.calibrationStatus === 'UNCALIBRATED_RAW'
                    ? 'Calibrator: None (UNCALIBRATED_RAW)'
                    : 'Calibrator: Not recorded'}
              </dd>
            </div>
          </dl>

          {syncEval.cohortCaveat && (
            <div className="rounded-md border border-border bg-subtle p-3 text-xs text-ink-secondary">
              <p className="font-semibold text-ink">{syncEval.cohortCaveat.headline}</p>
              <ul className="mt-1.5 list-disc space-y-0.5 pl-4 text-ink-muted">
                {syncEval.cohortCaveat.details.map((line, i) => (
                  <li key={i}>{line}</li>
                ))}
              </ul>
            </div>
          )}
        </CardContent>
      </Card>

      {/* Main Timeline Component */}
      <EventTimelineViewer
        run={run}
        totalDurationS={effectiveTotalDuration}
        viewStartS={activeWindow.startS}
        viewEndS={activeWindow.endS}
        downsampleFactor={activeWindow.downsampleFactor}
        events={events}
        selectedEvent={selectedEvent}
        syncEval={syncEval}
        timelineSlice={timelineQuery.data}
        timelineLoading={timelineQuery.isLoading}
        timelineFetching={timelineQuery.isFetching}
        timelinePlaceholderData={timelineQuery.isPlaceholderData}
        timelineError={timelineQuery.error}
        onRetryTimeline={() => void timelineQuery.refetch()}
        onSelectEvent={(ev) => setSelectedIntervalId(ev.intervalId)}
        onZoomIn={handleZoomIn}
        onZoomOut={handleZoomOut}
        onPanLeft={() => handlePan(-1)}
        onPanRight={() => handlePan(1)}
        onResetView={() => setCustomWindow(null)}
        onScrubWindow={handleScrub}
        onJumpToEvent={handleJumpToEvent}
      />

      {/* Selected Event Inspector */}
      <EventDetailPanel
        event={selectedEvent}
        run={run}
        session={session}
        authSession={authSession}
        syncEval={syncEval}
        canCenterTimeline={canNavigateTimeline}
        onCenterTimelineOnEvent={handleJumpToEvent}
      />

      {/* Paginated Event Intervals List */}
      <EventIntervalsTable
        run={run}
        events={events}
        selectedIntervalId={selectedEvent?.intervalId ?? null}
        onSelectEvent={(ev) => setSelectedIntervalId(ev.intervalId)}
        canCenterTimeline={canNavigateTimeline}
        onJumpToEvent={handleJumpToEvent}
        isLoading={eventsQuery.isLoading}
        error={eventsQuery.error}
        onRetry={() => void eventsQuery.refetch()}
      />
    </div>
  );
}

interface EventSessionWorkspaceProps {
  sessionId: string;
  urlRunId: string | null;
  authSession: AuthSession | null;
  onSyncRunId: (runId: string) => void;
}

function EventSessionWorkspace({
  sessionId,
  urlRunId,
  authSession,
  onSyncRunId,
}: EventSessionWorkspaceProps) {
  const detailQuery = useSessionDetailQuery(sessionId, true);
  const qualityQuery = useQualityAssessmentsQuery(sessionId, true);
  const runsQuery = useRunsQuery(sessionId, { enabled: true, pollWhenActive: true });

  const runs = useMemo(() => runsQuery.data ?? [], [runsQuery.data]);
  const qualityAssessments = useMemo(() => qualityQuery.data ?? [], [qualityQuery.data]);

  const missingUrlRun =
    runsQuery.isSuccess &&
    urlRunId !== null &&
    !runs.some((item) => item.runId === urlRunId);

  const selectedRun = useMemo<PredictionRunResponse | null>(() => {
    if (runs.length === 0) return null;
    if (urlRunId !== null) {
      return runs.find((item) => item.runId === urlRunId) ?? null;
    }
    return runs.find((item) => canFetchRunEvents(item.jobStatus)) ?? runs[0];
  }, [runs, urlRunId]);

  return (
    <div className="space-y-6">
      {(detailQuery.isLoading || runsQuery.isLoading) && (
        <LoadingState
          label="Loading session synchronization metadata and prediction runs"
          description="Fetching GET /api/v1/sessions/{sessionId} and /runs."
        />
      )}

      {detailQuery.isError && (
        <ErrorState
          title={detailQuery.error.title}
          description={detailQuery.error.message}
          code={detailQuery.error.code}
          onRetry={() => void detailQuery.refetch()}
        />
      )}

      {runsQuery.isError && (
        <ErrorState
          title={runsQuery.error.title}
          description={runsQuery.error.message}
          code={runsQuery.error.code}
          onRetry={() => void runsQuery.refetch()}
        />
      )}

      {runsQuery.isSuccess && runs.length === 0 && (
        <EmptyState
          icon={<Activity className="size-5" />}
          title="No Prediction Runs Available"
          description="Run retrospective signal quality and AI inference before inspecting event timelines."
          action={
            <Button asChild variant="primary" size="sm">
              <Link to={`/inference-runs?sessionId=${encodeURIComponent(sessionId)}`}>
                <span>Go to Inference Runs</span>
                <ArrowRight className="size-3.5" aria-hidden="true" />
              </Link>
            </Button>
          }
        />
      )}

      {runsQuery.isSuccess && runs.length > 0 && (
        <Card as="section" aria-labelledby="event-run-picker-heading">
          <CardHeader>
            <CardTitle id="event-run-picker-heading">Select Prediction Run</CardTitle>
            <CardDescription>
              Choose a completed or abstained run to inspect persisted event candidates and
              synchronized 1 Hz timeline traces.
            </CardDescription>
          </CardHeader>
          <CardContent className="space-y-3">
            {missingUrlRun && (
              <div
                role="alert"
                className="flex items-start gap-2 rounded-md border border-status-warning-border bg-status-warning-bg px-3.5 py-2.5 text-xs text-status-warning-fg"
              >
                <AlertTriangle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
                <span>
                  Requested <code className="font-mono">runId</code> ({urlRunId}) was not found for
                  this recording session. Select an existing prediction run below.
                </span>
              </div>
            )}

            <ul className="flex flex-wrap gap-2" aria-label="Prediction runs for session">
              {runs.map((item) => {
                const isSelected = selectedRun?.runId === item.runId;
                return (
                  <li key={item.runId}>
                    <button
                      type="button"
                      onClick={() => onSyncRunId(item.runId)}
                      aria-pressed={isSelected}
                      className={`flex items-center gap-2 rounded-md border px-3 py-2 text-xs transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus ${
                        isSelected
                          ? 'border-accent-border bg-accent-soft text-ink'
                          : 'border-border bg-panel text-ink-secondary hover:bg-subtle'
                      }`}
                    >
                      <Badge
                        variant={
                          item.jobStatus === 'COMPLETED'
                            ? 'success'
                            : item.jobStatus === 'ABSTAINED_FULL'
                              ? 'warning'
                              : item.jobStatus === 'FAILED'
                                ? 'danger'
                                : 'info'
                        }
                        mono
                      >
                        {item.jobStatus}
                      </Badge>
                      <span className="font-mono font-semibold text-ink">
                        {item.runId.slice(0, 8)}…
                      </span>
                      <span className="font-mono text-ink-muted">
                        {item.operatingRegime} · {item.calibrationStatus}
                      </span>
                    </button>
                  </li>
                );
              })}
            </ul>
          </CardContent>
        </Card>
      )}

      {detailQuery.isSuccess && selectedRun && (
        <EventRunWorkspace
          key={`${sessionId}:${selectedRun.runId}`}
          session={detailQuery.data}
          run={selectedRun}
          qualityAssessments={qualityAssessments}
          authSession={authSession}
          onRefreshRuns={() => void runsQuery.refetch()}
        />
      )}
    </div>
  );
}

export function EventAnalysisPage() {
  const { session: authSession } = useAuth();
  const {
    sessionsQuery,
    sortedSessions,
    validUrlSessionId,
    validUrlRunId,
    validSelectedId,
    handleSelectSession,
    handleSyncRunId,
  } = useSessionSelection(authSession?.subject);

  const orphanRunParamNotice = validUrlRunId !== null && validUrlSessionId === null;

  return (
    <div className="space-y-6">
      <section aria-labelledby="event-analysis-page-heading" className="space-y-2">
        <div className="flex flex-wrap items-center gap-2">
          <StatusBadge status="active" label="Protected Route · M1-D5" />
          <Badge variant="info" mono icon={<Activity className="size-3.5" />}>
            Events &amp; Synchronized 1 Hz Timeline
          </Badge>
          <Badge variant="neutral" mono>
            /api/v1/sessions/{'{sessionId}'}/runs/{'{runId}'}/{'{events,timeline}'}
          </Badge>
        </div>

        <h1
          id="event-analysis-page-heading"
          className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl"
        >
          Event Analysis &amp; Synchronized Timeline
        </h1>
        <p className="max-w-3xl text-sm text-ink-secondary">
          Inspect predicted respiratory event intervals alongside synchronized SpO2, model-estimated
          probability, abstention intervals, and audio-branch gate weights where cohort and contract
          synchronization is verified.
        </p>
      </section>

      {orphanRunParamNotice && (
        <div className="flex items-start gap-2 rounded-md border border-status-info-border bg-status-info-bg px-3.5 py-2.5 text-xs text-status-info-fg">
          <Info className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
          <span>
            Query parameter <code className="font-mono">runId</code> requires a matching{' '}
            <code className="font-mono">sessionId</code>. Select the owning recording session below.
          </span>
        </div>
      )}

      <SessionSelectorCard
        headingId="event-session-picker-heading"
        selectId="event-analysis-session-select"
        subject={authSession?.subject}
        sortedSessions={sortedSessions}
        validSelectedId={validSelectedId}
        onSelectSession={handleSelectSession}
        isLoading={sessionsQuery.isLoading}
        isFetching={sessionsQuery.isFetching}
        isSuccess={sessionsQuery.isSuccess}
        error={sessionsQuery.error}
        onRefresh={() => void sessionsQuery.refetch()}
        emptyIcon={<Activity className="size-5" />}
        emptyDescription="Register, finalize, quality-audit, and run AI inference on a recording before inspecting timeline events."
        actions={
          validSelectedId && (
            <>
              <Button asChild variant="outline" size="sm">
                <Link to={`/inference-runs?sessionId=${encodeURIComponent(validSelectedId)}`}>
                  Inference Runs
                </Link>
              </Button>
              <Button asChild variant="outline" size="sm">
                <Link to={`/recordings/${encodeURIComponent(validSelectedId)}`}>
                  Session Detail
                </Link>
              </Button>
            </>
          )
        }
      />

      {validSelectedId !== null && (
        <EventSessionWorkspace
          key={validSelectedId}
          sessionId={validSelectedId}
          urlRunId={validUrlSessionId === validSelectedId ? validUrlRunId : null}
          authSession={authSession}
          onSyncRunId={handleSyncRunId}
        />
      )}

      <div className="flex items-start gap-2 rounded-md border border-border bg-subtle px-4 py-3 text-xs text-ink-muted">
        <Info className="mt-0.5 size-4 shrink-0 text-accent" aria-hidden="true" />
        <p>
          Event intervals and timeline slices are served strictly from relative Spring Boot{' '}
          <code className="font-mono">/api/v1/sessions/{'{sessionId}'}/runs/{'{runId}'}/*</code>{' '}
          routes. All predictions and timelines represent non-clinical research prototype outputs.
        </p>
      </div>
    </div>
  );
}

export default EventAnalysisPage;
