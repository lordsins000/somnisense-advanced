import { useState } from 'react';
import { Link } from 'react-router';
import { ArrowRight, CheckCircle2, Database, Globe, KeyRound, Lock, RefreshCw, Server, ShieldAlert } from 'lucide-react';
import { NAV_ITEMS } from '@/config/navigation';
import { useModelsQuery, useGatewayHealthQuery } from '@/hooks';
import { useOptionalAuth } from '@/lib/auth';
import { LocalDevAuthDialog } from '@/components/auth';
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
  Separator,
  StatusBadge,
} from '@/components/ui';

interface TopologyNode {
  layer: string;
  title: string;
  endpoint: string;
  exposure: string;
  description: string;
  icon: typeof Globe;
}

const TOPOLOGY_NODES: readonly TopologyNode[] = [
  {
    layer: 'Presentation Tier',
    title: 'React 19 SPA',
    endpoint: 'Browser Context',
    exposure: 'Public UI',
    description:
      'Communicates exclusively with the Spring Boot gateway over relative /api/v1 routes without storing credentials in browser web storage.',
    icon: Globe,
  },
  {
    layer: 'Control Plane',
    title: 'Spring Boot Gateway',
    endpoint: 'Same-Origin /api/v1 Edge',
    exposure: 'Sole API Edge',
    description:
      'Owns RBAC, session assignment checks, finalization validation, append-only auditing, and service orchestration.',
    icon: Server,
  },
  {
    layer: 'Persistence & Internal Services',
    title: 'PostgreSQL · FastAPI · Simulator',
    endpoint: 'Private Server Network',
    exposure: 'Internal Only',
    description:
      'Relational storage and Python inference/simulator runtimes remain strictly server-side behind authenticated internal boundaries.',
    icon: Database,
  },
];

function GatewayVerificationCard() {
  const auth = useOptionalAuth();
  const [healthRequested, setHealthRequested] = useState(false);
  const [modelsRequestedSessionKey, setModelsRequestedSessionKey] = useState<string | null>(null);
  const [authDialogOpen, setAuthDialogOpen] = useState(false);

  const currentSessionKey =
    auth?.status === 'authenticated' && auth.session !== null
      ? (auth.session.sessionId ?? `${auth.session.subject}:${auth.session.expiresAtIso}`)
      : null;
  const modelsRequestedForCurrentSession =
    currentSessionKey !== null && modelsRequestedSessionKey === currentSessionKey;

  const healthQuery = useGatewayHealthQuery(healthRequested && auth !== null);
  const modelsQuery = useModelsQuery(modelsRequestedForCurrentSession);

  if (auth === null) {
    return null;
  }

  return (
    <Card as="section" aria-labelledby="gateway-verify-heading">
      <CardHeader>
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div>
            <CardTitle id="gateway-verify-heading">Gateway &amp; Authentication Foundation</CardTitle>
            <CardDescription>
              On-demand verification against the Spring Boot /actuator/health and /api/v1/models endpoints.
            </CardDescription>
          </div>
          <Badge variant="info" mono>
            Workstation Edge
          </Badge>
        </div>
      </CardHeader>
      <CardContent className="space-y-4">
        <div className="flex flex-wrap items-center gap-2.5">
          <Button
            variant="outline"
            size="sm"
            loading={healthQuery.isFetching}
            leftIcon={<RefreshCw className="size-3.5" />}
            onClick={() => {
              if (!healthRequested) {
                setHealthRequested(true);
              } else {
                void healthQuery.refetch();
              }
            }}
          >
            Check Gateway Health
          </Button>

          {auth.status !== 'authenticated' ? (
            <Button
              variant="primary"
              size="sm"
              leftIcon={<KeyRound className="size-3.5" />}
              onClick={() => {
                if (auth.authMode === 'bff-oidc') {
                  auth.signInWithOidc();
                } else {
                  setAuthDialogOpen(true);
                }
              }}
            >
              {auth.authMode === 'bff-oidc' ? 'Sign In with SSO' : 'Sign In (Local Dev Auth)'}
            </Button>
          ) : (
            <Button
              variant="primary"
              size="sm"
              loading={modelsQuery.isFetching}
              leftIcon={<CheckCircle2 className="size-3.5" />}
              onClick={() => {
                if (!modelsRequestedForCurrentSession) {
                  setModelsRequestedSessionKey(currentSessionKey);
                } else {
                  void modelsQuery.refetch();
                }
              }}
            >
              Verify Protected API (/api/v1/models)
            </Button>
          )}

          <Button asChild variant="ghost" size="sm">
            <Link to="/gateway-access">
              <span>Inspect protected route guard</span>
              <ArrowRight className="size-3.5" aria-hidden="true" />
            </Link>
          </Button>
        </div>

        {auth.terminationReason && auth.status === 'unauthenticated' && auth.error && (
          <ErrorState
            title={auth.error.title}
            description={auth.error.message}
            code={auth.error.code}
            onRetry={auth.clearError}
            retryLabel="Dismiss"
          />
        )}

        {healthQuery.isLoading && <LoadingState label="Checking Spring Boot /actuator/health" />}
        {healthQuery.isError && (
          <ErrorState
            title={healthQuery.error.title}
            description={healthQuery.error.message}
            code={healthQuery.error.code}
            onRetry={() => void healthQuery.refetch()}
          />
        )}
        {healthQuery.isSuccess && (
          <div className="flex items-center justify-between rounded-md border border-status-success-border bg-status-success-bg px-3 py-2 text-xs text-status-success-fg">
            <span className="font-medium">Spring Boot Gateway Health</span>
            <Badge variant="success" mono>
              {healthQuery.data.status}
            </Badge>
          </div>
        )}

        {modelsQuery.isLoading && <LoadingState label="Querying /api/v1/models" />}
        {modelsQuery.isError && (
          <ErrorState
            title={modelsQuery.error.title}
            description={modelsQuery.error.message}
            code={modelsQuery.error.code}
            onRetry={() => void modelsQuery.refetch()}
          />
        )}
        {modelsQuery.isSuccess && (
          <div className="space-y-2 rounded-md border border-border bg-subtle p-3">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <span className="text-xs font-semibold text-ink">
                Authenticated Registry Response (/api/v1/models)
              </span>
              <Badge variant="success" mono>
                {modelsQuery.data.length} model(s) returned
              </Badge>
            </div>
            {modelsQuery.data.length > 0 && (
              <ul role="list" className="divide-y divide-border text-xs">
                {modelsQuery.data.map((model) => (
                  <li key={model.modelVersionId} className="flex flex-wrap items-center justify-between gap-2 py-1.5">
                    <span className="font-mono font-medium text-ink">{model.modelTag}</span>
                    <span className="text-ink-muted">
                      {model.architecture} · {model.calibrationKind}
                    </span>
                  </li>
                ))}
              </ul>
            )}
          </div>
        )}
      </CardContent>
      <LocalDevAuthDialog open={authDialogOpen} onOpenChange={setAuthDialogOpen} />
    </Card>
  );
}

