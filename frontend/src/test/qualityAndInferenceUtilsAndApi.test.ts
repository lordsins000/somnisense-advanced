import { describe, expect, it, vi } from 'vitest';
import type {
  AuthSession,
  JobStatus,
  ModelVersionResponse,
  PredictionRunResponse,
  QualityAssessmentResponse,
  SessionResponse,
  StreamAssetResponse,
} from '@/types/api';
import {
  ApiClient,
  ApiClientError,
  DEFAULT_INFERENCE_OP_TIMEOUT_MS,
  DEFAULT_QUALITY_CHECK_TIMEOUT_MS,
} from '@/lib/api';
import {
  canFetchRunEvents,
  describeRunFailureCode,
  evaluateInferenceEligibility,
  isActiveJobStatus,
  isTerminalJobStatus,
  parseHardQualityMaskedReasons,
  parseHysteresisConfig,
} from '@/lib/inference';
import {
  evaluateQualityEligibility,
  isInferenceDisabledOrUnconfiguredError,
  parseFeatureQuantiles,
} from '@/lib/quality';

const SESSION_ID = '11111111-1111-1111-1111-111111111111';
const QC_ID = '22222222-2222-2222-2222-222222222222';
const RUN_ID = '33333333-3333-3333-3333-333333333333';
const PATIENT_ID = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa';

function makeAsset(overrides: Partial<StreamAssetResponse> = {}): StreamAssetResponse {
  return {
    assetId: '44444444-4444-4444-4444-444444444444',
    sessionId: SESSION_ID,
    streamKind: 'RAW_AUDIO_WAV',
    sha256Hex: 'a'.repeat(64),
    byteSize: 320_000,
    sampleRateHz: 4000,
    createdAt: '2026-12-06T10:01:00Z',
    idempotentReplay: false,
    checksumVerified: true,
    ...overrides,
  };
}

function makeSession(overrides: Partial<SessionResponse> = {}): SessionResponse {
  return {
    sessionId: SESSION_ID,
    patientId: PATIENT_ID,
    patientPseudonym: 'ADV_SIM_0001',
    cohortOrigin: 'SYNTHETIC_SIM',
    ownerSubject: 'researcher.alpha',
    lifecycleStatus: 'READY',
    syncContract: 'CONTRACT_A_RETROSPECTIVE',
    syncSlope: 1.0,
    syncInterceptS: 0.0,
    durationSeconds: 300,
    ingestedAt: '2026-12-06T10:00:00Z',
    finalizedAt: '2026-12-06T10:05:00Z',
    researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
    streams: [
      makeAsset({ streamKind: 'RAW_AUDIO_WAV' }),
      makeAsset({ streamKind: 'SPO2_1HZ_CSV', sampleRateHz: 1 }),
    ],
    ...overrides,
  };
}

function makeAuth(overrides: Partial<AuthSession> = {}): AuthSession {
  return {
    sessionId: 'sess-auth-1',
    subject: 'researcher.alpha',
    roles: ['researcher_analyst'],
    issuer: 'somnisense-local-dev',
    issuedAtIso: '2026-12-06T10:00:00Z',
    expiresAtIso: '2026-12-06T11:00:00Z',
    authMode: 'local-dev',
    ...overrides,
  };
}

function makeQc(overrides: Partial<QualityAssessmentResponse> = {}): QualityAssessmentResponse {
  return {
    qcId: QC_ID,
    sessionId: SESSION_ID,
    provenance: 'SYNTHETIC_FIXTURE',
    provenanceLabel: 'SYNTHETIC FIXTURE - NON-CLINICAL TEST DATA',
    syncContract: 'CONTRACT_A_RETROSPECTIVE',
    qcSchemaVersion: 'phase6b_qc_24_v1',
    validAudioPct: 98.5,
    validSpo2Pct: 99.0,
    clippedMaskedPct: 1.5,
    featureQuantiles: {},
    assessedAt: '2026-12-06T10:10:00Z',
    researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
    ...overrides,
  };
}

function makeModel(overrides: Partial<ModelVersionResponse> = {}): ModelVersionResponse {
  return {
    modelVersionId: '55555555-5555-5555-5555-555555555555',
    modelTag: 'p6b_multimodal_v1',
    architecture: 'TwoStreamCausalHybridGRU',
    calibrationKind: 'platt',
    bundleSha256: 'b'.repeat(64),
    calibratorSha256: 'c'.repeat(64),
    activeForResearch: true,
    createdAt: '2026-12-01T00:00:00Z',
    ...overrides,
  };
}

