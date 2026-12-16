import { Link, useLocation } from 'react-router';
import { ArrowLeft, Compass } from 'lucide-react';
import { Badge, Button, EmptyState } from '@/components/ui';

export function NotFoundPage() {
  const location = useLocation();

  return (
    <div className="space-y-6">
      <section aria-labelledby="not-found-heading" className="space-y-1.5">
        <h1
          id="not-found-heading"
          className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl"
        >
          Route Not Found
        </h1>
        <p className="text-sm text-ink-secondary">
          No workspace view is registered for the requested path.
        </p>
      </section>

      <EmptyState
        icon={<Compass className="size-5" />}
        badge={<Badge variant="warning" mono>HTTP 404 · UNKNOWN ROUTE</Badge>}
        title="The requested workspace route does not exist"
        description={`Path "${location.pathname}" is not part of the SOMNISENSE ADVANCED workspace route registry.`}
        action={
          <Button asChild variant="primary" size="md">
            <Link to="/">
              <ArrowLeft className="size-4" aria-hidden="true" />
              <span>Return to Overview</span>
            </Link>
          </Button>
        }
      />
    </div>
  );
}
