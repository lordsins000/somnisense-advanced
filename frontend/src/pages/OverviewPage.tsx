import { Link } from 'react-router';
import { Activity, ArrowRight, FileAudio, FlaskConical, ShieldCheck, Users } from 'lucide-react';
import { useModelsQuery, useSessionsQuery } from '@/hooks';
import { useAuth } from '@/lib/auth';
import type { SomnisenseRole } from '@/types/api';
import { Badge, Button, Card, CardContent, CardDescription, CardHeader, CardTitle, ErrorState, LoadingState } from '@/components/ui';

const SHORTCUTS = [
  { path: '/recordings', title: 'Recordings', description: 'Add a study recording or review available sessions.', icon: FileAudio, roles: ['researcher_analyst', 'clinician_reviewer', 'system_admin'] },
  { path: '/signal-quality', title: 'Signal quality', description: 'Review available quality assessments.', icon: ShieldCheck, roles: ['researcher_analyst', 'clinician_reviewer', 'system_admin'] },
  { path: '/inference-runs', title: 'Analysis', description: 'Check analysis runs and processing status.', icon: Activity, roles: ['researcher_analyst', 'clinician_reviewer', 'system_admin'] },
  { path: '/patients', title: 'Participants', description: 'Manage participant records and consent links.', icon: Users, roles: ['researcher_analyst', 'clinician_reviewer', 'system_admin'] },
  { path: '/research', title: 'Research models', description: 'View registered research model versions.', icon: FlaskConical, roles: ['researcher_analyst', 'clinician_reviewer', 'ml_operator', 'system_admin'] },
];

export function OverviewPage() {
  const auth = useAuth();
  const canSeeSessions = auth.hasAnyRole(['researcher_analyst', 'clinician_reviewer', 'system_admin']);
  const sessions = useSessionsQuery(canSeeSessions);
  const models = useModelsQuery(true);
  const greeting = auth.session?.displayName?.split(' ')[0] ?? 'Welcome';
  const shortcuts = SHORTCUTS.filter((item) => auth.hasAnyRole(item.roles as readonly SomnisenseRole[]));

  return (
    <div className="space-y-7">
      <section className="rounded-2xl border border-border bg-panel px-5 py-7 sm:px-8 sm:py-9">
        <Badge variant="info">Research workspace</Badge>
        <h1 className="mt-3 text-2xl font-semibold tracking-tight sm:text-3xl">{greeting}, here’s your workspace.</h1>
        <p className="mt-2 max-w-2xl text-sm leading-6 text-ink-secondary">Choose a task to continue. You’ll only see tools available to your assigned account role.</p>
        <div className="mt-6 flex flex-wrap gap-3">
          {auth.hasAnyRole(['researcher_analyst']) && <Button asChild variant="primary"><Link to="/recordings">Add a recording <ArrowRight className="ml-2 size-4" /></Link></Button>}
          <Button asChild variant="secondary"><Link to="/inference-runs">Review analysis</Link></Button>
        </div>
      </section>

      <section aria-label="Workspace summary" className="grid gap-4 sm:grid-cols-2">
        {canSeeSessions && <Card><CardHeader><CardDescription>Accessible recordings</CardDescription><CardTitle className="text-3xl">{sessions.isLoading ? '—' : sessions.error ? 'Unavailable' : sessions.data?.length ?? 0}</CardTitle></CardHeader><CardContent className="text-xs text-ink-muted">Count from your current account’s session access.</CardContent></Card>}
        <Card><CardHeader><CardDescription>Registered research models</CardDescription><CardTitle className="text-3xl">{models.isLoading ? '—' : models.error ? 'Unavailable' : models.data?.length ?? 0}</CardTitle></CardHeader><CardContent className="text-xs text-ink-muted">Count from the model registry.</CardContent></Card>
      </section>
      {(sessions.error || models.error) && <ErrorState title="Some workspace information could not be loaded" description="Retry the affected section or check your connection and account access." code="WORKSPACE_DATA_UNAVAILABLE" />}
      {(sessions.isFetching || models.isFetching) && <LoadingState label="Updating workspace information…" />}

      <section aria-labelledby="tasks-heading">
        <div className="mb-3"><h2 id="tasks-heading" className="text-lg font-semibold">Your tools</h2><p className="mt-1 text-sm text-ink-muted">Open a workspace to continue.</p></div>
        <div className="grid gap-4 md:grid-cols-2 xl:grid-cols-3">
          {shortcuts.map(({ path, title, description, icon: Icon }) => <Link key={path} to={path} className="group rounded-xl focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"><Card className="h-full transition-colors group-hover:border-accent-border"><CardContent className="flex h-full items-start gap-4 p-5"><span className="flex size-10 shrink-0 items-center justify-center rounded-lg bg-accent-soft text-accent"><Icon className="size-5" /></span><span><span className="font-semibold text-ink">{title}</span><span className="mt-1 block text-sm leading-5 text-ink-secondary">{description}</span><span className="mt-3 inline-flex items-center text-xs font-medium text-accent">Open <ArrowRight className="ml-1 size-3.5" /></span></span></CardContent></Card></Link>)}
        </div>
      </section>
      <p className="text-xs leading-5 text-ink-muted">This is a research workspace, not a clinical service. Results are not medical advice or a diagnosis.</p>
    </div>
  );
}