function makeRun(overrides: Partial<PredictionRunResponse> = {}): PredictionRunResponse {
  return {
    runId: RUN_ID,
    sessionId: SESSION_ID,
    provenance: 'SYNTHETIC_FIXTURE',
    provenanceLabel: 'SYNTHETIC FIXTURE - NON-CLINICAL TEST DATA',
    modelTag: 'p6b_multimodal_v1',
    bundleSha256: 'b'.repeat(64),
    qualityAssessmentId: QC_ID,
    jobStatus: 'COMPLETED',
    calibrationStatus: 'CALIBRATED_TRAIN_ONLY',
    syncContractUsed: 'CONTRACT_A_RETROSPECTIVE',
    operatingRegime: 'FA_LE_10',
    qcRuleProfile: 'R6_Composite_Hardened6B',
    applyQualitySafetyRules: true,
    calibratorSha256: 'c'.repeat(64),
    hysteresisConfig: {
      t_enter: 0.5,
      t_exit: 0.35,
      smooth_s: 1,
      merge_gap_s: 5,
      min_dur_s: 10,
    },
    hardQualityMaskedReasons: [],
    outputNpzSha256: 'd'.repeat(64),
    abstainPct: 2.0,
    audioActivePct: 98.0,
    spo2ActivePct: 99.0,
    meanGatePhys: 1.25,
    meanGateAudio: 0.92,
    maxGateAudioObserved: 1.65,
    eventRatePerValidHour: 4.5,
    errorCode: null,
    createdAt: '2026-12-06T10:11:00Z',
    completedAt: '2026-12-06T10:11:05Z',
    researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
    ...overrides,
  };
}

describe('qualityDomain helpers', () => {
  it('evaluates quality eligibility accurately across owner, lifecycle, finalization, sync, duration, and assets', () => {
    const ok = evaluateQualityEligibility(makeSession(), makeAuth());
    expect(ok.canModify).toBe(true);
    expect(ok.sessionEligible).toBe(true);
    expect(ok.canRunQualityCheck).toBe(true);
    expect(ok.blockingReason).toBeNull();

    const unfinalized = evaluateQualityEligibility(makeSession({ finalizedAt: null }), makeAuth());
    expect(unfinalized.sessionEligible).toBe(false);
    expect(unfinalized.canRunQualityCheck).toBe(false);
    expect(unfinalized.blockingReason).toContain('explicitly finalized');

    const failed = evaluateQualityEligibility(makeSession({ lifecycleStatus: 'FAILED' }), makeAuth());
    expect(failed.sessionEligible).toBe(false);

    const archived = evaluateQualityEligibility(makeSession({ lifecycleStatus: 'ARCHIVED' }), makeAuth());
    expect(archived.sessionEligible).toBe(false);

    const unverified = evaluateQualityEligibility(
      makeSession({ streams: [makeAsset({ checksumVerified: false })] }),
      makeAuth(),
    );
    expect(unverified.sessionEligible).toBe(false);
    expect(unverified.blockingReason).toContain('checksumVerified');

    const clinician = evaluateQualityEligibility(
      makeSession(),
      makeAuth({ roles: ['clinician_reviewer'] }),
    );
    expect(clinician.canModify).toBe(false);
    expect(clinician.sessionEligible).toBe(true);
    expect(clinician.canRunQualityCheck).toBe(false);

    const nonOwner = evaluateQualityEligibility(
      makeSession(),
      makeAuth({ subject: 'researcher.beta' }),
    );
    expect(nonOwner.canModify).toBe(false);
    expect(nonOwner.canRunQualityCheck).toBe(false);
  });

  it('parses phase6b_qc_24_v1 feature quantiles cleanly and rejects malformed/NaN entries', () => {
    const parsed = parseFeatureQuantiles({
      qc6b_clip_frac_30s_rail: { support_s: 30, p0: 0, p50: 0.001, p95: 0.002, p99: 0.003, p100: 0.004 },
      qc6b_longest_clip_run_1s_samples: { support_s: 1, p0: 0, p50: 0, p95: 1, p99: 2, p100: 4 },
      bad_nan: { support_s: 30, p0: Number.NaN, p50: 0, p95: 0, p99: 0, p100: 0 },
      bad_shape: 'not-an-object',
    });
    expect(parsed).toHaveLength(2);
    expect(parsed[0].key).toBe('qc6b_longest_clip_run_1s_samples');
    expect(parsed[0].supportS).toBe(1);
    expect(parsed[0].unit).toBe('samples');
    expect(parsed[1].key).toBe('qc6b_clip_frac_30s_rail');
    expect(parsed[1].supportS).toBe(30);
    expect(parseFeatureQuantiles({})).toEqual([]);
    expect(parseFeatureQuantiles(undefined)).toEqual([]);
  });

  it('detects 501 disabled / unconfigured backend errors accurately', () => {
    expect(
      isInferenceDisabledOrUnconfiguredError(
        new ApiClientError({
          kind: 'http',
          code: 'INFERENCE_SERVICE_M1B_PENDING',
          title: 'Disabled',
          message: 'Disabled',
          status: 501,
          retryable: false,
        }),
      ),
    ).toBe(true);
    expect(
      isInferenceDisabledOrUnconfiguredError(
        new ApiClientError({
          kind: 'http',
          code: 'INFERENCE_TOKEN_UNCONFIGURED',
          title: 'Unconfigured',
          message: 'Unconfigured',
          status: 503,
          retryable: false,
        }),
      ),
    ).toBe(true);
    expect(
      isInferenceDisabledOrUnconfiguredError(
        new ApiClientError({
          kind: 'http',
          code: 'RUN_ALREADY_IN_PROGRESS',
          title: 'Conflict',
          message: 'Conflict',
          status: 409,
          retryable: false,
        }),
      ),
    ).toBe(false);
  });
});

