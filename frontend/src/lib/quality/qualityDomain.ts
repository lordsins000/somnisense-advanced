import type {
  AuthSession,
  FeatureQuantileSummaryDto,
  QcRuleProfile,
  SessionResponse,
  StreamAssetResponse,
} from '@/types/api';
import { ApiClientError } from '@/lib/api';

export interface QcRuleProfileOption {
  value: QcRuleProfile;
  label: string;
  criteriaSummary: string;
}

export const DEFAULT_QC_RULE_PROFILE: QcRuleProfile = 'R6_Composite_Hardened6B';

export const QC_RULE_PROFILES: readonly QcRuleProfileOption[] = [
  {
    value: 'R6_Composite_Hardened6B',
    label: 'R6 Composite Hardened 6B (Default)',
    criteriaSummary:
      'clip_rail_30s < 0.01, clip_near85_30s < 0.005, clip_half50_30s < 0.05, spec_flatness_30s < 0.45, valid_support_60s >= 0.70',
  },
  {
    value: 'R7_Composite_Plus_FloorJump120s',
    label: 'R7 Composite + Noise-Floor Jump (120 s)',
    criteriaSummary: 'All R6 criteria plus noise_floor_jump_30s_vs_120s < 12.0 dB',
  },
  {
    value: 'R0_Phase6A_Rail01',
    label: 'R0 Phase 6A Rail Clipping Only',
    criteriaSummary: 'Hard rail-clipping check only: qc6b_clip_frac_30s_rail < 0.01',
  },
] as const;

export interface QualityEligibilityCheckItem {
  key:
    | 'role_and_owner'
    | 'lifecycle_status'
    | 'finalized'
    | 'sync_contract'
    | 'duration'
    | 'sensor_assets';
  label: string;
  met: boolean;
  detail: string;
}

export interface QualityEligibilityResult {
  canModify: boolean;
  sessionEligible: boolean;
  canRunQualityCheck: boolean;
  checks: readonly QualityEligibilityCheckItem[];
  audioAsset: StreamAssetResponse | null;
  spo2Asset: StreamAssetResponse | null;
  blockingReason: string | null;
}

