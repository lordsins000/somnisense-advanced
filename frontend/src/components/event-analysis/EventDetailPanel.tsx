import { Link } from 'react-router';
import { Crosshair, Info, PlaySquare, ShieldAlert } from 'lucide-react';
import type {
  AuthSession,
  PredictedEventResponse,
  PredictionRunResponse,
  SessionResponse,
} from '@/types/api';
import { evaluateSimulatorEligibility } from '@/lib/simulator';
import { formatRelativeTime, type TimelineSyncEvaluation } from '@/lib/timeline';
import { Badge, Button, Card, CardContent, CardDescription, CardHeader, CardTitle, EmptyState, Separator } from '@/components/ui';

export interface EventDetailPanelProps {
  event: PredictedEventResponse | null;
  run: PredictionRunResponse;
  session: SessionResponse | undefined;
  authSession: AuthSession | null;
  syncEval: TimelineSyncEvaluation;
  canCenterTimeline: boolean;
  onCenterTimelineOnEvent: (event: PredictedEventResponse) => void;
}

export function EventDetailPanel({
  event,
  run,
  session,
  authSession,
  syncEval,
  canCenterTimeline,
  onCenterTimelineOnEvent,
}: EventDetailPanelProps) {
  const simulatorEligible =
    session !== undefined && evaluateSimulatorEligibility(session, authSession).eligible;

  const isCalibrated = run.calibrationStatus === 'CALIBRATED_TRAIN_ONLY';
  const scoreHeading = isCalibrated
    ? 'Model-Estimated Probability (Calibrated)'
    : 'Uncalibrated Raw Model Score (Ablation)';

  return (
    <Card as="section" aria-labelledby="event-detail-panel-heading">
      <CardHeader>
        <div className="flex flex-wrap items-start justify-between gap-2">
          <div>
            <CardTitle id="event-detail-panel-heading">Selected Event Candidate Detail</CardTitle>
            <CardDescription>
              Research interval metadata persisted by Spring Boot; scores represent algorithmic
              model estimates, not confirmed clinical apneas.
            </CardDescription>
          </div>
          {event && (
            <div className="flex flex-wrap items-center gap-2">
              <Badge variant={event.usedAudioBranch ? 'info' : 'neutral'} mono>
                {event.usedAudioBranch ? 'Audio Branch (>=1s overlap)' : 'Physiology-Only (SpO2)'}
              </Badge>
              <Badge variant="warning" mono>
                {run.researchDisclaimer}
              </Badge>
            </div>
          )}
        </div>
      </CardHeader>

      <CardContent className="space-y-4">
        {!event ? (
          <EmptyState
            icon={<Crosshair className="size-5" />}
            title="No Event Interval Selected"
            description="Select an event bar on the timeline or an event row in the table below to inspect its timestamps, model probabilities, and provenance."
          />
        ) : (
          <>
            <div className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-border bg-subtle px-3.5 py-2.5 text-xs">
              <div>
                <span className="text-ink-muted">Event Interval ID: </span>
                <code className="font-mono font-semibold text-ink">{event.intervalId}</code>
              </div>
              <div className="flex flex-wrap items-center gap-2">
                {canCenterTimeline && (
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    onClick={() => onCenterTimelineOnEvent(event)}
                    leftIcon={<Crosshair className="size-3.5" />}
                  >
                    Center Timeline on Event
                  </Button>
                )}
                {simulatorEligible && session && (
                  <Button asChild variant="outline" size="sm">
                    <Link
                      to={`/simulator?sessionId=${encodeURIComponent(session.sessionId)}`}
                      title={`Opens Virtual Simulator for manual playback; seek manually to ${event.onsetRelS.toFixed(1)} s`}
                    >
                      <PlaySquare className="size-3.5" aria-hidden="true" />
                      <span>
                        Open in Simulator (Manual Seek: {event.onsetRelS.toFixed(1)} s)
                      </span>
                    </Link>
                  </Button>
                )}
              </div>
            </div>

            <dl className="grid gap-3 text-xs sm:grid-cols-2 lg:grid-cols-4">
              <div className="rounded-md border border-border bg-panel p-3">
                <dt className="text-ink-muted">Recording-Relative Onset</dt>
                <dd className="mt-1 font-mono text-sm font-semibold text-ink tabular-nums">
                  {formatRelativeTime(event.onsetRelS)}
                </dd>
              </div>
              <div className="rounded-md border border-border bg-panel p-3">
                <dt className="text-ink-muted">Recording-Relative Offset</dt>
                <dd className="mt-1 font-mono text-sm font-semibold text-ink tabular-nums">
                  {formatRelativeTime(event.offsetRelS)}
                </dd>
              </div>
              <div className="rounded-md border border-border bg-panel p-3">
                <dt className="text-ink-muted">Interval Duration</dt>
                <dd className="mt-1 font-mono text-sm font-semibold text-ink tabular-nums">
                  {event.durationS.toFixed(3)} s
                </dd>
              </div>
              <div className="rounded-md border border-border bg-panel p-3">
                <dt className="text-ink-muted">Audio Branch Participation</dt>
                <dd className="mt-1 font-mono text-sm font-semibold text-ink">
                  {event.usedAudioBranch ? 'Active (>= 1 s audio)' : 'Masked / Physiology-Only'}
                </dd>
              </div>
            </dl>

            <dl className="grid gap-3 rounded-md border border-border bg-subtle p-3.5 text-xs sm:grid-cols-2 lg:grid-cols-4">
              <div>
                <dt className="text-ink-muted">Peak {scoreHeading}</dt>
                <dd className="mt-0.5 font-mono text-sm font-semibold text-ink tabular-nums">
                  {event.peakProb.toFixed(4)}
                </dd>
              </div>
              <div>
                <dt className="text-ink-muted">Mean {scoreHeading}</dt>
                <dd className="mt-0.5 font-mono text-sm font-semibold text-ink tabular-nums">
                  {event.meanProb.toFixed(4)}
                </dd>
              </div>
              <div>
                <dt className="text-ink-muted">Prediction Run ID</dt>
                <dd className="mt-0.5 break-all font-mono text-ink">{event.runId}</dd>
              </div>
              <div>
                <dt className="text-ink-muted">Model Tag &amp; Regime</dt>
                <dd className="mt-0.5 font-mono text-ink">
                  {run.modelTag} · {run.operatingRegime}
                </dd>
              </div>
              <div>
                <dt className="text-ink-muted">Quality Assessment Ref</dt>
                <dd className="mt-0.5 break-all font-mono text-ink">
                  {run.qualityAssessmentId ?? 'None recorded'}
                </dd>
              </div>
              <div>
                <dt className="text-ink-muted">Bundle SHA-256</dt>
                <dd className="mt-0.5 break-all font-mono text-ink" title={run.bundleSha256}>
                  {run.bundleSha256.slice(0, 16)}…
                </dd>
              </div>
              <div>
                <dt className="text-ink-muted">QC Profile &amp; Safety Rules</dt>
                <dd className="mt-0.5 font-mono text-ink">
                  {run.qcRuleProfile} ({run.applyQualitySafetyRules ? 'Enabled' : 'Bypassed'})
                </dd>
              </div>
              <div>
                <dt className="text-ink-muted">Sync Status</dt>
                <dd className="mt-0.5 font-mono text-ink">
                  {syncEval.isSyncVerified ? run.syncContractUsed : 'UNVERIFIED_SYNC'}
                </dd>
              </div>
            </dl>

            <Separator />

            <div className="space-y-2 text-xs text-ink-secondary">
              {!isCalibrated && (
                <div className="flex items-start gap-2 rounded-md border border-status-warning-border bg-status-warning-bg px-3 py-2 text-status-warning-fg">
                  <ShieldAlert className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
                  <span>
                    This run used <code className="font-mono">UNCALIBRATED_RAW</code> ablation
                    scores. Reported numbers are uncalibrated fusion logits rather than calibrated
                    event probabilities, and inner-CV FA/hr thresholds do not transfer directly.
                  </span>
                </div>
              )}
              <div className="flex items-start gap-2 rounded-md border border-border bg-subtle px-3 py-2 text-ink-muted">
                <Info className="mt-0.5 size-4 shrink-0 text-accent" aria-hidden="true" />
                <span>
                  Hysteresis reconstruction merges adjacent activations separated by &le; 5 s and
                  requires duration &ge; 10 s while skipping abstained seconds inside the interval;{' '}
                  <code className="font-mono">usedAudioBranch=true</code> denotes &ge; 1 s of
                  effective audio within [{event.onsetRelS.toFixed(1)} s,{' '}
                  {event.offsetRelS.toFixed(1)} s). Not a diagnostic confirmation.
                </span>
              </div>
            </div>
          </>
        )}
      </CardContent>
    </Card>
  );
}
