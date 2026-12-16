import type { FormEvent } from 'react';
import { Link } from 'react-router';
import {
  AlertTriangle,
  CheckCircle2,
  Cpu,
  Info,
  Lock,
  ShieldAlert,
  ShieldCheck,
  XCircle,
} from 'lucide-react';
import type {
  CalibrationStatus,
  ModelVersionResponse,
  OperatingRegime,
  QcRuleProfile,
  SessionResponse,
} from '@/types/api';
import { ApiClientError } from '@/lib/api';
import { formatDurationSeconds } from '@/lib/recordings';
import { isInferenceDisabledOrUnconfiguredError, QC_RULE_PROFILES } from '@/lib/quality';
import {
  CALIBRATION_MODES,
  OPERATING_REGIMES,
  type InferenceEligibilityResult,
} from '@/lib/inference';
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

export interface InferenceLaunchPanelProps {
  session: SessionResponse;
  eligibility: InferenceEligibilityResult;
  allModels: readonly ModelVersionResponse[];
  selectedModelTag: string;
  onModelTagChange: (tag: string) => void;
  operatingRegime: OperatingRegime;
  onOperatingRegimeChange: (regime: OperatingRegime) => void;
  calibrationMode: CalibrationStatus;
  onCalibrationModeChange: (mode: CalibrationStatus) => void;
  qcRuleProfile: QcRuleProfile;
  onQcRuleProfileChange: (profile: QcRuleProfile) => void;
  applyQualitySafetyRules: boolean;
  onApplyQualitySafetyRulesChange: (apply: boolean) => void;
  isEnqueueing: boolean;
  enqueueError: Error | null;
  onRequestConfirm: () => void;
}

