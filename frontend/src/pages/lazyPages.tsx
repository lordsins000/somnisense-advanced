import { lazy, Suspense, type ComponentType } from 'react';
import { useLocation } from 'react-router';
import { Button, ErrorBoundary, LoadingState } from '@/components/ui';

function createLazyRouteComponent(
  loader: () => Promise<{ default: ComponentType }>,
  moduleLabel: string,
) {
  const LazyModule = lazy(loader);

  return function LazyRoutePage() {
    const { pathname } = useLocation();

    return (
      <ErrorBoundary
        resetKey={pathname}
        fallbackTitle={`${moduleLabel} failed to load`}
        action={
          <Button
            type="button"
            variant="outline"
            size="sm"
            onClick={() => window.location.reload()}
          >
            Reload application
          </Button>
        }
      >
        <Suspense fallback={<LoadingState label={`Loading ${moduleLabel}`} />}>
          <LazyModule />
        </Suspense>
      </ErrorBoundary>
    );
  };
}

export const LazyRecordingsPage = createLazyRouteComponent(
  () => import('@/pages/recordings/RecordingsPage').then((m) => ({ default: m.RecordingsPage })),
  'Recordings workspace',
);

export const LazyRecordingDetailPage = createLazyRouteComponent(
  () =>
    import('@/pages/recordings/RecordingDetailPage').then((m) => ({
      default: m.RecordingDetailPage,
    })),
  'Recording session detail',
);

export const LazySimulatorPage = createLazyRouteComponent(
  () => import('@/pages/simulator/SimulatorPage').then((m) => ({ default: m.SimulatorPage })),
  'Virtual Simulator workspace',
);

export const LazySignalQualityPage = createLazyRouteComponent(
  () =>
    import('@/pages/quality/SignalQualityPage').then((m) => ({
      default: m.SignalQualityPage,
    })),
  'Signal Quality workspace',
);

export const LazyInferenceRunsPage = createLazyRouteComponent(
  () =>
    import('@/pages/inference/InferenceRunsPage').then((m) => ({
      default: m.InferenceRunsPage,
    })),
  'Inference Runs workspace',
);

export const LazyEventAnalysisPage = createLazyRouteComponent(
  () => import('@/pages/event-analysis/EventAnalysisPage'),
  'Event Analysis workspace',
);

export const LazyGatewayAccessPage = createLazyRouteComponent(
  () =>
    import('@/pages/GatewayAccessPage').then((m) => ({
      default: m.GatewayAccessPage,
    })),
  'Gateway Session workspace',
);

export const LazyResearchPage = createLazyRouteComponent(
  () => import('@/pages/research/ResearchPage').then((m) => ({ default: m.ResearchPage })),
  'Research Model Registry',
);

export const LazySettingsPage = createLazyRouteComponent(
  () => import('@/pages/settings/SettingsPage').then((m) => ({ default: m.SettingsPage })),
  'User Profile & Workspace Settings',
);

export const LazyAdminGovernancePage = createLazyRouteComponent(
  () =>
    import('@/pages/admin/AdminGovernancePage').then((m) => ({
      default: m.AdminGovernancePage,
    })),
  'Admin Governance & Audit Operations',
);

export const LazyPatientRegistryPage = createLazyRouteComponent(
  () =>
    import('@/pages/patients/PatientRegistryPage').then((m) => ({
      default: m.PatientRegistryPage,
    })),
  'Patient Registry & Portal Links',
);

export const LazyPatientPortalPage = createLazyRouteComponent(
  () =>
    import('@/pages/portal/PatientPortalPage').then((m) => ({
      default: m.PatientPortalPage,
    })),
  'Patient Portal',
);
