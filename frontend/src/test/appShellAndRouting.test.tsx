import { describe, expect, it, vi } from 'vitest';
import { render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { appRoutes } from '@/app/routes';
import { NAV_ITEMS } from '@/config/navigation';

function renderAtRoute(initialPath: string) {
  const router = createMemoryRouter(appRoutes, {
    initialEntries: [initialPath],
  });
  return {
    router,
    ...render(<RouterProvider router={router} />),
  };
}

describe('Application shell and routing', () => {
  it('renders AppShell landmarks, non-clinical disclaimer, and Overview page without network calls or console errors', () => {
    const fetchSpy = vi.spyOn(globalThis, 'fetch');
    const errorSpy = vi.spyOn(console, 'error').mockImplementation(() => {});

    try {
      renderAtRoute('/');

      expect(
        screen.getByRole('region', { name: 'Research prototype disclaimer' }),
      ).toHaveTextContent(
        'NON-CLINICAL RESEARCH PROTOTYPE ONLY — NOT FOR DIAGNOSTIC OR SCREENING USE',
      );
      expect(screen.getByRole('link', { name: 'Skip to main content' })).toHaveAttribute(
        'href',
        '#main-content',
      );
      expect(screen.getByRole('banner')).toBeInTheDocument();
      expect(screen.getByRole('complementary', { name: 'Workspace sidebar' })).toBeInTheDocument();
      expect(screen.getByRole('main')).toBeInTheDocument();
      expect(
        screen.getByRole('navigation', { name: 'Primary workspace navigation' }),
      ).toBeInTheDocument();
      expect(screen.getByRole('navigation', { name: 'Breadcrumb' })).toBeInTheDocument();

      expect(screen.getByRole('heading', { level: 1, name: 'Overview' })).toBeInTheDocument();
      expect(screen.getByText('Canonical Service Topology')).toBeInTheDocument();
      expect(screen.getByText('Backend Unconnected')).toBeInTheDocument();
      expect(fetchSpy).not.toHaveBeenCalled();
      expect(errorSpy).not.toHaveBeenCalled();
    } finally {
      fetchSpy.mockRestore();
      errorSpy.mockRestore();
    }
  });

  it('tracks active navigation item with aria-current="page" and navigates between Overview, protected routes, and planned routes', async () => {
    const user = userEvent.setup();
    renderAtRoute('/');

    const nav = screen.getByRole('navigation', { name: 'Primary workspace navigation' });
    const overviewLink = within(nav).getByRole('link', { name: 'Overview' });
    expect(overviewLink).toHaveAttribute('aria-current', 'page');

    const researchLink = within(nav).getByRole('link', { name: /Research/ });
    await user.click(researchLink);

    expect(researchLink).toHaveAttribute('aria-current', 'page');
    expect(screen.getByRole('heading', { level: 1, name: 'Authentication Required' })).toBeInTheDocument();

    const settingsLink = within(nav).getByRole('link', { name: /Settings/ });
    await user.click(settingsLink);

    expect(settingsLink).toHaveAttribute('aria-current', 'page');
    expect(screen.getByRole('heading', { level: 1, name: 'Authentication Required' })).toBeInTheDocument();

    const eventAnalysisLink = within(nav).getByRole('link', { name: /Event Analysis/ });
    await user.click(eventAnalysisLink);
    expect(eventAnalysisLink).toHaveAttribute('aria-current', 'page');
    expect(screen.getByRole('heading', { level: 1, name: 'Authentication Required' })).toBeInTheDocument();

    const signalQualityLink = within(nav).getByRole('link', { name: /Signal Quality/ });
    await user.click(signalQualityLink);
    expect(signalQualityLink).toHaveAttribute('aria-current', 'page');
    expect(screen.getByRole('heading', { level: 1, name: 'Authentication Required' })).toBeInTheDocument();

    const inferenceRunsLink = within(nav).getByRole('link', { name: /Inference Runs/ });
    await user.click(inferenceRunsLink);
    expect(inferenceRunsLink).toHaveAttribute('aria-current', 'page');
    expect(screen.getByRole('heading', { level: 1, name: 'Authentication Required' })).toBeInTheDocument();

    const simulatorLink = within(nav).getByRole('link', { name: /Virtual Simulator/ });
    await user.click(simulatorLink);
    expect(simulatorLink).toHaveAttribute('aria-current', 'page');
    expect(screen.getByRole('heading', { level: 1, name: 'Authentication Required' })).toBeInTheDocument();

    const recordingsLink = within(nav).getByRole('link', { name: /Recordings/ });
    await user.click(recordingsLink);
    expect(recordingsLink).toHaveAttribute('aria-current', 'page');
    expect(screen.getByRole('heading', { level: 1, name: 'Authentication Required' })).toBeInTheDocument();

    await user.click(screen.getByRole('link', { name: 'Return to Overview' }));
    expect(screen.getByRole('heading', { level: 1, name: 'Overview' })).toBeInTheDocument();
  });

  it('marks all M2-D navigation modules as active routes', () => {
    expect(NAV_ITEMS.filter((item) => item.availability === 'planned')).toHaveLength(0);
    expect(NAV_ITEMS.every((item) => item.availability === 'active')).toBe(true);
  });

  it('renders NotFoundPage for unknown routes inside AppShell with navigation back to Overview', async () => {
    const user = userEvent.setup();
    renderAtRoute('/non-existent-route');

    expect(screen.getByRole('heading', { level: 1, name: 'Route Not Found' })).toBeInTheDocument();
    expect(screen.getByText(/\/non-existent-route/)).toBeInTheDocument();
    expect(
      screen.getByRole('region', { name: 'Research prototype disclaimer' }),
    ).toBeInTheDocument();

    await user.click(screen.getByRole('link', { name: 'Return to Overview' }));
    expect(screen.getByRole('heading', { level: 1, name: 'Overview' })).toBeInTheDocument();
  });
});
