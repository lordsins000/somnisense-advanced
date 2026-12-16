import type { ReactNode } from 'react';
import { Link } from 'react-router';
import { ArrowLeft } from 'lucide-react';
import type { SomnisenseRole } from '@/types/api';
import { useAuth } from '@/lib/auth';
import { Button, ErrorState } from '@/components/ui';

export interface RequireRoleProps {
  allowedRoles: readonly SomnisenseRole[];
  children: ReactNode;
}

export function RequireRole({ allowedRoles, children }: RequireRoleProps) {
  const { status, session, hasAnyRole } = useAuth();

  if (status !== 'authenticated' || session === null) {
    return (
      <div className="space-y-4">
        <h1 className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl">
          Authentication Required
        </h1>
        <ErrorState
          title="Authentication Required"
          description="Sign in before accessing role-restricted workspace tools."
          code="UNAUTHORIZED"
          action={
            <Button asChild variant="outline" size="sm">
              <Link to="/">Return to Overview</Link>
            </Button>
          }
        />
      </div>
    );
  }

  if (!hasAnyRole(allowedRoles)) {
    return (
      <div className="space-y-4">
        <h1 className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl">
          Role Access Restricted
        </h1>
        <ErrorState
          title="Role Access Restricted"
          description={`This view requires one of [${allowedRoles.join(', ')}]. Current session roles (${session.roles.join(', ') || 'none'}) remain governed by Spring Boot backend authorization.`}
          code="ROLE_RESTRICTED"
          action={
            <Button asChild variant="outline" size="sm">
              <Link to="/">
                <ArrowLeft className="size-3.5" aria-hidden="true" />
                <span>Return to Overview</span>
              </Link>
            </Button>
          }
        />
      </div>
    );
  }

  return <>{children}</>;
}
