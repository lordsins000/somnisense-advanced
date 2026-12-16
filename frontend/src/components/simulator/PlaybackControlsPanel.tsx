import { useState, type FormEvent } from 'react';
import {
  AlertTriangle,
  FastForward,
  Lock,
  Pause,
  Play,
  RefreshCw,
  Rewind,
  Square,
  Trash2,
} from 'lucide-react';
import type { ControlPlaybackRequest, PlaybackStateResponse } from '@/types/api';
import { ApiClientError } from '@/lib/api';
import {
  formatPlaybackTimestamp,
  isActionAllowedInState,
  isEndOfRecordingReached,
  MAX_PLAYBACK_SPEED,
  MIN_PLAYBACK_SPEED,
  PLAYBACK_SPEED_PRESETS,
  validatePlaybackSpeed,
  validateSeekTarget,
} from '@/lib/simulator';
import {
  Badge,
  Button,
  Card,
  CardContent,
  CardDescription,
  CardHeader,
  CardTitle,
  ErrorState,
  Input,
  Label,
  Separator,
  StatusBadge,
} from '@/components/ui';

export interface PlaybackControlsPanelProps {
  playbackState: PlaybackStateResponse;
  controlError: ApiClientError | null;
  autoPollHalted: boolean;
  isControlling: boolean;
  isRefreshingState: boolean;
  isReadingWindow: boolean;
  isReleasing: boolean;
  onControl: (request: ControlPlaybackRequest) => void;
  onRefreshState: () => void;
  onRefreshWindow: () => void;
  onResumeAutoPoll: () => void;
  onRequestFinalizeSlot: () => void;
  onReleaseSlot: () => void;
}

const STATE_BADGE_VARIANT: Record<
  PlaybackStateResponse['state'],
  'neutral' | 'info' | 'success' | 'warning' | 'danger'
> = {
  READY: 'info',
  PLAYING: 'success',
  PAUSED: 'warning',
  STOPPED: 'neutral',
  FINALIZED: 'danger',
};

