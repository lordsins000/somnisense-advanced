import { describe, expect, it, vi } from 'vitest';
import type {
  PredictionRunResponse,
  SessionResponse,
  StreamAssetResponse,
  TimelineSliceResponse,
} from '@/types/api';
import { ApiClient, DEFAULT_TIMELINE_TIMEOUT_MS } from '@/lib/api';
import {
  buildPolylinePath,
  coalesceIntervalsForPlot,
  computeDownsampleFactor,
  computeEventJumpWindow,
  evaluateTimelineSynchronization,
  findNearestTimelineSample,
  getCohortCaveat,
  normalizeTimelineSlice,
  quantizeTimelineWindow,
} from '@/lib/timeline';

const SESSION_ID = '11111111-1111-1111-1111-111111111111';
const RUN_ID = '22222222-2222-2222-2222-222222222222';
const PATIENT_ID = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa';

function makeAsset(streamKind: StreamAssetResponse['streamKind']): StreamAssetResponse {
  return {
    assetId: '33333333-3333-3333-3333-333333333333',
    sessionId: SESSION_ID,
    streamKind,
    sha256Hex: 'a'.repeat(64),
    byteSize: 1024,
    sampleRateHz: streamKind === 'RAW_AUDIO_WAV' ? 4000 : 1,
    createdAt: '2026-12-07T10:00:00Z',
    idempotentReplay: false,
    checksumVerified: true,
  };
}

function makeSession(overrides: Partial<SessionResponse> = {}): SessionResponse {
  return {
    sessionId: SESSION_ID,
    patientId: PATIENT_ID,
    patientPseudonym: 'ADV_SIM_0010',
    cohortOrigin: 'SYNTHETIC_SIM',
    ownerSubject: 'researcher.alpha',
    lifecycleStatus: 'READY',
    syncContract: 'CONTRACT_A_RETROSPECTIVE',
    syncSlope: 1.0,
    syncInterceptS: 0.0,
    durationSeconds: 3600,
    ingestedAt: '2026-12-07T10:00:00Z',
    finalizedAt: '2026-12-07T10:05:00Z',
    researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
    streams: [makeAsset('RAW_AUDIO_WAV'), makeAsset('SPO2_1HZ_CSV')],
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
    qualityAssessmentId: '44444444-4444-4444-4444-444444444444',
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
    abstainPct: 5.0,
    audioActivePct: 90.0,
    spo2ActivePct: 95.0,
    meanGatePhys: 1.2,
    meanGateAudio: 0.9,
    maxGateAudioObserved: 1.85,
    eventRatePerValidHour: 4.0,
    errorCode: null,
    createdAt: '2026-12-07T10:06:00Z',
    completedAt: '2026-12-07T10:06:10Z',
    researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
    ...overrides,
  };
}

function makeSlice(overrides: Partial<TimelineSliceResponse> = {}): TimelineSliceResponse {
  return {
    runId: RUN_ID,
    sessionId: SESSION_ID,
    provenance: 'SYNTHETIC_FIXTURE',
    provenanceLabel: 'SYNTHETIC FIXTURE - NON-CLINICAL TEST DATA',
    modelTag: 'p6b_multimodal_v1',
    bundleSha256: 'b'.repeat(64),
    qualityAssessmentId: '44444444-4444-4444-4444-444444444444',
    syncContractUsed: 'CONTRACT_A_RETROSPECTIVE',
    outputNpzSha256: 'd'.repeat(64),
    nPoints: 5,
    startS: 0,
    endS: 5,
    downsampleFactor: 1,
    tRelS: [0, 1, 2, 3, 4],
    spo21hz: [97.0, 96.5, null, 95.0, 96.0],
    prob1hz: [0.12, 0.25, null, 0.78, 0.72],
    abstainMask: [false, false, true, false, false],
    gatePhys: [1.1, 1.3, 0.0, 1.5, 1.4],
    gateAudio: [0.8, 0.9, 0.0, 1.85, 0.0],
    physMaskEffective: [true, true, false, true, true],
    audioMaskEffective: [true, true, false, true, false],
    researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
    ...overrides,
  };
}

