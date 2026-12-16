import { describe, expect, it, vi } from 'vitest';
import type { AuthSession, CsvMetaPublicDto, SessionResponse, StreamAssetResponse } from '@/types/api';
import { ApiClient, ApiClientError } from '@/lib/api';
import {
  analyzeSpo2Window,
  buildEnvelopeSvgPath,
  decodePcm16Envelope,
  evaluateSimulatorEligibility,
  formatPlaybackTimestamp,
  getAllowedActionsForState,
  isActionAllowedInState,
  isEndOfRecordingReached,
  isPlaybackSlotGoneError,
  resolveCsvHeaders,
  validatePlaybackSpeed,
  validateSeekTarget,
  validateWindowDuration,
} from '@/lib/simulator';

const SESSION_ID = '11111111-1111-1111-1111-111111111111';
const PLAYBACK_ID = '22222222-2222-2222-2222-222222222222';
const PATIENT_ID = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa';

function makeAuthSession(overrides: Partial<AuthSession> = {}): AuthSession {
  return {
    subject: 'researcher.alpha',
    roles: ['researcher_analyst'],
    issuer: 'somnisense-local-dev',
    issuedAtIso: '2026-12-06T10:00:00Z',
    expiresAtIso: '2026-12-06T12:00:00Z',
    authMode: 'local-dev',
    ...overrides,
  };
}

function makeAsset(overrides: Partial<StreamAssetResponse> = {}): StreamAssetResponse {
  return {
    assetId: '33333333-3333-3333-3333-333333333333',
    sessionId: SESSION_ID,
    streamKind: 'SPO2_1HZ_CSV',
    sha256Hex: 'a'.repeat(64),
    byteSize: 256,
    sampleRateHz: 1,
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
    streams: [makeAsset({ streamKind: 'SPO2_1HZ_CSV' })],
    ...overrides,
  };
}

function encodeInt16LeToBase64(samples: readonly number[]): string {
  const bytes = new Uint8Array(samples.length * 2);
  const view = new DataView(bytes.buffer);
  samples.forEach((sample, i) => {
    view.setInt16(i * 2, sample, true);
  });
  let binary = '';
  for (let i = 0; i < bytes.length; i += 1) {
    binary += String.fromCharCode(bytes[i]);
  }
  return globalThis.btoa(binary);
}

