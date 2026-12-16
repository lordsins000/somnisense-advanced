import { useMemo } from 'react';
import { Link } from 'react-router';
import {
  Activity,
  AlertTriangle,
  CheckCircle2,
  Clock,
  Info,
  RefreshCw,
  ShieldAlert,
  XCircle,
} from 'lucide-react';
import type { PredictionRunResponse } from '@/types/api';
import { useRunEventsQuery } from '@/hooks';
import {
  canFetchRunEvents,
  describeRunFailureCode,
  isActiveJobStatus,
  parseHardQualityMaskedReasons,
  parseHysteresisConfig,
} from '@/lib/inference';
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
  Separator,
  StatusBadge,
} from '@/components/ui';

export interface PredictionRunDetailPanelProps {
  run: PredictionRunResponse;
  onRefreshRuns: () => void;
  isRefreshingRuns: boolean;
  isPollingPaused?: boolean;
}

function getJobStatusVariant(
  status: PredictionRunResponse['jobStatus'],
): 'neutral' | 'info' | 'success' | 'warning' | 'danger' {
  if (status === 'COMPLETED') return 'success';
  if (status === 'ABSTAINED_FULL') return 'warning';
  if (status === 'FAILED') return 'danger';
  return 'info';
}

export function PredictionRunDetailPanel({
  run,
  onRefreshRuns,
  isRefreshingRuns,
  isPollingPaused = false,
}: PredictionRunDetailPanelProps) {
  const isActive = isActiveJobStatus(run.jobStatus);
  const isCompleted = run.jobStatus === 'COMPLETED';
  const isAbstainedFull = run.jobStatus === 'ABSTAINED_FULL';
  const isFailed = run.jobStatus === 'FAILED';
  const eventsEligible = canFetchRunEvents(run.jobStatus);

  const eventsQuery = useRunEventsQuery(run.sessionId, run.runId, run.jobStatus, eventsEligible);

  const maskedReasons = useMemo(
    () => parseHardQualityMaskedReasons(run.hardQualityMaskedReasons),
    [run.hardQualityMaskedReasons],
  );
  const hysteresis = useMemo(
    () => parseHysteresisConfig(run.hysteresisConfig),
    [run.hysteresisConfig],
  );
  const failureInfo = useMemo(
    () => (isFailed ? describeRunFailureCode(run.errorCode) : null),
    [isFailed, run.errorCode],
  );

  const probabilityLabel =
    run.calibrationStatus === 'CALIBRATED_TRAIN_ONLY'
      ? 'Train-Only Calibrated Probability'
      : 'Uncalibrated Raw Score';

  return (
    <Card as="section" aria-labelledby="run-detail-heading">
      <CardHeader>
        <div className="flex flex-wrap items-start justify-between gap-3">
          <div className="space-y-1">
            <div className="flex flex-wrap items-center gap-2">
              <StatusBadge
                status={
                  isCompleted
                    ? 'active'
                    : isFailed
                      ? 'error'
                      : isActive
                        ? 'planned'
                        : 'unconnected'
                }
                label={run.jobStatus}
              />
              <Badge variant={getJobStatusVariant(run.jobStatus)} mono>
                {run.calibrationStatus}
              </Badge>
              <Badge variant="info" mono>
                {run.provenanceLabel}
              </Badge>
              <Badge variant="warning" mono>
                {run.researchDisclaimer}
              </Badge>
            </div>
            <CardTitle id="run-detail-heading" className="pt-1 font-mono text-base">
              Prediction Run {run.runId}
            </CardTitle>
            <CardDescription className="tabular-nums">
              Created {new Date(run.createdAt).toLocaleString()}
              {run.completedAt
                ? ` · Completed ${new Date(run.completedAt).toLocaleString()}`
                : ' · Execution in progress'}
            </CardDescription>
          </div>

          <Button
            variant="outline"
            size="sm"
            loading={isRefreshingRuns}
            onClick={onRefreshRuns}
            leftIcon={<RefreshCw className="size-3.5" />}
          >
            Refresh Run Status
          </Button>
        </div>
      </CardHeader>

      <CardContent className="space-y-5">
        {/* Active Async State */}
        {isActive && (
          <div
            role="status"
            aria-live="polite"
            className="flex items-start gap-2.5 rounded-md border border-status-info-border bg-status-info-bg px-3.5 py-3 text-xs text-status-info-fg"
          >
            <Clock className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <span>
              {isPollingPaused ? (
                <>
                  Prediction run was last observed in stage{' '}
                  <strong className="font-mono">{run.jobStatus}</strong>. Automatic polling is
                  paused after a status fetch error — use <strong>Refresh Run Status</strong>{' '}
                  above to check updates.
                </>
              ) : (
                <>
                  Prediction run is currently in stage{' '}
                  <strong className="font-mono">{run.jobStatus}</strong>. Automatic bounded polling
                  (2.5 s cadence) refreshes until terminal completion (
                  <code className="font-mono">COMPLETED</code>,{' '}
                  <code className="font-mono">ABSTAINED_FULL</code>, or{' '}
                  <code className="font-mono">FAILED</code>).
                </>
              )}
            </span>
          </div>
        )}

        {/* FAILED Run Diagnostic */}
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

        {/* ABSTAINED_FULL Warning Banner */}
        {isAbstainedFull && (
          <div
            role="status"
            aria-live="polite"
            className="flex items-start gap-2.5 rounded-md border border-status-warning-border bg-status-warning-bg px-3.5 py-3 text-xs text-status-warning-fg"
          >
            <AlertTriangle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <div className="space-y-1">
              <p className="font-semibold">
                Full Timeline Abstention (ABSTAINED_FULL · 100.0% Abstained)
              </p>
              <p>
                Every 1 Hz second lacked both finite SpO2 and quality-passing audio across executed
                folds. <strong>Abstention is NOT a negative/normal finding</strong> — the model
                withheld predictions instead of emitting ungrounded scores.
              </p>
            </div>
          </div>
        )}

        {/* Terminal Outputs & Quality-Gate Metrics */}
        {(isCompleted || isAbstainedFull) && (
          <div className="space-y-4">
            <div className="grid gap-4 sm:grid-cols-2 lg:grid-cols-4">
              <div className="rounded-md border border-border bg-subtle p-3.5">
                <p className="text-xs font-medium text-ink-secondary">
                  Predicted Event Rate (/valid hr)
                </p>
                <p className="mt-1 font-mono text-xl font-semibold text-ink tabular-nums">
                  {isAbstainedFull
                    ? 'N/A — Full Abstention'
                    : run.eventRatePerValidHour !== null
                      ? `${run.eventRatePerValidHour.toFixed(2)} / valid hr`
                      : '—'}
                </p>
                <p className="mt-1 text-[11px] text-ink-muted">
                  Non-abstained denominator only; NOT polysomnographic AHI.
                </p>
              </div>

              <div className="rounded-md border border-border bg-subtle p-3.5">
                <p className="text-xs font-medium text-ink-secondary">Abstained Timeline</p>
                <p className="mt-1 font-mono text-xl font-semibold text-ink tabular-nums">
                  {run.abstainPct !== null ? `${run.abstainPct.toFixed(2)}%` : '—'}
                </p>
                <p className="mt-1 text-[11px] text-ink-muted">
                  Seconds where predictions were withheld (<code className="font-mono">prob=null</code>).
                </p>
              </div>

              <div className="rounded-md border border-border bg-subtle p-3.5">
                <p className="text-xs font-medium text-ink-secondary">Effective Audio Coverage</p>
                <p className="mt-1 font-mono text-xl font-semibold text-ink tabular-nums">
                  {run.audioActivePct !== null ? `${run.audioActivePct.toFixed(2)}%` : '—'}
                </p>
                <p className="mt-1 text-[11px] text-ink-muted">
                  {run.applyQualitySafetyRules
                    ? `Timeline % passing alignment, rail clipping, and ${run.qcRuleProfile}.`
                    : 'Timeline % passing alignment and hard rail-clipping (< 0.01); composite QC profile rules bypassed.'}
                </p>
              </div>

              <div className="rounded-md border border-border bg-subtle p-3.5">
                <p className="text-xs font-medium text-ink-secondary">Valid SpO2 Coverage</p>
                <p className="mt-1 font-mono text-xl font-semibold text-ink tabular-nums">
                  {run.spo2ActivePct !== null ? `${run.spo2ActivePct.toFixed(2)}%` : '—'}
                </p>
                <p className="mt-1 text-[11px] text-ink-muted">
                  Timeline % with finite SpO2 samples in [50.0, 100.0]%.
                </p>
              </div>
            </div>

            {/* Quality Gate Weights */}
            <dl className="grid gap-3 rounded-md border border-border bg-subtle px-3.5 py-2.5 text-xs sm:grid-cols-3">
              <div>
                <dt className="text-ink-muted">Mean Gate Phys (0–2 logit scale)</dt>
                <dd className="mt-0.5 font-mono text-ink tabular-nums">
                  {run.meanGatePhys !== null ? run.meanGatePhys.toFixed(4) : '—'}
                </dd>
              </div>
              <div>
                <dt className="text-ink-muted">Mean Gate Audio (0–2 logit scale)</dt>
                <dd className="mt-0.5 font-mono text-ink tabular-nums">
                  {run.meanGateAudio !== null ? run.meanGateAudio.toFixed(4) : '—'}
                </dd>
              </div>
              <div>
                <dt className="text-ink-muted">Max Gate Audio Observed</dt>
                <dd className="mt-0.5 font-mono text-ink tabular-nums">
                  {run.maxGateAudioObserved !== null ? run.maxGateAudioObserved.toFixed(4) : '—'}
                </dd>
              </div>
            </dl>
          </div>
        )}

        {/* Provenance, Lineage & Calibration */}
        <div className="space-y-3 rounded-md border border-border bg-panel p-4 text-xs">
          <h3 className="text-sm font-semibold text-ink">
            Model, Calibration &amp; Quality Lineage
          </h3>
          <dl className="grid gap-3 sm:grid-cols-2 lg:grid-cols-3">
            <div>
              <dt className="text-ink-muted">Model Tag</dt>
              <dd className="mt-0.5 font-mono text-ink">{run.modelTag}</dd>
            </div>
            <div>
              <dt className="text-ink-muted">Bundle SHA-256</dt>
              <dd className="mt-0.5 break-all font-mono text-ink" title={run.bundleSha256}>
                {run.bundleSha256}
              </dd>
            </div>
            <div>
              <dt className="text-ink-muted">Authorizing QC Reference</dt>
              <dd className="mt-0.5 break-all font-mono text-ink">
                {run.qualityAssessmentId ?? 'None'}
              </dd>
            </div>
            <div>
              <dt className="text-ink-muted">Calibration Policy</dt>
              <dd className="mt-0.5 font-mono text-ink">{run.calibrationStatus}</dd>
            </div>
            <div>
              <dt className="text-ink-muted">Calibrator SHA-256</dt>
              <dd className="mt-0.5 break-all font-mono text-ink">
                {run.calibratorSha256 ??
                  (run.calibrationStatus === 'UNCALIBRATED_RAW'
                    ? 'None (UNCALIBRATED_RAW)'
                    : 'Not recorded')}
              </dd>
            </div>
            <div>
              <dt className="text-ink-muted">Output NPZ SHA-256</dt>
              <dd className="mt-0.5 break-all font-mono text-ink">
                {run.outputNpzSha256 ?? 'Not persisted'}
              </dd>
            </div>
            <div>
              <dt className="text-ink-muted">Operating Regime &amp; Sync</dt>
              <dd className="mt-0.5 font-mono text-ink">
                {run.operatingRegime} · {run.syncContractUsed}
              </dd>
            </div>
            <div>
              <dt className="text-ink-muted">QC Profile &amp; Safety Rules</dt>
              <dd className="mt-0.5 font-mono text-ink">
                {run.qcRuleProfile} ({run.applyQualitySafetyRules ? 'Enabled' : 'Disabled'})
              </dd>
            </div>
            {hysteresis && (
              <div>
                <dt className="text-ink-muted">Hysteresis Config Used</dt>
                <dd className="mt-0.5 font-mono text-ink tabular-nums">
                  t_enter={hysteresis.t_enter ?? '—'}, t_exit={hysteresis.t_exit ?? '—'}, smooth=
                  {hysteresis.smooth_s ?? '—'}s, gap={hysteresis.merge_gap_s ?? '—'}s, min_dur=
                  {hysteresis.min_dur_s ?? '—'}s
                </dd>
              </div>
            )}
          </dl>

          <p className="text-[11px] text-ink-muted">
            Routing note: Enrolled <code className="font-mono">APSAA_V2</code> subjects route to
            their single held-out outer fold (recording that fold&apos;s calibrator SHA-256); external
            cohorts and synthetic fixtures execute all 4 folds (4-fold ensemble digest). Individual
            outputs do not establish clinical sensitivity, specificity, or patient calibration.
          </p>
        </div>

        {/* Hard Quality Masked Reasons */}
        {maskedReasons.length > 0 && (
          <div className="space-y-2 rounded-md border border-status-warning-border bg-status-warning-bg p-3.5 text-xs text-status-warning-fg">
            <div className="flex items-center gap-2 font-semibold">
              <ShieldAlert className="size-4 shrink-0" aria-hidden="true" />
              <span>Quality Safety Mask Reasons ({maskedReasons.length})</span>
            </div>
            <ul className="space-y-1 pl-1">
              {maskedReasons.map((item, idx) => (
                <li key={`${item.token}-${idx}`} className="flex flex-wrap items-center gap-2">
                  <Badge variant="warning" mono>
                    {item.token}
                  </Badge>
                  <span>{item.description}</span>
                </li>
              ))}
            </ul>
          </div>
        )}

        <Separator />

        {/* Detected Event Intervals (Only for COMPLETED or ABSTAINED_FULL) */}
        <div className="space-y-3">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <h3 className="text-sm font-semibold text-ink">
                Detected Event Intervals (<code className="font-mono">/events</code>)
              </h3>
              <p className="text-xs text-ink-muted">
                Scores reflect{' '}
                <strong className="text-ink">{probabilityLabel}</strong> (never clinical diagnosis).
              </p>
            </div>
            {eventsQuery.isSuccess && (
              <Badge variant="neutral" mono>
                {eventsQuery.data.length} interval(s)
              </Badge>
            )}
          </div>

          {!eventsEligible && (
            <p className="rounded-md border border-border bg-subtle px-3.5 py-3 text-xs text-ink-muted">
              Event intervals are queried only after the run reaches{' '}
              <code className="font-mono">COMPLETED</code> or{' '}
              <code className="font-mono">ABSTAINED_FULL</code>.
            </p>
          )}

          {eventsEligible && eventsQuery.isLoading && (
            <LoadingState label="Loading predicted event intervals" />
          )}

          {eventsEligible && eventsQuery.isError && (
            <ErrorState
              title={eventsQuery.error.title}
              description={eventsQuery.error.message}
              code={eventsQuery.error.code}
              onRetry={() => void eventsQuery.refetch()}
            />
          )}

          {eventsEligible && eventsQuery.isSuccess && eventsQuery.data.length === 0 && (
            <EmptyState
              icon={
                isCompleted ? <CheckCircle2 className="size-5" /> : <Activity className="size-5" />
              }
              title={
                isAbstainedFull
                  ? 'Zero Events (Full Timeline Abstention)'
                  : 'Zero Event Intervals Detected'
              }
              description={
                isAbstainedFull
                  ? 'Because 100% of timeline seconds were abstained, zero event intervals could be reconstructed.'
                  : 'No valid evaluated segments crossed the hysteresis entry/duration thresholds; abstained segments (if any) remain unevaluated.'
              }
            />
          )}

          {eventsEligible && eventsQuery.isSuccess && eventsQuery.data.length > 0 && (
            <div className="overflow-x-auto rounded-md border border-border">
              <table className="w-full border-collapse text-left text-xs">
                <thead className="border-b border-border bg-subtle text-ink-secondary">
                  <tr>
                    <th scope="col" className="px-3 py-2 font-mono font-semibold">
                      Onset (s)
                    </th>
                    <th scope="col" className="px-3 py-2 font-mono font-semibold">
                      Offset (s)
                    </th>
                    <th scope="col" className="px-3 py-2 font-mono font-semibold">
                      Duration (s)
                    </th>
                    <th scope="col" className="px-3 py-2 font-mono font-semibold">
                      {run.calibrationStatus === 'CALIBRATED_TRAIN_ONLY'
                        ? 'Peak Cal. Prob'
                        : 'Peak Raw Score'}
                    </th>
                    <th scope="col" className="px-3 py-2 font-mono font-semibold">
                      {run.calibrationStatus === 'CALIBRATED_TRAIN_ONLY'
                        ? 'Mean Cal. Prob'
                        : 'Mean Raw Score'}
                    </th>
                    <th scope="col" className="px-3 py-2 font-semibold">
                      Branch Activity
                    </th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-border bg-panel font-mono tabular-nums">
                  {eventsQuery.data.map((ev) => (
                    <tr key={ev.intervalId}>
                      <td className="px-3 py-1.5 text-ink">{ev.onsetRelS.toFixed(1)}</td>
                      <td className="px-3 py-1.5 text-ink">{ev.offsetRelS.toFixed(1)}</td>
                      <td className="px-3 py-1.5 text-ink-secondary">{ev.durationS.toFixed(1)}</td>
                      <td className="px-3 py-1.5 text-ink">{ev.peakProb.toFixed(4)}</td>
                      <td className="px-3 py-1.5 text-ink-secondary">{ev.meanProb.toFixed(4)}</td>
                      <td className="px-3 py-1.5 font-sans">
                        <Badge variant={ev.usedAudioBranch ? 'info' : 'neutral'}>
                          {ev.usedAudioBranch
                            ? 'Audio Branch Active (>=1s)'
                            : 'Physiology-Only (SpO2)'}
                        </Badge>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}

          <div className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-border bg-subtle px-3.5 py-2.5 text-xs text-ink-muted">
            <div className="flex items-start gap-2">
              <Info className="mt-0.5 size-4 shrink-0 text-accent" aria-hidden="true" />
              <span>
                Inspect synchronized SpO2, model score, abstention intervals, and audio-gate
                weights on the Event Analysis timeline view.
              </span>
            </div>
            {eventsEligible && (
              <Link
                to={`/event-analysis?sessionId=${encodeURIComponent(run.sessionId)}&runId=${encodeURIComponent(run.runId)}`}
                className="font-medium text-accent hover:underline"
              >
                Open Event Analysis Timeline
              </Link>
            )}
          </div>
        </div>
      </CardContent>
    </Card>
  );
}