describe('inferenceDomain helpers', () => {
  it('classifies all JobStatus values into active, terminal, and event-fetchable states', () => {
    const active: JobStatus[] = [
      'QUEUED',
      'LOADING_CHECKPOINTS',
      'EXTRACTING_FEATURES',
      'INFERRING',
      'CALIBRATING',
      'POSTPROCESSING',
    ];
    const terminal: JobStatus[] = ['COMPLETED', 'ABSTAINED_FULL', 'FAILED'];

    for (const s of active) {
      expect(isActiveJobStatus(s)).toBe(true);
      expect(isTerminalJobStatus(s)).toBe(false);
      expect(canFetchRunEvents(s)).toBe(false);
    }
    for (const s of terminal) {
      expect(isActiveJobStatus(s)).toBe(false);
      expect(isTerminalJobStatus(s)).toBe(true);
    }
    expect(canFetchRunEvents('COMPLETED')).toBe(true);
    expect(canFetchRunEvents('ABSTAINED_FULL')).toBe(true);
    expect(canFetchRunEvents('FAILED')).toBe(false);
  });

  it('evaluates all 5 inference prerequisites accurately', () => {
    const ready = evaluateInferenceEligibility(makeSession(), makeAuth(), [makeQc()], [makeModel()], []);
    expect(ready.canInitiateInference).toBe(true);
    expect(ready.latestQc?.qcId).toBe(QC_ID);

    const noQc = evaluateInferenceEligibility(makeSession(), makeAuth(), [], [makeModel()], []);
    expect(noQc.canInitiateInference).toBe(false);
    expect(noQc.blockingReason).toContain('QUALITY_ASSESSMENT_REQUIRED');

    const noModel = evaluateInferenceEligibility(
      makeSession(),
      makeAuth(),
      [makeQc()],
      [makeModel({ activeForResearch: false })],
      [],
    );
    expect(noModel.canInitiateInference).toBe(false);
    expect(noModel.blockingReason).toContain('activeForResearch=true');

    const activeRun = evaluateInferenceEligibility(
      makeSession(),
      makeAuth(),
      [makeQc()],
      [makeModel()],
      [makeRun({ jobStatus: 'INFERRING' })],
    );
    expect(activeRun.canInitiateInference).toBe(false);
    expect(activeRun.blockingReason).toContain('RUN_ALREADY_IN_PROGRESS');
  });

  it('parses hard quality masked reasons and hysteresis configs from backend payloads', () => {
    const reasons = parseHardQualityMaskedReasons([
      'spo2_unavailable_or_all_missing',
      'R6:clip_rail_30s_max',
    ]);
    expect(reasons).toHaveLength(2);
    expect(reasons[0].token).toBe('spo2_unavailable_or_all_missing');
    expect(reasons[0].description).toContain('SpO2 stream absent');
    expect(reasons[1].description).toContain('rail-clipping');

    const parsed = parseHysteresisConfig({
      t_enter: 0.65,
      t_exit: 0.5,
      smooth_s: 1,
      merge_gap_s: 5,
      min_dur_s: 10,
    });
    expect(parsed).toEqual({
      t_enter: 0.65,
      t_exit: 0.5,
      smooth_s: 1,
      merge_gap_s: 5,
      min_dur_s: 10,
    });

    expect(parseHysteresisConfig(null)).toBeNull();
    expect(parseHysteresisConfig({})).toBeNull();
  });

  it('categorizes infrastructure vs execution run failure codes accurately', () => {
    expect(describeRunFailureCode('INFERENCE_TOKEN_UNCONFIGURED').category).toBe(
      'Infrastructure / Configuration',
    );
    expect(describeRunFailureCode('INFERENCE_SERVICE_UNREACHABLE_OR_TIMEOUT').category).toBe(
      'Infrastructure / Configuration',
    );
    expect(describeRunFailureCode('AUDIO_WORKLOAD_EXCEEDS_BUDGET').category).toBe(
      'Execution / Resource Failure',
    );
    expect(describeRunFailureCode('AUDIO_TIMELINE_SPARSE_OR_DISJOINT').category).toBe(
      'Execution / Resource Failure',
    );
  });
});

