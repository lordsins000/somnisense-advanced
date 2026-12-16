import { useMemo, useRef, useState, type KeyboardEvent, type MouseEvent } from 'react';
import {
  AlertTriangle,
  ArrowLeft,
  ArrowRight,
  Crosshair,
  Info,
  RotateCcw,
  ShieldAlert,
  ZoomIn,
  ZoomOut,
} from 'lucide-react';
import type {
  PredictedEventResponse,
  PredictionRunResponse,
  TimelineSliceResponse,
} from '@/types/api';
import { ApiClientError } from '@/lib/api';
import { parseHysteresisConfig } from '@/lib/inference';
import { isInferenceDisabledOrUnconfiguredError } from '@/lib/quality';
import {
  buildPolylinePath,
  coalesceIntervalsForPlot,
  findNearestTimelineSample,
  normalizeTimelineSlice,
  type TimelineSyncEvaluation,
} from '@/lib/timeline';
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

export interface EventTimelineViewerProps {
  run: PredictionRunResponse;
  totalDurationS: number;
  viewStartS: number;
  viewEndS: number;
  downsampleFactor: number;
  events: readonly PredictedEventResponse[];
  selectedEvent: PredictedEventResponse | null;
  syncEval: TimelineSyncEvaluation;
  timelineSlice: TimelineSliceResponse | undefined;
  timelineLoading: boolean;
  timelineFetching: boolean;
  timelinePlaceholderData: boolean;
  timelineError: Error | null;
  onRetryTimeline: () => void;
  onSelectEvent: (event: PredictedEventResponse) => void;
  onZoomIn: () => void;
  onZoomOut: () => void;
  onPanLeft: () => void;
  onPanRight: () => void;
  onResetView: () => void;
  onScrubWindow: (nextStartS: number) => void;
  onJumpToEvent: (event: PredictedEventResponse) => void;
}

const SVG_W = 840;
const SVG_H_SYNC = 430;
const SVG_H_EVENTS_ONLY = 132;
const PAD_L = 56;
const PAD_R = 18;
const PLOT_W = SVG_W - PAD_L - PAD_R;
const MAX_SVG_EVENTS = 250;

