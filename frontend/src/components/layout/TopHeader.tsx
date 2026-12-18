import { useEffect, useState } from 'react';
import { ChevronRight, Menu, Moon, Sun } from 'lucide-react';
import { SessionStatusControl } from '@/components/auth';
import { IconButton } from '@/components/ui';

export interface TopHeaderProps {
  pageTitle: string;
  sectionLabel: string;
  onOpenMobileNav: () => void;
  theme: 'light' | 'dark';
  onToggleTheme: () => void;
}

const WIDE_HEADER_QUERY = '(min-width: 1440px)';

function useWideHeaderControls() {
  const [isWide, setIsWide] = useState(() =>
    typeof window === 'undefined' || typeof window.matchMedia !== 'function'
      ? true
      : window.matchMedia(WIDE_HEADER_QUERY).matches,
  );

  useEffect(() => {
    if (typeof window.matchMedia !== 'function') return;
    const mediaQuery = window.matchMedia(WIDE_HEADER_QUERY);
    const handleChange = (event: MediaQueryListEvent) => setIsWide(event.matches);
    mediaQuery.addEventListener?.('change', handleChange);
    return () => mediaQuery.removeEventListener?.('change', handleChange);
  }, []);

  return isWide;
}

export function TopHeader({ pageTitle, sectionLabel, onOpenMobileNav, theme, onToggleTheme }: TopHeaderProps) {
  const isWide = useWideHeaderControls();
  return (
    <header className="sticky top-0 z-30 flex w-full min-w-0 min-h-[var(--topbar-height)] items-center justify-between gap-2 border-b border-border bg-panel px-3 py-2.5 sm:gap-4 sm:px-6">
      <div className="flex min-w-0 flex-1 items-center gap-2 sm:gap-3">
        <div className="lg:hidden">
          <IconButton
            aria-label="Open navigation"
            icon={<Menu className="size-5" />}
            variant="outline"
            onClick={onOpenMobileNav}
          />
        </div>

        <nav aria-label="Breadcrumb" className="min-w-0 flex-1 overflow-hidden">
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

      {isWide ? (
        <div role="group" aria-label="Appearance and account controls" className="flex shrink-0 items-center gap-2">
          <IconButton aria-label={`Switch to ${theme === 'light' ? 'dark' : 'light'} theme`} icon={theme === 'light' ? <Moon className="size-4" /> : <Sun className="size-4" />} variant="ghost" onClick={onToggleTheme} />
          <SessionStatusControl />
        </div>
      ) : (
        <div role="group" aria-label="Compact appearance and account controls" className="flex shrink-0 items-center gap-1">
          <IconButton aria-label={`Switch to ${theme === 'light' ? 'dark' : 'light'} theme`} icon={theme === 'light' ? <Moon className="size-4" /> : <Sun className="size-4" />} variant="ghost" onClick={onToggleTheme} />
          <SessionStatusControl compact />
        </div>
      )}
    </header>
  );
}