function extractUrl(input: RequestInfo | URL): string {
  if (typeof input === 'string') return input;
  if (input instanceof URL) return input.toString();
  return input.url;
}

describe('ApiClient quality & inference endpoints', () => {
  it('validates sessionId and runId UUIDs client-side before sending requests', async () => {
    const fetchSpy = vi.spyOn(globalThis, 'fetch');
    try {
      const client = new ApiClient({
        getAccessToken: () => 'tok',
        isTokenExpired: () => false,
        onUnauthorized: () => {},
      });
      await expect(client.listQualityAssessments('not-a-uuid')).rejects.toMatchObject({
        code: 'INVALID_SESSION_ID',
      });
      await expect(client.runQualityCheck('not-a-uuid')).rejects.toMatchObject({
        code: 'INVALID_SESSION_ID',
      });
      await expect(client.getPredictionRun(SESSION_ID, 'bad-run')).rejects.toMatchObject({
        code: 'INVALID_RUN_ID',
      });
      await expect(client.getPredictionRunEvents(SESSION_ID, 'bad-run')).rejects.toMatchObject({
        code: 'INVALID_RUN_ID',
      });
      expect(fetchSpy).not.toHaveBeenCalled();
    } finally {
      fetchSpy.mockRestore();
    }
  });

  it('calls relative Spring Boot /api/v1 routes only (no :8090/:8091 or internal tokens) and exposes timeouts', async () => {
    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) => {
      const url = extractUrl(input);
      expect(url.startsWith('/api/v1/sessions/')).toBe(true);
      expect(url).not.toMatch(/8090|8091|5432|5434/);
      const headers = init?.headers as Record<string, string>;
      expect(headers.Authorization).toBe('Bearer researcher-jwt');
      expect(headers['X-Internal-Inference-Token']).toBeUndefined();

      if (url.endsWith('/quality')) {
        return Promise.resolve(new Response(JSON.stringify([makeQc()]), { status: 200 }));
      }
      if (url.endsWith('/quality-check')) {
        return Promise.resolve(new Response(JSON.stringify(makeQc()), { status: 200 }));
      }
      if (url.endsWith('/runs')) {
        return Promise.resolve(
          new Response(
            JSON.stringify(init?.method === 'POST' ? makeRun({ jobStatus: 'QUEUED' }) : [makeRun()]),
            { status: init?.method === 'POST' ? 202 : 200 },
          ),
        );
      }
      if (url.endsWith(`/runs/${RUN_ID}`)) {
        return Promise.resolve(new Response(JSON.stringify(makeRun()), { status: 200 }));
      }
      return Promise.resolve(new Response(JSON.stringify([]), { status: 200 }));
    });

    try {
      expect(DEFAULT_QUALITY_CHECK_TIMEOUT_MS).toBe(150_000);
      expect(DEFAULT_INFERENCE_OP_TIMEOUT_MS).toBe(30_000);

      const client = new ApiClient({
        getAccessToken: () => 'researcher-jwt',
        isTokenExpired: () => false,
        onUnauthorized: () => {},
      });
      expect(await client.listQualityAssessments(SESSION_ID)).toHaveLength(1);
      expect(
        (await client.runQualityCheck(SESSION_ID, { qcRuleProfile: 'R7_Composite_Plus_FloorJump120s' })).qcId,
      ).toBe(QC_ID);
      expect((await client.enqueuePredictionRun(SESSION_ID, { operatingRegime: 'MAXF1' })).jobStatus).toBe(
        'QUEUED',
      );
      expect(await client.listPredictionRuns(SESSION_ID)).toHaveLength(1);
      expect((await client.getPredictionRun(SESSION_ID, RUN_ID)).runId).toBe(RUN_ID);
      expect(await client.getPredictionRunEvents(SESSION_ID, RUN_ID)).toEqual([]);
      expect(fetchSpy).toHaveBeenCalledTimes(6);
    } finally {
      fetchSpy.mockRestore();
    }
  });
});
