import { ChevronRight, Menu } from 'lucide-react';
import { SessionStatusControl } from '@/components/auth';
import { IconButton } from '@/components/ui';

export interface TopHeaderProps {
  pageTitle: string;
  sectionLabel: string;
  onOpenMobileNav: () => void;
}

export function TopHeader({ pageTitle, sectionLabel, onOpenMobileNav }: TopHeaderProps) {
  return (
    <header className="sticky top-0 z-30 flex min-h-[var(--topbar-height)] items-center justify-between gap-4 border-b border-border bg-panel px-4 py-2.5 sm:px-6">
      <div className="flex min-w-0 items-center gap-3">
        <div className="lg:hidden">
          <IconButton
            aria-label="Open navigation"
            icon={<Menu className="size-5" />}
            variant="outline"
            onClick={onOpenMobileNav}
          />
        </div>

        <nav aria-label="Breadcrumb" className="min-w-0">
          <ol className="flex flex-wrap items-center gap-1.5 text-xs text-ink-muted">
            <li className="font-medium text-ink-secondary">SOMNISENSE ADVANCED</li>
            <li aria-hidden="true">
              <ChevronRight className="size-3.5" />
            </li>
            <li>{sectionLabel}</li>
            <li aria-hidden="true">
              <ChevronRight className="size-3.5" />
            </li>
            <li aria-current="page" className="truncate font-semibold text-ink">
              {pageTitle}
            </li>
          </ol>
        </nav>
      </div>

      <div className="flex shrink-0 flex-wrap items-center gap-2">
        <SessionStatusControl />
      </div>
    </header>
  );
}
