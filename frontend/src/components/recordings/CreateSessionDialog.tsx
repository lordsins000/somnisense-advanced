import { useState, type FormEvent } from 'react';
import * as Dialog from '@radix-ui/react-dialog';
import { FolderPlus, Info, X } from 'lucide-react';
import type { CohortOrigin, CreateSessionRequest, SessionResponse, SyncContract } from '@/types/api';
import { useCreateSessionMutation } from '@/hooks';
import { ApiClientError } from '@/lib/api';
import { useAuth } from '@/lib/auth';
import {
  COHORT_ORIGINS,
  SYNC_CONTRACTS,
  validateCreateSessionDraft,
  type CreateSessionFormDraft,
} from '@/lib/recordings';
import {
  Badge,
  Button,
  ErrorState,
  IconButton,
  Input,
  Label,
  Separator,
} from '@/components/ui';

export interface CreateSessionDialogProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  onCreated: (session: SessionResponse) => void;
}

const INITIAL_DRAFT: CreateSessionFormDraft = {
  patientPseudonym: '',
  cohortOrigin: 'SYNTHETIC_SIM',
  syncContract: 'CONTRACT_A_RETROSPECTIVE',
  durationSeconds: '',
  syncSlope: '',
  syncInterceptS: '',
};

function createSubmitLock() {
  let locked = false;
  return {
    tryAcquire(): boolean {
      if (locked) {
        return false;
      }
      locked = true;
      return true;
    },
    release(): void {
      locked = false;
    },
  };
}

