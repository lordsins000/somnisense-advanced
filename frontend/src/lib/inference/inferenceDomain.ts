import type {
  AuthSession,
  CalibrationStatus,
  HysteresisConfigDto,
  JobStatus,
  ModelVersionResponse,
  OperatingRegime,
  PredictionRunResponse,
  QualityAssessmentResponse,
  SessionResponse,
} from '@/types/api';
import { ACTIVE_NON_TERMINAL_JOB_STATUSES, TERMINAL_JOB_STATUSES } from '@/types/api';
import { evaluateQualityEligibility } from '@/lib/quality';

export interface OperatingRegimeOption {
  value: OperatingRegime;
  label: string;
  innerCvSummary: string;
}

export const OPERATING_REGIMES: readonly OperatingRegimeOption[] = [
  {
    value: 'MAXF1',
    label: 'MAXF1 (Inner-CV Max Event F1)',
    innerCvSummary: 't_enter=0.45, t_exit=0.30, smooth=1s, merge=5s, min_dur=10s',
  },
  {
    value: 'FA_LE_10',
    label: 'FA <= 10 / hr (Inner-CV Target)',
    innerCvSummary: 't_enter=0.50, t_exit=0.35, smooth=1s, merge=5s, min_dur=10s',
  },
  {
    value: 'FA_LE_5',
    label: 'FA <= 5 / hr (Inner-CV Target)',
    innerCvSummary: 't_enter=0.65, t_exit=0.50, smooth=1s, merge=5s, min_dur=10s',
  },
  {
    value: 'FA_LE_5_CONSERVATIVE',
    label: 'FA <= 5 / hr Conservative',
    innerCvSummary: 't_enter=0.70, t_exit=0.55, smooth=1s, merge=5s, min_dur=10s',
  },
] as const;

export interface CalibrationModeOption {
  value: CalibrationStatus;
  label: string;
  description: string;
}

export const CALIBRATION_MODES: readonly CalibrationModeOption[] = [
  {
    value: 'CALIBRATED_TRAIN_ONLY',
    label: 'Train-Only Platt Calibrated (Default)',
    description:
      'Applies Platt parameters fitted strictly on APSAA outer-train partitions without target-cohort refitting.',
  },
  {
    value: 'UNCALIBRATED_RAW',
    label: 'Uncalibrated Raw Logit Scores (Ablation)',
    description:
      'Outputs raw fusion probabilities without Platt calibration; inner-CV FA/hr operating thresholds do not apply.',
  },
] as const;

export function isActiveJobStatus(status: JobStatus): boolean {
  return ACTIVE_NON_TERMINAL_JOB_STATUSES.includes(status);
}

export function isTerminalJobStatus(status: JobStatus): boolean {
  return TERMINAL_JOB_STATUSES.includes(status);
}

export function canFetchRunEvents(status: JobStatus | undefined | null): boolean {
  return status === 'COMPLETED' || status === 'ABSTAINED_FULL';
}

export interface MaskedReasonItem {
  token: string;
  description: string;
}

export function parseHardQualityMaskedReasons(raw: unknown): MaskedReasonItem[] {
  if (!Array.isArray(raw)) {
    return [];
  }
  const items: MaskedReasonItem[] = [];
  for (const entry of raw) {
    if (typeof entry !== 'string' || entry.trim().length === 0) {
      continue;
    }
    const token = entry.trim();
    items.push({
      token,
      description: describeMaskedReasonToken(token),
    });
  }
  return items;
}

function describeMaskedReasonToken(token: string): string {
  if (token === 'spo2_unavailable_or_all_missing') {
    return 'SpO2 stream absent or zero finite samples within [50, 100]% across timeline';
  }
  if (token === 'audio_stream_absent') {
    return 'Audio WAV stream absent or empty after causal alignment';
  }
  if (token.includes(':clip_rail_30s_max')) {
    return 'Audio seconds masked due to 30 s rail-clipping exceeding limit';
  }
  if (token.includes(':clip_near85_30s_max')) {
    return 'Audio seconds masked due to 30 s near-rail clipping (>= 0.85 FS)';
  }
  if (token.includes(':clip_half50_30s_max')) {
    return 'Audio seconds masked due to 30 s half-scale amplitude exceedance (>= 0.50 FS)';
  }
  if (token.includes(':spec_flatness_30s_max')) {
    return 'Audio seconds masked due to high broadband spectral flatness (>= 0.45)';
  }
  if (token.includes(':min_support_60s')) {
    return 'Audio seconds masked due to insufficient 60 s aligned valid support (< 0.70)';
  }
  if (token.includes(':noise_floor_jump_max_db')) {
    return 'Audio seconds masked due to abrupt 30 s vs 120 s noise-floor jump (>= 12.0 dB)';
  }
  return 'Quality safety mask triggered by backend causal rule check';
}

