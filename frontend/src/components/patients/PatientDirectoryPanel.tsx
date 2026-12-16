import { useState, type FormEvent } from 'react';
import { Plus, RefreshCw, Search, ShieldAlert, UserPlus, Users } from 'lucide-react';
import type { UseQueryResult } from '@tanstack/react-query';
import type { CohortOrigin, PatientRecordResponse } from '@/types/api';
import { useCreatePatientMutation } from '@/hooks';
import type { ApiClientError } from '@/lib/api';
import { useAuth } from '@/lib/auth';
import { PATIENT_COHORT_OPTIONS, validateCreatePatientInput } from '@/lib/patients/validation';
import {
  Badge,
  Button,
  Card,
  CardContent,
  CardDescription,
  CardHeader,
  CardTitle,
  EmptyState,
  Input,
  Label,
  LoadingState,
  StatusBadge,
} from '@/components/ui';
import { AccountLifecycleErrorState } from './AccountLifecycleErrorState';

export interface PatientDirectoryPanelProps {
  patientsQuery: UseQueryResult<PatientRecordResponse[], ApiClientError>;
  filteredPatients: readonly PatientRecordResponse[];
  cohortFilter: CohortOrigin | 'ALL';
  onCohortFilterChange: (nextCohort: CohortOrigin | 'ALL') => void;
  searchTerm: string;
  onSearchTermChange: (nextSearch: string) => void;
  selectedPatientId: string | null;
  onSelectPatient: (patient: PatientRecordResponse) => void;
  onPatientCreated: (patient: PatientRecordResponse) => void;
  canCreatePatient: boolean;
}

