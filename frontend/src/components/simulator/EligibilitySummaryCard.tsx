import { useState, type FormEvent } from 'react';
import { Link } from 'react-router';
import { AlertTriangle, CheckCircle2, Info, Lock, PlaySquare, RefreshCw, XCircle } from 'lucide-react';
import type { PlaybackStateResponse, SessionResponse } from '@/types/api';
import { ApiClientError } from '@/lib/api';
import {
  DEFAULT_PLAYBACK_SPEED,
  MAX_PLAYBACK_SPEED,
  MIN_PLAYBACK_SPEED,
  PLAYBACK_SPEED_PRESETS,
  validatePlaybackSpeed,
  type SimulatorEligibilityResult,
} from '@/lib/simulator';
import { formatDurationSeconds } from '@/lib/recordings';
import { ProvenanceBadge } from '@/components/recordings';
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
  StatusBadge,
} from '@/components/ui';

export interface EligibilitySummaryCardProps {
  session: SessionResponse;
  eligibility: SimulatorEligibilityResult;
  playbackState: PlaybackStateResponse | null;
  initError: ApiClientError | null;
  slotGoneError: ApiClientError | null;
  isInitializing: boolean;
  onInitialize: (speed: number) => void;
  onRefreshDetail: () => void;
  isRefreshingDetail: boolean;
}