export function PlaybackControlsPanel({
  playbackState,
  controlError,
  autoPollHalted,
  isControlling,
  isRefreshingState,
  isReadingWindow,
  isReleasing,
  onControl,
  onRefreshState,
  onRefreshWindow,
  onResumeAutoPoll,
  onRequestFinalizeSlot,
  onReleaseSlot,
}: PlaybackControlsPanelProps) {
  const [seekDraftState, setSeekDraftState] = useState<{
    playbackId: string;
    value: string;
  } | null>(null);
  const [scrubValue, setScrubValue] = useState<{
    playbackId: string;
    value: number;
  } | null>(null);
  const [seekError, setSeekError] = useState<string | null>(null);

  const [speedDraftState, setSpeedDraftState] = useState<{
    playbackId: string;
    value: string;
  } | null>(null);
  const [speedError, setSpeedError] = useState<string | null>(null);

  const { playbackId, state, positionS, durationS, speed } = playbackState;

  const seekDraft =
    seekDraftState && seekDraftState.playbackId === playbackId
      ? seekDraftState.value
      : positionS.toFixed(1);
  const activeScrub =
    scrubValue && scrubValue.playbackId === playbackId ? scrubValue.value : null;
  const speedDraft =
    speedDraftState && speedDraftState.playbackId === playbackId
      ? speedDraftState.value
      : String(speed);
  const isFinalized = state === 'FINALIZED';
  const atEndHold = isEndOfRecordingReached(state, positionS, durationS);

  const canPlay = isActionAllowedInState(state, 'play') && !atEndHold;
  const canResume = isActionAllowedInState(state, 'resume') && !atEndHold;
  const canPause = isActionAllowedInState(state, 'pause');
  const canStop = isActionAllowedInState(state, 'stop');
  const canSeek = isActionAllowedInState(state, 'seek');
  const canSetSpeed = isActionAllowedInState(state, 'set_speed');
  const canFinalize = isActionAllowedInState(state, 'finalize');

  const controlsLocked = isControlling || isReleasing || isFinalized;
  const displayedScrubberS = activeScrub ?? positionS;
  const progressPct =
    durationS > 0 ? Math.min(100, Math.max(0, (displayedScrubberS / durationS) * 100)) : 0;

  const handleSeekSubmit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const parsed = validateSeekTarget(seekDraft, durationS);
    if (!parsed.valid || parsed.value === null) {
      setSeekError(parsed.error);
      return;
    }
    setSeekError(null);
    setSeekDraftState(null);
    onControl({ action: 'seek', targetS: parsed.value });
  };

  const handleStepSeek = (deltaS: number) => {
    const clamped = Math.min(durationS, Math.max(0, Number((positionS + deltaS).toFixed(3))));
    setSeekError(null);
    setSeekDraftState(null);
    onControl({ action: 'seek', targetS: clamped });
  };

  const handleSpeedSubmit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const parsed = validatePlaybackSpeed(speedDraft);
    if (!parsed.valid || parsed.value === null) {
      setSpeedError(parsed.error);
      return;
    }
    setSpeedError(null);
    setSpeedDraftState(null);
    onControl({ action: 'set_speed', speed: parsed.value });
  };

  const handlePrimaryTransport = () => {
    if (state === 'PLAYING') {
      onControl({ action: 'pause' });
      return;
    }
    if (state === 'PAUSED') {
      onControl({ action: 'resume' });
      return;
    }
    onControl({ action: 'play' });
  };

  const primaryDisabled =
    isControlling ||
    isReleasing ||
    isFinalized ||
    (state === 'PLAYING' ? !canPause : state === 'PAUSED' ? !canResume : !canPlay);

  return (
    <Card as="section" aria-labelledby="playback-controls-heading">
      <CardHeader>
        <div className="flex flex-wrap items-start justify-between gap-3">
          <div className="space-y-1">
            <div className="flex flex-wrap items-center gap-2">
              <StatusBadge
                status={state === 'PLAYING' ? 'active' : isFinalized ? 'error' : 'planned'}
                label={state}
              />
              <Badge variant={STATE_BADGE_VARIANT[state]} mono>
                {speed}x speed
              </Badge>
              <Badge variant="info" mono>
                {playbackState.provenanceLabel}
              </Badge>
            </div>
            <CardTitle id="playback-controls-heading" className="pt-1">
              Virtual Playback Transport
            </CardTitle>
            <CardDescription className="font-mono text-xs tabular-nums">
              Slot UUID: {playbackState.playbackId}
            </CardDescription>
          </div>

          <div className="flex flex-wrap items-center gap-2">
            <Button
              variant="outline"
              size="sm"
              loading={isRefreshingState}
              disabled={isReleasing}
              onClick={onRefreshState}
              leftIcon={<RefreshCw className="size-3.5" />}
            >
              Refresh State
            </Button>
            <Button
              variant="outline"
              size="sm"
              loading={isReadingWindow}
              disabled={isReleasing}
              onClick={onRefreshWindow}
            >
              Refresh Window
            </Button>
            <Button
              variant="danger"
              size="sm"
              loading={isReleasing}
              onClick={onReleaseSlot}
              leftIcon={<Trash2 className="size-3.5" />}
            >
              Release Slot
            </Button>
          </div>
        </div>
      </CardHeader>

      <CardContent className="space-y-4">
        {controlError && (
          <ErrorState
            title={controlError.title}
            description={controlError.message}
            code={controlError.code}
          />
        )}

        {autoPollHalted && state === 'PLAYING' && (
          <div
            role="status"
            className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-status-warning-border bg-status-warning-bg px-3.5 py-2.5 text-xs text-status-warning-fg"
          >
            <span>
              Live window polling paused after a gateway/network error to avoid flooding.
            </span>
            <Button variant="outline" size="sm" onClick={onResumeAutoPoll}>
              Resume Window Polling
            </Button>
          </div>
        )}

        {atEndHold && (
          <div
            role="status"
            aria-live="polite"
            className="flex items-start gap-2 rounded-md border border-status-warning-border bg-status-warning-bg px-3.5 py-2.5 text-xs text-status-warning-fg"
          >
            <AlertTriangle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <span>
              End of recording reached (<strong>{state}</strong> at{' '}
              <code className="font-mono tabular-nums">
                {formatPlaybackTimestamp(durationS)}
              </code>
              ). Seek earlier{canStop ? ' or press Stop to rewind to 00:00.0' : ''} before{' '}
              {state === 'PAUSED' ? 'resuming' : 'playing'}.
            </span>
          </div>
        )}

        {isFinalized && (
          <div
            role="status"
            className="flex items-start gap-2 rounded-md border border-status-danger-border bg-status-danger-bg px-3.5 py-2.5 text-xs text-status-danger-fg"
          >
            <Lock className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <span>
              This playback instance is <strong>FINALIZED</strong> (terminal). Transport, seek,
              and speed commands are disabled; release the slot to initialize a fresh instance.
            </span>
          </div>
        )}

        {/* Position Progress & Scrubber */}
        <div className="space-y-2 rounded-md border border-border bg-subtle p-3.5">
          <div className="flex flex-wrap items-baseline justify-between gap-2">
            <div className="font-mono text-lg font-semibold text-ink tabular-nums">
              {formatPlaybackTimestamp(displayedScrubberS)}{' '}
              <span className="text-xs font-normal text-ink-muted">
                ({displayedScrubberS.toFixed(2)} s)
              </span>
            </div>
            <div className="font-mono text-xs text-ink-secondary tabular-nums">
              Duration {formatPlaybackTimestamp(durationS)} ({durationS.toFixed(2)} s) ·{' '}
              {progressPct.toFixed(1)}%
            </div>
          </div>

          <Label htmlFor="playback-scrubber" className="sr-only">
            Seek virtual playback position in seconds
          </Label>
          <input
            id="playback-scrubber"
            type="range"
            min={0}
            max={durationS > 0 ? durationS : 0}
            step="any"
            value={displayedScrubberS}
            disabled={!canSeek || controlsLocked || durationS <= 0}
            onChange={(e) => setScrubValue({ playbackId, value: Number(e.target.value) })}
            onMouseUp={() => {
              if (activeScrub !== null) {
                setSeekDraftState(null);
                onControl({ action: 'seek', targetS: activeScrub });
                setScrubValue(null);
              }
            }}
            onKeyUp={() => {
              if (activeScrub !== null) {
                setSeekDraftState(null);
                onControl({ action: 'seek', targetS: activeScrub });
                setScrubValue(null);
              }
            }}
            onTouchEnd={() => {
              if (activeScrub !== null) {
                setSeekDraftState(null);
                onControl({ action: 'seek', targetS: activeScrub });
                setScrubValue(null);
              }
            }}
            onBlur={() => {
              if (activeScrub !== null && Math.abs(activeScrub - positionS) > 1e-6) {
                setSeekDraftState(null);
                onControl({ action: 'seek', targetS: activeScrub });
                setScrubValue(null);
              }
            }}
            className="h-2 w-full cursor-pointer accent-accent disabled:cursor-not-allowed disabled:opacity-50"
          />

          <div className="flex flex-wrap items-center justify-between gap-3 pt-1">
            {/* Primary Lifecycle Actions */}
            <div className="flex flex-wrap items-center gap-2">
              <Button
                variant="primary"
                size="md"
                loading={isControlling}
                disabled={primaryDisabled}
                onClick={handlePrimaryTransport}
                leftIcon={
                  state === 'PLAYING' ? (
                    <Pause className="size-4" />
                  ) : (
                    <Play className="size-4" />
                  )
                }
              >
                {state === 'PLAYING' ? 'Pause' : state === 'PAUSED' ? 'Resume' : 'Play'}
              </Button>

              <Button
                variant="secondary"
                size="md"
                disabled={!canStop || isControlling || isReleasing}
                onClick={() => onControl({ action: 'stop' })}
                leftIcon={<Square className="size-3.5" />}
              >
                Stop (Rewind 0s)
              </Button>

              <Button
                variant="outline"
                size="sm"
                disabled={!canSeek || controlsLocked}
                onClick={() => handleStepSeek(-30)}
                leftIcon={<Rewind className="size-3.5" />}
              >
                -30s
              </Button>
              <Button
                variant="outline"
                size="sm"
                disabled={!canSeek || controlsLocked}
                onClick={() => handleStepSeek(-10)}
              >
                -10s
              </Button>
              <Button
                variant="outline"
                size="sm"
                disabled={!canSeek || controlsLocked}
                onClick={() => handleStepSeek(10)}
              >
                +10s
              </Button>
              <Button
                variant="outline"
                size="sm"
                disabled={!canSeek || controlsLocked}
                onClick={() => handleStepSeek(30)}
                rightIcon={<FastForward className="size-3.5" />}
              >
                +30s
              </Button>
            </div>

            {canFinalize && (
              <Button
                variant="outline"
                size="sm"
                disabled={controlsLocked}
                onClick={onRequestFinalizeSlot}
                leftIcon={<Lock className="size-3.5" />}
              >
                Freeze Playback Slot
              </Button>
            )}
          </div>
        </div>

        {/* Exact Seek & Speed Forms */}
        <div className="grid gap-4 lg:grid-cols-2">
          <form
            noValidate
            onSubmit={handleSeekSubmit}
            className="space-y-2 rounded-md border border-border bg-panel p-3.5"
          >
            <Label htmlFor="seek-target-input">
              Exact Seek Position (0–{durationS.toFixed(2)} s)
            </Label>
            <div className="flex items-center gap-2">
              <Input
                id="seek-target-input"
                type="number"
                step="any"
                min={0}
                max={durationS}
                disabled={!canSeek || controlsLocked}
                value={seekDraft}
                onChange={(e) => {
                  setSeekDraftState({ playbackId, value: e.target.value });
                  setSeekError(null);
                }}
                invalid={Boolean(seekError)}
                aria-describedby={seekError ? 'seek-target-error' : undefined}
                mono
              />
              <Button
                type="submit"
                variant="outline"
                size="sm"
                disabled={!canSeek || controlsLocked}
              >
                Seek
              </Button>
            </div>
            {seekError && (
              <p id="seek-target-error" role="alert" className="text-xs text-status-danger-fg">
                {seekError}
              </p>
            )}
          </form>

          <form
            noValidate
            onSubmit={handleSpeedSubmit}
            className="space-y-2 rounded-md border border-border bg-panel p-3.5"
          >
            <Label htmlFor="playback-speed-input">
              Playback Speed ({MIN_PLAYBACK_SPEED}–{MAX_PLAYBACK_SPEED}x)
            </Label>
            <div className="flex flex-wrap items-center gap-2">
              <Input
                id="playback-speed-input"
                type="number"
                step="any"
                min={MIN_PLAYBACK_SPEED}
                max={MAX_PLAYBACK_SPEED}
                disabled={!canSetSpeed || controlsLocked}
                value={speedDraft}
                onChange={(e) => {
                  setSpeedDraftState({ playbackId, value: e.target.value });
                  setSpeedError(null);
                }}
                invalid={Boolean(speedError)}
                aria-describedby={speedError ? 'playback-speed-error' : undefined}
                mono
                className="w-24"
              />
              <Button
                type="submit"
                variant="outline"
                size="sm"
                disabled={!canSetSpeed || controlsLocked}
              >
                Apply Speed
              </Button>
              <div className="flex flex-wrap gap-1">
                {PLAYBACK_SPEED_PRESETS.map((preset) => (
                  <Button
                    key={preset}
                    type="button"
                    size="sm"
                    variant={Math.abs(speed - preset) < 1e-6 ? 'secondary' : 'outline'}
                    disabled={!canSetSpeed || controlsLocked}
                    onClick={() => {
                      setSpeedDraftState(null);
                      setSpeedError(null);
                      onControl({ action: 'set_speed', speed: preset });
                    }}
                    className="px-2 font-mono text-[11px] tabular-nums"
                  >
                    {preset}x
                  </Button>
                ))}
              </div>
            </div>
            {speedError && (
              <p id="playback-speed-error" role="alert" className="text-xs text-status-danger-fg">
                {speedError}
              </p>
            )}
          </form>
        </div>

        <Separator />

        <div className="space-y-1 text-xs text-ink-muted">
          <p>
            <strong className="text-ink-secondary">Volatile Slot Notice:</strong>{' '}
            {playbackState.volatileInstanceNotice}
          </p>
          <p>
            <strong className="text-ink-secondary">Research Boundary:</strong>{' '}
            {playbackState.researchDisclaimer}
          </p>
        </div>
      </CardContent>
    </Card>
  );
}