describe('timelineDomain quantization, downsampling, and event jump', () => {
  it('computes bounded downsample factors from 1s up to 48h (172,800s) and guards non-finite inputs', () => {
    expect(computeDownsampleFactor(Number.NaN, 100)).toBe(1);
    expect(computeDownsampleFactor(0, Number.POSITIVE_INFINITY)).toBe(1);
    expect(computeDownsampleFactor(0, 600)).toBe(1);
    expect(computeDownsampleFactor(100, 220)).toBe(1);
    expect(computeDownsampleFactor(0, 3_600)).toBe(6);
    expect(computeDownsampleFactor(0, 28_800)).toBe(48);
    expect(computeDownsampleFactor(0, 172_800)).toBe(60);
  });

  it('quantizes windows to integer bounds, aligns stride startS, and handles short <10s sessions', () => {
    expect(quantizeTimelineWindow(0, 28_800, 28_800)).toEqual({
      startS: 0,
      endS: 28_800,
      downsampleFactor: 48,
    });
    expect(quantizeTimelineWindow(500.4, 502.1, 1000)).toEqual({
      startS: 496,
      endS: 506,
      downsampleFactor: 1,
    });
    expect(quantizeTimelineWindow(0, 4, 4)).toEqual({
      startS: 0,
      endS: 4,
      downsampleFactor: 1,
    });
    expect(quantizeTimelineWindow(135, 3600, 3600)).toEqual({
      startS: 132,
      endS: 3597,
      downsampleFactor: 6,
    });
  });

  it('centers 120s native 1 Hz window around event and clamps at recording edges', () => {
    expect(computeEventJumpWindow({ onsetRelS: 10, offsetRelS: 25 }, 300)).toEqual({
      startS: 0,
      endS: 120,
      downsampleFactor: 1,
    });
    expect(computeEventJumpWindow({ onsetRelS: 500, offsetRelS: 520 }, 1000)).toEqual({
      startS: 450,
      endS: 570,
      downsampleFactor: 1,
    });
  });
});

describe('timelineDomain synchronization governance & cohort caveats', () => {
  it('blocks ScienceDB 19070 cross-modal sync even when contract fields say CONTRACT_A_RETROSPECTIVE', () => {
    const scidb = evaluateTimelineSynchronization(
      makeSession({ cohortOrigin: 'SCIENCEDB_19070', syncContract: 'CONTRACT_A_RETROSPECTIVE' }),
      makeRun({ syncContractUsed: 'CONTRACT_A_RETROSPECTIVE' }),
    );
    expect(scidb.isSyncVerified).toBe(false);
    expect(scidb.reason).toContain('0/50 nights aligned');
    expect(scidb.unalignedTracksNotice).toContain('SCIENCEDB_19070');
  });

  it('blocks UNSYNCHRONIZED and mismatched sync contracts', () => {
    const unsync = evaluateTimelineSynchronization(
      makeSession({ syncContract: 'UNSYNCHRONIZED' }),
      makeRun({ syncContractUsed: 'CONTRACT_A_RETROSPECTIVE' }),
    );
    expect(unsync.isSyncVerified).toBe(false);
    expect(unsync.reason).toContain('UNSYNCHRONIZED');

    const ok = evaluateTimelineSynchronization(
      makeSession({
        streams: [
          makeAsset('RAW_AUDIO_WAV'),
          makeAsset('SPO2_1HZ_CSV'),
          makeAsset('HR_1HZ_CSV'),
          makeAsset('ANNOTATIONS_JSON'),
        ],
      }),
      makeRun(),
    );
    expect(ok.isSyncVerified).toBe(true);
    expect(ok.hasHrAsset).toBe(true);
    expect(ok.hasAnnotationsAsset).toBe(true);
  });

  it('provides accurate dataset caveats across all 6 cohorts', () => {
    expect(getCohortCaveat('SCIENCEDB_19070').requiresSyncRestriction).toBe(true);
    expect(getCohortCaveat('APSAA_V2').details.join(' ')).toContain('CSA and Mixed Apnea');
    expect(getCohortCaveat('MESA').details.join(' ')).toContain('32 Hz vibration');
    expect(getCohortCaveat('UCDDB').details.join(' ')).toContain('N=25');
    expect(getCohortCaveat('OSASUD').details.join(' ')).toContain('stroke-unit');
    expect(getCohortCaveat('SYNTHETIC_SIM').headline).toContain('SYNTHETIC FIXTURE');
  });
});