export function EligibilitySummaryCard({
  session,
  eligibility,
  playbackState,
  initError,
  slotGoneError,
  isInitializing,
  onInitialize,
  onRefreshDetail,
  isRefreshingDetail,
}: EligibilitySummaryCardProps) {
  const [speedDraft, setSpeedDraft] = useState(String(DEFAULT_PLAYBACK_SPEED));
  const [speedValidationError, setSpeedValidationError] = useState<string | null>(null);

  const handleSubmit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const parsed = validatePlaybackSpeed(speedDraft);
    if (!parsed.valid || parsed.value === null) {
      setSpeedValidationError(parsed.error);
      return;
    }
    setSpeedValidationError(null);
    onInitialize(parsed.value);
  };

  const handleRetryInit = () => {
    const parsed = validatePlaybackSpeed(speedDraft);
    if (!parsed.valid || parsed.value === null) {
      setSpeedValidationError(parsed.error);
      return;
    }
    setSpeedValidationError(null);
    onInitialize(parsed.value);
  };

  return (
    <Card as="section" aria-labelledby="eligibility-heading">
      <CardHeader>
        <div className="flex flex-wrap items-start justify-between gap-3">
          <div className="space-y-1">
            <div className="flex flex-wrap items-center gap-2">
              <ProvenanceBadge cohortOrigin={session.cohortOrigin} />
              <StatusBadge
                status={eligibility.eligible ? 'active' : 'error'}
                label={eligibility.eligible ? 'Simulator Eligible' : 'Playback Blocked'}
              />
              <Badge variant="neutral" mono>
                {session.lifecycleStatus}
              </Badge>
            </div>
            <CardTitle id="eligibility-heading" className="pt-1">
              Session Eligibility &amp; Initialization
            </CardTitle>
            <CardDescription>
              Recording <code className="font-mono text-ink">{session.patientPseudonym}</code> (
              <code className="font-mono">{session.sessionId}</code>) · Duration{' '}
              <span className="font-mono tabular-nums">
                {formatDurationSeconds(session.durationSeconds)}
              </span>
            </CardDescription>
          </div>

          <Button
            variant="outline"
            size="sm"
            loading={isRefreshingDetail}
            onClick={onRefreshDetail}
            leftIcon={<RefreshCw className="size-3.5" />}
          >
            Refresh Metadata
          </Button>
        </div>
      </CardHeader>

      <CardContent className="space-y-4">
        {slotGoneError && (
          <ErrorState
            title="Volatile Playback Slot Expired or Missing"
            description="The internal simulator instance returned HTTP 404 (expired after 1,800 s TTL or cleared on service restart). Initialize a new playback slot below to continue."
            code={slotGoneError.code}
            onRetry={eligibility.eligible ? handleRetryInit : undefined}
            retryLabel="Re-Initialize Slot"
          />
        )}

        {initError && (
          <ErrorState
            title={initError.title}
            description={initError.message}
            code={initError.code}
            onRetry={eligibility.eligible ? handleRetryInit : undefined}
            retryLabel="Retry Initialization"
          />
        )}

        <ul className="grid gap-2 sm:grid-cols-2" aria-label="Simulator eligibility checklist">
          {eligibility.checks.map((check) => (
            <li
              key={check.key}
              className="flex items-start gap-2.5 rounded-md border border-border bg-subtle px-3 py-2 text-xs"
            >
              {check.met ? (
                <CheckCircle2
                  className="mt-0.5 size-4 shrink-0 text-status-success-fg"
                  aria-hidden="true"
                />
              ) : (
                <XCircle
                  className="mt-0.5 size-4 shrink-0 text-status-danger-fg"
                  aria-hidden="true"
                />
              )}
              <div className="min-w-0 space-y-0.5">
                <div className="flex flex-wrap items-center gap-1.5">
                  <span className="font-semibold text-ink">{check.label}</span>
                  <Badge variant={check.met ? 'success' : 'danger'} className="px-1.5 py-0 text-[10px]">
                    {check.met ? 'Met' : 'Blocked'}
                  </Badge>
                </div>
                <p className="text-ink-secondary">{check.detail}</p>
              </div>
            </li>
          ))}
        </ul>

        {eligibility.nonStreamedAssets.length > 0 && (
          <div className="flex items-start gap-2 rounded-md border border-status-info-border bg-status-info-bg px-3.5 py-2.5 text-xs text-status-info-fg">
            <Info className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <span>
              Attached metadata stream(s){' '}
              <code className="font-mono">
                {eligibility.nonStreamedAssets.map((a) => a.streamKind).join(', ')}
              </code>{' '}
              are persisted for recording completeness but are not loaded or streamed by the
              simulator <code className="font-mono">/window</code> endpoint (only{' '}
              <code className="font-mono">RAW_AUDIO_WAV</code> and{' '}
              <code className="font-mono">SPO2_1HZ_CSV</code> are played back).
            </span>
          </div>
        )}

        {!eligibility.eligible && (
          <div className="flex flex-wrap items-center justify-between gap-3 rounded-md border border-status-warning-border bg-status-warning-bg px-3.5 py-3 text-xs text-status-warning-fg">
            <div className="flex items-start gap-2">
              <AlertTriangle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
              <span>{eligibility.blockingReason}</span>
            </div>
            <Button asChild variant="outline" size="sm">
              <Link to={`/recordings/${session.sessionId}`}>
                <Lock className="size-3.5" aria-hidden="true" />
                <span>Inspect / Finalize in Recordings</span>
              </Link>
            </Button>
          </div>
        )}

        {eligibility.eligible && playbackState === null && (
          <form
            noValidate
            onSubmit={handleSubmit}
            className="flex flex-wrap items-end justify-between gap-4 rounded-md border border-border bg-panel p-3.5"
          >
            <div className="space-y-1.5">
              <Label htmlFor="init-speed-input">
                Initial Playback Speed ({MIN_PLAYBACK_SPEED}–{MAX_PLAYBACK_SPEED}x)
              </Label>
              <div className="flex flex-wrap items-center gap-2">
                <Input
                  id="init-speed-input"
                  type="number"
                  step="any"
                  min={MIN_PLAYBACK_SPEED}
                  max={MAX_PLAYBACK_SPEED}
                  value={speedDraft}
                  onChange={(e) => {
                    setSpeedDraft(e.target.value);
                    setSpeedValidationError(null);
                  }}
                  invalid={Boolean(speedValidationError)}
                  aria-describedby={speedValidationError ? 'init-speed-error' : undefined}
                  mono
                  className="w-28"
                />
                <div className="flex flex-wrap gap-1">
                  {PLAYBACK_SPEED_PRESETS.map((preset) => (
                    <Button
                      key={preset}
                      type="button"
                      size="sm"
                      variant={Number(speedDraft) === preset ? 'secondary' : 'outline'}
                      onClick={() => {
                        setSpeedDraft(String(preset));
                        setSpeedValidationError(null);
                      }}
                      className="font-mono tabular-nums"
                    >
                      {preset}x
                    </Button>
                  ))}
                </div>
              </div>
              {speedValidationError && (
                <p id="init-speed-error" role="alert" className="text-xs text-status-danger-fg">
                  {speedValidationError}
                </p>
              )}
            </div>

            <Button
              type="submit"
              variant="primary"
              size="md"
              loading={isInitializing}
              leftIcon={<PlaySquare className="size-4" />}
            >
              Initialize Playback Slot
            </Button>
          </form>
        )}
      </CardContent>
    </Card>
  );
}