export function CreateSessionDialog({
  open,
  onOpenChange,
  onCreated,
}: CreateSessionDialogProps) {
  const { status: authStatus } = useAuth();
  const mutation = useCreateSessionMutation();
  const [submitLock] = useState(createSubmitLock);
  const [draft, setDraft] = useState<CreateSessionFormDraft>(INITIAL_DRAFT);
  const [submittedOnce, setSubmittedOnce] = useState(false);

  const validation = validateCreateSessionDraft(draft);
  const errorInfo =
    mutation.error instanceof ApiClientError
      ? { title: mutation.error.title, message: mutation.error.message, code: mutation.error.code }
      : mutation.error
        ? {
            title: 'Session Creation Failed',
            message: 'An unexpected error occurred while registering the recording session.',
            code: 'CREATE_SESSION_ERROR',
          }
        : null;

  const updateField = <K extends keyof CreateSessionFormDraft>(
    key: K,
    value: CreateSessionFormDraft[K],
  ) => {
    if (mutation.isError) {
      mutation.reset();
    }
    setDraft((prev) => ({ ...prev, [key]: value }));
  };

  const resetForm = () => {
    setDraft(INITIAL_DRAFT);
    setSubmittedOnce(false);
    mutation.reset();
  };

  const handleSubmit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    setSubmittedOnce(true);

    if (validation.payload === null || mutation.isPending || !submitLock.tryAcquire()) {
      return;
    }

    const payload: CreateSessionRequest = validation.payload;
    void mutation
      .mutateAsync(payload)
      .then((created) => {
        resetForm();
        onOpenChange(false);
        if (authStatus === 'authenticated') {
          onCreated(created);
        }
      })
      .catch(() => {
        // Error surfaced cleanly via mutation.error
      })
      .finally(() => {
        submitLock.release();
      });
  };

  return (
    <Dialog.Root
      open={open}
      onOpenChange={(nextOpen) => {
        if (mutation.isPending && !nextOpen) {
          return;
        }
        if (!nextOpen) {
          resetForm();
        }
        onOpenChange(nextOpen);
      }}
    >
      <Dialog.Portal>
        <Dialog.Overlay className="fixed inset-0 z-40 bg-ink/40 backdrop-blur-[1px]" />
        <Dialog.Content className="fixed top-1/2 left-1/2 z-50 max-h-[90vh] w-[min(94vw,36rem)] -translate-x-1/2 -translate-y-1/2 overflow-y-auto rounded-lg border border-border bg-panel p-5 text-ink shadow-md focus:outline-none">
          <div className="flex items-start justify-between gap-3">
            <div className="space-y-1">
              <Badge variant="info" mono>
                POST /api/v1/sessions
              </Badge>
              <Dialog.Title className="text-base font-semibold text-ink">
                Register Recording Session
              </Dialog.Title>
              <Dialog.Description className="text-xs text-ink-muted">
                Creates an unfinalized session container before uploading WAV/CSV stream assets.
              </Dialog.Description>
            </div>
            <Dialog.Close asChild>
              <IconButton
                aria-label="Close new session dialog"
                icon={<X className="size-4" />}
                disabled={mutation.isPending}
              />
            </Dialog.Close>
          </div>

          <Separator className="my-4" />

          <form onSubmit={handleSubmit} noValidate className="space-y-4">
            {errorInfo && (
              <ErrorState
                title={errorInfo.title}
                description={errorInfo.message}
                code={errorInfo.code}
              />
            )}

            <div className="grid gap-4 sm:grid-cols-2">
              <div className="space-y-1.5">
                <Label htmlFor="session-cohort" required>
                  Cohort Origin
                </Label>
                <select
                  id="session-cohort"
                  value={draft.cohortOrigin}
                  disabled={mutation.isPending}
                  onChange={(e) => updateField('cohortOrigin', e.target.value as CohortOrigin)}
                  className="flex h-9 w-full rounded-md border border-border-control bg-panel px-3 py-1.5 text-sm text-ink shadow-xs focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus disabled:cursor-not-allowed disabled:bg-subtle disabled:opacity-60"
                >
                  {COHORT_ORIGINS.map((cohort) => (
                    <option key={cohort} value={cohort} disabled={cohort === 'MESA'}>
                      {cohort === 'MESA' ? 'MESA (On Hold)' : cohort}
                    </option>
                  ))}
                </select>
                {submittedOnce && validation.fieldErrors.cohortOrigin && (
                  <p id="session-cohort-error" role="alert" className="text-xs text-status-danger-fg">
                    {validation.fieldErrors.cohortOrigin}
                  </p>
                )}
              </div>

              <div className="space-y-1.5">
                <Label htmlFor="session-pseudonym" required>
                  Research Pseudonym
                </Label>
                <Input
                  id="session-pseudonym"
                  mono
                  value={draft.patientPseudonym}
                  disabled={mutation.isPending}
                  invalid={Boolean(submittedOnce && validation.fieldErrors.patientPseudonym)}
                  aria-describedby={
                    submittedOnce && validation.fieldErrors.patientPseudonym
                      ? 'session-pseudonym-error'
                      : undefined
                  }
                  placeholder={draft.cohortOrigin === 'SYNTHETIC_SIM' ? 'ADV_SIM_0001' : 'ADV_APSAA_0001'}
                  onChange={(e) => updateField('patientPseudonym', e.target.value)}
                />
                {submittedOnce && validation.fieldErrors.patientPseudonym && (
                  <p id="session-pseudonym-error" role="alert" className="text-xs text-status-danger-fg">
                    {validation.fieldErrors.patientPseudonym}
                  </p>
                )}
              </div>
            </div>

            <div className="grid gap-4 sm:grid-cols-2">
              <div className="space-y-1.5">
                <Label htmlFor="session-sync-contract" required>
                  Synchronization Contract
                </Label>
                <select
                  id="session-sync-contract"
                  value={draft.syncContract}
                  disabled={mutation.isPending}
                  onChange={(e) => updateField('syncContract', e.target.value as SyncContract)}
                  className="flex h-9 w-full rounded-md border border-border-control bg-panel px-3 py-1.5 text-sm text-ink shadow-xs focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus disabled:cursor-not-allowed disabled:bg-subtle disabled:opacity-60"
                >
                  {SYNC_CONTRACTS.map((contract) => (
                    <option key={contract} value={contract}>
                      {contract}
                    </option>
                  ))}
                </select>
              </div>

              <div className="space-y-1.5">
                <Label htmlFor="session-duration" required>
                  Duration (seconds)
                </Label>
                <Input
                  id="session-duration"
                  type="number"
                  step="any"
                  min={0}
                  max={172800}
                  mono
                  value={draft.durationSeconds}
                  disabled={mutation.isPending}
                  invalid={Boolean(submittedOnce && validation.fieldErrors.durationSeconds)}
                  aria-describedby={
                    submittedOnce && validation.fieldErrors.durationSeconds
                      ? 'session-duration-error'
                      : undefined
                  }
                  placeholder="300"
                  onChange={(e) => updateField('durationSeconds', e.target.value)}
                />
                {submittedOnce && validation.fieldErrors.durationSeconds && (
                  <p id="session-duration-error" role="alert" className="text-xs text-status-danger-fg">
                    {validation.fieldErrors.durationSeconds}
                  </p>
                )}
              </div>
            </div>

            <div className="grid gap-4 sm:grid-cols-2">
              <div className="space-y-1.5">
                <Label htmlFor="session-sync-slope">Sync Slope (optional, 0.1–10.0)</Label>
                <Input
                  id="session-sync-slope"
                  type="number"
                  step="any"
                  mono
                  value={draft.syncSlope}
                  disabled={mutation.isPending}
                  invalid={Boolean(submittedOnce && validation.fieldErrors.syncSlope)}
                  aria-describedby={
                    submittedOnce && validation.fieldErrors.syncSlope
                      ? 'session-sync-slope-error'
                      : undefined
                  }
                  placeholder="1.0"
                  onChange={(e) => updateField('syncSlope', e.target.value)}
                />
                {submittedOnce && validation.fieldErrors.syncSlope && (
                  <p id="session-sync-slope-error" role="alert" className="text-xs text-status-danger-fg">
                    {validation.fieldErrors.syncSlope}
                  </p>
                )}
              </div>

              <div className="space-y-1.5">
                <Label htmlFor="session-sync-intercept">Sync Intercept (optional, ±172800 s)</Label>
                <Input
                  id="session-sync-intercept"
                  type="number"
                  step="any"
                  mono
                  value={draft.syncInterceptS}
                  disabled={mutation.isPending}
                  invalid={Boolean(submittedOnce && validation.fieldErrors.syncInterceptS)}
                  aria-describedby={
                    submittedOnce && validation.fieldErrors.syncInterceptS
                      ? 'session-sync-intercept-error'
                      : undefined
                  }
                  placeholder="0.0"
                  onChange={(e) => updateField('syncInterceptS', e.target.value)}
                />
                {submittedOnce && validation.fieldErrors.syncInterceptS && (
                  <p id="session-sync-intercept-error" role="alert" className="text-xs text-status-danger-fg">
                    {validation.fieldErrors.syncInterceptS}
                  </p>
                )}
              </div>
            </div>

            <div className="space-y-2 rounded-md border border-border bg-subtle p-3 text-xs text-ink-secondary">
              <div className="flex items-start gap-2">
                <Info className="mt-0.5 size-4 shrink-0 text-accent" aria-hidden="true" />
                <p>
                  Cohort origin, synchronization contract, and duration cannot be edited or deleted
                  after registration.
                </p>
              </div>
              {validation.warnings.map((warning) => (
                <p key={warning} className="font-medium text-status-warning-fg">
                  • {warning}
                </p>
              ))}
            </div>

            <div className="flex items-center justify-end gap-2 pt-2">
              <Dialog.Close asChild>
                <Button variant="outline" disabled={mutation.isPending}>
                  Cancel
                </Button>
              </Dialog.Close>
              <Button
                type="submit"
                variant="primary"
                loading={mutation.isPending}
                leftIcon={<FolderPlus className="size-4" />}
              >
                Create Session
              </Button>
            </div>
          </form>
        </Dialog.Content>
      </Dialog.Portal>
    </Dialog.Root>
  );
}