export function evaluateQualityEligibility(
  session: SessionResponse | undefined | null,
  authSession: AuthSession | null,
): QualityEligibilityResult {
  if (!session) {
    return {
      canModify: false,
      sessionEligible: false,
      canRunQualityCheck: false,
      checks: [],
      audioAsset: null,
      spo2Asset: null,
      blockingReason: 'Select a recording session to inspect quality assessments.',
    };
  }

  const audioAsset = session.streams.find((s) => s.streamKind === 'RAW_AUDIO_WAV') ?? null;
  const spo2Asset = session.streams.find((s) => s.streamKind === 'SPO2_1HZ_CSV') ?? null;
  const presentSensors = [audioAsset, spo2Asset].filter(
    (s): s is StreamAssetResponse => s !== null,
  );

  const hasResearcherRole = authSession?.roles.includes('researcher_analyst') ?? false;
  const isOwner = authSession !== null && session.ownerSubject === authSession.subject;
  const canModify = hasResearcherRole && isOwner;

  const lifecycleMet =
    session.lifecycleStatus !== 'FAILED' && session.lifecycleStatus !== 'ARCHIVED';
  const finalizedMet = session.finalizedAt !== null;
  const contractMet = session.syncContract === 'CONTRACT_A_RETROSPECTIVE';
  const durationMet =
    Number.isFinite(session.durationSeconds) &&
    session.durationSeconds > 0 &&
    session.durationSeconds <= 172_800;

  const allChecksumsVerified = presentSensors.every((s) => s.checksumVerified);
  const sensorsMet = presentSensors.length > 0 && allChecksumsVerified;

  let sensorDetail: string;
  if (presentSensors.length === 0) {
    sensorDetail = 'Requires at least one uploaded RAW_AUDIO_WAV or SPO2_1HZ_CSV sensor stream.';
  } else if (!allChecksumsVerified) {
    const badKinds = presentSensors
      .filter((s) => !s.checksumVerified)
      .map((s) => s.streamKind)
      .join(', ');
    sensorDetail = `Stored asset(s) [${badKinds}] failed SHA-256 verification (checksumVerified = false).`;
  } else {
    sensorDetail = `Verified sensor asset(s): ${presentSensors.map((s) => s.streamKind).join(', ')}.`;
  }

  const checks: QualityEligibilityCheckItem[] = [
    {
      key: 'role_and_owner',
      label: 'Owner & Researcher Write Access',
      met: canModify,
      detail: canModify
        ? `Owned by active researcher (${session.ownerSubject}).`
        : `Triggering quality checks requires researcher_analyst role and ownerSubject (${session.ownerSubject}).`,
    },
    {
      key: 'lifecycle_status',
      label: 'Eligible Lifecycle Status',
      met: lifecycleMet,
      detail: lifecycleMet
        ? `Status is ${session.lifecycleStatus} (not FAILED or ARCHIVED).`
        : `Status ${session.lifecycleStatus} blocks quality assessment and inference.`,
    },
    {
      key: 'finalized',
      label: 'Recording Finalized',
      met: finalizedMet,
      detail: finalizedMet
        ? `Finalized at ${new Date(session.finalizedAt!).toLocaleString()}.`
        : 'Session must be explicitly finalized before quality assessment.',
    },
    {
      key: 'sync_contract',
      label: 'Synchronization Contract',
      met: contractMet,
      detail: contractMet
        ? 'CONTRACT_A_RETROSPECTIVE confirmed.'
        : `Contract ${session.syncContract} is ineligible; requires CONTRACT_A_RETROSPECTIVE.`,
    },
    {
      key: 'duration',
      label: 'Bounded Duration (0, 172800] s',
      met: durationMet,
      detail: durationMet
        ? `${session.durationSeconds} s within retrospective bounds.`
        : 'Session durationSeconds must be within (0, 172800] seconds.',
    },
    {
      key: 'sensor_assets',
      label: 'Verified Audio / SpO2 Asset',
      met: sensorsMet,
      detail: sensorDetail,
    },
  ];

  const sessionChecks = checks.filter((c) => c.key !== 'role_and_owner');
  const firstSessionBlocker = sessionChecks.find((c) => !c.met) ?? null;
  const sessionEligible = firstSessionBlocker === null;
  const canRunQualityCheck = sessionEligible && canModify;

  const firstOverallBlocker = checks.find((c) => !c.met) ?? null;

  return {
    canModify,
    sessionEligible,
    canRunQualityCheck,
    checks,
    audioAsset,
    spo2Asset,
    blockingReason: firstOverallBlocker ? firstOverallBlocker.detail : null,
  };
}

export interface ParsedFeatureQuantileRow {
  key: string;
  unit: string;
  description: string;
  supportS: number;
  p0: number;
  p50: number;
  p95: number;
  p99: number;
  p100: number;
}

