import { useMemo, useState } from 'react';
import { Activity, AlertTriangle, CheckCircle2, ChevronLeft, ChevronRight } from 'lucide-react';
import type { PredictedEventResponse, PredictionRunResponse } from '@/types/api';
import type { ApiClientError } from '@/lib/api';
import { Badge, Button, Card, CardContent, CardDescription, CardHeader, CardTitle, EmptyState, ErrorState, LoadingState } from '@/components/ui';

export const EVENTS_TABLE_PAGE_SIZE = 50;

export interface EventIntervalsTableProps {
  run: PredictionRunResponse;
  events: readonly PredictedEventResponse[];
  selectedIntervalId: string | null;
  onSelectEvent: (event: PredictedEventResponse) => void;
  canCenterTimeline: boolean;
  onJumpToEvent: (event: PredictedEventResponse) => void;
  isLoading: boolean;
  error: ApiClientError | Error | null;
  onRetry: () => void;
}

export function EventIntervalsTable({
  run,
  events,
  selectedIntervalId,
  onSelectEvent,
  canCenterTimeline,
  onJumpToEvent,
  isLoading,
  error,
  onRetry,
}: EventIntervalsTableProps) {
  const [pageState, setPageState] = useState<{ runId: string; index: number }>(() => ({
    runId: run.runId,
    index: 0,
  }));

  const isAbstainedFull = run.jobStatus === 'ABSTAINED_FULL';
  const isCompleted = run.jobStatus === 'COMPLETED';
  const isTerminalAnalyzable = isCompleted || isAbstainedFull;
  const isCalibrated = run.calibrationStatus === 'CALIBRATED_TRAIN_ONLY';

  const totalPages = Math.max(1, Math.ceil(events.length / EVENTS_TABLE_PAGE_SIZE));
  const currentIndex = pageState.runId === run.runId ? pageState.index : 0;
  const safePageIndex = Math.min(currentIndex, totalPages - 1);

  const visibleEvents = useMemo(() => {
    const start = safePageIndex * EVENTS_TABLE_PAGE_SIZE;
    return events.slice(start, start + EVENTS_TABLE_PAGE_SIZE);
  }, [events, safePageIndex]);

  const apiCode = error && 'code' in error && typeof error.code === 'string' ? error.code : undefined;
  const apiTitle =
    error && 'title' in error && typeof error.title === 'string'
      ? error.title
      : 'Failed to Load Event Intervals';

  return (
    <Card as="section" aria-labelledby="events-table-heading">
      <CardHeader>
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div>
            <CardTitle id="events-table-heading">
              Predicted Event Candidate Intervals (<code className="font-mono">/events</code>)
            </CardTitle>
            <CardDescription>
              Recording-relative 1 Hz intervals reconstructed by backend post-processing. Select a
              row to inspect metadata or jump to it on the timeline.
            </CardDescription>
          </div>
          <div className="flex flex-wrap items-center gap-2">
            <Badge variant="neutral" mono>
              {events.length} interval(s)
            </Badge>
            {events.length > EVENTS_TABLE_PAGE_SIZE && (
              <Badge variant="info" mono>
                Showing {safePageIndex * EVENTS_TABLE_PAGE_SIZE + 1}–
                {Math.min((safePageIndex + 1) * EVENTS_TABLE_PAGE_SIZE, events.length)} of{' '}
                {events.length}
              </Badge>
            )}
          </div>
        </div>
      </CardHeader>

      <CardContent className="space-y-4">
        {!isTerminalAnalyzable && (
          <EmptyState
            icon={<Activity className="size-5" />}
            title="Run Not Eligible for Event Retrieval"
            description={`Backend event intervals are retrieved only for COMPLETED or ABSTAINED_FULL runs (current status: ${run.jobStatus}).`}
          />
        )}

        {isTerminalAnalyzable && isLoading && (
          <LoadingState label="Loading persisted event intervals" />
        )}

        {isTerminalAnalyzable && error && (
          <ErrorState
            title={apiTitle}
            description={error.message}
            code={apiCode ?? 'EVENTS_LOAD_ERROR'}
            onRetry={onRetry}
          />
        )}

        {isTerminalAnalyzable && !isLoading && !error && events.length === 0 && (
          <div className="space-y-3">
            {isAbstainedFull ? (
              <div
                role="status"
                className="flex items-start gap-2.5 rounded-md border border-status-warning-border bg-status-warning-bg px-3.5 py-3 text-xs text-status-warning-fg"
              >
                <AlertTriangle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
                <div className="space-y-1">
                  <p className="font-semibold">
                    Full Timeline Abstention (ABSTAINED_FULL — Zero Intervals Reconstructed)
                  </p>
                  <p>
                    100% of timeline seconds were abstained due to missing physiological SpO2 and
                    quality-blocked audio. An empty event list under abstention is{' '}
                    <strong>NOT a negative or clinically normal recording</strong>.
                  </p>
                </div>
              </div>
            ) : (
              <EmptyState
                icon={<CheckCircle2 className="size-5" />}
                title="Zero Predicted Event Intervals"
                description={`No evaluated segments crossed hysteresis thresholds (${run.operatingRegime}). Note: zero predicted event intervals does not establish a clinically normal recording, and ${run.abstainPct !== null && run.abstainPct > 0 ? `${run.abstainPct.toFixed(1)}% abstained timeline remained unevaluated` : 'clinical interpretation remains out of scope'}.`}
              />
            )}
          </div>
        )}

        {isTerminalAnalyzable && !isLoading && !error && events.length > 0 && (
          <>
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
                      {isCalibrated ? 'Peak Cal. Prob' : 'Peak Raw Score'}
                    </th>
                    <th scope="col" className="px-3 py-2 font-mono font-semibold">
                      {isCalibrated ? 'Mean Cal. Prob' : 'Mean Raw Score'}
                    </th>
                    <th scope="col" className="px-3 py-2 font-semibold">
                      Modality
                    </th>
                    <th scope="col" className="px-3 py-2 text-right font-semibold">
                      Actions
                    </th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-border bg-panel font-mono tabular-nums">
                  {visibleEvents.map((ev) => {
                    const isSelected = ev.intervalId === selectedIntervalId;
                    return (
                      <tr
                        key={ev.intervalId}
                        className={isSelected ? 'bg-accent-soft/60' : 'hover:bg-subtle/60'}
                      >
                        <td className="px-3 py-2 text-ink">{ev.onsetRelS.toFixed(1)}</td>
                        <td className="px-3 py-2 text-ink">{ev.offsetRelS.toFixed(1)}</td>
                        <td className="px-3 py-2 text-ink-secondary">{ev.durationS.toFixed(1)}</td>
                        <td className="px-3 py-2 text-ink">{ev.peakProb.toFixed(4)}</td>
                        <td className="px-3 py-2 text-ink-secondary">{ev.meanProb.toFixed(4)}</td>
                        <td className="px-3 py-2 font-sans">
                          <Badge variant={ev.usedAudioBranch ? 'info' : 'neutral'}>
                            {ev.usedAudioBranch ? 'Audio +/or Phys' : 'SpO2-Only'}
                          </Badge>
                        </td>
                        <td className="px-3 py-2 text-right font-sans">
                          <div className="flex justify-end gap-1.5">
                            <Button
                              type="button"
                              variant={isSelected ? 'primary' : 'outline'}
                              size="sm"
                              aria-pressed={isSelected}
                              onClick={() => onSelectEvent(ev)}
                            >
                              {isSelected ? 'Selected' : 'Inspect'}
                            </Button>
                            {canCenterTimeline && (
                              <Button
                                type="button"
                                variant="ghost"
                                size="sm"
                                onClick={() => onJumpToEvent(ev)}
                              >
                                Jump
                              </Button>
                            )}
                          </div>
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>

            {totalPages > 1 && (
              <div className="flex flex-wrap items-center justify-between gap-2 text-xs text-ink-secondary">
                <span>
                  Page {safePageIndex + 1} of {totalPages}
                </span>
                <div className="flex items-center gap-2">
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    disabled={safePageIndex === 0}
                    onClick={() =>
                      setPageState({ runId: run.runId, index: Math.max(0, safePageIndex - 1) })
                    }
                    leftIcon={<ChevronLeft className="size-3.5" />}
                  >
                    Previous 50
                  </Button>
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    disabled={safePageIndex >= totalPages - 1}
                    onClick={() =>
                      setPageState({
                        runId: run.runId,
                        index: Math.min(totalPages - 1, safePageIndex + 1),
                      })
                    }
                    rightIcon={<ChevronRight className="size-3.5" />}
                  >
                    Next 50
                  </Button>
                </div>
              </div>
            )}
          </>
        )}
      </CardContent>
    </Card>
  );
}
