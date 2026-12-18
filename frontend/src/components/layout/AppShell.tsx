import { useEffect, useState } from 'react';
import { Link, Outlet, useLocation } from 'react-router';
import { getRouteBreadcrumbMeta } from '@/config/navigation';
import { Button, ErrorBoundary, TooltipProvider } from '@/components/ui';
import { MobileNavDrawer } from './MobileNavDrawer';
import { NonClinicalBanner } from './NonClinicalBanner';
import { SidebarNav } from './SidebarNav';
import { TopHeader } from './TopHeader';

const DESKTOP_MEDIA_QUERY = '(min-width: 1024px)';

export function AppShell() {
  const [mobileNavOpen, setMobileNavOpen] = useState(false);
  const [theme, setTheme] = useState<'light' | 'dark'>('light');
  const location = useLocation();
  const { pageTitle, sectionLabel } = getRouteBreadcrumbMeta(location.pathname);
  const isPortalEntry = location.pathname === '/' || location.pathname === '/admin/login' || location.pathname === '/user/login' || location.pathname === '/access-required';

  useEffect(() => {
    document.title = `${pageTitle} — SOMNISENSE ADVANCED`;
  }, [pageTitle]);

  useEffect(() => {
    document.documentElement.dataset.theme = theme;
  }, [theme]);

  useEffect(() => {
    if (typeof window.matchMedia !== 'function') {
      return;
    }
    const mediaQuery = window.matchMedia(DESKTOP_MEDIA_QUERY);
    if (!mediaQuery || typeof mediaQuery.addEventListener !== 'function') {
      return;
    }
    const handleViewportChange = (event: MediaQueryListEvent) => {
      if (event.matches) {
        setMobileNavOpen(false);
      }
    };

    mediaQuery.addEventListener('change', handleViewportChange);
    return () => {
      mediaQuery.removeEventListener('change', handleViewportChange);
    };
  }, []);

  if (isPortalEntry) {
    return <TooltipProvider delayDuration={300}><div className="min-h-screen bg-canvas text-ink"><a href="#main-content" className="sr-only focus:not-sr-only focus:fixed focus:top-2 focus:left-2 focus:z-50 focus:rounded-md focus:bg-accent focus:px-3 focus:py-2 focus:text-sm focus:font-medium focus:text-ink-inverse">Skip to main content</a><div id="main-content" tabIndex={-1} className="focus:outline-none"><ErrorBoundary resetKey={location.pathname}><Outlet /></ErrorBoundary></div></div></TooltipProvider>;
  }

  return (
    <TooltipProvider delayDuration={300}>
      <div className="flex min-h-screen flex-col bg-canvas text-ink">
        <a
          href="#main-content"
          className="sr-only focus:not-sr-only focus:fixed focus:top-2 focus:left-2 focus:z-50 focus:rounded-md focus:bg-accent focus:px-3 focus:py-2 focus:text-sm focus:font-medium focus:text-ink-inverse focus:shadow-md"
        >
          Skip to main content
        </a>

        <NonClinicalBanner />

        <div className="flex min-h-0 flex-1">
          <aside
            aria-label="Workspace sidebar"
            className="hidden w-[var(--sidebar-width)] shrink-0 border-r border-border bg-panel lg:block"
          >
            <div className="sticky top-0 h-screen">
              <SidebarNav />
            </div>
          </aside>

          <MobileNavDrawer open={mobileNavOpen} onOpenChange={setMobileNavOpen} />

          <div className="flex min-w-0 flex-1 flex-col">
            <TopHeader
              pageTitle={pageTitle}
              sectionLabel={sectionLabel}
              onOpenMobileNav={() => setMobileNavOpen(true)}
              theme={theme}
              onToggleTheme={() => setTheme((value) => value === 'light' ? 'dark' : 'light')}
            />

            <main id="main-content" tabIndex={-1} className="flex-1 focus:outline-none">
              <div className="mx-auto w-full max-w-7xl px-4 py-6 sm:px-6 lg:px-8">
                <ErrorBoundary
                  resetKey={location.pathname}
                  action={
                    <Button asChild variant="secondary" size="sm">
                      <Link to="/">Return to Overview</Link>
                    </Button>
                  }
                >
                  <Outlet />
                </ErrorBoundary>
              </div>
            </main>
          </div>
        </div>
      </div>
    </TooltipProvider>
  );
}