export function parseHysteresisConfig(raw: unknown): HysteresisConfigDto | null {
  if (typeof raw !== 'object' || raw === null || Array.isArray(raw)) {
    return null;
  }
  const obj = raw as Record<string, unknown>;
  const result: HysteresisConfigDto = {};
  let hasAny = false;
  if (typeof obj.smooth_s === 'number' && Number.isFinite(obj.smooth_s)) {
    result.smooth_s = obj.smooth_s;
    hasAny = true;
  }
  if (typeof obj.t_enter === 'number' && Number.isFinite(obj.t_enter)) {
    result.t_enter = obj.t_enter;
    hasAny = true;
  }
  if (typeof obj.t_exit === 'number' && Number.isFinite(obj.t_exit)) {
    result.t_exit = obj.t_exit;
    hasAny = true;
  }
  if (typeof obj.merge_gap_s === 'number' && Number.isFinite(obj.merge_gap_s)) {
    result.merge_gap_s = obj.merge_gap_s;
    hasAny = true;
  }
  if (typeof obj.min_dur_s === 'number' && Number.isFinite(obj.min_dur_s)) {
    result.min_dur_s = obj.min_dur_s;
    hasAny = true;
  }
  return hasAny ? result : null;
}

export interface FailureCodeDescription {
  category: 'Infrastructure / Configuration' | 'Execution / Resource Failure';
  title: string;
  explanation: string;
}

export function describeRunFailureCode(errorCode: string | null | undefined): FailureCodeDescription {
  const code = errorCode?.trim() || 'UNKNOWN_ERROR';
  switch (code) {
    case 'INFERENCE_TOKEN_UNCONFIGURED':
      return {
        category: 'Infrastructure / Configuration',
        title: 'Internal Inference Credential Unconfigured',
        explanation:
          'Spring Boot dispatched the queued run asynchronously, but internal FastAPI credential validation failed.',
      };
    case 'INFERENCE_SERVICE_UNREACHABLE_OR_TIMEOUT':
      return {
        category: 'Infrastructure / Configuration',
        title: 'Internal Inference Service Unreachable or Timed Out',
        explanation:
          'The backend could not reach the internal inference worker or exceeded the configured request timeout.',
      };
    case 'INFERENCE_SERVICE_M1B_PENDING':
      return {
        category: 'Infrastructure / Configuration',
        title: 'Runtime Inference Service Disabled',
        explanation:
          'SOMNISENSE_INFERENCE_ENABLED is false or no active research model bundle is enabled.',
      };
    case 'EXECUTOR_QUEUE_FULL':
      return {
        category: 'Infrastructure / Configuration',
        title: 'Inference Worker Queue Saturated',
        explanation: 'All async inference worker slots were occupied; retry after active runs finish.',
      };
    case 'ORPHANED_BY_RESTART':
      return {
        category: 'Infrastructure / Configuration',
        title: 'Run Orphaned by Backend Restart',
        explanation:
          'This run was in a non-terminal state when the backend restarted and was cleanly marked FAILED.',
      };
    case 'AUDIO_WORKLOAD_EXCEEDS_BUDGET':
      return {
        category: 'Execution / Resource Failure',
        title: 'Audio Memory Budget Exceeded',
        explanation:
          'Causal audio resampling exceeded backend configured memory or sample count caps.',
      };
    case 'AUDIO_TIMELINE_SPARSE_OR_DISJOINT':
      return {
        category: 'Execution / Resource Failure',
        title: 'Sparse or Disjoint Audio Timeline',
        explanation:
          'Mapped audio coverage or SpO2 density fell below long-timeline pairing safety thresholds.',
      };
    case 'STORAGE_CHECKSUM_MISMATCH':
    case 'UPSTREAM_RESPONSE_MISMATCH':
    case 'CALIBRATOR_SHA256_MISMATCH':
      return {
        category: 'Execution / Resource Failure',
        title: 'Artifact Integrity Verification Failed',
        explanation: `SHA-256 or run-metadata integrity check rejected artifacts (${code}).`,
      };
    case 'SESSION_INELIGIBLE':
      return {
        category: 'Execution / Resource Failure',
        title: 'Session Became Ineligible During Execution',
        explanation: 'The session became purged, failed, or archived before run completion.',
      };
    default:
      return {
        category: 'Execution / Resource Failure',
        title: `Run Failed (${code})`,
        explanation:
          'Model inference execution terminated with an error before producing terminal prediction artifacts.',
      };
  }
}