export function EventTimelineViewer({
  run,
  totalDurationS,
  viewStartS,
  viewEndS,
  downsampleFactor,
  events,
  selectedEvent,
  syncEval,
  timelineSlice,
  timelineLoading,
  timelineFetching,
  timelinePlaceholderData,
  timelineError,
  onRetryTimeline,
  onSelectEvent,
  onZoomIn,
  onZoomOut,
  onPanLeft,
  onPanRight,
  onResetView,
  onScrubWindow,
  onJumpToEvent,
}: EventTimelineViewerProps) {
  const svgRef = useRef<SVGSVGElement | null>(null);
  const [cursorTimeS, setCursorTimeS] = useState<number | null>(null);

  const normalized = useMemo(
    () => (syncEval.isSyncVerified && timelineSlice ? normalizeTimelineSlice(timelineSlice) : null),
    [syncEval.isSyncVerified, timelineSlice],
  );

  const hysteresis = useMemo(
    () => parseHysteresisConfig(run.hysteresisConfig),
    [run.hysteresisConfig],
  );

  const effectiveStartS = normalized ? normalized.startS : viewStartS;
  const effectiveEndS = normalized ? normalized.endS : viewEndS;
  const effectiveSpanS = Math.max(0.001, effectiveEndS - effectiveStartS);
  const safeMaxDuration = Math.max(1, totalDurationS, effectiveEndS);
  const currentSpanS = Math.max(1, viewEndS - viewStartS);
  const isZoomedIn = currentSpanS < safeMaxDuration - 0.5;
  const isCalibrated = run.calibrationStatus === 'CALIBRATED_TRAIN_ONLY';
  const isTerminalAnalyzable =
    run.jobStatus === 'COMPLETED' || run.jobStatus === 'ABSTAINED_FULL';
  const timelineNavigationLocked =
    !isTerminalAnalyzable || (syncEval.isSyncVerified && Boolean(timelineError));

  const mapX = (t: number) => {
    const ratio = (t - effectiveStartS) / effectiveSpanS;
    return PAD_L + Math.min(1, Math.max(0, ratio)) * PLOT_W;
  };

  // Overlapping events sorted by onset, capped for DOM performance while always retaining selectedEvent
  const visibleEvents = useMemo(() => {
    const overlapping = events.filter(
      (ev) => ev.offsetRelS >= effectiveStartS && ev.onsetRelS <= effectiveEndS,
    );
    if (overlapping.length <= MAX_SVG_EVENTS) {
      return overlapping;
    }
    const sliced = overlapping.slice(0, MAX_SVG_EVENTS - 1);
    if (
      selectedEvent &&
      overlapping.some((ev) => ev.intervalId === selectedEvent.intervalId) &&
      !sliced.some((ev) => ev.intervalId === selectedEvent.intervalId)
    ) {
      sliced.push(selectedEvent);
    }
    return sliced;
  }, [effectiveEndS, effectiveStartS, events, selectedEvent]);

  const spo2YBounds = useMemo(() => {
    if (!normalized || normalized.minSpo2 === null || normalized.maxSpo2 === null) {
      return { minY: 70, maxY: 100 };
    }
    const minY = Math.max(0, Math.floor(Math.min(70, normalized.minSpo2 - 2)));
    const maxY = Math.min(100, Math.ceil(Math.max(100, normalized.maxSpo2 + 1)));
    return maxY > minY ? { minY, maxY } : { minY: 0, maxY: 100 };
  }, [normalized]);

  const gateYMax = useMemo(
    () => (normalized ? Math.max(2, Math.ceil(normalized.observedMaxGate * 10) / 10) : 2),
    [normalized],
  );

  const paths = useMemo(() => {
    if (!normalized) return null;
    const xMap = (t: number) =>
      PAD_L + Math.min(1, Math.max(0, (t - effectiveStartS) / effectiveSpanS)) * PLOT_W;

    const mapProbY = (v: number) => 96 + (1 - Math.min(1, Math.max(0, v))) * 80;
    const mapSpo2Y = (v: number) => {
      const ratio = (v - spo2YBounds.minY) / Math.max(1, spo2YBounds.maxY - spo2YBounds.minY);
      return 206 + (1 - Math.min(1, Math.max(0, ratio))) * 80;
    };
    const mapGateY = (v: number) => {
      const ratio = v / gateYMax;
      return 316 + (1 - Math.min(1, Math.max(0, ratio))) * 74;
    };

    return {
      probPath: buildPolylinePath(normalized.probSegments, xMap, mapProbY),
      spo2Path: buildPolylinePath(normalized.spo2Segments, xMap, mapSpo2Y),
      gateAudioPath: buildPolylinePath(normalized.gateAudioSegments, xMap, mapGateY),
      gatePhysPath: buildPolylinePath(normalized.gatePhysSegments, xMap, mapGateY),
      abstainRects: coalesceIntervalsForPlot(
        normalized.abstainIntervals,
        effectiveStartS,
        effectiveEndS,
        PLOT_W,
      ),
      audioActiveRects: coalesceIntervalsForPlot(
        normalized.audioActiveIntervals,
        effectiveStartS,
        effectiveEndS,
        PLOT_W,
      ),
      spo2MissingRects: coalesceIntervalsForPlot(
        normalized.spo2MissingIntervals,
        effectiveStartS,
        effectiveEndS,
        PLOT_W,
      ),
      showSpo2Dots: normalized.downsampleFactor === 1 && normalized.nPoints <= 120,
      mapProbY,
      mapSpo2Y,
      mapGateY,
    };
  }, [effectiveEndS, effectiveSpanS, effectiveStartS, gateYMax, normalized, spo2YBounds]);

  const cursorSample = useMemo(
    () =>
      normalized && cursorTimeS !== null
        ? findNearestTimelineSample(normalized.samples, cursorTimeS)
        : null,
    [cursorTimeS, normalized],
  );

  const ticks = useMemo(() => {
    return [0, 0.25, 0.5, 0.75, 1].map((frac) => {
      const t = effectiveStartS + frac * effectiveSpanS;
      return {
        x: PAD_L + frac * PLOT_W,
        label: `${t.toFixed(0)}s`,
      };
    });
  }, [effectiveSpanS, effectiveStartS]);

  const apiTimelineError = timelineError instanceof ApiClientError ? timelineError : null;
  const isDisabledTimelineError = isInferenceDisabledOrUnconfiguredError(apiTimelineError);
  const isChecksumMismatch = apiTimelineError?.code === 'STORAGE_CHECKSUM_MISMATCH';

  const handleSvgPointer = (e: MouseEvent<SVGSVGElement>) => {
    const svgEl = svgRef.current;
    if (!svgEl) return;
    const rect = svgEl.getBoundingClientRect();
    if (rect.width <= 0) return;
    const svgX = ((e.clientX - rect.left) / rect.width) * SVG_W;
    const clampedPlotX = Math.min(PAD_L + PLOT_W, Math.max(PAD_L, svgX));
    const ratio = (clampedPlotX - PAD_L) / PLOT_W;
    setCursorTimeS(effectiveStartS + ratio * effectiveSpanS);
  };

  const handleViewportKeyDown = (e: KeyboardEvent<HTMLDivElement>) => {
    if (timelineNavigationLocked) return;
    if (e.key === '+' || e.key === '=') {
      e.preventDefault();
      onZoomIn();
    } else if (e.key === '-' || e.key === '_') {
      e.preventDefault();
      onZoomOut();
    } else if (e.key === 'ArrowLeft') {
      e.preventDefault();
      onPanLeft();
    } else if (e.key === 'ArrowRight') {
      e.preventDefault();
      onPanRight();
    } else if (e.key === '0' || e.key === 'Home') {
      e.preventDefault();
      onResetView();
    }
  };

  const scrubMaxStart = Math.max(0, Math.floor(safeMaxDuration - currentSpanS));
  const decimatedResolution = normalized ? normalized.downsampleFactor : downsampleFactor;
  const strideHidingAbstentions =
    normalized !== null &&
    decimatedResolution > 1 &&
    run.abstainPct !== null &&
    run.abstainPct > 0 &&
    normalized.abstainedCount === 0;

  const canRenderFullSyncSvg =
    syncEval.isSyncVerified &&
    isTerminalAnalyzable &&
    normalized !== null &&
    paths !== null &&
    !timelineError;

  return (
    <Card as="section" aria-labelledby="timeline-viewer-heading">
      <CardHeader>
        <div className="flex flex-wrap items-start justify-between gap-3">
          <div className="space-y-1">
            <div className="flex flex-wrap items-center gap-2">
              <Badge
                variant={syncEval.isSyncVerified ? 'info' : 'warning'}
                mono
              >
                {syncEval.isSyncVerified
                  ? `Sync Verified (${run.syncContractUsed})`
                  : 'Cross-Modal Sync Unverified'}
              </Badge>
              {syncEval.isSyncVerified && (
                <Badge variant={decimatedResolution === 1 ? 'success' : 'neutral'} mono>
                  {decimatedResolution === 1
                    ? '1 Hz Native Resolution'
                    : `Overview · 1 sample / ${decimatedResolution}s`}
                </Badge>
              )}
              {(timelineFetching || timelinePlaceholderData) && (
                <Badge variant="info" mono>
                  Updating slice…
                </Badge>
              )}
            </div>
            <CardTitle id="timeline-viewer-heading">
              {!isTerminalAnalyzable
                ? `Timeline Unavailable (${run.jobStatus})`
                : syncEval.isSyncVerified
                  ? 'Synchronized Event & Signal Timeline'
                  : 'Event-Only Temporal Timeline (Cross-Modal Sync Withheld)'}
            </CardTitle>
            <CardDescription>
              {isTerminalAnalyzable ? (
                <>
                  Window [{viewStartS.toFixed(0)} s, {viewEndS.toFixed(0)} s) · Recording-relative
                  timebase (<code className="font-mono">t_rel_s</code>) ·{' '}
                  {events.length.toLocaleString()} total predicted event interval(s)
                </>
              ) : (
                'Predicted events and timeline signals become available only once the run reaches COMPLETED or ABSTAINED_FULL.'
              )}
            </CardDescription>
          </div>

          {/* Navigation Toolbar */}
          <div className="flex flex-wrap items-center gap-1.5" role="toolbar" aria-label="Timeline navigation controls">
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={onPanLeft}
              disabled={timelineNavigationLocked || viewStartS <= 0}
              leftIcon={<ArrowLeft className="size-3.5" />}
            >
              Pan Left
            </Button>
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={onPanRight}
              disabled={timelineNavigationLocked || viewEndS >= safeMaxDuration}
              rightIcon={<ArrowRight className="size-3.5" />}
            >
              Pan Right
            </Button>
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={onZoomIn}
              disabled={timelineNavigationLocked || currentSpanS <= Math.min(10, safeMaxDuration)}
              leftIcon={<ZoomIn className="size-3.5" />}
            >
              Zoom In
            </Button>
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={onZoomOut}
              disabled={timelineNavigationLocked || !isZoomedIn}
              leftIcon={<ZoomOut className="size-3.5" />}
            >
              Zoom Out
            </Button>
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={onResetView}
              disabled={timelineNavigationLocked || !isZoomedIn}
              leftIcon={<RotateCcw className="size-3.5" />}
            >
              Reset
            </Button>
            {selectedEvent && !timelineNavigationLocked && (
              <Button
                type="button"
                variant="primary"
                size="sm"
                onClick={() => onJumpToEvent(selectedEvent)}
                leftIcon={<Crosshair className="size-3.5" />}
              >
                Jump to Event
              </Button>
            )}
          </div>
        </div>
      </CardHeader>

      <CardContent className="space-y-4">
        {/* Sync Restriction Warning when Cohort/Contract forbids synchronized alignment */}
        {!syncEval.isSyncVerified && (
          <div
            role="status"
            className="flex items-start gap-2.5 rounded-md border border-status-warning-border bg-status-warning-bg px-3.5 py-3 text-xs text-status-warning-fg"
          >
            <AlertTriangle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <div className="space-y-1">
              <p className="font-semibold">
                Cross-Modal Synchronization Not Verified — Displaying Event Intervals Only
              </p>
              <p>{syncEval.reason}</p>
              {syncEval.unalignedTracksNotice && <p>{syncEval.unalignedTracksNotice}</p>}
            </div>
          </div>
        )}

        {/* Stride Decimation Honesty Disclosure */}
        {syncEval.isSyncVerified && decimatedResolution > 1 && !timelineError && (
          <div className="flex items-start gap-2 rounded-md border border-status-info-border bg-status-info-bg px-3.5 py-2.5 text-xs text-status-info-fg">
            <Info className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <span>
              <strong>Display representation:</strong> Signal traces below use server-side stride
              decimation (1 sample every {decimatedResolution} s) while Event Intervals above retain
              exact backend <code className="font-mono">onsetRelS</code> /{' '}
              <code className="font-mono">offsetRelS</code> boundaries.{' '}
              {strideHidingAbstentions
                ? `Notice: this run has ${run.abstainPct?.toFixed(1)}% abstained seconds that may sit between stride-${decimatedResolution} samples.`
                : 'Short abstentions or SpO2 dropouts may fall between decimated samples.'}{' '}
              Zoom into &le; 600 s or click an event to inspect native 1 Hz data.
            </span>
          </div>
        )}

        {/* Timeline Slice Error States (Events remain usable!) */}
        {syncEval.isSyncVerified && isTerminalAnalyzable && timelineLoading && (
          <LoadingState
            label="Loading synchronized 1 Hz prediction timeline slice"
            description="Verifying SHA-256 artifact digest and retrieving SpO2, probability, abstention, and gate arrays."
          />
        )}

        {syncEval.isSyncVerified && isTerminalAnalyzable && timelineError && (
          <>
            {isDisabledTimelineError ? (
              <div
                role="status"
                className="flex items-start gap-2.5 rounded-md border border-status-warning-border bg-status-warning-bg px-3.5 py-3 text-xs text-status-warning-fg"
              >
                <ShieldAlert className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
                <div className="space-y-1">
                  <div className="flex flex-wrap items-center gap-2">
                    <span className="font-semibold">
                      1 Hz Timeline Slice Endpoint Unavailable on Backend Runtime
                    </span>
                    {apiTimelineError && (
                      <Badge variant="warning" mono>
                        {apiTimelineError.code}
                      </Badge>
                    )}
                  </div>
                  <p>
                    <code className="font-mono">SOMNISENSE_INFERENCE_ENABLED</code> is disabled or
                    internal service credentials are unconfigured; 1 Hz signal traces cannot be
                    sliced. Persisted <code className="font-mono">/events</code> intervals remain
                    interactive below.
                  </p>
                </div>
              </div>
            ) : isChecksumMismatch ? (
              <ErrorState
                title="Timeline Artifact Integrity Verification Failed"
                description="Backend rejected the prediction .npz artifact with STORAGE_CHECKSUM_MISMATCH. Signal arrays cannot be rendered."
                code="STORAGE_CHECKSUM_MISMATCH"
                onRetry={onRetryTimeline}
              />
            ) : (
              <ErrorState
                title={apiTimelineError?.title ?? 'Timeline Slice Request Failed'}
                description={
                  apiTimelineError?.message ??
                  'Could not retrieve synchronized timeline slice for the selected window.'
                }
                code={apiTimelineError?.code ?? 'TIMELINE_LOAD_ERROR'}
                onRetry={onRetryTimeline}
              />
            )}
          </>
        )}

        {/* Non-terminal / Failed run guard instead of empty canvas */}
        {!isTerminalAnalyzable ? (
          <EmptyState
            icon={<AlertTriangle className="size-5" />}
            title={
              run.jobStatus === 'FAILED'
                ? 'Timeline Unavailable (Prediction Run Failed)'
                : `Timeline Awaiting Completion (${run.jobStatus})`
            }
            description={
              run.jobStatus === 'FAILED'
                ? `Run ${run.runId} terminated with error (${run.errorCode ?? 'UNKNOWN_ERROR'}) and produced no event intervals or timeline artifacts.`
                : 'Backend rejects timeline extraction until execution completes cleanly.'
            }
          />
        ) : (
          <>
        {/* Interactive SVG Viewport */}
        <div
          role="region"
          tabIndex={0}
          onKeyDown={handleViewportKeyDown}
          aria-label="Synchronized respiratory event timeline canvas. Use plus and minus keys to zoom, Left and Right arrow keys to pan, and Home or zero to reset."
          className="rounded-md border border-border bg-panel p-2 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
        >
          <svg
            ref={svgRef}
            viewBox={`0 0 ${SVG_W} ${canRenderFullSyncSvg ? SVG_H_SYNC : SVG_H_EVENTS_ONLY}`}
            className="h-auto w-full select-none"
            role="group"
            aria-label={
              canRenderFullSyncSvg
                ? 'Multi-track timeline displaying predicted events, model probability, SpO2, and audio gate weight'
                : 'Event-only timeline displaying predicted event candidate intervals'
            }
            onMouseMove={handleSvgPointer}
            onClick={handleSvgPointer}
            onMouseLeave={() => setCursorTimeS(null)}
          >
            {/* Track 1: Event Candidate Intervals (Always grounded from /events) */}
            <text x={PAD_L} y={16} className="fill-ink text-[11px] font-semibold">
              Event Candidates ({visibleEvents.length} shown in window
              {events.length > visibleEvents.length ? ` of ${events.length}` : ''})
            </text>
            <rect
              x={PAD_L}
              y={22}
              width={PLOT_W}
              height={46}
              rx={4}
              className="fill-subtle stroke-border"
            />
            {visibleEvents.map((ev) => {
              const clippedStart = Math.max(effectiveStartS, ev.onsetRelS);
              const clippedEnd = Math.min(effectiveEndS, ev.offsetRelS);
              const x1 = mapX(clippedStart);
              const x2 = mapX(clippedEnd);
              const w = Math.max(3, x2 - x1);
              const isSelected = selectedEvent?.intervalId === ev.intervalId;
              return (
                <g
                  key={ev.intervalId}
                  role="button"
                  tabIndex={0}
                  aria-label={`Event interval ${ev.onsetRelS.toFixed(1)} to ${ev.offsetRelS.toFixed(1)} seconds, peak score ${ev.peakProb.toFixed(3)}`}
                  onClick={(e) => {
                    e.stopPropagation();
                    onSelectEvent(ev);
                  }}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter' || e.key === ' ') {
                      e.preventDefault();
                      e.stopPropagation();
                      onSelectEvent(ev);
                    }
                  }}
                  className="cursor-pointer outline-none focus-visible:[&>rect]:stroke-[var(--color-accent)] focus-visible:[&>rect]:stroke-[2.5]"
                >
                  <rect
                    x={x1}
                    y={28}
                    width={w}
                    height={34}
                    rx={3}
                    fill={
                      ev.usedAudioBranch
                        ? 'var(--color-accent)'
                        : 'var(--color-status-info-fg)'
                    }
                    fillOpacity={isSelected ? 0.95 : 0.65}
                    stroke={isSelected ? 'var(--color-ink)' : 'none'}
                    strokeWidth={isSelected ? 2 : 0}
                  >
                    <title>
                      {`${ev.onsetRelS.toFixed(1)}s–${ev.offsetRelS.toFixed(1)}s (${ev.durationS.toFixed(1)}s) | Peak=${ev.peakProb.toFixed(3)} | ${ev.usedAudioBranch ? 'Audio+Phys' : 'SpO2-Only'}`}
                    </title>
                  </rect>
                </g>
              );
            })}

            {canRenderFullSyncSvg && paths && (
              <>
                {/* Track 2: Probability & Abstention */}
                <text x={PAD_L} y={88} className="fill-ink text-[11px] font-semibold">
                  {isCalibrated
                    ? 'Calibrated Event Probability [0–1] & Abstention'
                    : 'Uncalibrated Raw Score [0–1] & Abstention'}
                </text>
                <rect
                  x={PAD_L}
                  y={94}
                  width={PLOT_W}
                  height={84}
                  rx={4}
                  className="fill-subtle stroke-border"
                />
                <text x={8} y={102} className="fill-ink-muted font-mono text-[10px]">
                  1.0
                </text>
                <text x={8} y={178} className="fill-ink-muted font-mono text-[10px]">
                  0.0
                </text>
                {paths.abstainRects.map((iv, idx) => {
                  const x1 = mapX(iv.startS);
                  const w = Math.max(1.5, mapX(iv.endS) - x1);
                  return (
                    <rect
                      key={`abst-${idx}`}
                      x={x1}
                      y={94}
                      width={w}
                      height={84}
                      fill="var(--color-status-warning-fg)"
                      fillOpacity={0.18}
                    />
                  );
                })}
                {hysteresis?.t_enter !== undefined && (
                  <line
                    x1={PAD_L}
                    x2={PAD_L + PLOT_W}
                    y1={paths.mapProbY(hysteresis.t_enter)}
                    y2={paths.mapProbY(hysteresis.t_enter)}
                    stroke="var(--color-status-danger-fg)"
                    strokeDasharray="4 4"
                    strokeWidth={1}
                  />
                )}
                {hysteresis?.t_exit !== undefined && (
                  <line
                    x1={PAD_L}
                    x2={PAD_L + PLOT_W}
                    y1={paths.mapProbY(hysteresis.t_exit)}
                    y2={paths.mapProbY(hysteresis.t_exit)}
                    stroke="var(--color-ink-muted)"
                    strokeDasharray="2 3"
                    strokeWidth={1}
                  />
                )}
                {paths.probPath && (
                  <path
                    d={paths.probPath}
                    fill="none"
                    stroke="var(--color-accent)"
                    strokeWidth={1.75}
                    strokeLinecap="round"
                    strokeLinejoin="round"
                  />
                )}

                {/* Track 3: Physiological SpO2 (%) */}
                <text x={PAD_L} y={198} className="fill-ink text-[11px] font-semibold">
                  Physiological SpO2 (%) — Missing/Null Gaps Preserved (Never Interpolated)
                </text>
                <rect
                  x={PAD_L}
                  y={204}
                  width={PLOT_W}
                  height={84}
                  rx={4}
                  className="fill-subtle stroke-border"
                />
                <text x={8} y={214} className="fill-ink-muted font-mono text-[10px]">
                  {spo2YBounds.maxY}%
                </text>
                <text x={8} y={286} className="fill-ink-muted font-mono text-[10px]">
                  {spo2YBounds.minY}%
                </text>
                {paths.spo2MissingRects.map((iv, idx) => {
                  const x1 = mapX(iv.startS);
                  const w = Math.max(1.5, mapX(iv.endS) - x1);
                  return (
                    <rect
                      key={`spo2miss-${idx}`}
                      x={x1}
                      y={204}
                      width={w}
                      height={84}
                      fill="var(--color-ink-muted)"
                      fillOpacity={0.14}
                    />
                  );
                })}
                {paths.spo2Path && (
                  <path
                    d={paths.spo2Path}
                    fill="none"
                    stroke="var(--color-status-info-fg)"
                    strokeWidth={1.75}
                    strokeLinecap="round"
                    strokeLinejoin="round"
                  />
                )}
                {paths.showSpo2Dots &&
                  normalized.samples.map((pt) =>
                    pt.spo2 !== null ? (
                      <circle
                        key={`spdot-${pt.tRelS}`}
                        cx={mapX(pt.tRelS)}
                        cy={paths.mapSpo2Y(pt.spo2)}
                        r={2}
                        fill="var(--color-status-info-fg)"
                      />
                    ) : null,
                  )}

                {/* Track 4: Audio Branch Activity & Bounded Logit Gate (0-2) */}
                <text x={PAD_L} y={308} className="fill-ink text-[11px] font-semibold">
                  Model Audio-Branch Activity &amp; Bounded Gate Weights (0–{gateYMax.toFixed(1)} Logit Scale · Not Raw Audio Waveform)
                </text>
                <rect
                  x={PAD_L}
                  y={314}
                  width={PLOT_W}
                  height={78}
                  rx={4}
                  className="fill-subtle stroke-border"
                />
                <text x={8} y={322} className="fill-ink-muted font-mono text-[10px]">
                  {gateYMax.toFixed(1)}
                </text>
                <text x={8} y={390} className="fill-ink-muted font-mono text-[10px]">
                  0.0
                </text>
                {paths.audioActiveRects.map((iv, idx) => {
                  const x1 = mapX(iv.startS);
                  const w = Math.max(1.5, mapX(iv.endS) - x1);
                  return (
                    <rect
                      key={`audact-${idx}`}
                      x={x1}
                      y={314}
                      width={w}
                      height={78}
                      fill="var(--color-status-success-fg)"
                      fillOpacity={0.15}
                    />
                  );
                })}
                {paths.gatePhysPath && (
                  <path
                    d={paths.gatePhysPath}
                    fill="none"
                    stroke="var(--color-ink-muted)"
                    strokeDasharray="4 3"
                    strokeWidth={1.3}
                    strokeLinecap="round"
                  />
                )}
                {paths.gateAudioPath && (
                  <path
                    d={paths.gateAudioPath}
                    fill="none"
                    stroke="var(--color-status-success-fg)"
                    strokeWidth={1.75}
                    strokeLinecap="round"
                  />
                )}
              </>
            )}

            {/* Cursor line */}
            {cursorTimeS !== null && (
              <line
                x1={mapX(cursorTimeS)}
                x2={mapX(cursorTimeS)}
                y1={22}
                y2={canRenderFullSyncSvg ? 392 : 68}
                stroke="var(--color-ink)"
                strokeOpacity={0.45}
                strokeDasharray="3 3"
              />
            )}

            {/* Time Axis */}
            {ticks.map((tick, idx) => (
              <g key={`tick-${idx}`}>
                <line
                  x1={tick.x}
                  x2={tick.x}
                  y1={canRenderFullSyncSvg ? 396 : 74}
                  y2={canRenderFullSyncSvg ? 402 : 80}
                  stroke="var(--color-border-control)"
                />
                <text
                  x={tick.x}
                  y={canRenderFullSyncSvg ? 418 : 96}
                  textAnchor={idx === 0 ? 'start' : idx === ticks.length - 1 ? 'end' : 'middle'}
                  className="fill-ink-muted font-mono text-[10px]"
                >
                  {tick.label}
                </text>
              </g>
            ))}
          </svg>
        </div>

        {/* Horizontal Window Scrubber when zoomed */}
        {isZoomedIn && scrubMaxStart > 0 && !timelineNavigationLocked && (
          <div className="flex flex-wrap items-center gap-3 rounded-md border border-border bg-subtle px-3.5 py-2 text-xs">
            <label htmlFor="timeline-window-scrubber" className="font-medium text-ink-secondary">
              Horizontal Window Position
            </label>
            <input
              id="timeline-window-scrubber"
              type="range"
              min={0}
              max={scrubMaxStart}
              step={Math.max(1, Math.floor(currentSpanS / 10))}
              value={Math.min(scrubMaxStart, Math.floor(viewStartS))}
              onChange={(e) => onScrubWindow(Number(e.target.value))}
              className="min-w-44 flex-1 accent-accent"
            />
            <span className="font-mono text-ink-muted tabular-nums">
              {viewStartS.toFixed(0)} s – {viewEndS.toFixed(0)} s
            </span>
          </div>
        )}

        {/* Cursor Telemetry Readout */}
        {canRenderFullSyncSvg && (
          <div className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-border bg-subtle px-3.5 py-2 text-xs">
            {cursorSample ? (
              <div className="flex flex-wrap items-center gap-x-4 gap-y-1 font-mono text-ink tabular-nums">
                <span>t={cursorSample.tRelS.toFixed(1)}s</span>
                <span>
                  SpO2={cursorSample.spo2 !== null ? `${cursorSample.spo2.toFixed(1)}%` : 'null (missing)'}
                </span>
                <span>
                  {isCalibrated ? 'Prob' : 'Raw'}=
                  {cursorSample.abstained
                    ? 'ABSTAINED'
                    : cursorSample.prob !== null
                      ? cursorSample.prob.toFixed(4)
                      : 'null'}
                </span>
                <span>AudioAct={cursorSample.audioEffective ? '1' : '0'}</span>
                <span>
                  GatePhys={cursorSample.gatePhys !== null ? cursorSample.gatePhys.toFixed(3) : '—'}
                </span>
                <span>
                  GateAud={cursorSample.gateAudio !== null ? cursorSample.gateAudio.toFixed(3) : '—'}
                </span>
              </div>
            ) : (
              <span className="text-ink-muted">
                Move or click across the timeline SVG to inspect per-second SpO2, score, abstention,
                and gate telemetry.
              </span>
            )}
            <div className="flex flex-wrap items-center gap-3 text-[11px] text-ink-muted">
              <span>Valid SpO2 pts: {normalized.validSpo2Count}</span>
              <span>Valid Score pts: {normalized.validProbCount}</span>
              <span>Abstained pts: {normalized.abstainedCount}</span>
            </div>
          </div>
        )}
          </>
        )}

        {/* Explicit Unexposed / Unsupported Modalities Disclosure */}
        <div className="grid gap-3 text-xs sm:grid-cols-3">
          <div className="rounded-md border border-border bg-subtle p-3">
            <div className="flex items-center justify-between gap-2">
              <span className="font-semibold text-ink">Audio Waveform / Envelope</span>
              <Badge variant="neutral">Not in /timeline</Badge>
            </div>
            <p className="mt-1 text-ink-muted">
              {syncEval.hasAudioAsset
                ? 'RAW_AUDIO_WAV exists on the session, and M1-D5 shows model audioMaskEffective & gateAudio (0–2 logit weight). Raw PCM16 waveform belongs exclusively to the Virtual Simulator.'
                : 'No RAW_AUDIO_WAV stream attached to this session; audio track reflects inactive modality masking.'}
            </p>
          </div>

          <div className="rounded-md border border-border bg-subtle p-3">
            <div className="flex items-center justify-between gap-2">
              <span className="font-semibold text-ink">Heart Rate (HR_1HZ_CSV)</span>
              <Badge variant="neutral">Unavailable</Badge>
            </div>
            <p className="mt-1 text-ink-muted">
              {syncEval.hasHrAsset
                ? 'An HR_1HZ_CSV asset is uploaded to this session, but neither inference models nor /timeline expose heart-rate samples. HR is never derived from SpO2.'
                : 'No HR_1HZ_CSV stream uploaded, and heart-rate telemetry is not part of the M1-B2 prediction timeline.'}
            </p>
          </div>

          <div className="rounded-md border border-border bg-subtle p-3">
            <div className="flex items-center justify-between gap-2">
              <span className="font-semibold text-ink">Reference Annotations</span>
              <Badge variant="neutral">Unavailable</Badge>
            </div>
            <p className="mt-1 text-ink-muted">
              {syncEval.hasAnnotationsAsset
                ? 'ANNOTATIONS_JSON is ingested for archival integrity only; Spring Boot exposes no parsed reference annotation timeline endpoint. AI intervals are never labeled as human annotations.'
                : 'No reference annotation stream is exposed by the prediction timeline API; plotted bars reflect model event candidates only.'}
            </p>
          </div>
        </div>
      </CardContent>
    </Card>
  );
}
