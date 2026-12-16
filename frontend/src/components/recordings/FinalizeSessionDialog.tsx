import * as Dialog from '@radix-ui/react-dialog';
import { Lock, ShieldAlert, X } from 'lucide-react';
import { ApiClientError } from '@/lib/api';
import {
  Badge,
  Button,
  ErrorState,
  IconButton,
  Separator,
} from '@/components/ui';

export interface FinalizeSessionDialogProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  patientPseudonym: string;
  sessionId: string;
  isPending: boolean;
  error: Error | null;
  onConfirm: () => void;
}

export function FinalizeSessionDialog({
  open,
  onOpenChange,
  patientPseudonym,
  sessionId,
  isPending,
  error,
  onConfirm,
}: FinalizeSessionDialogProps) {
  const errorInfo =
    error instanceof ApiClientError
      ? { title: error.title, message: error.message, code: error.code }
      : error
        ? {
            title: 'Finalization Failed',
            message: 'An unexpected error occurred while finalizing this recording session.',
            code: 'FINALIZE_ERROR',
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
        <Dialog.Content className="fixed top-1/2 left-1/2 z-50 w-[min(92vw,32rem)] -translate-x-1/2 -translate-y-1/2 rounded-lg border border-border bg-panel p-5 text-ink shadow-md focus:outline-none">
          <div className="flex items-start justify-between gap-3">
            <div className="space-y-1">
              <Badge variant="warning" icon={<ShieldAlert className="size-3.5" />}>
                Irreversible Operation
              </Badge>
              <Dialog.Title className="text-base font-semibold text-ink">
                Finalize Recording Session
              </Dialog.Title>
              <Dialog.Description className="text-xs text-ink-muted">
                POST /api/v1/sessions/{'{sessionId}'}/finalize
              </Dialog.Description>
            </div>
            <Dialog.Close asChild>
              <IconButton
                aria-label="Close finalization confirmation"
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

            <p>
              Finalizing{' '}
              <span className="font-mono font-semibold text-ink">{patientPseudonym}</span>{' '}
              (<span className="font-mono">{sessionId}</span>) verifies SHA-256 digests, WAV/CSV
              durations, and timeline overlap on the Spring Boot gateway.
            </p>
            <ul className="list-disc space-y-1 pl-5">
              <li>
                <strong className="text-ink">Permanent lock:</strong> Additional stream uploads or
                modifications are blocked once <code className="font-mono">finalizedAt</code> is
                recorded.
              </li>
              <li>
                <strong className="text-ink">Non-inference step:</strong> Finalization does{' '}
                <strong>not</strong> trigger Signal Quality auditing or AI model inference.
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
              onClick={onConfirm}
              leftIcon={<Lock className="size-4" />}
            >
              Confirm Finalization
            </Button>
          </div>
        </Dialog.Content>
      </Dialog.Portal>
    </Dialog.Root>
  );
}
