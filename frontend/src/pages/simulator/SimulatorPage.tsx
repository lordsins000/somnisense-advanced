import { useMemo, useState, type FormEvent } from 'react';
import { Link, useSearchParams } from 'react-router';
import { Info, PlaySquare, RefreshCw, ShieldCheck } from 'lucide-react';
import type { AuthSession, SessionResponse } from '@/types/api';
import { useSessionDetailQuery, useSessionsQuery, useSimulatorPlayback } from '@/hooks';
import { useAuth } from '@/lib/auth';
import { isValidUuid } from '@/lib/recordings';
import {
  evaluateSimulatorEligibility,
  MAX_WINDOW_SECONDS,
  validateWindowDuration,
  WINDOW_DURATION_PRESETS,
} from '@/lib/simulator';
import {
  AudioEnvelopePreview,
  EligibilitySummaryCard,
  FinalizePlaybackSlotDialog,
  PlaybackControlsPanel,
  Spo2WindowPanel,
} from '@/components/simulator';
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

interface SimulatorSessionWorkspaceProps {
  sessionId: string;
  authSession: AuthSession | null;
}

function SimulatorSessionWorkspace({ sessionId, authSession }: SimulatorSessionWorkspaceProps) {
  const [freezeDialogOpen, setFreezeDialogOpen] = useState(false);

  const detailQuery = useSessionDetailQuery(sessionId, true);
  const eligibility = useMemo(
    () => evaluateSimulatorEligibility(detailQuery.data, authSession),
    [detailQuery.data, authSession],
  );

  const simulator = useSimulatorPlayback(sessionId);

  const [windowDraftState, setWindowDraftState] = useState<{
    anchorWindowS: number;
    value: string;
  } | null>(null);
  const [windowValidationError, setWindowValidationError] = useState<string | null>(null);

  const windowDraft =
    windowDraftState && windowDraftState.anchorWindowS === simulator.windowDurationS
      ? windowDraftState.value
      : String(simulator.windowDurationS);

  const handleWindowFormSubmit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const parsed = validateWindowDuration(windowDraft);
    if (!parsed.valid || parsed.value === null) {
      setWindowValidationError(parsed.error);
      return;
    }
    setWindowValidationError(null);
    setWindowDraftState(null);
    simulator.setWindowDurationS(parsed.value);
  };

  const handleRequestFinalizeSlot = () => {
    simulator.clearControlError();
    setFreezeDialogOpen(true);
  };

  const handleConfirmFreezeSlot = () => {
    void simulator.sendControl({ action: 'finalize' }).then((updated) => {
      if (updated) {
        setFreezeDialogOpen(false);
      }
    });
  };

  const activePlayback = simulator.playbackState;

  return (
    <>
      {detailQuery.isLoading && (
        <LoadingState
          label="Inspecting recording eligibility and stream assets"
          description="Fetching GET /api/v1/sessions/{sessionId} to verify finalization and sensor assets."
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

      {detailQuery.isSuccess && (
        <EligibilitySummaryCard
          session={detailQuery.data}
          eligibility={eligibility}
          playbackState={activePlayback}
          initError={simulator.initError}
          slotGoneError={simulator.slotGoneError}
          isInitializing={simulator.isInitializing}
          onInitialize={(speed) => void simulator.initializeSlot(speed)}
          onRefreshDetail={() => void detailQuery.refetch()}
          isRefreshingDetail={detailQuery.isFetching}
        />
      )}

      {activePlayback !== null && (
        <>
          <PlaybackControlsPanel
            playbackState={activePlayback}
            controlError={simulator.controlError}
            autoPollHalted={simulator.autoPollHalted}
            isControlling={simulator.isControlling}
            isRefreshingState={simulator.isRefreshingState}
            isReadingWindow={simulator.isReadingWindow}
            isReleasing={simulator.isReleasing}
            onControl={(req) => void simulator.sendControl(req)}
            onRefreshState={() => void simulator.refreshState()}
            onRefreshWindow={() => void simulator.readWindow()}
            onResumeAutoPoll={simulator.resumeAutoPoll}
            onRequestFinalizeSlot={handleRequestFinalizeSlot}
            onReleaseSlot={() => void simulator.releaseSlot()}
          />

          <Card as="section" aria-labelledby="window-config-heading">
            <CardHeader>
              <CardTitle id="window-config-heading">Signal Window Parameters</CardTitle>
              <CardDescription>
                Bounded window length (0 &lt; windowS ≤ {MAX_WINDOW_SECONDS} s) and modality
                toggles for <code className="font-mono">/simulator/playbacks/{'{playbackId}'}/window</code>.
              </CardDescription>
            </CardHeader>
            <CardContent className="space-y-4">
              {simulator.windowError && (
                <ErrorState
                  title={simulator.windowError.title}
                  description={simulator.windowError.message}
                  code={simulator.windowError.code}
                  onRetry={() => void simulator.readWindow()}
                  retryLabel="Retry Window Read"
                />
              )}

              <div className="flex flex-wrap items-end justify-between gap-4">
                <form noValidate onSubmit={handleWindowFormSubmit} className="space-y-1.5">
                  <Label htmlFor="window-duration-input">
                    Window Size (seconds, max {MAX_WINDOW_SECONDS} s)
                  </Label>
                  <div className="flex flex-wrap items-center gap-2">
                    <Input
                      id="window-duration-input"
                      type="number"
                      step="any"
                      min={0.1}
                      max={MAX_WINDOW_SECONDS}
                      value={windowDraft}
                      onChange={(e) => {
                        setWindowDraftState({
                          anchorWindowS: simulator.windowDurationS,
                          value: e.target.value,
                        });
                        setWindowValidationError(null);
                      }}
                      invalid={Boolean(windowValidationError)}
                      aria-describedby={windowValidationError ? 'window-duration-error' : undefined}
                      mono
                      className="w-24"
                    />
                    <Button type="submit" variant="outline" size="sm">
                      Apply Window
                    </Button>
                    <div className="flex flex-wrap gap-1">
                      {WINDOW_DURATION_PRESETS.map((preset) => (
                        <Button
                          key={preset}
                          type="button"
                          size="sm"
                          variant={
                            Math.abs(simulator.windowDurationS - preset) < 1e-6
                              ? 'secondary'
                              : 'outline'
                          }
                          onClick={() => {
                            setWindowDraftState(null);
                            setWindowValidationError(null);
                            simulator.setWindowDurationS(preset);
                          }}
                          className="font-mono tabular-nums"
                        >
                          {preset}s
                        </Button>
                      ))}
                    </div>
                  </div>
                  {windowValidationError && (
                    <p id="window-duration-error" role="alert" className="text-xs text-status-danger-fg">
                      {windowValidationError}
                    </p>
                  )}
                </form>

                <fieldset className="space-y-1.5">
                  <legend className="text-xs font-medium text-ink">Requested Window Modalities</legend>
                  <div className="flex flex-wrap items-center gap-3">
                    <label className="flex cursor-pointer items-center gap-2 rounded-md border border-border-control bg-subtle px-3 py-1.5 text-xs text-ink">
                      <input
                        type="checkbox"
                        checked={simulator.modalitySelection.audio}
                        disabled={
                          !activePlayback.hasAudio ||
                          (simulator.modalitySelection.audio && !simulator.modalitySelection.spo2)
                        }
                        onChange={(e) =>
                          simulator.setModalitySelection({
                            ...simulator.modalitySelection,
                            audio: e.target.checked,
                          })
                        }
                        className="size-4 accent-accent"
                      />
                      <span className="font-mono">RAW_AUDIO_WAV</span>
                    </label>
                    <label className="flex cursor-pointer items-center gap-2 rounded-md border border-border-control bg-subtle px-3 py-1.5 text-xs text-ink">
                      <input
                        type="checkbox"
                        checked={simulator.modalitySelection.spo2}
                        disabled={
                          !activePlayback.hasSpo2 ||
                          (simulator.modalitySelection.spo2 && !simulator.modalitySelection.audio)
                        }
                        onChange={(e) =>
                          simulator.setModalitySelection({
                            ...simulator.modalitySelection,
                            spo2: e.target.checked,
                          })
                        }
                        className="size-4 accent-accent"
                      />
                      <span className="font-mono">SPO2_1HZ_CSV</span>
                    </label>
                  </div>
                </fieldset>
              </div>
            </CardContent>
          </Card>

          <div className="grid gap-6 xl:grid-cols-2">
            <AudioEnvelopePreview
              hasAudio={activePlayback.hasAudio}
              wavMeta={activePlayback.wav}
              audioWindow={simulator.windowData?.audio ?? null}
            />
            <Spo2WindowPanel
              hasSpo2={activePlayback.hasSpo2}
              csvMeta={activePlayback.csv}
              spo2Window={simulator.windowData?.spo2 ?? null}
            />
          </div>

          <FinalizePlaybackSlotDialog
            open={freezeDialogOpen}
            onOpenChange={(nextOpen) => {
              if (!nextOpen) {
                simulator.clearControlError();
              }
              setFreezeDialogOpen(nextOpen);
            }}
            playbackId={activePlayback.playbackId}
            positionS={activePlayback.positionS}
            isPending={simulator.isControlling}
            error={simulator.controlError}
            onConfirm={handleConfirmFreezeSlot}
          />
        </>
      )}
    </>
  );
}

export function SimulatorPage() {
  const { session: authSession } = useAuth();
  const [searchParams, setSearchParams] = useSearchParams();
  const urlParam = searchParams.get('sessionId');
  const validUrlId = isValidUuid(urlParam ?? undefined) ? urlParam!.trim() : null;
  const [pinnedSessionId, setPinnedSessionId] = useState<string | null>(null);

  const sessionsQuery = useSessionsQuery(true);
  const allSessions = useMemo<readonly SessionResponse[]>(
    () => sessionsQuery.data ?? [],
    [sessionsQuery.data],
  );

  // Sort owned finalized sessions first for researcher ergonomics.
  const sortedSessions = useMemo(() => {
    const subject = authSession?.subject ?? '';
    return [...allSessions].sort((a, b) => {
      const score = (s: typeof a) =>
        (s.ownerSubject === subject ? 2 : 0) + (s.finalizedAt !== null ? 1 : 0);
      const diff = score(b) - score(a);
      if (diff !== 0) return diff;
      return b.ingestedAt.localeCompare(a.ingestedAt);
    });
  }, [allSessions, authSession?.subject]);

  const validSelectedId = useMemo(() => {
    if (validUrlId !== null) {
      return validUrlId;
    }
    if (
      pinnedSessionId !== null &&
      sortedSessions.some((item) => item.sessionId === pinnedSessionId)
    ) {
      return pinnedSessionId;
    }
    return sortedSessions[0]?.sessionId ?? null;
  }, [pinnedSessionId, sortedSessions, validUrlId]);

  const handleSelectSession = (nextId: string) => {
    const normalized = isValidUuid(nextId) ? nextId : null;
    setPinnedSessionId(normalized);
    if (normalized) {
      setSearchParams({ sessionId: normalized }, { replace: true });
    } else {
      setSearchParams({}, { replace: true });
    }
  };

  return (
    <div className="space-y-6">
      {/* Page Header */}
      <section aria-labelledby="simulator-heading" className="space-y-2">
        <div className="flex flex-wrap items-center gap-2">
          <StatusBadge status="active" label="Protected Route · M1-D3" />
          <Badge variant="info" mono icon={<ShieldCheck className="size-3.5" />}>
            researcher_analyst · Owner Only
          </Badge>
          <Badge variant="neutral" mono>
            POST /api/v1/sessions/{'{sessionId}'}/simulator/playbacks
          </Badge>
        </div>

        <h1
          id="simulator-heading"
          className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl"
        >
          Virtual Recording Simulator
        </h1>
        <p className="max-w-3xl text-sm text-ink-secondary">
          Deterministic retrospective playback over finalized{' '}
          <code className="font-mono text-ink">CONTRACT_A_RETROSPECTIVE</code> sessions through the
          Spring Boot gateway. Playback does not modify stored files or trigger signal quality or
          AI inference runs.
        </p>
      </section>

      {/* Recording Selector */}
      <Card as="section" aria-labelledby="session-selector-heading">
        <CardHeader>
          <div className="flex flex-wrap items-start justify-between gap-3">
            <div>
              <CardTitle id="session-selector-heading">Select Recording Session</CardTitle>
              <CardDescription>
                Choose a finalized recording session owned by your researcher identity (
                <code className="font-mono text-ink">{authSession?.subject ?? 'unknown'}</code>).
              </CardDescription>
            </div>
            <Button
              variant="outline"
              size="sm"
              loading={sessionsQuery.isFetching}
              onClick={() => void sessionsQuery.refetch()}
              leftIcon={<RefreshCw className="size-3.5" />}
            >
              Refresh Sessions
            </Button>
          </div>
        </CardHeader>
        <CardContent className="space-y-3">
          {sessionsQuery.isLoading && <LoadingState label="Loading recording sessions" />}

          {sessionsQuery.isError && (
            <ErrorState
              title={sessionsQuery.error.title}
              description={sessionsQuery.error.message}
              code={sessionsQuery.error.code}
              onRetry={() => void sessionsQuery.refetch()}
            />
          )}

          {sessionsQuery.isSuccess && sortedSessions.length === 0 && (
            <EmptyState
              icon={<PlaySquare className="size-5" />}
              title="No Recording Sessions Available"
              description="Register a session, upload RAW_AUDIO_WAV or SPO2_1HZ_CSV, and finalize it in Recordings before starting simulator playback."
              action={
                <Button asChild variant="primary" size="sm">
                  <Link to="/recordings">Go to Recordings</Link>
                </Button>
              }
            />
          )}

          {sessionsQuery.isSuccess && sortedSessions.length > 0 && (
            <div className="grid gap-3 sm:grid-cols-[minmax(0,1fr)_auto] sm:items-end">
              <div className="space-y-1.5">
                <Label htmlFor="simulator-session-select">Recording Session</Label>
                <select
                  id="simulator-session-select"
                  value={validSelectedId ?? ''}
                  onChange={(e) => handleSelectSession(e.target.value)}
                  className="h-9 w-full rounded-md border border-border-control bg-panel px-3 text-sm text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                >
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
              {validSelectedId && (
                <Button asChild variant="outline" size="sm">
                  <Link to={`/recordings/${validSelectedId}`}>Open Session Detail</Link>
                </Button>
              )}
            </div>
          )}
        </CardContent>
      </Card>

      {/* Session Workspace keyed by validSelectedId guarantees clean slot teardown on A -> B -> A switches */}
      {validSelectedId !== null && (
        <SimulatorSessionWorkspace
          key={validSelectedId}
          sessionId={validSelectedId}
          authSession={authSession}
        />
      )}

      {/* Boundary Footer */}
      <div className="flex items-start gap-2 rounded-md border border-border bg-subtle px-4 py-3 text-xs text-ink-muted">
        <Info className="mt-0.5 size-4 shrink-0 text-accent" aria-hidden="true" />
        <p>
          All simulator commands proxy exclusively through relative{' '}
          <code className="font-mono">/api/v1/sessions/{'{sessionId}'}/simulator/*</code> routes on
          Spring Boot. Browser sessions hold zero internal service tokens and cannot inspect{' '}
          <code className="font-mono">HR_1HZ_CSV</code> or{' '}
          <code className="font-mono">ANNOTATIONS_JSON</code> streams via simulator windows.
        </p>
      </div>
    </div>
  );
}
