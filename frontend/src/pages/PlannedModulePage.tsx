import { Link } from 'react-router';
import { ArrowLeft, Wrench } from 'lucide-react';
import type { NavItem } from '@/config/navigation';
import {
  Badge,
  Button,
  Card,
  CardContent,
  CardDescription,
  CardHeader,
  CardTitle,
  EmptyState,
  StatusBadge,
} from '@/components/ui';

export interface PlannedModulePageProps {
  item: NavItem;
}

export function PlannedModulePage({ item }: PlannedModulePageProps) {
  return (
    <div className="space-y-6">
      <section aria-labelledby="planned-heading" className="space-y-2">
        <div className="flex flex-wrap items-center gap-2">
          <StatusBadge status="planned" label={`Under Development · ${item.targetMilestone}`} />
          <Badge variant="neutral" mono>
            {item.plannedApiPrefix}
          </Badge>
        </div>
        <h1
          id="planned-heading"
          className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl"
        >
          {item.label}
        </h1>
        <p className="max-w-2xl text-sm text-ink-secondary">{item.summary}</p>
      </section>

      <EmptyState
        icon={<Wrench className="size-5" />}
        badge={<Badge variant="info" mono>{item.targetMilestone}</Badge>}
        title={`${item.label} is not yet connected in M1-D0`}
        description="This workspace area is intentionally disabled while backend integration and interactive scientific visualizations are staged for upcoming milestones. No placeholder API calls or fabricated telemetry are loaded here."
        action={
          <Button asChild variant="outline" size="md">
            <Link to="/">
              <ArrowLeft className="size-4" aria-hidden="true" />
              <span>Return to Overview</span>
            </Link>
          </Button>
        }
      />

      <Card as="section" aria-labelledby="integration-contract-heading">
        <CardHeader>
          <CardTitle id="integration-contract-heading">Planned Integration Boundary</CardTitle>
          <CardDescription>
            Reserved Spring Boot edge route for {item.label.toLowerCase()} workflows.
          </CardDescription>
        </CardHeader>
        <CardContent className="flex flex-wrap items-center justify-between gap-3 text-xs text-ink-secondary">
          <span>
            Browser requests will communicate solely with the Spring Boot API gateway without
            direct access to internal inference or simulator services.
          </span>
          <code className="rounded border border-border bg-subtle px-2 py-1 font-mono text-ink tabular-nums">
            {item.plannedApiPrefix}
          </code>
        </CardContent>
      </Card>
    </div>
  );
}