describe('timelineDomain null-gap preservation, decimation bucketing, and cursors', () => {
  it('breaks segments cleanly at null/abstained points without interpolation and supports 0-2 logit gate weights', () => {
    const norm = normalizeTimelineSlice(makeSlice());
    expect(norm.spo2Segments).toHaveLength(2);
    expect(norm.spo2Segments[0]).toEqual([
      { tRelS: 0, value: 97.0 },
      { tRelS: 1, value: 96.5 },
    ]);
    expect(norm.spo2Segments[1]).toEqual([
      { tRelS: 3, value: 95.0 },
      { tRelS: 4, value: 96.0 },
    ]);
    expect(norm.probSegments).toHaveLength(2);
    expect(norm.abstainIntervals).toEqual([{ startS: 2, endS: 3 }]);
    expect(norm.spo2MissingIntervals).toEqual([{ startS: 2, endS: 3 }]);
    expect(norm.audioActiveIntervals).toEqual([
      { startS: 0, endS: 2 },
      { startS: 3, endS: 4 },
    ]);
    expect(norm.observedMaxGate).toBe(2.0);

    const path = buildPolylinePath(
      norm.spo2Segments,
      (t) => t * 10,
      (v) => 100 - v,
    );
    expect(path.startsWith('M0.00,3.00 L10.00,3.50 M30.00,5.00 L40.00,4.00')).toBe(true);

    const singlePtPath = buildPolylinePath(
      [[{ tRelS: 5, value: 94.0 }]],
      (t) => t * 10,
      (v) => 100 - v,
    );
    expect(singlePtPath).toBe('M50.00,6.00 h0.01');
  });

  it('preserves nadir/peak extrema AND trailing segment point under min-max bucketing for large slices (>720 points)', () => {
    const n = 1483;
    const tRelS = Array.from({ length: n }, (_, i) => i);
    const spo21hz = Array.from({ length: n }, (_, i) =>
      i === 750 ? 71.0 : i === n - 1 ? 82.0 : 97.0,
    );
    const prob1hz = Array.from({ length: n }, (_, i) => (i === 750 ? 0.94 : 0.05));
    const zeros = Array.from({ length: n }, () => false);
    const ones = Array.from({ length: n }, () => true);
    const gates = Array.from({ length: n }, () => 1.0);

    const norm = normalizeTimelineSlice(
      makeSlice({
        nPoints: n,
        endS: n,
        tRelS,
        spo21hz,
        prob1hz,
        abstainMask: zeros,
        gatePhys: gates,
        gateAudio: gates,
        physMaskEffective: ones,
        audioMaskEffective: ones,
      }),
    );

    const spo2Flat = norm.spo2Segments.flat();
    expect(spo2Flat.length).toBeLessThanOrEqual(720);
    expect(spo2Flat.some((pt) => pt.value === 71.0)).toBe(true);
    expect(spo2Flat.some((pt) => pt.tRelS === n - 1 && pt.value === 82.0)).toBe(true);

    const probFlat = norm.probSegments.flat();
    expect(probFlat.some((pt) => pt.value === 0.94)).toBe(true);
  });

  it('coalesces dense intervals for bounded SVG rect counts and finds nearest sample cleanly', () => {
    const dense = Array.from({ length: 500 }, (_, i) => ({ startS: i * 10, endS: i * 10 + 5 }));
    const merged = coalesceIntervalsForPlot(dense, 0, 5000, 500);
    expect(merged.length).toBeLessThan(500);

    const norm = normalizeTimelineSlice(makeSlice());
    expect(findNearestTimelineSample(norm.samples, 2.8)?.tRelS).toBe(3);
    expect(findNearestTimelineSample([], 1.0)).toBeNull();
  });
});

describe('ApiClient.getPredictionRunTimeline contract', () => {
  it('validates UUIDs, range [startS, endS), and integer downsampleFactor [1, 60] client-side before fetch', async () => {
    const fetchSpy = vi.spyOn(globalThis, 'fetch');
    try {
      const client = new ApiClient({
        getAccessToken: () => 'tok',
        isTokenExpired: () => false,
        onUnauthorized: () => {},
      });
      await expect(client.getPredictionRunTimeline('bad-id', RUN_ID)).rejects.toMatchObject({
        code: 'INVALID_SESSION_ID',
      });
      await expect(client.getPredictionRunTimeline(SESSION_ID, 'bad-run')).rejects.toMatchObject({
        code: 'INVALID_RUN_ID',
      });
      await expect(
        client.getPredictionRunTimeline(SESSION_ID, RUN_ID, { startS: -1 }),
      ).rejects.toMatchObject({ code: 'INVALID_TIME_RANGE' });
      await expect(
        client.getPredictionRunTimeline(SESSION_ID, RUN_ID, { startS: 50, endS: 50 }),
      ).rejects.toMatchObject({ code: 'INVALID_TIME_RANGE' });
      await expect(
        client.getPredictionRunTimeline(SESSION_ID, RUN_ID, { downsampleFactor: 61 }),
      ).rejects.toMatchObject({ code: 'INVALID_DOWNSAMPLE' });
      await expect(
        client.getPredictionRunTimeline(SESSION_ID, RUN_ID, { downsampleFactor: 1.5 }),
      ).rejects.toMatchObject({ code: 'INVALID_DOWNSAMPLE' });
      expect(fetchSpy).not.toHaveBeenCalled();
    } finally {
      fetchSpy.mockRestore();
    }
  });

  it('requests relative Spring Boot /timeline URL without internal ports or tokens', async () => {
    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      expect(url).toBe(
        `/api/v1/sessions/${SESSION_ID}/runs/${RUN_ID}/timeline?startS=60&endS=180&downsampleFactor=1`,
      );
      expect(url).not.toMatch(/8090|8091|5432|5434/);
      const headers = init?.headers as Record<string, string>;
      expect(headers.Authorization).toBe('Bearer jwt-token');
      expect(headers['X-Internal-Inference-Token']).toBeUndefined();
      return Promise.resolve(new Response(JSON.stringify(makeSlice()), { status: 200 }));
    });

    try {
      expect(DEFAULT_TIMELINE_TIMEOUT_MS).toBe(45_000);
      const client = new ApiClient({
        getAccessToken: () => 'jwt-token',
        isTokenExpired: () => false,
        onUnauthorized: () => {},
      });
      const resp = await client.getPredictionRunTimeline(SESSION_ID, RUN_ID, {
        startS: 60,
        endS: 180,
        downsampleFactor: 1,
      });
      expect(resp.nPoints).toBe(5);
      expect(fetchSpy).toHaveBeenCalledTimes(1);
    } finally {
      fetchSpy.mockRestore();
    }
  });
});
