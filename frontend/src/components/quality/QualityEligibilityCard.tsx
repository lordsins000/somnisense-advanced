import type { FormEvent } from 'react';
import { Link } from 'react-router';
import { AlertTriangle, CheckCircle2, Info, Lock, ShieldAlert, ShieldCheck, XCircle } from 'lucide-react';
import type { QcRuleProfile, SessionResponse } from '@/types/api';
import { ApiClientError } from '@/lib/api';
import { formatDurationSeconds } from '@/lib/recordings';
import {
  isInferenceDisabledOrUnconfiguredError,
  QC_RULE_PROFILES,
  type QualityEligibilityResult,
} from '@/lib/quality';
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
  Label,
  StatusBadge,
} from '@/components/ui';

export interface QualityEligibilityCardProps {
  session: SessionResponse;
  eligibility: QualityEligibilityResult;
  selectedProfile: QcRuleProfile;
  onProfileChange: (profile: QcRuleProfile) => void;
  isRunning: boolean;
  runError: Error | null;
  onRunQualityCheck: () => void;
  onCancelQualityCheck: () => void;
}

export function QualityEligibilityCard({
  session,
  eligibility,
  selectedProfile,
  onProfileChange,
  isRunning,
  runError,
  onRunQualityCheck,
  onCancelQualityCheck,
}: QualityEligibilityCardProps) {
  const apiError = runError instanceof ApiClientError ? runError : null;
  const isDisabledError = isInferenceDisabledOrUnconfiguredError(apiError);
  const isAbortedError = apiError?.kind === 'aborted';

  const handleSubmit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!eligibility.canRunQualityCheck || isRunning) {
      return;
    }
    onRunQualityCheck();
  };

  const activeProfileOption =
    QC_RULE_PROFILES.find((opt) => opt.value === selectedProfile) ?? QC_RULE_PROFILES[0];

  return (
    <Card as="section" aria-labelledby="qc-eligibility-heading">
      <CardHeader>
        <div className="flex flex-wrap items-start justify-between gap-3">
          <div className="space-y-1">
            <div className="flex flex-wrap items-center gap-2">
              <ProvenanceBadge cohortOrigin={session.cohortOrigin} />
              <StatusBadge
                status={eligibility.sessionEligible ? 'active' : 'error'}
                label={eligibility.sessionEligible ? 'Session QC Eligible' : 'QC Prerequisites Blocked'}
              />
              <Badge variant="neutral" mono>
                {session.lifecycleStatus}
              </Badge>
            </div>
            <CardTitle id="qc-eligibility-heading" className="pt-1">
              Signal Quality Prerequisites &amp; Audit Trigger
            </CardTitle>
            <CardDescription>
              Recording <code className="font-mono text-ink">{session.patientPseudonym}</code> (
              <code className="font-mono">{session.sessionId}</code>) · Duration{' '}
              <span className="font-mono tabular-nums">
                {formatDurationSeconds(session.durationSeconds)}
              </span>
            </CardDescription>
          </div>
        </div>
      </CardHeader>

      <CardContent className="space-y-4">
        {!eligibility.canModify && (
          <div className="flex items-start gap-2 rounded-md border border-status-info-border bg-status-info-bg px-3.5 py-2.5 text-xs text-status-info-fg">
            <Info className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <span>
              Read-only access: persisted quality assessment history is visible, while running{' '}
              <code className="font-mono">POST /quality-check</code> requires both{' '}
              <code className="font-mono">researcher_analyst</code> role and matching owner (
              <code className="font-mono">{session.ownerSubject}</code>).
            </span>
          </div>
        )}

        <ul className="grid gap-2 sm:grid-cols-2" aria-label="Signal quality prerequisites checklist">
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

        {!eligibility.sessionEligible && (
          <div className="flex flex-wrap items-center justify-between gap-3 rounded-md border border-status-warning-border bg-status-warning-bg px-3.5 py-3 text-xs text-status-warning-fg">
            <div className="flex items-start gap-2">
              <AlertTriangle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
              <span>{eligibility.blockingReason}</span>
            </div>
            <Button asChild variant="outline" size="sm">
              <Link to={`/recordings/${encodeURIComponent(session.sessionId)}`}>
                <Lock className="size-3.5" aria-hidden="true" />
                <span>Inspect / Finalize in Recordings</span>
              </Link>
            </Button>
          </div>
        )}

        {isDisabledError && apiError && (
          <div
            role="status"
            className="flex items-start gap-2.5 rounded-md border border-status-warning-border bg-status-warning-bg px-3.5 py-3 text-xs text-status-warning-fg"
          >
            <ShieldAlert className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <div className="space-y-1">
              <div className="flex flex-wrap items-center gap-2">
                <span className="font-semibold">
                  Backend Quality / Inference Service Disabled or Unconfigured
                </span>
                <Badge variant="warning" mono>
                  {apiError.code}
                </Badge>
              </div>
              <p>
                {apiError.message} Runtime execution is governed server-side via{' '}
                <code className="font-mono">SOMNISENSE_INFERENCE_ENABLED</code> (default{' '}
                <code className="font-mono">false</code>). Historical quality records remain readable
                below.
              </p>
            </div>
          </div>
        )}

        {isAbortedError && (
          <div
            role="status"
            aria-live="polite"
            className="flex items-center gap-2 rounded-md border border-border bg-subtle px-3.5 py-2.5 text-xs text-ink-secondary"
          >
            <Info className="size-4 shrink-0 text-ink-muted" aria-hidden="true" />
            <span>Quality assessment request was cancelled before completion.</span>
          </div>
        )}

        {apiError && !isDisabledError && !isAbortedError && (
          <ErrorState
            title={apiError.title}
            description={apiError.message}
            code={apiError.code}
          />
        )}

        {!apiError && runError && (
          <ErrorState
            title="Quality Assessment Request Failed"
            description="An unexpected error occurred while running retrospective signal quality audit."
            code="QUALITY_CHECK_ERROR"
          />
        )}

        {eligibility.canModify && eligibility.sessionEligible && (
          <form
            noValidate
            onSubmit={handleSubmit}
            className="space-y-3 rounded-md border border-border bg-panel p-4"
          >
            <div className="grid gap-3 sm:grid-cols-[minmax(0,1fr)_auto] sm:items-end">
              <div className="space-y-1.5">
                <Label htmlFor="qc-rule-profile-select">
                  Causal Audio Quality Rule Profile (SQE v1.0.1 / Phase 6B)
                </Label>
                <select
                  id="qc-rule-profile-select"
                  value={selectedProfile}
                  disabled={isRunning}
                  onChange={(e) => onProfileChange(e.target.value as QcRuleProfile)}
                  className="h-9 w-full rounded-md border border-border-control bg-panel px-3 text-sm text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus disabled:opacity-60"
                >
                  {QC_RULE_PROFILES.map((opt) => (
                    <option key={opt.value} value={opt.value}>
                      {opt.label}
                    </option>
                  ))}
                </select>
                <p className="text-xs text-ink-muted">{activeProfileOption.criteriaSummary}</p>
              </div>

              <div className="flex flex-wrap items-center gap-2">
                {isRunning && (
                  <Button type="button" variant="outline" size="md" onClick={onCancelQualityCheck}>
                    Cancel Request
                  </Button>
                )}
                <Button
                  type="submit"
                  variant="primary"
                  size="md"
                  loading={isRunning}
                  disabled={isRunning}
                  leftIcon={<ShieldCheck className="size-4" />}
                >
                  Run Signal Quality Check
                </Button>
              </div>
            </div>

            {isRunning && (
              <p className="text-xs text-ink-secondary" role="status" aria-live="polite">
                Executing synchronous causal quality audit via Spring Boot gateway (up to 150 s
                client timeout for large WAV checksum verification and 4 kHz resampling).
              </p>
            )}
          </form>
        )}
      </CardContent>
    </Card>
  );
}
