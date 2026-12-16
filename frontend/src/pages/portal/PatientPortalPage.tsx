import { Link } from 'react-router';
import { HeartHandshake, ShieldAlert } from 'lucide-react';
import { useOwnPatientConsentQuery, useOwnPatientSummaryQuery } from '@/hooks';
import { useAuth } from '@/lib/auth';
import { PatientConsentCard, PatientSummarySection } from '@/components/portal';
import { Badge, Button, StatusBadge } from '@/components/ui';

export function PatientPortalPage() {
  const { activeTenantId, hasRole } = useAuth();
  const isPatient = hasRole('patient');

  const consentQuery = useOwnPatientConsentQuery(isPatient);
  const consent = consentQuery.data;
  const isSummaryAllowed =
    isPatient && consent?.linked === true && consent.effectiveStatus === 'GRANTED';
  const summaryQuery = useOwnPatientSummaryQuery(isSummaryAllowed);

  return (
    <div className="space-y-6">
      <section aria-labelledby="patient-portal-heading" className="space-y-2">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div className="flex flex-wrap items-center gap-2">
            <Badge variant="info" mono>
              M5
            </Badge>
            <StatusBadge status="active" label="Patient Portal" />
            <Badge variant="neutral" mono>
              {activeTenantId ? `Tenant: ${activeTenantId.slice(0, 8)}...` : 'Default Tenant Context'}
            </Badge>
          </div>
          <Button asChild variant="outline" size="sm">
            <Link to="/settings">Account &amp; Tenant Settings</Link>
          </Button>
        </div>

        <div className="flex items-center gap-2">
          <HeartHandshake className="size-6 text-accent" aria-hidden="true" />
          <h1
            id="patient-portal-heading"
            className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl"
          >
            Personal Research Portal
          </h1>
        </div>
        <p className="max-w-3xl text-sm leading-relaxed text-ink-muted">
          Review your active <code>PORTAL_SUMMARY_READ</code> consent status, exercise consent
          withdrawal at any time, and inspect strictly sanitized research session summaries.
        </p>
      </section>

      <div
        role="note"
        className="flex items-start gap-2.5 rounded-md border border-status-warning-border bg-status-warning-bg px-4 py-3 text-xs text-status-warning-fg"
      >
        <ShieldAlert className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
        <p className="leading-relaxed">
          <strong>Important Non-Clinical Notice:</strong> SOMNISENSE ADVANCED is a research
          prototype, not a medical diagnostic, clinical screening, or treatment service. Never use
          these research summaries for medical decisions.
        </p>
      </div>

      <PatientConsentCard
        consent={consent}
        isLoading={consentQuery.isLoading}
        isFetching={consentQuery.isFetching}
        error={consentQuery.error}
        onRetry={() => void consentQuery.refetch()}
      />

      <PatientSummarySection
        linked={consent?.linked ?? false}
        effectiveConsentStatus={consent?.effectiveStatus}
        consentLoading={consentQuery.isLoading}
        consentError={consentQuery.error}
        summary={summaryQuery.data}
        isLoading={summaryQuery.isLoading}
        isFetching={summaryQuery.isFetching}
        error={summaryQuery.error}
        onRetry={() => void summaryQuery.refetch()}
      />
    </div>
  );
}

export default PatientPortalPage;