export interface InferenceEligibilityCheckItem {
  key:
    | 'role_and_owner'
    | 'session_prereqs'
    | 'quality_assessment'
    | 'active_model'
    | 'no_active_run';
  label: string;
  met: boolean;
  detail: string;
}

export interface InferenceEligibilityResult {
  canModify: boolean;
  canInitiateInference: boolean;
  checks: readonly InferenceEligibilityCheckItem[];
  latestQc: QualityAssessmentResponse | null;
  activeModels: readonly ModelVersionResponse[];
  activeRun: PredictionRunResponse | null;
  blockingReason: string | null;
}

export function evaluateInferenceEligibility(
  session: SessionResponse | undefined | null,
  authSession: AuthSession | null,
  qualityAssessments: readonly QualityAssessmentResponse[],
  models: readonly ModelVersionResponse[],
  runs: readonly PredictionRunResponse[],
): InferenceEligibilityResult {
  const qualityEligibility = evaluateQualityEligibility(session, authSession);
  const latestQc = qualityAssessments[0] ?? null;
  const activeModels = models.filter((m) => m.activeForResearch);
  const activeRun = runs.find((r) => isActiveJobStatus(r.jobStatus)) ?? null;

  if (!session) {
    return {
      canModify: false,
      canInitiateInference: false,
      checks: [],
      latestQc: null,
      activeModels,
      activeRun: null,
      blockingReason: 'Select a recording session to inspect inference eligibility and runs.',
    };
  }

  const qcMet = latestQc !== null;
  const modelMet = activeModels.length > 0;
  const noActiveRunMet = activeRun === null;

  const checks: InferenceEligibilityCheckItem[] = [
    {
      key: 'role_and_owner',
      label: 'Owner & Researcher Write Access',
      met: qualityEligibility.canModify,
      detail: qualityEligibility.canModify
        ? `Owned by active researcher (${session.ownerSubject}).`
        : `Initiating inference requires researcher_analyst role and ownerSubject (${session.ownerSubject}).`,
    },
    {
      key: 'session_prereqs',
      label: 'Finalized Session & Verified Sensor Assets',
      met: qualityEligibility.sessionEligible,
      detail: qualityEligibility.sessionEligible
        ? 'Finalized CONTRACT_A_RETROSPECTIVE session with verified WAV/SpO2 assets.'
        : (qualityEligibility.checks.find((c) => c.key !== 'role_and_owner' && !c.met)?.detail ??
          'Session failed eligibility checks.'),
    },
    {
      key: 'quality_assessment',
      label: 'Persisted Signal Quality Assessment',
      met: qcMet,
      detail: qcMet
        ? `Authorizing QC ${latestQc.qcId.slice(0, 8)}... recorded at ${new Date(latestQc.assessedAt).toLocaleString()}.`
        : 'Backend requires a completed Signal Quality Assessment before dispatching inference (QUALITY_ASSESSMENT_REQUIRED).',
    },
    {
      key: 'active_model',
      label: 'Active Qualified Research Model',
      met: modelMet,
      detail: modelMet
        ? `Active bundle(s): ${activeModels.map((m) => m.modelTag).join(', ')}.`
        : 'No ModelVersion with activeForResearch=true is registered on backend.',
    },
    {
      key: 'no_active_run',
      label: 'No Active In-Flight Run',
      met: noActiveRunMet,
      detail: noActiveRunMet
        ? 'No active non-terminal prediction run is running for this session.'
        : `Active run ${activeRun.runId.slice(0, 8)}... is currently ${activeRun.jobStatus} (RUN_ALREADY_IN_PROGRESS).`,
    },
  ];

  const firstUnmet = checks.find((c) => !c.met) ?? null;

  return {
    canModify: qualityEligibility.canModify,
    canInitiateInference: firstUnmet === null,
    checks,
    latestQc,
    activeModels,
    activeRun,
    blockingReason: firstUnmet ? firstUnmet.detail : null,
  };
}
