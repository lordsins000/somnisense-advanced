import { createBrowserRouter, Outlet, type RouteObject } from 'react-router';
import { SOMNISENSE_ROLES, type SomnisenseRole } from '@/types/api';
import { ProtectedRoute, RequireRole } from '@/components/auth';
import { AppShell } from '@/components/layout';
import { Button, ErrorState } from '@/components/ui';
import { NAV_ITEMS } from '@/config/navigation';
import {
  LazyAdminGovernancePage,
  LazyEventAnalysisPage,
  LazyGatewayAccessPage,
  LazyInferenceRunsPage,
  LazyPatientPortalPage,
  LazyPatientRegistryPage,
  LazyRecordingDetailPage,
  LazyRecordingsPage,
  LazyResearchPage,
  LazySettingsPage,
  LazySignalQualityPage,
  LazySimulatorPage,
} from '@/pages/lazyPages';
import { NotFoundPage } from '@/pages/NotFoundPage';
import { OverviewPage } from '@/pages/OverviewPage';
import { AccessRequiredPage } from '@/pages/AccessRequiredPage';
import { PortalEntryPage } from '@/pages/PortalEntryPage';
import { PortalLoginPage } from '@/pages/PortalLoginPage';
import { PlannedModulePage } from '@/pages/PlannedModulePage';
import { AppProviders, type AppProvidersProps } from './AppProviders';

const RECORDINGS_ALLOWED_ROLES: readonly SomnisenseRole[] = [
  'researcher_analyst',
  'clinician_reviewer',
  'system_admin',
];

const RESEARCH_ALLOWED_ROLES: readonly SomnisenseRole[] = [
  'researcher_analyst',
  'clinician_reviewer',
  'ml_operator',
  'system_admin',
];

const plannedRoutes: RouteObject[] = NAV_ITEMS.filter(
  (item) => item.availability === 'planned',
).map((item) => ({
  path: item.path.slice(1),
  element: <PlannedModulePage item={item} />,
}));

export function createAppRoutes(
  providerOptions: Omit<AppProvidersProps, 'children'> = {},
): RouteObject[] {
  return [
    {
      path: '/',
      element: (
        <AppProviders {...providerOptions}>
          <AppShell />
        </AppProviders>
      ),
      errorElement: (
        <div className="mx-auto max-w-2xl p-6">
          <ErrorState
            title="Application routing error"
            description="An unexpected error occurred while resolving this workspace route."
            code="ROUTER_ERROR"
            action={
              <Button asChild variant="outline" size="sm">
                <a href="/">Reload workspace</a>
              </Button>
            }
          />
        </div>
      ),
      children: [
        {
          index: true,
          element: <PortalEntryPage />,
        },
        { path: 'admin/login', element: <PortalLoginPage portal="staff" /> },
        { path: 'user/login', element: <PortalLoginPage portal="participant" /> },
        { path: 'access-required', element: <AccessRequiredPage /> },
        {
          path: 'workspace',
          element: (
            <ProtectedRoute>
              <RequireRole allowedRoles={RESEARCH_ALLOWED_ROLES}>
                <OverviewPage />
              </RequireRole>
            </ProtectedRoute>
          ),
        },
        {
          path: 'recordings',
          element: (
            <ProtectedRoute>
              <RequireRole allowedRoles={RECORDINGS_ALLOWED_ROLES}>
                <Outlet />
              </RequireRole>
            </ProtectedRoute>
          ),
          children: [
            {
              index: true,
              element: <LazyRecordingsPage />,
            },
            {
              path: ':sessionId',
              element: <LazyRecordingDetailPage />,
            },
          ],
        },
        {
          path: 'simulator',
          element: (
            <ProtectedRoute>
              <RequireRole allowedRoles={['researcher_analyst']}>
                <LazySimulatorPage />
              </RequireRole>
            </ProtectedRoute>
          ),
        },
        {
          path: 'signal-quality',
          element: (
            <ProtectedRoute>
              <RequireRole allowedRoles={RECORDINGS_ALLOWED_ROLES}>
                <LazySignalQualityPage />
              </RequireRole>
            </ProtectedRoute>
          ),
        },
        {
          path: 'inference-runs',
          element: (
            <ProtectedRoute>
              <RequireRole allowedRoles={RECORDINGS_ALLOWED_ROLES}>
                <LazyInferenceRunsPage />
              </RequireRole>
            </ProtectedRoute>
          ),
        },
        {
          path: 'event-analysis',
          element: (
            <ProtectedRoute>
              <RequireRole allowedRoles={RECORDINGS_ALLOWED_ROLES}>
                <LazyEventAnalysisPage />
              </RequireRole>
            </ProtectedRoute>
          ),
        },
        {
          path: 'gateway-access',
          element: (
            <ProtectedRoute>
              <RequireRole allowedRoles={SOMNISENSE_ROLES}>
                <LazyGatewayAccessPage />
              </RequireRole>
            </ProtectedRoute>
          ),
        },
        {
          path: 'research',
          element: (
            <ProtectedRoute>
              <RequireRole allowedRoles={RESEARCH_ALLOWED_ROLES}>
                <LazyResearchPage />
              </RequireRole>
            </ProtectedRoute>
          ),
        },
        {
          path: 'patients',
          element: (
            <ProtectedRoute>
              <RequireRole allowedRoles={RECORDINGS_ALLOWED_ROLES}>
                <LazyPatientRegistryPage />
              </RequireRole>
            </ProtectedRoute>
          ),
        },
        {
          path: 'patient-portal',
          element: (
            <ProtectedRoute>
              <RequireRole allowedRoles={['patient']}>
                <LazyPatientPortalPage />
              </RequireRole>
            </ProtectedRoute>
          ),
        },
        {
          path: 'settings',
          element: (
            <ProtectedRoute>
              <RequireRole allowedRoles={SOMNISENSE_ROLES}>
                <LazySettingsPage />
              </RequireRole>
            </ProtectedRoute>
          ),
        },
        {
          path: 'admin',
          element: (
            <ProtectedRoute>
              <RequireRole allowedRoles={['system_admin']}>
                <LazyAdminGovernancePage />
              </RequireRole>
            </ProtectedRoute>
          ),
        },
        ...plannedRoutes,
        {
          path: '*',
          element: <NotFoundPage />,
        },
      ],
    },
  ];
}

export const appRoutes: RouteObject[] = createAppRoutes();

export function createAppRouter() {
  return createBrowserRouter(appRoutes);
}
