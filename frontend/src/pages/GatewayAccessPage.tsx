import { useState } from 'react';
import { Link } from 'react-router';
import { ArrowLeft, ShieldCheck } from 'lucide-react';
import { useAuth } from '@/lib/auth';
import { useModelsQuery } from '@/hooks';
import {
  Badge,
  Button,
  Card,
  CardContent,
  CardDescription,
  CardHeader,
  CardTitle,
  ErrorState,
  LoadingState,
  StatusBadge,
} from '@/components/ui';

export function GatewayAccessPage() {
  const { session } = useAuth();
  const [modelsRequested, setModelsRequested] = useState(false);
  const modelsQuery = useModelsQuery(modelsRequested);

  return (
    <div className="space-y-6">
      <section aria-labelledby="gateway-access-heading" className="space-y-2">
        <div className="flex flex-wrap items-center gap-2">
          <StatusBadge status="active" label="Protected Route · Active" />
          <Badge variant="info" mono icon={<ShieldCheck className="size-3.5" />}>
            Role-Guarded Workspace
          </Badge>
        </div>
        <h1
          id="gateway-access-heading"
          className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl"
        >
          Authenticated Gateway Session
        </h1>
        <p className="max-w-2xl text-sm text-ink-secondary">
          Active session verified inside ProtectedRoute and RequireRole. Backend Spring Security
          authorization remains authoritative on all /api/v1 requests.
        </p>
      </section>

      <Card as="section" aria-labelledby="session-summary-heading">
        <CardHeader>
          <CardTitle id="session-summary-heading">Active Session Context</CardTitle>
          <CardDescription>Parsed non-authoritative UI claims from the in-memory JWT.</CardDescription>
        </CardHeader>
        <CardContent className="space-y-3 text-sm">
          <div className="flex flex-wrap items-center gap-2">
            <span className="font-medium text-ink-secondary">Subject:</span>
            <Badge variant="info" mono>
              {session?.subject ?? 'Unknown'}
            </Badge>
          </div>
          <div className="flex flex-wrap items-center gap-2">
            <span className="font-medium text-ink-secondary">Roles:</span>
            {session?.roles.map((role) => (
              <Badge key={role} variant="neutral" mono>
                {role}
              </Badge>
            ))}
          </div>
          <div className="flex flex-wrap items-center gap-2 pt-2">
            <Button
              variant="primary"
              size="sm"
              loading={modelsQuery.isFetching}
              onClick={() => {
                if (!modelsRequested) {
                  setModelsRequested(true);
                } else {
                  void modelsQuery.refetch();
                }
              }}
            >
              Query /api/v1/models
            </Button>
            <Button asChild variant="outline" size="sm">
              <Link to="/">
                <ArrowLeft className="size-3.5" aria-hidden="true" />
                <span>Return to Overview</span>
              </Link>
            </Button>
          </div>

          {modelsQuery.isLoading && <LoadingState label="Loading model registry" />}
          {modelsQuery.isError && (
            <ErrorState
              title={modelsQuery.error.title}
              description={modelsQuery.error.message}
              code={modelsQuery.error.code}
              onRetry={() => void modelsQuery.refetch()}
            />
          )}
          {modelsQuery.isSuccess && (
            <Badge variant="success" mono>
              Verified {modelsQuery.data.length} model(s) from Spring Boot
            </Badge>
          )}
        </CardContent>
      </Card>
    </div>
  );
}
