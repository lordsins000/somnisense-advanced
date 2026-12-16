import { useState, type ReactNode } from 'react';
import { Link, Outlet } from 'react-router';
import { ArrowLeft, KeyRound, Lock } from 'lucide-react';
import { useAuth } from '@/lib/auth';
import { Badge, Button, EmptyState, ErrorState, LoadingState } from '@/components/ui';
import { LocalDevAuthDialog } from './LocalDevAuthDialog';

export interface ProtectedRouteProps {
  children?: ReactNode;
  onRequestSignIn?: () => void;
}

export function ProtectedRoute({ children, onRequestSignIn }: ProtectedRouteProps) {
  const { authMode, session, status, error, terminationReason, authModeLabel, clearError, signInWithOidc, signOut } =
    useAuth();
  const [dialogOpen, setDialogOpen] = useState(false);

  if (status === 'authenticated') {
    if (session?.accountStatus === 'PENDING_ACTIVATION') {
      return (
        <div className="space-y-4">
          <h1 className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl">
            Account Pending Activation
          </h1>
          <EmptyState
            icon={<Lock className="size-5" />}
            badge={
              <Badge variant="warning" mono>
                ACCOUNT_PENDING_ACTIVATION
              </Badge>
            }
            title="Your OIDC identity has not been activated by an administrator"
            description="Authentication succeeded, but access to research APIs stays disabled until a system_admin activates your account and assigns PostgreSQL tenant roles."
            action={
              <>
                <Button variant="outline" size="md" onClick={signOut}>
                  Sign Out
                </Button>
                <Button asChild variant="outline" size="md">
                  <Link to="/">
                    <ArrowLeft className="size-4" aria-hidden="true" />
                    <span>Return to Overview</span>
                  </Link>
                </Button>
              </>
            }
          />
        </div>
      );
    }
    if (session?.accountStatus === 'SUSPENDED') {
      return (
        <div className="space-y-4">
          <h1 className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl">
            Account Suspended
          </h1>
          <EmptyState
            icon={<Lock className="size-5" />}
            badge={
              <Badge variant="danger" mono>
                ACCOUNT_SUSPENDED
              </Badge>
            }
            title="Your account has been suspended by an administrator"
            description="Access to research APIs is disabled for suspended accounts. You can sign out of your OIDC session below or contact a system administrator."
            action={
              <>
                <Button variant="outline" size="md" onClick={signOut}>
                  Sign Out
                </Button>
                <Button asChild variant="outline" size="md">
                  <Link to="/">
                    <ArrowLeft className="size-4" aria-hidden="true" />
                    <span>Return to Overview</span>
                  </Link>
                </Button>
              </>
            }
          />
        </div>
      );
    }
    return <>{children ?? <Outlet />}</>;
  }

  const handleOpenSignIn = () => {
    if (onRequestSignIn) {
      onRequestSignIn();
      return;
    }
    if (authMode === 'bff-oidc') {
      signInWithOidc();
      return;
    }
    setDialogOpen(true);
  };

  let fallbackContent: ReactNode;
  if (status === 'loading') {
    fallbackContent = (
      <>
        <h1 className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl">
          Verifying Session
        </h1>
        <LoadingState
          label="Verifying workspace session"
          description="Validating authentication state with the backend gateway."
        />
      </>
    );
  } else if (status === 'error') {
    fallbackContent = (
      <>
        <h1 className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl">
          Authentication Error
        </h1>
        <ErrorState
          title={error?.title ?? 'Authentication Error'}
          description={
            error?.message ?? 'Unable to establish an authenticated session with the backend.'
          }
          code={error?.code ?? 'AUTH_ERROR'}
          onRetry={clearError}
          retryLabel="Dismiss error"
          action={
            <Button asChild variant="outline" size="sm">
              <Link to="/">Return to Overview</Link>
            </Button>
          }
        />
      </>
    );
  } else {
    const expiredOrRejected =
      terminationReason === 'SESSION_EXPIRED' || terminationReason === 'UNAUTHORIZED_401';

    fallbackContent = (
      <>
        <h1 className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl">
          Authentication Required
        </h1>

        {expiredOrRejected && error && (
          <ErrorState
            title={error.title}
            description={error.message}
            code={error.code}
            onRetry={clearError}
            retryLabel="Acknowledge"
          />
        )}

        <EmptyState
          icon={<Lock className="size-5" />}
          badge={
            <Badge variant="info" mono>
              AUTHENTICATION REQUIRED
            </Badge>
          }
          title="Sign in to access protected research endpoints"
          description={
            authMode === 'bff-oidc'
              ? `This route requires an authenticated OIDC BFF session (${authModeLabel}). Spring Boot enforces access server-side on every /api/v1 request.`
              : `This route requires an authenticated backend bearer session (${authModeLabel}). Spring Boot enforces access server-side on every /api/v1 request.`
          }
          action={
            <>
              <Button
                variant="primary"
                size="md"
                onClick={handleOpenSignIn}
                leftIcon={<KeyRound className="size-4" />}
              >
                {authMode === 'bff-oidc' ? 'Sign In with Keycloak SSO' : 'Open Sign-In'}
              </Button>
              <Button asChild variant="outline" size="md">
                <Link to="/">
                  <ArrowLeft className="size-4" aria-hidden="true" />
                  <span>Return to Overview</span>
                </Link>
              </Button>
            </>
          }
        />
      </>
    );
  }

  return (
    <div className="space-y-4">
      {fallbackContent}
      {!onRequestSignIn && (
        <LocalDevAuthDialog open={dialogOpen} onOpenChange={setDialogOpen} />
      )}
    </div>
  );
}