const QC_FEATURE_META: Readonly<Record<string, { unit: string; description: string }>> = {
  qc6b_clip_frac_1s_rail: {
    unit: 'fraction [0,1]',
    description: 'Trailing 1 s fraction of samples at +/-full-scale rail (~0.99996)',
  },
  qc6b_clip_frac_1s_near85: {
    unit: 'fraction [0,1]',
    description: 'Trailing 1 s fraction of samples with |x| >= 0.85 FS',
  },
  qc6b_clip_frac_1s_half50: {
    unit: 'fraction [0,1]',
    description: 'Trailing 1 s fraction of samples with |x| >= 0.50 FS',
  },
  qc6b_longest_clip_run_1s_samples: {
    unit: 'samples',
    description: 'Trailing 1 s max consecutive near-clipped samples (0–4000)',
  },
  qc6b_longest_zero_run_1s_samples: {
    unit: 'samples',
    description: 'Trailing 1 s max consecutive near-zero samples (0–4000)',
  },
  qc6b_dc_offset_1s: {
    unit: 'norm FS',
    description: 'Trailing 1 s absolute DC offset |mean(x)|',
  },
  qc6b_crest_factor_1s: {
    unit: 'ratio',
    description: 'Trailing 1 s peak / max(rms, 1e-6) crest ratio',
  },
  qc6b_spec_flatness_1s: {
    unit: 'ratio [0,1]',
    description: 'Trailing 1 s mean 40–1900 Hz spectral flatness (Wiener entropy)',
  },
  qc6b_clip_frac_30s_rail: {
    unit: 'fraction [0,1]',
    description: 'Trailing 30 s mean rail-clipped sample fraction',
  },
  qc6b_clip_frac_30s_near85: {
    unit: 'fraction [0,1]',
    description: 'Trailing 30 s mean |x| >= 0.85 FS fraction',
  },
  qc6b_clip_frac_30s_half50: {
    unit: 'fraction [0,1]',
    description: 'Trailing 30 s mean |x| >= 0.50 FS fraction',
  },
  qc6b_longest_clip_run_30s_samples: {
    unit: 'samples',
    description: 'Trailing 30 s max consecutive subframe near-clipped run',
  },
  qc6b_longest_zero_run_30s_samples: {
    unit: 'samples',
    description: 'Trailing 30 s max consecutive subframe near-zero run',
  },
  qc6b_dc_offset_30s: {
    unit: 'norm FS',
    description: 'Trailing 30 s mean subframe absolute DC offset',
  },
  qc6b_crest_factor_30s: {
    unit: 'ratio',
    description: 'Trailing 30 s mean subframe crest factor',
  },
  qc6b_spec_flatness_30s: {
    unit: 'ratio [0,1]',
    description: 'Trailing 30 s mean 40–1900 Hz spectral flatness',
  },
  qc6b_silent_frac_30s: {
    unit: 'fraction [0,1]',
    description: 'Trailing 30 s fraction of subframes with RMS < 1e-4',
  },
  qc6b_zero_frac_30s: {
    unit: 'fraction [0,1]',
    description: 'Trailing 30 s exact zero sample fraction',
  },
  qc6b_db_iqr_30s: {
    unit: 'dB (P90-P10)',
    description: 'Trailing 30 s inter-decile (P90 - P10) subframe dB spread',
  },
  qc6b_noise_floor_db_30s: {
    unit: 'dBFS proxy',
    description: 'Trailing 30 s P10 subframe log-RMS noise floor',
  },
  qc6b_abrupt_jump_frac_30s: {
    unit: 'fraction [0,1]',
    description: 'Trailing 30 s fraction of subframe jumps |delta dB| > 12.0 dB',
  },
  qc6b_valid_support_frac_30s: {
    unit: 'fraction [0,1]',
    description: 'Trailing 30 s aligned & finite valid support fraction',
  },
  qc6b_valid_support_frac_60s: {
    unit: 'fraction [0,1]',
    description: 'Trailing 60 s aligned & finite valid support fraction',
  },
  qc6b_noise_floor_jump_30s_vs_120s: {
    unit: 'dB shift',
    description: 'Signed dB shift of 30 s floor vs trailing 120 s baseline',
  },
};

function isFiniteSummary(val: unknown): val is FeatureQuantileSummaryDto {
  if (typeof val !== 'object' || val === null || Array.isArray(val)) {
    return false;
  }
  const obj = val as Record<string, unknown>;
  return (
    typeof obj.support_s === 'number' &&
    Number.isFinite(obj.support_s) &&
    typeof obj.p0 === 'number' &&
    Number.isFinite(obj.p0) &&
    typeof obj.p50 === 'number' &&
    Number.isFinite(obj.p50) &&
    typeof obj.p95 === 'number' &&
    Number.isFinite(obj.p95) &&
    typeof obj.p99 === 'number' &&
    Number.isFinite(obj.p99) &&
    typeof obj.p100 === 'number' &&
    Number.isFinite(obj.p100)
  );
}

export function parseFeatureQuantiles(
  raw: Record<string, unknown> | null | undefined,
): ParsedFeatureQuantileRow[] {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) {
    return [];
  }
  const rows: ParsedFeatureQuantileRow[] = [];
  for (const [key, value] of Object.entries(raw)) {
    if (!isFiniteSummary(value)) {
      continue;
    }
    const meta = QC_FEATURE_META[key];
    rows.push({
      key,
      unit: meta?.unit ?? 'raw',
      description: meta?.description ?? 'Phase 6B causal QC schema quantile',
      supportS: value.support_s,
      p0: value.p0,
      p50: value.p50,
      p95: value.p95,
      p99: value.p99,
      p100: value.p100,
    });
  }
  rows.sort((a, b) => (a.supportS !== b.supportS ? a.supportS - b.supportS : a.key.localeCompare(b.key)));
  return rows;
}

export function isInferenceDisabledOrUnconfiguredError(error: unknown): boolean {
  if (!(error instanceof ApiClientError)) {
    return false;
  }
  return (
    error.code === 'INFERENCE_SERVICE_M1B_PENDING' ||
    error.code === 'INFERENCE_TOKEN_UNCONFIGURED' ||
    error.status === 501
  );
}
