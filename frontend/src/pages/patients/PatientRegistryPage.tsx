import { useMemo, useState } from 'react';
import { Link } from 'react-router';
import { ShieldAlert, Users } from 'lucide-react';
import type { CohortOrigin, PatientRecordResponse } from '@/types/api';
import { usePatientDetailQuery, usePatientsQuery } from '@/hooks';
import { useAuth } from '@/lib/auth';
import {
  AdminPatientLinksOverviewCard,
  PatientDirectoryPanel,
  PatientProfileAndConsentPanel,
} from '@/components/patients';
import { Badge, Button, Card, CardContent, LoadingState, StatusBadge } from '@/components/ui';

interface PatientSelectionState {
  tenantId: string | null;
  patientId: string | null;
  autoSelectFirst: boolean;
}

function filterPatientsBySearch(
  patients: readonly PatientRecordResponse[],
  searchTerm: string,
): PatientRecordResponse[] {
  const q = searchTerm.trim().toLowerCase();
  if (!q) {
    return [...patients];
  }
  return patients.filter(
    (p) =>
      p.patientPseudonym.toLowerCase().includes(q) ||
      p.patientId.toLowerCase().includes(q) ||
      p.cohortOrigin.toLowerCase().includes(q),
  );
}

export function PatientRegistryPage() {
  const { activeTenantId, hasAnyRole, hasRole } = useAuth();
  const isSystemAdmin = hasRole('system_admin');
  const canCreateOrConsent = hasAnyRole(['researcher_analyst', 'system_admin']);

  const [cohortFilter, setCohortFilter] = useState<CohortOrigin | 'ALL'>('ALL');
  const [searchTerm, setSearchTerm] = useState('');
  const [selection, setSelection] = useState<PatientSelectionState>(() => ({
    tenantId: activeTenantId,
    patientId: null,
    autoSelectFirst: true,
  }));

  const patientsQuery = usePatientsQuery(cohortFilter === 'ALL' ? null : cohortFilter, true);
  const filteredPatients = useMemo(
    () => filterPatientsBySearch(patientsQuery.data ?? [], searchTerm),
    [patientsQuery.data, searchTerm],
  );

  const scopedSelection =
    selection.tenantId === activeTenantId
      ? selection
      : { tenantId: activeTenantId, patientId: null, autoSelectFirst: true };

  const currentCandidateId =
    scopedSelection.autoSelectFirst &&
    cohortFilter === 'ALL' &&
    searchTerm.trim().length === 0 &&
    scopedSelection.patientId === null
      ? (filteredPatients[0]?.patientId ?? null)
      : scopedSelection.patientId;

  const isSelectedInFiltered =
    currentCandidateId !== null &&
    filteredPatients.some((p) => p.patientId === currentCandidateId);

  const effectiveSelectedId =
    !patientsQuery.isPending && !patientsQuery.isError && isSelectedInFiltered
      ? currentCandidateId
      : null;

  const selectedDetailQuery = usePatientDetailQuery(
    effectiveSelectedId,
    Boolean(effectiveSelectedId),
  );
  const activePatient: PatientRecordResponse | null =
    effectiveSelectedId === null
      ? null
      : (selectedDetailQuery.data ??
        filteredPatients.find((p) => p.patientId === effectiveSelectedId) ??
        null);

  const handleCohortFilterChange = (nextCohort: CohortOrigin | 'ALL') => {
    setCohortFilter(nextCohort);
    const retainedId = scopedSelection.patientId ?? currentCandidateId;
    const retainedRecord =
      activePatient ??
      (retainedId !== null
        ? (filteredPatients.find((p) => p.patientId === retainedId) ?? null)
        : null);
    const excludedByNextCohort =
      nextCohort !== 'ALL' &&
      retainedRecord !== null &&
      retainedRecord.cohortOrigin !== nextCohort;

    setSelection({
      tenantId: activeTenantId,
      patientId: excludedByNextCohort ? null : retainedId,
      autoSelectFirst: false,
    });
  };

  const handleSearchTermChange = (nextSearch: string) => {
    setSearchTerm(nextSearch);
    const retainedId = scopedSelection.patientId ?? currentCandidateId;
    if (patientsQuery.data === undefined || patientsQuery.isPending) {
      setSelection({
        tenantId: activeTenantId,
        patientId: retainedId,
        autoSelectFirst: false,
      });
      return;
    }
    const nextFiltered = filterPatientsBySearch(patientsQuery.data, nextSearch);
    const stillVisible =
      retainedId !== null && nextFiltered.some((p) => p.patientId === retainedId);
    setSelection({
      tenantId: activeTenantId,
      patientId: stillVisible ? retainedId : null,
      autoSelectFirst: false,
    });
  };

  const handleSelectPatient = (patient: PatientRecordResponse) => {
    setSelection({
      tenantId: activeTenantId,
      patientId: patient.patientId,
      autoSelectFirst: false,
    });
  };

  const handlePatientCreated = (created: PatientRecordResponse) => {
    setCohortFilter('ALL');
    setSearchTerm('');
    setSelection({
      tenantId: activeTenantId,
      patientId: created.patientId,
      autoSelectFirst: false,
    });
  };

  const handleSelectPatientIdFromOverview = (patientId: string) => {
    setCohortFilter('ALL');
    setSearchTerm('');
    setSelection({
      tenantId: activeTenantId,
      patientId,
      autoSelectFirst: false,
    });
  };

  return (
    <div className="space-y-6">
      <section aria-labelledby="patient-registry-heading" className="space-y-2">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div className="flex flex-wrap items-center gap-2">
            <Badge variant="info" mono>
              M5
            </Badge>
            <StatusBadge status="active" label="Tenant-Scoped Registry" />
            {activeTenantId ? (
              <Badge variant="success" mono>
                X-Tenant-ID: {activeTenantId.slice(0, 8)}...
              </Badge>
            ) : (
              <Badge variant="neutral" mono>
                Default Tenant Context
              </Badge>
            )}
          </div>

          <div className="flex flex-wrap items-center gap-2">
            <Button asChild variant="outline" size="sm">
              <Link to="/settings">Workspace Context</Link>
            </Button>
            {isSystemAdmin && (
              <Button asChild variant="outline" size="sm">
                <Link to="/admin">Admin Governance</Link>
              </Button>
            )}
          </div>
        </div>

        <div className="flex items-center gap-2">
          <Users className="size-6 text-accent" aria-hidden="true" />
          <h1
            id="patient-registry-heading"
            className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl"
          >
            Patient Registry &amp; Portal Links
          </h1>
        </div>
        <p className="max-w-3xl text-sm leading-relaxed text-ink-muted">
          Manage pseudonymous participant records inside the active tenant, govern 1:1 portal user
          assignments, and maintain append-only <code>PORTAL_SUMMARY_READ</code> consent status.
        </p>
      </section>

      <div
        role="note"
        className="flex items-start gap-2.5 rounded-md border border-status-warning-border bg-status-warning-bg px-4 py-3 text-xs text-status-warning-fg"
      >
        <ShieldAlert className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
        <p className="leading-relaxed">
          <strong>Research Prototype Disclosure:</strong> SOMNISENSE ADVANCED is a non-clinical
          research prototype and is not a diagnostic or treatment service. Synthetic simulator
          cohorts (<code>SYNTHETIC_SIM</code> / <code>ADV_SIM_*</code>) are strictly excluded from
          portal linking and portal consent.
        </p>
      </div>

      <div className="grid gap-6 lg:grid-cols-12">
        <div className="lg:col-span-5">
          <PatientDirectoryPanel
            patientsQuery={patientsQuery}
            filteredPatients={filteredPatients}
            cohortFilter={cohortFilter}
            onCohortFilterChange={handleCohortFilterChange}
            searchTerm={searchTerm}
            onSearchTermChange={handleSearchTermChange}
            selectedPatientId={effectiveSelectedId}
            onSelectPatient={handleSelectPatient}
            onPatientCreated={handlePatientCreated}
            canCreatePatient={canCreateOrConsent}
          />
        </div>

        <div className="lg:col-span-7">
          {patientsQuery.isPending && scopedSelection.patientId !== null ? (
            <Card>
              <CardContent className="pt-6">
                <LoadingState label="Updating filtered patient selection" />
              </CardContent>
            </Card>
          ) : (
            <PatientProfileAndConsentPanel
              key={`${activeTenantId ?? 'default'}:${activePatient?.patientId ?? 'none'}`}
              patient={activePatient}
              isSystemAdmin={isSystemAdmin}
              canManageConsent={canCreateOrConsent}
            />
          )}
        </div>
      </div>

      {isSystemAdmin && (
        <AdminPatientLinksOverviewCard
          onSelectPatientId={handleSelectPatientIdFromOverview}
        />
      )}
    </div>
  );
}

export default PatientRegistryPage;
