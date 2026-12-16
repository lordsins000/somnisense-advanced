import type { AuthSession, SessionResponse, StreamAssetResponse } from '@/types/api';

export interface EligibilityCheckItem {
  key:
    | 'role_and_owner'
    | 'lifecycle_status'
    | 'finalized'
    | 'sync_contract'
    | 'duration'
    | 'playable_streams';
  label: string;
  met: boolean;
  detail: string;
}

export interface SimulatorEligibilityResult {
  eligible: boolean;
  checks: readonly EligibilityCheckItem[];
  audioAsset: StreamAssetResponse | null;
  spo2Asset: StreamAssetResponse | null;
  nonStreamedAssets: readonly StreamAssetResponse[];
  blockingReason: string | null;
}

export function evaluateSimulatorEligibility(
  session: SessionResponse | undefined | null,
  authSession: AuthSession | null,
): SimulatorEligibilityResult {
  if (!session) {
    return {
      eligible: false,
      checks: [],
      audioAsset: null,
      spo2Asset: null,
      nonStreamedAssets: [],
      blockingReason: 'Select a recording session to evaluate simulator playback prerequisites.',
    };
  }

  const audioAsset = session.streams.find((s) => s.streamKind === 'RAW_AUDIO_WAV') ?? null;
  const spo2Asset = session.streams.find((s) => s.streamKind === 'SPO2_1HZ_CSV') ?? null;
  const nonStreamedAssets = session.streams.filter(
    (s) => s.streamKind === 'HR_1HZ_CSV' || s.streamKind === 'ANNOTATIONS_JSON',
  );

  const hasResearcherRole = authSession?.roles.includes('researcher_analyst') ?? false;
  const isOwner = authSession !== null && session.ownerSubject === authSession.subject;
  const roleAndOwnerMet = hasResearcherRole && isOwner;

  const lifecycleMet =
    session.lifecycleStatus !== 'FAILED' && session.lifecycleStatus !== 'ARCHIVED';
  const finalizedMet = session.finalizedAt !== null;
  const contractMet = session.syncContract === 'CONTRACT_A_RETROSPECTIVE';
  const durationMet = Number.isFinite(session.durationSeconds) && session.durationSeconds > 0;

  const presentPlayable = [audioAsset, spo2Asset].filter(
    (item): item is StreamAssetResponse => item !== null,
  );
  const allPresentVerified = presentPlayable.every((item) => item.checksumVerified);
  const playableStreamsMet = presentPlayable.length > 0 && allPresentVerified;

  let streamDetail: string;
  if (presentPlayable.length === 0) {
    streamDetail =
      'At least one verified RAW_AUDIO_WAV or SPO2_1HZ_CSV asset is required (HR_1HZ_CSV and ANNOTATIONS_JSON cannot initiate playback).';
  } else if (!allPresentVerified) {
    const failedKinds = presentPlayable
      .filter((a) => !a.checksumVerified)
      .map((a) => a.streamKind)
      .join(', ');
    streamDetail = `Attached sensor asset(s) [${failedKinds}] report checksumVerified = false; backend blocks simulator initialization.`;
  } else {
    streamDetail = `Verified sensor asset(s): ${presentPlayable.map((a) => a.streamKind).join(', ')}.`;
  }

  const checks: EligibilityCheckItem[] = [
    {
      key: 'role_and_owner',
      label: 'Owner & Researcher Role',
      met: roleAndOwnerMet,
      detail: roleAndOwnerMet
        ? `Owned by active researcher (${session.ownerSubject}).`
        : `Requires researcher_analyst role and matching ownerSubject (${session.ownerSubject}).`,
    },
    {
      key: 'lifecycle_status',
      label: 'Playable Lifecycle Status',
      met: lifecycleMet,
      detail: lifecycleMet
        ? `Status is ${session.lifecycleStatus} (not FAILED or ARCHIVED).`
        : `Status ${session.lifecycleStatus} is ineligible for simulator playback.`,
    },
    {
      key: 'finalized',
      label: 'Recording Finalized',
      met: finalizedMet,
      detail: finalizedMet
        ? `Finalized at ${new Date(session.finalizedAt!).toLocaleString()}.`
        : 'Session must be explicitly finalized in Recordings before simulator playback can start.',
    },
    {
      key: 'sync_contract',
      label: 'Synchronization Contract',
      met: contractMet,
      detail: contractMet
        ? 'CONTRACT_A_RETROSPECTIVE confirmed.'
        : `Contract ${session.syncContract} is rejected; only CONTRACT_A_RETROSPECTIVE is supported.`,
    },
    {
      key: 'duration',
      label: 'Positive Duration',
      met: durationMet,
      detail: durationMet
        ? `${session.durationSeconds} s (${Math.round((session.durationSeconds / 60) * 10) / 10} min).`
        : 'Recording durationSeconds must be strictly > 0.',
    },
    {
      key: 'playable_streams',
      label: 'Verified Audio / SpO2 Asset',
      met: playableStreamsMet,
      detail: streamDetail,
    },
  ];

  const firstUnmet = checks.find((check) => !check.met) ?? null;

  return {
    eligible: firstUnmet === null,
    checks,
    audioAsset,
    spo2Asset,
    nonStreamedAssets,
    blockingReason: firstUnmet ? firstUnmet.detail : null,
  };
}
