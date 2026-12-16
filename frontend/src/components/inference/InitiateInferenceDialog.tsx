import * as Dialog from '@radix-ui/react-dialog';
import { Cpu, ShieldAlert, X } from 'lucide-react';
import type {
  CalibrationStatus,
  ModelVersionResponse,
  OperatingRegime,
  QcRuleProfile,
  QualityAssessmentResponse,
  SessionResponse,
} from '@/types/api';
import { ApiClientError } from '@/lib/api';
import { ProvenanceBadge } from '@/components/recordings';
import { Badge, Button, ErrorState, IconButton, Separator } from '@/components/ui';

export interface InitiateInferenceDialogProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  session: SessionResponse;
  latestQc: QualityAssessmentResponse;
  selectedModel: ModelVersionResponse;
  operatingRegime: OperatingRegime;
  calibrationMode: CalibrationStatus;
  qcRuleProfile: QcRuleProfile;
  applyQualitySafetyRules: boolean;
  canInitiateInference?: boolean;
  isPending: boolean;
  error: Error | null;
  onConfirm: () => void;
}

export function InitiateInferenceDialog({
  open,
  onOpenChange,
  session,
  latestQc,
  selectedModel,
  operatingRegime,
  calibrationMode,
  qcRuleProfile,
  applyQualitySafetyRules,
  canInitiateInference = true,
  isPending,
  error,
  onConfirm,
}: InitiateInferenceDialogProps) {
  const errorInfo =
    error instanceof ApiClientError
      ? { title: error.title, message: error.message, code: error.code }
      : error
        ? {
            title: 'Inference Enqueue Failed',
            message: 'An unexpected error occurred while enqueueing AI inference.',
            code: 'ENQUEUE_RUN_ERROR',
          }
        : null;

  return (
    <Dialog.Root
      open={open}
      onOpenChange={(nextOpen) => {
        if (isPending && !nextOpen) {
          return;
        }
        onOpenChange(nextOpen);
      }}
    >
      <Dialog.Portal>
        <Dialog.Overlay className="fixed inset-0 z-40 bg-ink/40 backdrop-blur-[1px]" />
        <Dialog.Content className="fixed top-1/2 left-1/2 z-50 max-h-[90vh] w-[min(94vw,38rem)] -translate-x-1/2 -translate-y-1/2 overflow-y-auto rounded-lg border border-border bg-panel p-5 text-ink shadow-md focus:outline-none">
          <div className="flex items-start justify-between gap-3">
            <div className="space-y-1">
              <div className="flex flex-wrap items-center gap-2">
                <Badge variant="warning" icon={<ShieldAlert className="size-3.5" />}>
                  Explicit Execution Confirmation
                </Badge>
                <ProvenanceBadge cohortOrigin={session.cohortOrigin} />
              </div>
              <Dialog.Title className="pt-1 text-base font-semibold text-ink">
                Confirm AI Inference Dispatch
              </Dialog.Title>
              <Dialog.Description className="font-mono text-xs text-ink-muted">
                POST /api/v1/sessions/{'{sessionId}'}/runs (202 Accepted · Asynchronous)
              </Dialog.Description>
            </div>
            <Dialog.Close asChild>
              <IconButton
                aria-label="Close inference confirmation"
                icon={<X className="size-4" />}
                disabled={isPending}
              />
            </Dialog.Close>
          </div>

          <Separator className="my-4" />

          <div className="space-y-3 text-xs text-ink-secondary">
            {errorInfo && (
              <ErrorState
                title={errorInfo.title}
                description={errorInfo.message}
                code={errorInfo.code}
              />
            )}

            <dl className="grid gap-2.5 rounded-md border border-border bg-subtle p-3 sm:grid-cols-2">
              <div>
                <dt className="text-ink-muted">Session ID &amp; Pseudonym</dt>
                <dd className="mt-0.5 font-mono text-ink">
                  {session.patientPseudonym} ({session.sessionId.slice(0, 8)}…)
                </dd>
              </div>
              <div>
                <dt className="text-ink-muted">Finalization &amp; Sync Contract</dt>
                <dd className="mt-0.5 font-mono text-ink">
                  Finalized · {session.syncContract}
                </dd>
              </div>
              <div>
                <dt className="text-ink-muted">Authorizing Quality Assessment</dt>
                <dd className="mt-0.5 font-mono text-ink">
                  {latestQc.qcId.slice(0, 8)}… · {latestQc.validAudioPct.toFixed(1)}% audio /{' '}
                  {latestQc.validSpo2Pct.toFixed(1)}% SpO2 / {latestQc.clippedMaskedPct.toFixed(1)}%
                  clipped
                </dd>
              </div>
              <div>
                <dt className="text-ink-muted">Model &amp; Runtime Bundle</dt>
                <dd className="mt-0.5 font-mono text-ink">
                  {selectedModel.modelTag} ({selectedModel.bundleSha256.slice(0, 12)}…)
                </dd>
              </div>
              <div>
                <dt className="text-ink-muted">Operating Regime &amp; Calibration</dt>
                <dd className="mt-0.5 font-mono text-ink">
                  {operatingRegime} · {calibrationMode}
                </dd>
              </div>
              <div>
                <dt className="text-ink-muted">QC Profile &amp; Safety Rules</dt>
                <dd className="mt-0.5 font-mono text-ink">
                  {qcRuleProfile} · {applyQualitySafetyRules ? 'Rules Enabled' : 'Rules Bypassed'}
                </dd>
              </div>
            </dl>

            <ul className="list-disc space-y-1 pl-5">
              <li>
                <strong className="text-ink">Server-side routing:</strong> Enrolled{' '}
                <code className="font-mono">APSAA_V2</code> subjects route strictly to their held-out
                OOF fold; external/synthetic sessions use the 4-fold calibrated probability mean.
              </li>
              <li>
                <strong className="text-ink">Quality-first abstention:</strong> Masked or missing
                intervals are abstained rather than guessed; full abstention reports{' '}
                <code className="font-mono">ABSTAINED_FULL</code>.
              </li>
              <li>
                <strong className="text-ink">Non-clinical prototype:</strong> Output metrics and
                event rates are research artifacts only and not diagnostic AHI scores.
              </li>
            </ul>
          </div>

          <div className="mt-5 flex items-center justify-end gap-2">
            <Dialog.Close asChild>
              <Button variant="outline" disabled={isPending}>
                Cancel
              </Button>
            </Dialog.Close>
            <Button
              variant="primary"
              loading={isPending}
              disabled={isPending || !canInitiateInference}
              onClick={onConfirm}
              leftIcon={<Cpu className="size-4" />}
            >
              Confirm &amp; Enqueue Inference Run
            </Button>
          </div>
        </Dialog.Content>
      </Dialog.Portal>
    </Dialog.Root>
  );
}
