import { Link } from 'react-router';
import { Building2, LogOut } from 'lucide-react';
import type { ApiClientError } from '@/lib/api';
import { Button, ErrorState } from '@/components/ui';

export interface AccountLifecycleErrorStateProps {
  error: ApiClientError;
  onRetry?: () => void;
  onSignOut?: () => void;
}

export function AccountLifecycleErrorState({
  error,
  onRetry,
  onSignOut,
}: AccountLifecycleErrorStateProps) {
  if (error.code === 'ACCOUNT_SUSPENDED' || error.code === 'ACCOUNT_PENDING_ACTIVATION') {
    const isSuspended = error.code === 'ACCOUNT_SUSPENDED';
    return (
      <ErrorState
        title={isSuspended ? 'Account Suspended' : 'Account Pending Activation'}
        description={
          isSuspended
            ? 'Your account has been suspended by an administrator. Workspace API access is disabled until an administrator reactivates your account.'
            : 'Your account is pending administrator activation and role assignment before workspace APIs become available.'
        }
        code={error.code}
        action={
          <div className="flex flex-wrap items-center gap-2">
            {onSignOut && (
              <Button
                type="button"
                variant="outline"
                size="sm"
                leftIcon={<LogOut className="size-3.5" />}
                onClick={onSignOut}
              >
                Sign Out
              </Button>
            )}
            <Button asChild variant="outline" size="sm">
              <Link to="/">Return to Overview</Link>
            </Button>
          </div>
        }
      />
    );
  }

  if (error.code === 'TENANT_CONTEXT_REQUIRED') {
    return (
      <ErrorState
        title="Active Tenant Context Required"
        description="Select or bind an active tenant workspace in Settings before accessing tenant-scoped records."
        code={error.code}
        action={
          <div className="flex flex-wrap items-center gap-2">
            <Button asChild variant="primary" size="sm" leftIcon={<Building2 className="size-3.5" />}>
              <Link to="/settings">Select Active Tenant</Link>
            </Button>
            {onRetry && (
              <Button type="button" variant="outline" size="sm" onClick={onRetry}>
                Retry
              </Button>
            )}
          </div>
        }
      />
    );
  }

  return (
    <ErrorState
      title={error.title}
      description={error.message}
      code={error.code}
      onRetry={onRetry}
    />
  );
}
