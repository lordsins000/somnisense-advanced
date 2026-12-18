import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { AuthContext, type AuthContextValue } from '@/lib/auth';
import { TopHeader } from '@/components/layout/TopHeader';
import { TooltipProvider } from '@/components/ui';

function makeAuthContext(
  status: AuthContextValue['status'],
  overrides: Partial<AuthContextValue> = {},
): AuthContextValue {
  const roles = ['researcher_analyst'] as const;
  return {
    status,
    session: status === 'authenticated'
      ? {
          subject: 'researcher.local',
          displayName: 'Researcher Local',
          roles,
          issuer: 'somnisense-local-dev',
          issuedAtIso: '2026-12-18T00:00:00Z',
          expiresAtIso: '2026-12-18T01:00:00Z',
          authMode: 'local-dev',
        }
      : null,
    error: null,
    terminationReason: null,
    authMode: 'local-dev',
    authModeLabel: 'Local Dev Auth',
    apiClient: {} as AuthContextValue['apiClient'],
    activeTenantId: null,
    setActiveTenantId: vi.fn(),
    signInWithLocalDev: vi.fn().mockResolvedValue(true),
    signInWithOidc: vi.fn(),
    signOut: vi.fn(),
    clearError: vi.fn(),
    hasRole: (role) => roles.includes(role as (typeof roles)[number]),
    hasAnyRole: (allowed) => allowed.some((role) => roles.includes(role as (typeof roles)[number])),
    ...overrides,
  };
}

function renderHeader(auth: AuthContextValue, onOpenMobileNav = vi.fn(), onToggleTheme = vi.fn()) {
  return {
    onOpenMobileNav,
    onToggleTheme,
    ...render(
      <TooltipProvider>
        <AuthContext.Provider value={auth}>
          <TopHeader
            pageTitle="Recordings"
            sectionLabel="Ingest"
            onOpenMobileNav={onOpenMobileNav}
            theme="light"
            onToggleTheme={onToggleTheme}
          />
        </AuthContext.Provider>
      </TooltipProvider>,
    ),
  };
}

describe('Responsive authenticated header controls', () => {
  beforeEach(() => {
    Object.defineProperty(window, 'innerWidth', { configurable: true, value: 390 });
    vi.spyOn(window, 'matchMedia').mockImplementation((query: string) => ({
      matches: false,
      media: query,
      onchange: null,
      addListener: vi.fn(),
      removeListener: vi.fn(),
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
      dispatchEvent: vi.fn(),
    }));
  });

  afterEach(() => vi.restoreAllMocks());

  it('keeps theme, identity, and sign-out independently available in the compact control group', async () => {
    const user = userEvent.setup();
    const auth = makeAuthContext('authenticated');
    const signOut = vi.fn();
    auth.signOut = signOut;
    const onToggleTheme = vi.fn();
    renderHeader(auth, vi.fn(), onToggleTheme);

    const compactControls = screen.getByRole('group', { name: 'Compact appearance and account controls' });
    await user.click(within(compactControls).getByRole('button', { name: 'Switch to dark theme' }));
    expect(onToggleTheme).toHaveBeenCalledOnce();

    const accountSummary = within(compactControls).getByText('Account controls');
    await user.click(accountSummary);
    expect(compactControls.querySelector('details')).toHaveProperty('open', true);
    expect(within(compactControls).getByText('Researcher Local')).toBeInTheDocument();
    expect(within(compactControls).getByText('researcher_analyst')).toBeInTheDocument();

    await user.click(within(compactControls).getByRole('button', { name: 'Sign Out' }));
    expect(signOut).toHaveBeenCalledOnce();
  });

  it('keeps local development sign-in available from the compact account control', async () => {
    const user = userEvent.setup();
    renderHeader(makeAuthContext('unauthenticated'));

    const compactControls = screen.getByRole('group', { name: 'Compact appearance and account controls' });
    await user.click(within(compactControls).getByText('Account controls'));
    expect(within(compactControls).getByText('Backend Unconnected')).toBeInTheDocument();
    await user.click(within(compactControls).getByRole('button', { name: 'Sign In' }));

    expect(await screen.findByRole('dialog')).toBeInTheDocument();
    expect(screen.getByRole('heading', { name: 'Acquire In-Memory Bearer Session' })).toBeInTheDocument();
  });
});
