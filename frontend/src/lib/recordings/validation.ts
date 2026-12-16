import type { CohortOrigin, CreateSessionRequest, StreamKind, SyncContract } from '@/types/api';

export const COHORT_ORIGINS: readonly CohortOrigin[] = [
  'SYNTHETIC_SIM',
  'APSAA_V2',
  'SCIENCEDB_19070',
  'MESA',
  'UCDDB',
  'OSASUD',
] as const;

export const SYNC_CONTRACTS: readonly SyncContract[] = [
  'CONTRACT_A_RETROSPECTIVE',
  'CONTRACT_B_STREAMING',
  'UNSYNCHRONIZED',
] as const;

export const STREAM_KINDS: readonly StreamKind[] = [
  'RAW_AUDIO_WAV',
  'SPO2_1HZ_CSV',
  'HR_1HZ_CSV',
  'ANNOTATIONS_JSON',
] as const;

export const MAX_AUDIO_BYTES = 2_147_483_648;
export const MAX_TEXT_ASSET_BYTES = 536_870_912;
export const MAX_DURATION_SECONDS = 172_800;
export const MIN_SYNC_SLOPE = 0.1;
export const MAX_SYNC_SLOPE = 10.0;
export const MAX_ABS_SYNC_INTERCEPT_S = 172_800;

const PSEUDONYM_PATTERN = /^ADV_[A-Z]+_[0-9]{4,}$/;
const SIM_PSEUDONYM_PATTERN = /^ADV_SIM_[0-9]{4,}$/;
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export function isValidUuid(value: string | undefined): value is string {
  return typeof value === 'string' && UUID_PATTERN.test(value.trim());
}

export interface CreateSessionFormDraft {
  patientPseudonym: string;
  cohortOrigin: CohortOrigin;
  syncContract: SyncContract;
  durationSeconds: string;
  syncSlope: string;
  syncInterceptS: string;
}

export interface CreateSessionValidationResult {
  payload: CreateSessionRequest | null;
  fieldErrors: Partial<Record<keyof CreateSessionFormDraft, string>>;
  warnings: string[];
}

export function validateCreateSessionDraft(
  draft: CreateSessionFormDraft,
): CreateSessionValidationResult {
  const fieldErrors: Partial<Record<keyof CreateSessionFormDraft, string>> = {};
  const warnings: string[] = [];

  const pseudonym = draft.patientPseudonym.trim();
  if (draft.cohortOrigin === 'MESA') {
    fieldErrors.cohortOrigin =
      'Cohort MESA is currently on hold under research dataset policy and cannot create new sessions.';
  }
  if (pseudonym.length === 0) {
    fieldErrors.patientPseudonym = 'Research pseudonym is required.';
  } else if (!PSEUDONYM_PATTERN.test(pseudonym)) {
    fieldErrors.patientPseudonym = 'Pseudonym must match ^ADV_[A-Z]+_[0-9]{4,}$ (e.g. ADV_SIM_0001).';
  } else {
    const isSynthetic = draft.cohortOrigin === 'SYNTHETIC_SIM';
    const matchesSim = SIM_PSEUDONYM_PATTERN.test(pseudonym);
    if (isSynthetic && !matchesSim) {
      fieldErrors.patientPseudonym =
        'SYNTHETIC_SIM cohort strictly requires the ADV_SIM_xxxx pseudonym prefix.';
    } else if (!isSynthetic && matchesSim) {
      fieldErrors.patientPseudonym =
        'Real cohorts forbid the ADV_SIM_ prefix; choose SYNTHETIC_SIM or another cohort prefix.';
    }
  }

  const parsedDuration = Number(draft.durationSeconds.trim());
  if (
    draft.durationSeconds.trim().length === 0 ||
    !Number.isFinite(parsedDuration) ||
    parsedDuration < 0 ||
    parsedDuration > MAX_DURATION_SECONDS
  ) {
    fieldErrors.durationSeconds = 'Duration must be finite and within [0, 172800] seconds.';
  } else if (parsedDuration === 0) {
    warnings.push('Sessions with durationSeconds = 0 cannot be finalized later.');
  }

  if (draft.syncContract !== 'CONTRACT_A_RETROSPECTIVE') {
    warnings.push(
      'Only CONTRACT_A_RETROSPECTIVE sessions can be finalized for retrospective workflows.',
    );
  }

  let parsedSlope: number | null = null;
  if (draft.syncSlope.trim().length > 0) {
    const candidate = Number(draft.syncSlope.trim());
    if (!Number.isFinite(candidate) || candidate < MIN_SYNC_SLOPE || candidate > MAX_SYNC_SLOPE) {
      fieldErrors.syncSlope = 'syncSlope must be finite and within [0.1, 10.0].';
    } else {
      parsedSlope = candidate;
    }
  }

  let parsedIntercept: number | null = null;
  if (draft.syncInterceptS.trim().length > 0) {
    const candidate = Number(draft.syncInterceptS.trim());
    if (!Number.isFinite(candidate) || Math.abs(candidate) > MAX_ABS_SYNC_INTERCEPT_S) {
      fieldErrors.syncInterceptS = 'syncInterceptS must be finite and within [-172800, 172800] seconds.';
    } else {
      parsedIntercept = candidate;
    }
  }

  if (Object.keys(fieldErrors).length > 0) {
    return { payload: null, fieldErrors, warnings };
  }

  return {
    payload: {
      patientPseudonym: pseudonym,
      cohortOrigin: draft.cohortOrigin,
      syncContract: draft.syncContract,
      durationSeconds: parsedDuration,
      syncSlope: parsedSlope,
      syncInterceptS: parsedIntercept,
    },
    fieldErrors,
    warnings,
  };
}

export function formatByteSize(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes < 0) {
    return '0 B';
  }
  if (bytes < 1024) {
    return `${bytes} B`;
  }
  if (bytes < 1024 * 1024) {
    return `${(bytes / 1024).toFixed(1)} KiB`;
  }
  if (bytes < 1024 * 1024 * 1024) {
    return `${(bytes / (1024 * 1024)).toFixed(2)} MiB`;
  }
  return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GiB`;
}

export function formatDurationSeconds(seconds: number): string {
  if (!Number.isFinite(seconds) || seconds < 0) {
    return '0 s';
  }
  const roundedSeconds = Math.floor(seconds);
  const remTenths = Math.round((seconds - roundedSeconds) * 10);
  const normalizedWhole = remTenths === 10 ? roundedSeconds + 1 : roundedSeconds;
  const normalizedFrac = remTenths === 10 ? 0 : remTenths;
  const hrs = Math.floor(normalizedWhole / 3600);
  const mins = Math.floor((normalizedWhole % 3600) / 60);
  const secsWhole = normalizedWhole % 60;
  const secsDisplay = normalizedFrac > 0 ? `${secsWhole}.${normalizedFrac}` : `${secsWhole}`;
  if (hrs > 0) {
    return `${hrs}h ${mins}m ${secsDisplay}s (${seconds} s)`;
  }
  if (mins > 0) {
    return `${mins}m ${secsDisplay}s (${seconds} s)`;
  }
  return `${seconds} s`;
}
