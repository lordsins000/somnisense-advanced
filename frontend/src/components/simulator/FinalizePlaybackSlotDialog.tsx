import * as Dialog from '@radix-ui/react-dialog';
import { Lock, ShieldAlert, X } from 'lucide-react';
import { ApiClientError } from '@/lib/api';
import { Badge, Button, ErrorState, IconButton, Separator } from '@/components/ui';

export interface FinalizePlaybackSlotDialogProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  playbackId: string;
  positionS: number;
  isPending: boolean;
  error: ApiClientError | null;
  onConfirm: () => void;
}

export function FinalizePlaybackSlotDialog({
  open,
  onOpenChange,
  playbackId,
  positionS,
  isPending,
  error,
  onConfirm,
}: FinalizePlaybackSlotDialogProps) {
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
                Terminal Slot Action
              </Badge>
              <Dialog.Title className="text-base font-semibold text-ink">
                Freeze Volatile Playback Slot
              </Dialog.Title>
              <Dialog.Description className="font-mono text-xs text-ink-muted">
                POST /simulator/playbacks/{'{playbackId}'}/control (action: finalize)
              </Dialog.Description>
            </div>
            <Dialog.Close asChild>
              <IconButton
                aria-label="Close slot freeze confirmation"
                icon={<X className="size-4" />}
                disabled={isPending}
              />
            </Dialog.Close>
          </div>

          <Separator className="my-4" />

          <div className="space-y-3 text-xs text-ink-secondary">
            {error && (
              <ErrorState
                title={error.title}
                description={error.message}
                code={error.code}
              />
            )}

            <p>
              Freezing slot <code className="font-mono text-ink">{playbackId}</code> transitions it
              to <code className="font-mono text-ink">FINALIZED</code> at virtual position{' '}
              <strong className="font-mono text-ink">{positionS.toFixed(2)} s</strong>.
            </p>
            <ul className="list-disc space-y-1 pl-5">
              <li>
                Further play, pause, resume, seek, speed, and stop commands on this slot will be
                rejected by the backend.
              </li>
              <li>
                This freezes ONLY the temporary in-memory simulator instance — the persisted
                recording session in PostgreSQL is unchanged.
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
              variant="danger"
              loading={isPending}
              onClick={onConfirm}
              leftIcon={<Lock className="size-4" />}
            >
              Confirm Freeze Slot
            </Button>
          </div>
        </Dialog.Content>
      </Dialog.Portal>
    </Dialog.Root>
  );
}