export function PatientDirectoryPanel({
  patientsQuery,
  filteredPatients,
  cohortFilter,
  onCohortFilterChange,
  searchTerm,
  onSearchTermChange,
  selectedPatientId,
  onSelectPatient,
  onPatientCreated,
  canCreatePatient,
}: PatientDirectoryPanelProps) {
  const { signOut } = useAuth();

  const [createOpen, setCreateOpen] = useState(false);
  const [pseudonymInput, setPseudonymInput] = useState('');
  const [newCohortOrigin, setNewCohortOrigin] = useState<CohortOrigin>('APSAA_V2');
  const [validationError, setValidationError] = useState<string | null>(null);
  const [createFeedback, setCreateFeedback] = useState<string | null>(null);

  const createPatientMutation = useCreatePatientMutation();

  const patients = patientsQuery.data ?? [];

  const handleCreateSubmit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    setValidationError(null);
    setCreateFeedback(null);
    createPatientMutation.reset();

    const validationIssue = validateCreatePatientInput(pseudonymInput, newCohortOrigin);
    if (validationIssue) {
      setValidationError(validationIssue);
      return;
    }

    const trimmedPseudonym = pseudonymInput.trim();
    createPatientMutation.mutate(
      { patientPseudonym: trimmedPseudonym, cohortOrigin: newCohortOrigin },
      {
        onSuccess: (created) => {
          setPseudonymInput('');
          setCreateOpen(false);
          setCreateFeedback(`Registered patient ${created.patientPseudonym} in current tenant.`);
          onPatientCreated(created);
        },
      },
    );
  };

  return (
    <Card className="h-full">
      <CardHeader>
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div>
            <CardTitle>Tenant Patient Directory</CardTitle>
            <CardDescription>
              Pseudonym-only tenant registry via <code>/api/v1/patients</code>.
            </CardDescription>
          </div>
          <div className="flex flex-wrap items-center gap-2">
            <Button
              type="button"
              variant="outline"
              size="sm"
              loading={patientsQuery.isFetching}
              onClick={() => void patientsQuery.refetch()}
              leftIcon={<RefreshCw className="size-3.5" />}
            >
              Refresh
            </Button>
            {canCreatePatient && (
              <Button
                type="button"
                variant={createOpen ? 'secondary' : 'primary'}
                size="sm"
                onClick={() => {
                  setCreateOpen((prev) => !prev);
                  setValidationError(null);
                  setCreateFeedback(null);
                  createPatientMutation.reset();
                }}
                leftIcon={<Plus className="size-3.5" />}
              >
                {createOpen ? 'Close Registration' : 'Register Patient'}
              </Button>
            )}
          </div>
        </div>
      </CardHeader>

      <CardContent className="space-y-4">
        {createFeedback && (
          <div
            role="status"
            className="rounded-md border border-status-success-border bg-status-success-bg px-3 py-2 text-xs font-medium text-status-success-fg"
          >
            {createFeedback}
          </div>
        )}

        {canCreatePatient && createOpen && (
          <form
            onSubmit={handleCreateSubmit}
            className="space-y-3 rounded-md border border-border-strong bg-subtle p-3.5"
            aria-label="Register patient record"
          >
            <div className="flex items-center gap-2 text-xs font-semibold text-ink">
              <UserPlus className="size-4 text-accent" aria-hidden="true" />
              <span>Register New Patient Pseudonym</span>
            </div>

            {validationError && (
              <div
                id="create-patient-validation-error"
                role="alert"
                className="rounded-md border border-status-danger-border bg-status-danger-bg px-3 py-2 text-xs text-status-danger-fg"
              >
                {validationError}
              </div>
            )}

            {createPatientMutation.isError && (
              <AccountLifecycleErrorState
                error={createPatientMutation.error}
                onSignOut={signOut}
              />
            )}

            <div className="grid gap-3 sm:grid-cols-2">
              <div className="space-y-1.5">
                <Label htmlFor="patient-create-pseudonym" required>
                  Patient Pseudonym
                </Label>
                <Input
                  id="patient-create-pseudonym"
                  mono
                  value={pseudonymInput}
                  onChange={(e) => {
                    setValidationError(null);
                    createPatientMutation.reset();
                    setPseudonymInput(e.target.value);
                  }}
                  placeholder={newCohortOrigin === 'SYNTHETIC_SIM' ? 'ADV_SIM_1001' : 'ADV_APSAA_1001'}
                  invalid={Boolean(validationError)}
                  aria-describedby={
                    validationError
                      ? 'create-patient-validation-error patient-pseudonym-help'
                      : 'patient-pseudonym-help'
                  }
                />
                <p id="patient-pseudonym-help" className="text-[11px] text-ink-muted">
                  Pattern <code>^ADV_[A-Z]+_[0-9]&#123;4,&#125;$</code>. Synthetic cohorts require{' '}
                  <code>ADV_SIM_</code>.
                </p>
              </div>

              <div className="space-y-1.5">
                <Label htmlFor="patient-create-cohort" required>
                  Cohort Origin
                </Label>
                <select
                  id="patient-create-cohort"
                  value={newCohortOrigin}
                  onChange={(e) => {
                    setValidationError(null);
                    createPatientMutation.reset();
                    setNewCohortOrigin(e.target.value as CohortOrigin);
                  }}
                  className="h-9 w-full rounded-md border border-border-control bg-panel px-3 text-sm text-ink focus:outline-none focus:ring-2 focus:ring-focus"
                >
                  {PATIENT_COHORT_OPTIONS.map((cohort) => (
                    <option key={cohort} value={cohort} disabled={cohort === 'MESA'}>
                      {cohort === 'MESA' ? 'MESA (On Hold)' : cohort}
                    </option>
                  ))}
                </select>
                {newCohortOrigin === 'SYNTHETIC_SIM' && (
                  <p className="flex items-center gap-1 text-[11px] text-status-warning-fg">
                    <ShieldAlert className="size-3 shrink-0" aria-hidden="true" />
                    <span>Synthetic patients are excluded from portal linking and consent.</span>
                  </p>
                )}
              </div>
            </div>

            <div className="flex flex-wrap justify-end gap-2">
              <Button
                type="button"
                variant="outline"
                size="sm"
                onClick={() => {
                  setCreateOpen(false);
                  setValidationError(null);
                  createPatientMutation.reset();
                }}
              >
                Cancel
              </Button>
              <Button
                type="submit"
                variant="primary"
                size="sm"
                loading={createPatientMutation.isPending}
              >
                Create Patient Record
              </Button>
            </div>
          </form>
        )}

        <div className="grid gap-3 sm:grid-cols-2">
          <div className="space-y-1.5">
            <Label htmlFor="patient-directory-search">Search Pseudonym or UUID</Label>
            <div className="relative">
              <Search
                className="pointer-events-none absolute top-2.5 left-2.5 size-4 text-ink-muted"
                aria-hidden="true"
              />
              <Input
                id="patient-directory-search"
                value={searchTerm}
                onChange={(e) => onSearchTermChange(e.target.value)}
                placeholder="ADV_APSAA_ or UUID"
                className="pl-8"
              />
            </div>
          </div>

          <div className="space-y-1.5">
            <Label htmlFor="patient-cohort-filter">Cohort Filter</Label>
            <select
              id="patient-cohort-filter"
              value={cohortFilter}
              onChange={(e) => onCohortFilterChange(e.target.value as CohortOrigin | 'ALL')}
              className="h-9 w-full rounded-md border border-border-control bg-panel px-3 text-sm text-ink focus:outline-none focus:ring-2 focus:ring-focus"
            >
              <option value="ALL">All Cohorts</option>
              {PATIENT_COHORT_OPTIONS.map((cohort) => (
                <option key={cohort} value={cohort}>
                  {cohort}
                </option>
              ))}
            </select>
          </div>
        </div>

        {patientsQuery.isLoading && <LoadingState label="Loading tenant patient directory" />}

        {patientsQuery.isError && (
          <AccountLifecycleErrorState
            error={patientsQuery.error}
            onRetry={() => void patientsQuery.refetch()}
            onSignOut={signOut}
          />
        )}

        {!patientsQuery.isLoading && !patientsQuery.isError && filteredPatients.length === 0 && (
          <EmptyState
            icon={<Users className="size-8" aria-hidden="true" />}
            title={
              patients.length === 0 && cohortFilter === 'ALL'
                ? 'No patients registered in active tenant'
                : 'No matching patients'
            }
            description={
              patients.length === 0 && cohortFilter === 'ALL'
                ? 'Register a pseudonymous participant record or verify your active X-Tenant-ID context.'
                : 'Adjust the pseudonym/UUID query or cohort filter to inspect registered patients.'
            }
          />
        )}

        {!patientsQuery.isLoading && !patientsQuery.isError && filteredPatients.length > 0 && (
          <ul
            className="max-h-[30rem] divide-y divide-border overflow-y-auto rounded-md border border-border"
            aria-label="Registered tenant patients"
          >
            {filteredPatients.map((patient) => {
              const selected = patient.patientId === selectedPatientId;
              return (
                <li key={patient.patientId}>
                  <button
                    type="button"
                    aria-current={selected ? 'true' : undefined}
                    onClick={() => onSelectPatient(patient)}
                    className={`flex w-full items-start justify-between gap-3 px-3.5 py-3 text-left transition-colors focus-visible:outline-2 focus-visible:outline-offset-[-2px] focus-visible:outline-focus ${
                      selected
                        ? 'bg-accent-soft text-ink'
                        : 'bg-panel text-ink hover:bg-subtle'
                    }`}
                  >
                    <div className="min-w-0 space-y-1">
                      <div className="flex flex-wrap items-center gap-2">
                        <span className="font-mono text-sm font-semibold text-ink">
                          {patient.patientPseudonym}
                        </span>
                        <Badge variant="neutral" mono>
                          {patient.cohortOrigin}
                        </Badge>
                      </div>
                      <p className="truncate font-mono text-[11px] text-ink-muted tabular-nums">
                        {patient.patientId}
                      </p>
                    </div>
                    <div className="shrink-0">
                      <StatusBadge
                        status={patient.portalEligible ? 'active' : 'warning'}
                        label={patient.portalEligible ? 'Portal Eligible' : 'Synthetic Excluded'}
                      />
                    </div>
                  </button>
                </li>
              );
            })}
          </ul>
        )}
      </CardContent>
    </Card>
  );
}
