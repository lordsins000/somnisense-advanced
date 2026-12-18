import { useState } from 'react';
import { Link } from 'react-router';
import { FileAudio, FileText, HeartHandshake, Settings, ShieldAlert } from 'lucide-react';
import { useOwnPatientConsentQuery, useOwnPatientSummaryQuery } from '@/hooks';
import { useAuth } from '@/lib/auth';
import { PatientConsentCard, PatientSummarySection } from '@/components/portal';
import { Button, Card, CardContent, StatusBadge } from '@/components/ui';

type PortalTab = 'home' | 'recordings' | 'reports' | 'add' | 'account';
const TABS: readonly { id: PortalTab; label: string; icon: typeof FileAudio }[] = [
  { id: 'home', label: 'Home', icon: HeartHandshake },
  { id: 'recordings', label: 'My recordings', icon: FileAudio },
  { id: 'reports', label: 'My reports', icon: FileText },
  { id: 'add', label: 'Add a recording', icon: FileAudio },
  { id: 'account', label: 'My account', icon: Settings },
];

export function PatientPortalPage() {
  const { hasRole } = useAuth();
  const [tab, setTab] = useState<PortalTab>('home');
  const isPatient = hasRole('patient');
  const consentQuery = useOwnPatientConsentQuery(isPatient);
  const consent = consentQuery.data;
  const isSummaryAllowed = isPatient && consent?.linked === true && consent.effectiveStatus === 'GRANTED';
  const summaryQuery = useOwnPatientSummaryQuery(isSummaryAllowed);
  const showSummary = tab === 'home' || tab === 'recordings' || tab === 'reports';

  return (
    <div className="space-y-6">
      <section className="rounded-2xl border border-border bg-panel p-5 sm:p-7">
        <div className="flex flex-wrap items-start justify-between gap-4">
          <div>
            <div className="flex items-center gap-2"><HeartHandshake className="size-5 text-accent" /><StatusBadge status="active" label="Participant portal" /></div>
            <h1 className="mt-3 text-2xl font-semibold tracking-tight sm:text-3xl">Your research portal</h1>
            <p className="mt-2 max-w-2xl text-sm leading-6 text-ink-secondary">See recording summaries shared with your account and manage your sharing consent.</p>
          </div>
          <Button asChild variant="outline" size="sm"><Link to="/settings">Account details</Link></Button>
        </div>
      </section>

      <nav aria-label="Participant portal sections" className="flex gap-2 overflow-x-auto pb-1">
        {TABS.map(({ id, label, icon: Icon }) => <Button key={id} variant={tab === id ? 'secondary' : 'ghost'} size="sm" className="min-h-11 shrink-0" aria-current={tab === id ? 'page' : undefined} onClick={() => setTab(id)}><Icon className="mr-1.5 size-4" />{label}</Button>)}
      </nav>

      {tab === 'home' && <><Card><CardContent className="p-5"><h2 className="font-semibold">Welcome</h2><p className="mt-1 text-sm text-ink-secondary">Your recordings and reports appear here when your account is linked and sharing consent is active.</p></CardContent></Card><PatientConsentCard consent={consent} isLoading={consentQuery.isLoading} isFetching={consentQuery.isFetching} error={consentQuery.error} onRetry={() => void consentQuery.refetch()} /></>}

      {tab === 'add' && <Card><CardContent className="flex items-start gap-3 p-5"><FileAudio className="mt-0.5 size-5 shrink-0 text-ink-muted" /><div><h2 className="font-semibold">Recording upload is not available here</h2><p className="mt-1 text-sm leading-6 text-ink-secondary">Participant uploads are not supported by this portal. Please contact your study team to share a recording.</p></div></CardContent></Card>}

      {tab === 'account' && <><PatientConsentCard consent={consent} isLoading={consentQuery.isLoading} isFetching={consentQuery.isFetching} error={consentQuery.error} onRetry={() => void consentQuery.refetch()} /><Card><CardContent className="flex items-center justify-between gap-4 p-5"><div><h2 className="font-semibold">Account information</h2><p className="mt-1 text-sm text-ink-secondary">Review the account information associated with your sign-in.</p></div><Button asChild variant="outline" size="sm"><Link to="/settings"><Settings className="mr-2 size-4" />Open account</Link></Button></CardContent></Card></>}

      {showSummary && <>
        {tab !== 'home' && <div><h2 className="text-lg font-semibold">{tab === 'recordings' ? 'My recordings' : 'My reports'}</h2><p className="mt-1 text-sm text-ink-muted">Information shared with your account by your study team.</p></div>}
        {tab === 'home' && <div className="grid gap-3 sm:grid-cols-2"><Card><CardContent className="p-4"><p className="text-sm text-ink-muted">Recording summaries</p><p className="mt-1 text-2xl font-semibold">{summaryQuery.data?.sessionCount ?? '—'}</p></CardContent></Card><Card><CardContent className="p-4"><p className="text-sm text-ink-muted">Sharing consent</p><p className="mt-1"><StatusBadge status={consent?.effectiveStatus === 'GRANTED' ? 'active' : 'warning'} label={consent?.effectiveStatus === 'GRANTED' ? 'Active' : consentQuery.isLoading ? 'Checking' : 'Not active'} /></p></CardContent></Card></div>}
        <PatientSummarySection linked={consent?.linked ?? false} effectiveConsentStatus={consent?.effectiveStatus} consentLoading={consentQuery.isLoading} consentError={consentQuery.error} summary={summaryQuery.data} isLoading={summaryQuery.isLoading} isFetching={summaryQuery.isFetching} error={summaryQuery.error} onRetry={() => void summaryQuery.refetch()} />
      </>}

      <div role="note" className="flex items-start gap-2.5 rounded-md border border-status-warning-border bg-status-warning-bg px-4 py-3 text-xs text-status-warning-fg"><ShieldAlert className="mt-0.5 size-4 shrink-0" /><p className="leading-relaxed"><strong>Research information only.</strong> This portal does not provide medical advice, diagnosis, or emergency services. Do not use research summaries to make medical decisions.</p></div>
    </div>
  );
}

export default PatientPortalPage;
