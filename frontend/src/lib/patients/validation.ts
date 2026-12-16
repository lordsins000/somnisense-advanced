import type { CohortOrigin, PatientRecordResponse } from '@/types/api';

export const PATIENT_COHORT_OPTIONS: readonly CohortOrigin[] = [
  'APSAA_V2',
  'SCIENCEDB_19070',
  'MESA',
  'UCDDB',
  'OSASUD',
  'SYNTHETIC_SIM',
];

const PATIENT_PSEUDONYM_PATTERN = /^ADV_[A-Z]+_[0-9]{4,}$/;
const SYNTHETIC_PSEUDONYM_PATTERN = /^ADV_SIM_[0-9]{4,}$/;

export function isPortalEligibleRecord(patient: PatientRecordResponse | null | undefined): boolean {
  return Boolean(
    patient &&
      patient.portalEligible &&
      patient.cohortOrigin !== 'SYNTHETIC_SIM' &&
      !patient.patientPseudonym.startsWith('ADV_SIM_'),
  );
}

export function formatUtcTimestamp(iso: string | null | undefined): string {
  if (!iso) return '—';
  const dt = new Date(iso);
  return Number.isNaN(dt.getTime()) ? iso : dt.toLocaleString();
}

export function validateCreatePatientInput(
  rawPseudonym: string,
  cohortOrigin: CohortOrigin,
): string | null {
  if (cohortOrigin === 'MESA') {
    return 'Cohort MESA is currently on hold under research dataset policy and cannot register new patients.';
  }
  const pseudonym = rawPseudonym.trim();
  if (!PATIENT_PSEUDONYM_PATTERN.test(pseudonym)) {
    return 'Patient pseudonym must match ^ADV_[A-Z]+_[0-9]{4,}$ (for example ADV_APSAA_1001 or ADV_SIM_1001).';
  }
  const isSyntheticCohort = cohortOrigin === 'SYNTHETIC_SIM';
  const matchesSim = SYNTHETIC_PSEUDONYM_PATTERN.test(pseudonym);
  if (isSyntheticCohort && !matchesSim) {
    return 'SYNTHETIC_SIM cohort strictly requires an ADV_SIM_xxxx pseudonym.';
  }
  if (!isSyntheticCohort && matchesSim) {
    return 'Non-synthetic cohorts forbid ADV_SIM_xxxx pseudonyms.';
  }
  return null;
}
