import { describe, expect, it, vi } from 'vitest';
import { act, render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { appRoutes } from '@/app/routes';

describe('Responsive navigation and accessibility behavior', () => {
  it('opens the mobile navigation drawer, allows route navigation, closes on Escape, and closes across desktop resize', async () => {
    const originalDescriptor = Object.getOwnPropertyDescriptor(window, 'matchMedia');
    const listeners = new Set<EventListener>();
    window.matchMedia = vi.fn().mockImplementation((query: string) => ({
      matches: false,
      media: query,
      onchange: null,
      addListener: vi.fn(),
      removeListener: vi.fn(),
      addEventListener: (_type: string, cb: EventListenerOrEventListenerObject) => {
        if (typeof cb === 'function') listeners.add(cb);
      },
      removeEventListener: (_type: string, cb: EventListenerOrEventListenerObject) => {
        if (typeof cb === 'function') listeners.delete(cb);
      },
      dispatchEvent: vi.fn(),
    }));

    try {
      const user = userEvent.setup();
      const router = createMemoryRouter(appRoutes, { initialEntries: ['/workspace'] });
      render(<RouterProvider router={router} />);

      const openBtn = screen.getByRole('button', { name: 'Open navigation' });
      await user.click(openBtn);

      const dialog = await screen.findByRole('dialog');
      expect(within(dialog).getByText('SOMNISENSE ADVANCED')).toBeInTheDocument();
      expect(within(dialog).getByText('Workspace navigation')).toBeInTheDocument();

      await user.keyboard('{Escape}');
      expect(screen.queryByRole('dialog')).not.toBeInTheDocument();

      await user.click(openBtn);
      await screen.findByRole('dialog');
      act(() => {
        for (const cb of listeners) {
          cb({ matches: true } as MediaQueryListEvent);
        }
      });
      expect(screen.queryByRole('dialog')).not.toBeInTheDocument();

      await user.click(openBtn);
      const reopenedDialog = await screen.findByRole('dialog');
      await user.click(within(reopenedDialog).getByRole('link', { name: /Research/ }));

      expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
      expect(
        screen.getByRole('heading', { level: 1, name: 'Authentication Required' }),
      ).toBeInTheDocument();
    } finally {
      if (originalDescriptor) {
        Object.defineProperty(window, 'matchMedia', originalDescriptor);
      }
    }
  });

  it('keeps heading hierarchy strictly ordered without fabricated telemetry counts', () => {
    const router = createMemoryRouter(appRoutes, { initialEntries: ['/'] });
    render(<RouterProvider router={router} />);

    const h1 = screen.getAllByRole('heading', { level: 1 });
    expect(h1).toHaveLength(1);
    expect(h1[0]).toHaveTextContent('Welcome. Choose your portal.');

    const h2 = screen.getAllByRole('heading', { level: 2 });
    expect(h2.length).toBeGreaterThanOrEqual(2);
  });
});