describe('M1-D3 simulator domain logic and API client extensions', () => {
  it('evaluates session eligibility rules strictly against backend constraints', () => {
    const auth = makeAuthSession();

    const eligible = evaluateSimulatorEligibility(makeSession(), auth);
    expect(eligible.eligible).toBe(true);
    expect(eligible.blockingReason).toBeNull();

    const unfinalized = evaluateSimulatorEligibility(makeSession({ finalizedAt: null }), auth);
    expect(unfinalized.eligible).toBe(false);
    expect(unfinalized.checks.find((c) => c.key === 'finalized')?.met).toBe(false);

    const nonOwner = evaluateSimulatorEligibility(
      makeSession({ ownerSubject: 'other.researcher' }),
      auth,
    );
    expect(nonOwner.eligible).toBe(false);
    expect(nonOwner.checks.find((c) => c.key === 'role_and_owner')?.met).toBe(false);

    const streamingContract = evaluateSimulatorEligibility(
      makeSession({ syncContract: 'CONTRACT_B_STREAMING' }),
      auth,
    );
    expect(streamingContract.eligible).toBe(false);
    expect(streamingContract.checks.find((c) => c.key === 'sync_contract')?.met).toBe(false);

    const failedStatus = evaluateSimulatorEligibility(
      makeSession({ lifecycleStatus: 'FAILED' }),
      auth,
    );
    expect(failedStatus.eligible).toBe(false);

    const nonStreamedOnly = evaluateSimulatorEligibility(
      makeSession({
        streams: [makeAsset({ streamKind: 'HR_1HZ_CSV' }), makeAsset({ streamKind: 'ANNOTATIONS_JSON' })],
      }),
      auth,
    );
    expect(nonStreamedOnly.eligible).toBe(false);
    expect(nonStreamedOnly.nonStreamedAssets).toHaveLength(2);

    const unverifiedPlayable = evaluateSimulatorEligibility(
      makeSession({
        streams: [
          makeAsset({ streamKind: 'RAW_AUDIO_WAV', checksumVerified: true }),
          makeAsset({ streamKind: 'SPO2_1HZ_CSV', checksumVerified: false }),
        ],
      }),
      auth,
    );
    expect(unverifiedPlayable.eligible).toBe(false);
    expect(unverifiedPlayable.checks.find((c) => c.key === 'playable_streams')?.detail).toContain(
      'checksumVerified = false',
    );
  });

  it('validates speed, seek bounds, window bounds, state transitions, and formatting', () => {
    expect(validatePlaybackSpeed(0.125)).toMatchObject({ valid: true, value: 0.125 });
    expect(validatePlaybackSpeed(16)).toMatchObject({ valid: true, value: 16 });
    expect(validatePlaybackSpeed(0.1).valid).toBe(false);
    expect(validatePlaybackSpeed(16.1).valid).toBe(false);
    expect(validatePlaybackSpeed('abc').valid).toBe(false);

    expect(validateSeekTarget(0, 300)).toMatchObject({ valid: true, value: 0 });
    expect(validateSeekTarget(300, 300)).toMatchObject({ valid: true, value: 300 });
    expect(validateSeekTarget('', 300).valid).toBe(false);
    expect(validateSeekTarget('   ', 300).valid).toBe(false);
    expect(validatePlaybackSpeed('').valid).toBe(false);
    expect(validateWindowDuration('').valid).toBe(false);
    expect(validateSeekTarget(-0.1, 300).valid).toBe(false);
    expect(validateSeekTarget(300.1, 300).valid).toBe(false);

    expect(validateWindowDuration(0.5)).toMatchObject({ valid: true, value: 0.5 });
    expect(validateWindowDuration(10)).toMatchObject({ valid: true, value: 10 });
    expect(validateWindowDuration(0).valid).toBe(false);
    expect(validateWindowDuration(10.5).valid).toBe(false);

    expect(getAllowedActionsForState('PAUSED')).toEqual([
      'resume',
      'seek',
      'set_speed',
      'stop',
      'finalize',
    ]);
    expect(isActionAllowedInState('PAUSED', 'play')).toBe(false);
    expect(isActionAllowedInState('PAUSED', 'resume')).toBe(true);
    expect(isActionAllowedInState('STOPPED', 'stop')).toBe(false);
    expect(isActionAllowedInState('STOPPED', 'play')).toBe(true);
    expect(getAllowedActionsForState('FINALIZED')).toEqual([]);

    expect(isEndOfRecordingReached('PAUSED', 300, 300)).toBe(true);
    expect(isEndOfRecordingReached('PAUSED', 299.5, 300)).toBe(false);
    expect(formatPlaybackTimestamp(3661.4)).toBe('01:01:01.4');
    expect(formatPlaybackTimestamp(65.2)).toBe('01:05.2');
  });

  it('decodes little-endian PCM16 mono and stereo windows and handles empty/corrupt inputs safely', () => {
    const monoB64 = encodeInt16LeToBase64([0, 32767, -32768, 16384]);
    const mono = decodePcm16Envelope(monoB64, 1, 2);
    expect(mono.valid).toBe(true);
    expect(mono.frameCount).toBe(4);
    expect(mono.channels[0].clippedSampleCount).toBe(2);
    expect(mono.channels[0].peakAbsNorm).toBeCloseTo(1.0, 5);
    expect(buildEnvelopeSvgPath(mono.channels[0].buckets, 400, 100)).toContain('M ');

    const stereoB64 = encodeInt16LeToBase64([1000, -2000, 3000, -4000]);
    const stereo = decodePcm16Envelope(stereoB64, 2, 10);
    expect(stereo.valid).toBe(true);
    expect(stereo.frameCount).toBe(2);
    expect(stereo.channels).toHaveLength(2);

    const empty = decodePcm16Envelope('', 1, 10);
    expect(empty.valid).toBe(true);
    expect(empty.frameCount).toBe(0);

    const badB64 = decodePcm16Envelope('!!!not-base64!!!', 1, 10);
    expect(badB64.valid).toBe(false);
    expect(badB64.error).toContain('base64');

    const unaligned = decodePcm16Envelope(globalThis.btoa('ABC'), 2, 10);
    expect(unaligned.valid).toBe(false);
    expect(unaligned.error).toContain('aligned');
  });

  it('partitions SpO2 window samples without interpolating across missing nulls and resolves CSV headers', () => {
    const csvMeta: CsvMetaPublicDto = {
      columnNames: ['timestamp_s', 'spo2', 'hr_bpm', 'qc_flag'],
      columnCount: 4,
      rowCount: 100,
      validSpo2Count: 95,
      missingSpo2Count: 5,
      firstTimestampS: 0,
      lastTimestampS: 99,
      sha256Hex: 'b'.repeat(64),
    };

    const rows = [
      { timestampS: 0, spo2: 96, extraValues: [68, 1] },
      { timestampS: 1, spo2: 95, extraValues: [69, 1] },
      { timestampS: 2, spo2: null, extraValues: [70, 0] },
      { timestampS: 3, spo2: 93, extraValues: [71, 1] },
      { timestampS: 4, spo2: 94, extraValues: [null, 1] },
    ];

    const headers = resolveCsvHeaders(csvMeta, rows);
    expect(headers).toEqual({
      timestampLabel: 'timestamp_s',
      spo2Label: 'spo2',
      extraLabels: ['hr_bpm', 'qc_flag'],
    });

    const analysis = analyzeSpo2Window(rows);
    expect(analysis.validCount).toBe(4);
    expect(analysis.missingCount).toBe(1);
    expect(analysis.missingTimestampsS).toEqual([2]);
    expect(analysis.segments).toHaveLength(2);
    expect(analysis.segments[0].map((p) => p.timestampS)).toEqual([0, 1]);
    expect(analysis.segments[1].map((p) => p.timestampS)).toEqual([3, 4]);
    expect(analysis.minSpo2).toBe(93);
    expect(analysis.maxSpo2).toBe(96);
  });

  it('invokes relative simulator gateway endpoints, validates UUIDs, and maps error codes cleanly', async () => {
    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      expect(url.startsWith('/api/v1/sessions/')).toBe(true);
      expect(url).not.toContain('8091');
      expect(url).not.toContain('8090');

      if (url.endsWith('/control') && init?.method === 'POST') {
        return Promise.resolve(
          new Response(
            JSON.stringify({
              title: 'PLAYBACK_END_REACHED',
              detail: 'Cannot resume at end of recording.',
              status: 409,
              errorCode: 'PLAYBACK_END_REACHED',
            }),
            { status: 409, headers: { 'Content-Type': 'application/problem+json' } },
          ),
        );
      }

      if (init?.method === 'DELETE') {
        return Promise.resolve(new Response(null, { status: 204 }));
      }

      return Promise.resolve(
        new Response(
          JSON.stringify({
            playbackId: PLAYBACK_ID,
            sessionId: SESSION_ID,
            provenance: 'SYNTHETIC_FIXTURE',
            provenanceLabel: 'SYNTHETIC FIXTURE - NON-CLINICAL TEST DATA',
            syncContract: 'CONTRACT_A_RETROSPECTIVE',
            state: 'READY',
            positionS: 0,
            durationS: 300,
            speed: 1,
            hasAudio: true,
            hasSpo2: true,
            wav: null,
            csv: null,
            volatileInstanceNotice: 'Volatile memory slot',
            researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      );
    });

    try {
      const client = new ApiClient({
        getAccessToken: () => 'jwt.token',
        isTokenExpired: () => false,
        onUnauthorized: vi.fn(),
      });

      await expect(client.initSimulatorPlayback('not-a-uuid')).rejects.toMatchObject({
        code: 'INVALID_SESSION_ID',
      });
      await expect(client.getSimulatorPlaybackState(SESSION_ID, 'bad-playback')).rejects.toMatchObject({
        code: 'INVALID_PLAYBACK_ID',
      });

      const created = await client.initSimulatorPlayback(SESSION_ID, { speed: 1 });
      expect(created.playbackId).toBe(PLAYBACK_ID);

      await expect(
        client.controlSimulatorPlayback(SESSION_ID, PLAYBACK_ID, { action: 'resume' }),
      ).rejects.toMatchObject({
        status: 409,
        code: 'PLAYBACK_END_REACHED',
      });

      await expect(client.deleteSimulatorPlayback(SESSION_ID, PLAYBACK_ID)).resolves.toBeUndefined();

      expect(
        isPlaybackSlotGoneError(
          new ApiClientError({
            kind: 'http',
            status: 404,
            code: 'PLAYBACK_INSTANCE_EXPIRED',
            title: 'Expired',
            message: 'Expired',
            retryable: false,
          }),
        ),
      ).toBe(true);
    } finally {
      fetchSpy.mockRestore();
    }
  });
});
