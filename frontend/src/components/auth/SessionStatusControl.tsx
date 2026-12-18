import { useRef, useState } from 'react';
import { KeyRound, LogOut, UserCheck, UserRound } from 'lucide-react';
import { useOptionalAuth } from '@/lib/auth';
import { Badge, Button, StatusBadge, Tooltip, TooltipContent, TooltipTrigger } from '@/components/ui';
import { LocalDevAuthDialog } from './LocalDevAuthDialog';

interface SessionStatusControlProps {
  compact?: boolean;
}

export function SessionStatusControl({ compact = false }: SessionStatusControlProps) {
  const auth = useOptionalAuth();
  const [dialogOpen, setDialogOpen] = useState(false);
  const accountMenuRef = useRef<HTMLDetailsElement>(null);

  if (compact) {
    const isAuthenticated = auth?.status === 'authenticated' && auth.session !== null;
    const isPatientOnly = isAuthenticated
      && auth.hasRole('patient')
      && !auth.hasAnyRole(['researcher_analyst', 'clinician_reviewer', 'ml_operator', 'system_admin']);
    const statusLabel = auth === null
      ? 'No Active Auth Session'
      : auth.status === 'authenticated' && auth.session !== null
        ? auth.session.accountStatus === 'PENDING_ACTIVATION'
          ? 'Pending Activation'
          : auth.session.accountStatus === 'SUSPENDED'
            ? 'Account Suspended'
            : auth.authMode === 'bff-oidc'
              ? 'OIDC BFF Session Active'
              : 'In-Memory Session Active'
        : auth.status === 'error'
          ? 'Authentication Error'
          : auth.status === 'loading'
            ? 'Checking Session'
            : 'Backend Unconnected';
    const statusTone = auth?.status === 'error'
      ? 'error'
      : auth?.status === 'authenticated'
        ? auth.session?.accountStatus === 'PENDING_ACTIVATION' || auth.session?.accountStatus === 'SUSPENDED'
          ? 'warning'
          : 'active'
        : 'unconnected';

    return (
      <details ref={accountMenuRef} className="relative">
        <summary
          aria-label="Account controls"
          title="Account controls"
          className="flex size-9 cursor-pointer list-none items-center justify-center rounded-md border border-border-control bg-panel text-ink transition-colors hover:bg-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus [&::-webkit-details-marker]:hidden"
        >
          {isPatientOnly ? <UserCheck className="size-4" aria-hidden="true" /> : <UserRound className="size-4" aria-hidden="true" />}
          <span className="sr-only">Account controls</span>
        </summary>

        <div className="absolute right-0 top-full z-20 mt-2 w-72 max-w-[calc(100vw-2rem)] space-y-3 rounded-lg border border-border bg-panel p-4 text-ink shadow-md">
          <div className="space-y-2">
            <p className="text-sm font-semibold">Account</p>
            {auth === null ? (
              <p className="text-xs text-ink-secondary">No active authentication session.</p>
            ) : (
              <>
                <StatusBadge status={statusTone} label={statusLabel} />
                {isAuthenticated && auth.session && (
                  <>
                    <div>
                      <p className="text-[11px] font-medium text-ink-muted">Signed in as</p>
                      <p className="break-all text-xs font-medium text-ink">
                        {auth.session.displayName ?? auth.session.subject}
                      </p>
                    </div>
                    <div>
                      <p className="text-[11px] font-medium text-ink-muted">Assigned roles</p>
                      <p className="break-words text-xs text-ink-secondary">
                        {auth.session.roles.join(', ') || auth.session.accountStatus || 'Authenticated'}
                      </p>
                    </div>
                    {auth.activeTenantId && (
                      <div>
                        <p className="text-[11px] font-medium text-ink-muted">Active tenant</p>
                        <p className="break-all text-xs text-ink-secondary">{auth.activeTenantId}</p>
                      </div>
                    )}
                  </>
                )}
                {auth.error && (
                  <p className="break-words text-xs text-status-danger-fg">{auth.error.message}</p>
                )}
              </>
            )}
          </div>

          {auth && (isAuthenticated ? (
            <Button
              variant="outline"
              size="sm"
              className="w-full"
              onClick={() => {
                if (accountMenuRef.current) accountMenuRef.current.open = false;
                auth.signOut();
              }}
              leftIcon={<LogOut className="size-3.5" />}
            >
              Sign Out
            </Button>
          ) : (
            <Button
              variant="primary"
              size="sm"
              className="w-full"
              disabled={auth.status === 'loading'}
              onClick={() => {
                if (accountMenuRef.current) accountMenuRef.current.open = false;
                if (auth.authMode === 'bff-oidc') auth.signInWithOidc();
                else setDialogOpen(true);
              }}
              leftIcon={<KeyRound className="size-3.5" />}
            >
              {auth.authMode === 'bff-oidc' ? 'Sign In with SSO' : 'Sign In'}
            </Button>
          ))}
        </div>

        {auth && auth.authMode !== 'bff-oidc' && (
          <LocalDevAuthDialog open={dialogOpen} onOpenChange={setDialogOpen} />
        )}
      </details>
    );
  }

  if (auth === null) {
    return (
      <>
        <Tooltip>
          <TooltipTrigger asChild>
            <button
              type="button"
              className="inline-flex cursor-help rounded-sm focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
              aria-label="Backend Unconnected — Local UI shell without API provider"
            >
              <StatusBadge status="unconnected" />
            </button>
          </TooltipTrigger>
          <TooltipContent side="bottom" align="end">
            API and auth providers are not mounted in this isolated view.
          </TooltipContent>
        </Tooltip>

        <StatusBadge status="shell-only" className="hidden sm:inline-flex" />

        <Badge
          variant="neutral"
          icon={<UserRound className="size-3.5" />}
          className="hidden md:inline-flex"
        >
          No Active Auth Session
        </Badge>
      </>
    );
  }

  if (auth.status === 'authenticated' && auth.session !== null) {
    if (auth.hasRole('patient') && !auth.hasAnyRole(['researcher_analyst', 'clinician_reviewer', 'ml_operator', 'system_admin'])) {
      return <><Badge variant="info" icon={<UserCheck className="size-3.5" />}>{auth.session.displayName ?? 'Participant'}</Badge><Button variant="outline" size="sm" onClick={auth.signOut} leftIcon={<LogOut className="size-3.5" />}>Sign Out</Button></>;
    }
    const expiryTime = new Date(auth.session.expiresAtIso).toLocaleTimeString([], {
      hour: '2-digit',
      minute: '2-digit',
    });
    const sessionLabel =
      auth.session.accountStatus === 'PENDING_ACTIVATION'
        ? 'Pending Activation'
        : auth.session.accountStatus === 'SUSPENDED'
          ? 'Account Suspended'
          : auth.authMode === 'bff-oidc'
            ? 'OIDC BFF Session Active'
            : 'In-Memory Session Active';

    const badgeStatus =
      auth.session.accountStatus === 'PENDING_ACTIVATION'
        ? 'warning'
        : auth.session.accountStatus === 'SUSPENDED'
          ? 'error'
          : 'active';

    return (
      <>
        <StatusBadge status={badgeStatus} label={sessionLabel} />

        <Badge
          variant="info"
          mono
          icon={<UserCheck className="size-3.5" />}
          className="max-w-56 min-w-0 truncate"
          title={auth.session.displayName ?? auth.session.subject}
        >
          {auth.session.displayName ?? auth.session.subject}
        </Badge>

        <Badge variant="neutral" mono className="hidden md:inline-flex" title={auth.activeTenantId ?? 'Default active tenant binding'}>
          {auth.activeTenantId ? `Tenant ${auth.activeTenantId.slice(0, 8)}…` : 'Tenant: Default'}
        </Badge>

        <Badge variant="neutral" mono className="hidden sm:inline-flex">
          {auth.authMode === 'bff-oidc'
            ? auth.session.roles.join(', ') || auth.session.accountStatus || 'authenticated'
            : `${auth.session.roles.join(', ') || 'authenticated'} · exp ${expiryTime}`}
        </Badge>

        <Button
          variant="outline"
          size="sm"
          onClick={auth.signOut}
          leftIcon={<LogOut className="size-3.5" />}
        >
          Sign Out
        </Button>
      </>
    );
  }

  return (
    <>
      <Tooltip>
        <TooltipTrigger asChild>
          <button
            type="button"
            className="inline-flex cursor-help rounded-sm focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
            aria-label={
              auth.status === 'error'
                ? 'Auth Error — API client authentication error'
                : 'Backend Unconnected — API client ready without active session'
            }
          >
            <StatusBadge
              status={auth.status === 'error' ? 'error' : 'unconnected'}
              label={auth.status === 'error' ? 'Auth Error' : 'Backend Unconnected'}
            />
          </button>
        </TooltipTrigger>
        <TooltipContent side="bottom" align="end">
          API client targets relative /api/v1 gateway. Sign in to obtain an in-memory bearer token
          when running against Spring Boot.
        </TooltipContent>
      </Tooltip>

      <Badge
        variant="neutral"
        icon={<UserRound className="size-3.5" />}
        className="hidden md:inline-flex"
      >
        No Active Auth Session
      </Badge>

      <Button
        variant="outline"
        size="sm"
        disabled={auth.status === 'loading'}
        onClick={() => {
          if (auth.authMode === 'bff-oidc') {
            auth.signInWithOidc();
          } else {
            setDialogOpen(true);
          }
        }}
        leftIcon={<KeyRound className="size-3.5" />}
      >
        {auth.authMode === 'bff-oidc' ? 'Sign In with SSO' : 'Sign In'}
      </Button>

      {auth.authMode !== 'bff-oidc' && (
        <LocalDevAuthDialog open={dialogOpen} onOpenChange={setDialogOpen} />
      )}
    </>
  );
}