export function OverviewPage() {
  return (
    <div className="space-y-6">
      <section aria-labelledby="overview-heading" className="space-y-3">
        <div className="flex flex-wrap items-start justify-between gap-4">
          <div className="space-y-1.5">
            <div className="flex flex-wrap items-center gap-2">
              <StatusBadge status="active" label="Workstation Operational" />
              <StatusBadge status="warning" />
            </div>
            <h1
              id="overview-heading"
              className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl"
            >
              Overview
            </h1>
            <p className="max-w-3xl text-sm text-ink-secondary">
              SOMNISENSE ADVANCED is a non-clinical research workstation for retrospective SpO2
              and nocturnal audio signal-quality assessment, causal fusion, and abstention-aware
              event analysis. Reported event rates remain{' '}
              <span className="font-mono text-xs font-medium text-ink">
                Predicted Event Rate (/valid hr)
              </span>{' '}
              and must not be interpreted as clinical diagnosis or screening.
            </p>
          </div>
        </div>
      </section>

      <GatewayVerificationCard />

      <Card as="section" aria-labelledby="topology-heading">
        <CardHeader>
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <CardTitle id="topology-heading">Canonical Service Topology</CardTitle>
              <CardDescription>
                Architectural communication boundaries aligned with ADR-001 Decision B.
              </CardDescription>
            </div>
            <Badge variant="info" icon={<Lock className="size-3.5" />}>
              Strict Browser Isolation
            </Badge>
          </div>
        </CardHeader>
        <CardContent>
          <div className="grid gap-4 md:grid-cols-3">
            {TOPOLOGY_NODES.map((node) => {
              const Icon = node.icon;
              return (
                <div
                  key={node.title}
                  className="flex flex-col justify-between rounded-md border border-border bg-subtle p-4"
                >
                  <div className="space-y-2">
                    <div className="flex items-center justify-between gap-2">
                      <span className="text-xs font-medium text-ink-muted">{node.layer}</span>
                      <Badge variant="neutral" mono>
                        {node.exposure}
                      </Badge>
                    </div>
                    <div className="flex items-center gap-2 text-ink">
                      <Icon className="size-4 shrink-0 text-accent" aria-hidden="true" />
                      <h3 className="text-sm font-semibold">{node.title}</h3>
                    </div>
                    <p className="text-xs leading-relaxed text-ink-secondary">{node.description}</p>
                  </div>
                  <div className="mt-3 border-t border-border pt-2.5">
                    <span className="font-mono text-xs text-ink-muted tabular-nums">
                      {node.endpoint}
                    </span>
                  </div>
                </div>
              );
            })}
          </div>
        </CardContent>
      </Card>

      <div className="grid gap-6 lg:grid-cols-3">
        <Card as="section" aria-labelledby="modules-heading" className="lg:col-span-2">
          <CardHeader>
            <CardTitle id="modules-heading">Workspace Module Readiness</CardTitle>
            <CardDescription>
              All 11 workspace modules route to live Spring Boot <code className="font-mono">/api/v1</code> endpoints
              with tenant-scoped PostgreSQL authorization and zero fabricated telemetry.
            </CardDescription>
          </CardHeader>
          <CardContent className="p-0">
            <ul role="list" className="divide-y divide-border">
              {NAV_ITEMS.map((item) => {
                const Icon = item.icon;
                const isActive = item.availability === 'active';
                return (
                  <li
                    key={item.id}
                    className="flex flex-col gap-3 px-5 py-3.5 sm:flex-row sm:items-center sm:justify-between"
                  >
                    <div className="flex min-w-0 items-start gap-3">
                      <div
                        className="mt-0.5 flex size-8 shrink-0 items-center justify-center rounded-md border border-border bg-subtle text-ink-secondary"
                        aria-hidden="true"
                      >
                        <Icon className="size-4" />
                      </div>
                      <div className="min-w-0 space-y-0.5">
                        <div className="flex flex-wrap items-center gap-2">
                          <span className="text-sm font-semibold text-ink">{item.label}</span>
                          <StatusBadge
                            status={isActive ? 'active' : 'planned'}
                            label={
                              isActive ? `Active · ${item.targetMilestone}` : `Planned · ${item.targetMilestone}`
                            }
                          />
                        </div>
                        <p className="text-xs text-ink-muted">{item.summary}</p>
                        <p className="font-mono text-[11px] text-ink-secondary tabular-nums">
                          {item.plannedApiPrefix}
                        </p>
                      </div>
                    </div>

                    {!isActive && (
                      <Button asChild variant="outline" size="sm" className="shrink-0 self-start sm:self-center">
                        <Link to={item.path}>
                          <span>Module status</span>
                          <ArrowRight className="size-3.5" aria-hidden="true" />
                        </Link>
                      </Button>
                    )}
                  </li>
                );
              })}
            </ul>
          </CardContent>
        </Card>

        <Card as="section" aria-labelledby="guardrails-heading">
          <CardHeader>
            <CardTitle id="guardrails-heading">Security &amp; State Boundaries</CardTitle>
            <CardDescription>Design system, accessibility, and authentication posture.</CardDescription>
          </CardHeader>
          <CardContent className="space-y-4 text-xs text-ink-secondary">
            <div className="space-y-1.5">
              <h3 className="text-sm font-semibold text-ink">Honest State Presentation</h3>
              <p>
                Zero synthetic patient records, mock recording counts, or placeholder model scores
                are rendered in this milestone.
              </p>
            </div>
            <Separator />
            <div className="space-y-1.5">
              <h3 className="text-sm font-semibold text-ink">Design System Tokens</h3>
              <p>
                Centralized Tailwind CSS 4 variables enforce light-first contrast, tabular numeric
                formatting, reduced-motion support, and future dark-mode overrides via{' '}
                <code className="rounded bg-subtle px-1 py-0.5 text-[11px] text-ink">
                  [data-theme=&quot;dark&quot;]
                </code>
                .
              </p>
            </div>
            <Separator />
            <div className="flex items-start gap-2 rounded-md border border-status-warning-border bg-status-warning-bg p-3 text-status-warning-fg">
              <ShieldAlert className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
              <p className="leading-relaxed">
                Bearer sessions stay strictly in runtime memory (never persisted to browser web
                storage) and purge cached queries immediately on sign-out, expiry, or HTTP 401.
              </p>
            </div>
          </CardContent>
        </Card>
      </div>
    </div>
  );
}
