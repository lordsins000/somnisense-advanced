import * as Dialog from '@radix-ui/react-dialog';
import { Microscope, X } from 'lucide-react';
import { IconButton, Separator } from '@/components/ui';
import { useOptionalAuth } from '@/lib/auth';
import { SidebarNav } from './SidebarNav';

export interface MobileNavDrawerProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
}

export function MobileNavDrawer({ open, onOpenChange }: MobileNavDrawerProps) {
  const auth = useOptionalAuth();
  const isParticipant = auth?.status === 'authenticated' && auth.hasRole('patient') && !auth.hasAnyRole(['researcher_analyst', 'clinician_reviewer', 'ml_operator', 'system_admin']);
  return (
    <Dialog.Root open={open} onOpenChange={onOpenChange}>
      <Dialog.Portal>
        <Dialog.Overlay className="fixed inset-0 z-40 bg-ink/40 backdrop-blur-[1px] lg:hidden" />
        <Dialog.Content className="fixed inset-y-0 left-0 z-50 flex w-72 max-w-[85vw] flex-col border-r border-border bg-panel shadow-md focus:outline-none lg:hidden">
          <div className="flex items-center justify-between gap-2 px-4 py-3.5">
            <div className="flex items-center gap-2.5 min-w-0">
              <div
                className="flex size-8 shrink-0 items-center justify-center rounded-md border border-accent-border bg-accent-soft text-accent"
                aria-hidden="true"
              >
                <Microscope className="size-4" />
              </div>
              <div className="min-w-0">
                <Dialog.Title className="truncate text-sm font-semibold text-ink">
                  SOMNISENSE ADVANCED
                </Dialog.Title>
                <Dialog.Description className="truncate text-xs text-ink-muted">
                  {isParticipant ? 'Participant navigation' : 'Workspace navigation'}
                </Dialog.Description>
              </div>
            </div>
            <Dialog.Close asChild>
              <IconButton
                aria-label="Close navigation"
                icon={<X className="size-4" />}
                variant="ghost"
              />
            </Dialog.Close>
          </div>
          <Separator />
          <div className="min-h-0 flex-1">
            <SidebarNav showBrandHeader={false} onNavigate={() => onOpenChange(false)} />
          </div>
        </Dialog.Content>
      </Dialog.Portal>
    </Dialog.Root>
  );
}