export function InferenceLaunchPanel({
  session,
  eligibility,
  allModels,
  selectedModelTag,
  onModelTagChange,
  operatingRegime,
  onOperatingRegimeChange,
  calibrationMode,
  onCalibrationModeChange,
  qcRuleProfile,
  onQcRuleProfileChange,
  applyQualitySafetyRules,
  onApplyQualitySafetyRulesChange,
  isEnqueueing,
  enqueueError,
  onRequestConfirm,
}: InferenceLaunchPanelProps) {
  const apiError = enqueueError instanceof ApiClientError ? enqueueError : null;
  const isDisabledError = isInferenceDisabledOrUnconfiguredError(apiError);

  const selectedModel =
    eligibility.activeModels.find((m) => m.modelTag === selectedModelTag) ??
    eligibility.activeModels[0] ??
    null;

  const handleSubmit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!eligibility.canInitiateInference || selectedModel === null || isEnqueueing) {
      return;
    }
    onRequestConfirm();
  };

  const activeRegimeMeta =
    OPERATING_REGIMES.find((r) => r.value === operatingRegime) ?? OPERATING_REGIMES[0];
  const activeCalibrationMeta =
    CALIBRATION_MODES.find((c) => c.value === calibrationMode) ?? CALIBRATION_MODES[0];

  return (
    <Card as="section" aria-labelledby="inference-eligibility-heading">
      <CardHeader>
        <div className="flex flex-wrap items-start justify-between gap-3">
          <div className="space-y-1">
            <div className="flex flex-wrap items-center gap-2">
              <ProvenanceBadge cohortOrigin={session.cohortOrigin} />
              <StatusBadge
                status={
                  eligibility.canInitiateInference
                    ? 'active'
                    : eligibility.activeRun
                      ? 'planned'
                      : 'error'
                }
                label={
                  eligibility.canInitiateInference
                    ? 'Ready for Inference Dispatch'
                    : eligibility.activeRun
                      ? `Run Active (${eligibility.activeRun.jobStatus})`
                      : 'Inference Blocked'
                }
              />
              <Badge variant="neutral" mono>
                {session.lifecycleStatus}
              </Badge>
            </div>
            <CardTitle id="inference-eligibility-heading" className="pt-1">
              Inference Eligibility, Model Provenance &amp; Dispatch
            </CardTitle>
            <CardDescription>
              Session <code className="font-mono text-ink">{session.patientPseudonym}</code> (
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
              Read-only view: run history and prediction details are readable for this session,
              while dispatching <code className="font-mono">POST /runs</code> requires{' '}
              <code className="font-mono">researcher_analyst</code> role and owner{' '}
              <code className="font-mono">{session.ownerSubject}</code>.
            </span>
          </div>
        )}

        {/* Prerequisite Checklist */}
        <ul className="grid gap-2 sm:grid-cols-2" aria-label="Inference eligibility checklist">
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

        {/* Contextual Navigation Helpers for Blocked Prerequisites */}
        {!eligibility.canInitiateInference && eligibility.canModify && !eligibility.activeRun && (
          <div className="flex flex-wrap items-center justify-between gap-3 rounded-md border border-status-warning-border bg-status-warning-bg px-3.5 py-3 text-xs text-status-warning-fg">
            <div className="flex items-start gap-2">
              <AlertTriangle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
              <span>{eligibility.blockingReason}</span>
            </div>
            <div className="flex flex-wrap gap-2">
              {eligibility.latestQc === null && (
                <Button asChild variant="outline" size="sm">
                  <Link to={`/signal-quality?sessionId=${encodeURIComponent(session.sessionId)}`}>
                    <ShieldCheck className="size-3.5" aria-hidden="true" />
                    <span>Run / Inspect Signal Quality</span>
                  </Link>
                </Button>
              )}
              <Button asChild variant="outline" size="sm">
                <Link to={`/recordings/${encodeURIComponent(session.sessionId)}`}>
                  <Lock className="size-3.5" aria-hidden="true" />
                  <span>Open Recording Detail</span>
                </Link>
              </Button>
            </div>
          </div>
        )}

        {/* Feature-flag disabled or unconfigured credential response */}
        {isDisabledError && apiError && (
          <div
            role="status"
            className="flex items-start gap-2.5 rounded-md border border-status-warning-border bg-status-warning-bg px-3.5 py-3 text-xs text-status-warning-fg"
          >
            <ShieldAlert className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <div className="space-y-1">
              <div className="flex flex-wrap items-center gap-2">
                <span className="font-semibold">
                  Runtime AI Inference Disabled or Unconfigured on Backend
                </span>
                <Badge variant="warning" mono>
                  {apiError.code}
                </Badge>
              </div>
              <p>
                {apiError.message} Backend execution stays governed by{' '}
                <code className="font-mono">SOMNISENSE_INFERENCE_ENABLED</code> (default{' '}
                <code className="font-mono">false</code>) and active model registry state; the
                browser cannot override this flag. Persisted run results remain accessible below.
              </p>
            </div>
          </div>
        )}

        {apiError && !isDisabledError && (
          <ErrorState
            title={apiError.title}
            description={apiError.message}
            code={apiError.code}
          />
        )}

        {!apiError && enqueueError && (
          <ErrorState
            title="Inference Dispatch Failed"
            description="An unexpected error occurred while requesting AI inference execution."
            code="RUN_DISPATCH_ERROR"
          />
        )}

        {/* Active Registered Model Registry Summary */}
        <div className="rounded-md border border-border bg-subtle p-3.5 text-xs">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <span className="font-semibold text-ink">
              Registered Runtime Models (<code className="font-mono">GET /api/v1/models</code>)
            </span>
            <Badge variant={eligibility.activeModels.length > 0 ? 'success' : 'warning'} mono>
              {eligibility.activeModels.length} active / {allModels.length} total
            </Badge>
          </div>
          {allModels.length === 0 ? (
            <p className="mt-1.5 text-ink-muted">No model versions returned by backend registry.</p>
          ) : (
            <ul className="mt-2 space-y-1.5">
              {allModels.map((m) => (
                <li
                  key={m.modelVersionId}
                  className="flex flex-wrap items-center justify-between gap-2 rounded border border-border bg-panel px-2.5 py-1.5 font-mono"
                >
                  <div className="space-y-0.5">
                    <span className="font-semibold text-ink">{m.modelTag}</span>{' '}
                    <span className="text-[11px] text-ink-muted">
                      ({m.architecture} · calibration={m.calibrationKind})
                    </span>
                    <div className="text-[11px] text-ink-muted">
                      Bundle SHA-256: {m.bundleSha256.slice(0, 16)}…
                      {m.calibratorSha256
                        ? ` · Calibrator SHA-256: ${m.calibratorSha256.slice(0, 16)}…`
                        : ''}
                    </div>
                  </div>
                  <Badge variant={m.activeForResearch ? 'success' : 'neutral'}>
                    {m.activeForResearch ? 'Active for Research' : 'Inactive'}
                  </Badge>
                </li>
              ))}
            </ul>
          )}
        </div>

        {/* Explicit Inference Parameters & Confirmation Trigger */}
        {eligibility.canModify && (
          <form
            noValidate
            onSubmit={handleSubmit}
            className="space-y-4 rounded-md border border-border bg-panel p-4"
          >
            <div className="grid gap-4 sm:grid-cols-2">
              <div className="space-y-1.5">
                <Label htmlFor="inference-model-select">Active Qualified Model Tag</Label>
                <select
                  id="inference-model-select"
                  value={selectedModel?.modelTag ?? ''}
                  disabled={eligibility.activeModels.length === 0 || isEnqueueing}
                  onChange={(e) => onModelTagChange(e.target.value)}
                  className="h-9 w-full rounded-md border border-border-control bg-panel px-3 font-mono text-xs text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus disabled:opacity-60"
                >
                  {eligibility.activeModels.map((m) => (
                    <option key={m.modelVersionId} value={m.modelTag}>
                      {m.modelTag}
                    </option>
                  ))}
                </select>
              </div>

              <div className="space-y-1.5">
                <Label htmlFor="inference-regime-select">
                  Operating Regime (4-Fold Inner-CV Estimate)
                </Label>
                <select
                  id="inference-regime-select"
                  value={operatingRegime}
                  disabled={isEnqueueing}
                  onChange={(e) => onOperatingRegimeChange(e.target.value as OperatingRegime)}
                  className="h-9 w-full rounded-md border border-border-control bg-panel px-3 text-xs text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus disabled:opacity-60"
                >
                  {OPERATING_REGIMES.map((opt) => (
                    <option key={opt.value} value={opt.value}>
                      {opt.label}
                    </option>
                  ))}
                </select>
                <p className="text-[11px] text-ink-muted">{activeRegimeMeta.innerCvSummary}</p>
              </div>

              <div className="space-y-1.5">
                <Label htmlFor="inference-calibration-select">Calibration Mode</Label>
                <select
                  id="inference-calibration-select"
                  value={calibrationMode}
                  disabled={isEnqueueing}
                  onChange={(e) => onCalibrationModeChange(e.target.value as CalibrationStatus)}
                  className="h-9 w-full rounded-md border border-border-control bg-panel px-3 text-xs text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus disabled:opacity-60"
                >
                  {CALIBRATION_MODES.map((opt) => (
                    <option key={opt.value} value={opt.value}>
                      {opt.label}
                    </option>
                  ))}
                </select>
                <p className="text-[11px] text-ink-muted">{activeCalibrationMeta.description}</p>
              </div>

              <div className="space-y-1.5">
                <Label htmlFor="inference-qc-profile-select">QC Rule Profile for Gating</Label>
                <select
                  id="inference-qc-profile-select"
                  value={qcRuleProfile}
                  disabled={isEnqueueing || !applyQualitySafetyRules}
                  onChange={(e) => onQcRuleProfileChange(e.target.value as QcRuleProfile)}
                  className="h-9 w-full rounded-md border border-border-control bg-panel px-3 text-xs text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus disabled:opacity-60"
                >
                  {QC_RULE_PROFILES.map((opt) => (
                    <option key={opt.value} value={opt.value}>
                      {opt.label}
                    </option>
                  ))}
                </select>
              </div>
            </div>

            <div className="flex flex-wrap items-center justify-between gap-3 pt-1">
              <label className="flex cursor-pointer items-center gap-2 text-xs text-ink-secondary">
                <input
                  type="checkbox"
                  checked={applyQualitySafetyRules}
                  disabled={isEnqueueing}
                  onChange={(e) => onApplyQualitySafetyRulesChange(e.target.checked)}
                  className="size-4 accent-accent"
                />
                <span>
                  Apply <code className="font-mono text-ink">{qcRuleProfile}</code> causal audio
                  safety rules (hard rail-clipping &lt; 0.01 remains enforced by runtime regardless)
                </span>
              </label>

              <Button
                type="submit"
                variant="primary"
                size="md"
                loading={isEnqueueing}
                disabled={!eligibility.canInitiateInference || selectedModel === null || isEnqueueing}
                leftIcon={<Cpu className="size-4" />}
              >
                Review &amp; Initiate AI Inference
              </Button>
            </div>

            {calibrationMode === 'UNCALIBRATED_RAW' && (
              <p className="rounded border border-status-warning-border bg-status-warning-bg px-3 py-2 text-xs text-status-warning-fg">
                <strong>Uncalibrated Ablation Warning:</strong> Inner-CV false-alarm hysteresis
                thresholds were selected for calibrated scores and do not transfer to{' '}
                <code className="font-mono">UNCALIBRATED_RAW</code> outputs.
              </p>
            )}
          </form>
        )}
      </CardContent>
    </Card>
  );
}
