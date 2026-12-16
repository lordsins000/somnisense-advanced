/**
 * Mocked Frontend Workflow & Contract Integration Suite for M1-D5
 * (Event Analysis & Synchronized Timeline Visualization).
 *
 * NOTE: All HTTP transport is mocked via `globalThis.fetch` inside jsdom.
 * Live Spring Boot (:8080) + FastAPI (:8090) runtime execution verification is
 * tracked separately from this mocked frontend workflow suite.
 */
import { StrictMode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { createMemoryRouter, RouterProvider } from 'react-router';
import type {
  PredictedEventResponse,
  PredictionRunResponse,
  QualityAssessmentResponse,
  SessionResponse,
  SomnisenseRole,
  StreamAssetResponse,
  TimelineSliceResponse,
} from '@/types/api';
import { createAppRoutes } from '@/app/routes';
import { createAppQueryClient } from '@/lib/query';

const SESSION_SYNC_ID = '11111111-1111-1111-1111-111111111111';
const SESSION_SCIDB_ID = '22222222-2222-2222-2222-222222222222';
const SESSION_UNSYNC_ID = '33333333-3333-3333-3333-333333333333';
const PATIENT_ID = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa';
const QC_ID = '44444444-4444-4444-4444-444444444444';
const RUN_COMPLETED_ID = '55555555-5555-5555-5555-555555555555';
const RUN_ABSTAINED_ID = '66666666-6666-6666-6666-666666666666';
const RUN_QUEUED_ID = '77777777-7777-7777-7777-777777777777';

function extractUrl(input: RequestInfo | URL): string {
  if (typeof input === 'string') return input;
  if (input instanceof URL) return input.toString();
  return input.url;
}

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

function makeAsset(streamKind: StreamAssetResponse['streamKind'], sessionId = SESSION_SYNC_ID): StreamAssetResponse {
  return {
    assetId: `88888888-0000-0000-0000-00000000000${streamKind.length}`,
    sessionId,
    streamKind,
    sha256Hex: 'a'.repeat(64),
    byteSize: 2048,
    sampleRateHz: streamKind === 'RAW_AUDIO_WAV' ? 4000 : 1,
    createdAt: '2026-12-07T10:00:00Z',
    idempotentReplay: false,
    checksumVerified: true,
  };
}

function makeSession(overrides: Partial<SessionResponse> = {}): SessionResponse {
  const sid = overrides.sessionId ?? SESSION_SYNC_ID;
  return {
    sessionId: sid,
    patientId: PATIENT_ID,
    patientPseudonym: 'ADV_SIM_0100',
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
    streams: [
      makeAsset('RAW_AUDIO_WAV', sid),
      makeAsset('SPO2_1HZ_CSV', sid),
      makeAsset('HR_1HZ_CSV', sid),
      makeAsset('ANNOTATIONS_JSON', sid),
    ],
    ...overrides,
  };
}

function makeQc(sessionId = SESSION_SYNC_ID): QualityAssessmentResponse {
  return {
    qcId: QC_ID,
    sessionId,
    provenance: 'SYNTHETIC_FIXTURE',
    provenanceLabel: 'SYNTHETIC FIXTURE - NON-CLINICAL TEST DATA',
    syncContract: 'CONTRACT_A_RETROSPECTIVE',
    qcSchemaVersion: 'phase6b_qc_24_v1',
    validAudioPct: 92.0,
    validSpo2Pct: 96.5,
    clippedMaskedPct: 8.0,
    featureQuantiles: {},
    assessedAt: '2026-12-07T10:05:30Z',
    researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
  };
}

function makeRun(overrides: Partial<PredictionRunResponse> = {}): PredictionRunResponse {
  return {
    runId: RUN_COMPLETED_ID,
    sessionId: SESSION_SYNC_ID,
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
    abstainPct: 4.0,
    audioActivePct: 88.0,
    spo2ActivePct: 96.0,
    meanGatePhys: 1.32,
    meanGateAudio: 0.91,
    maxGateAudioObserved: 1.75,
    eventRatePerValidHour: 5.5,
    errorCode: null,
    createdAt: '2026-12-07T10:06:00Z',
    completedAt: '2026-12-07T10:06:15Z',
    researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
    ...overrides,
  };
}

function makeEvent(overrides: Partial<PredictedEventResponse> = {}): PredictedEventResponse {
  return {
    intervalId: '99999999-1111-1111-1111-111111111111',
    runId: RUN_COMPLETED_ID,
    onsetRelS: 120.0,
    offsetRelS: 142.0,
    durationS: 22.0,
    peakProb: 0.871,
    meanProb: 0.742,
    usedAudioBranch: true,
    ...overrides,
  };
}

function makeSlice(overrides: Partial<TimelineSliceResponse> = {}): TimelineSliceResponse {
  return {
    runId: RUN_COMPLETED_ID,
    sessionId: SESSION_SYNC_ID,
    provenance: 'SYNTHETIC_FIXTURE',
    provenanceLabel: 'SYNTHETIC FIXTURE - NON-CLINICAL TEST DATA',
    modelTag: 'p6b_multimodal_v1',
    bundleSha256: 'b'.repeat(64),
    qualityAssessmentId: QC_ID,
    syncContractUsed: 'CONTRACT_A_RETROSPECTIVE',
    outputNpzSha256: 'd'.repeat(64),
    nPoints: 5,
    startS: 0,
    endS: 3600,
    downsampleFactor: 6,
    tRelS: [0, 60, 120, 180, 240],
    spo21hz: [97.0, 96.0, null, 93.0, 96.5],
    prob1hz: [0.1, 0.2, null, 0.84, 0.22],
    abstainMask: [false, false, true, false, false],
    gatePhys: [1.2, 1.3, 0.0, 1.6, 1.1],
    gateAudio: [0.7, 0.8, 0.0, 1.75, 0.5],
    physMaskEffective: [true, true, false, true, true],
    audioMaskEffective: [true, true, false, true, false],
    researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
    ...overrides,
  };
}

function renderAuthenticatedApp(options: {
  initialRoute: string;
  subject?: string;
  roles?: readonly SomnisenseRole[];
}) {
  const queryClient = createAppQueryClient();
  const routes = createAppRoutes({
    queryClient,
    authAdapterOverride: {
      mode: 'local-dev',
      label: 'Local Dev Auth',
      signIn: () =>
        Promise.resolve({
          accessToken: 'mock-jwt',
          expiresAtMs: Date.now() + 3_600_000,
          session: {
            sessionId: 'sess-m1d5',
            subject: options.subject ?? 'researcher.alpha',
            roles: options.roles ?? ['researcher_analyst'],
            issuer: 'somnisense-local-dev',
            issuedAtIso: '2026-12-07T10:00:00Z',
            expiresAtIso: '2026-12-07T11:00:00Z',
            authMode: 'local-dev',
          },
        }),
      signOut: () => {},
    },
  });
  const router = createMemoryRouter(routes, { initialEntries: [options.initialRoute] });
  const utils = render(
    <StrictMode>
      <RouterProvider router={router} />
    </StrictMode>,
  );
  return { ...utils, router, queryClient };
}

async function authenticateViaDialog(user: ReturnType<typeof userEvent.setup>) {
  await user.click(screen.getByRole('button', { name: 'Open Sign-In' }));
  const dialog = await screen.findByRole('dialog');
  await user.click(within(dialog).getByRole('button', { name: 'Mint Local Token' }));
}

afterEach(() => {
  vi.restoreAllMocks();
});

describe('M1-D5 Lazy Route Loading, RBAC & Cross-Links', () => {
  it('resolves lazy /event-analysis route cleanly, respects read-only clinician access without exposing simulator links, and denies ml_operator', async () => {
    const user = userEvent.setup();
    vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = extractUrl(input);
      if (url === '/api/v1/sessions') return Promise.resolve(jsonResponse([makeSession()]));
      if (url === `/api/v1/sessions/${SESSION_SYNC_ID}`) return Promise.resolve(jsonResponse(makeSession()));
      if (url === `/api/v1/sessions/${SESSION_SYNC_ID}/quality`) return Promise.resolve(jsonResponse([makeQc()]));
      if (url === `/api/v1/sessions/${SESSION_SYNC_ID}/runs`) return Promise.resolve(jsonResponse([makeRun()]));
      if (url.endsWith('/events')) return Promise.resolve(jsonResponse([makeEvent()]));
      if (url.includes('/timeline')) return Promise.resolve(jsonResponse(makeSlice()));
      return Promise.resolve(jsonResponse({}, 404));
    });

    // 1. clinician_reviewer can inspect Event Analysis & timeline, but does NOT receive broken Simulator link
    const first = renderAuthenticatedApp({
      initialRoute: `/event-analysis?sessionId=${SESSION_SYNC_ID}&runId=${RUN_COMPLETED_ID}`,
      subject: 'clinician.beta',
      roles: ['clinician_reviewer'],
    });
    await authenticateViaDialog(user);

    expect(
      await screen.findByRole('heading', { level: 1, name: 'Event Analysis & Synchronized Timeline' }, { timeout: 5000 }),
    ).toBeInTheDocument();
    expect(await screen.findByText('120.0')).toBeInTheDocument();
    expect(screen.queryByRole('link', { name: /Open in Simulator/ })).not.toBeInTheDocument();
    first.unmount();

    // 2. ml_operator is denied
    const second = renderAuthenticatedApp({
      initialRoute: '/event-analysis',
      subject: 'operator.ml',
      roles: ['ml_operator'],
    });
    await authenticateViaDialog(user);
    expect(
      await screen.findByRole('heading', { level: 1, name: 'Role Access Restricted' }),
    ).toBeInTheDocument();
    second.unmount();
  });

  it('adds Event Analysis cross-link on finalized RecordingDetailPage and InferenceRunsPage', async () => {
    const user = userEvent.setup();
    vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = extractUrl(input);
      if (url === '/api/v1/sessions') return Promise.resolve(jsonResponse([makeSession()]));
      if (url === '/api/v1/models') return Promise.resolve(jsonResponse([]));
      if (url === `/api/v1/sessions/${SESSION_SYNC_ID}`) return Promise.resolve(jsonResponse(makeSession()));
      if (url === `/api/v1/sessions/${SESSION_SYNC_ID}/quality`) return Promise.resolve(jsonResponse([makeQc()]));
      if (url === `/api/v1/sessions/${SESSION_SYNC_ID}/runs`) return Promise.resolve(jsonResponse([makeRun()]));
      if (url.endsWith('/events')) return Promise.resolve(jsonResponse([makeEvent()]));
      return Promise.resolve(jsonResponse({}, 404));
    });

    const first = renderAuthenticatedApp({ initialRoute: `/recordings/${SESSION_SYNC_ID}` });
    await authenticateViaDialog(user);

    await screen.findByText('ADV_SIM_0100');
    const main = within(screen.getByRole('main'));
    expect(main.getByRole('link', { name: 'Event Analysis' })).toHaveAttribute(
      'href',
      `/event-analysis?sessionId=${SESSION_SYNC_ID}`,
    );
    first.unmount();

    const second = renderAuthenticatedApp({
      initialRoute: `/inference-runs?sessionId=${SESSION_SYNC_ID}&runId=${RUN_COMPLETED_ID}`,
    });
    await authenticateViaDialog(user);
    expect(await screen.findByRole('link', { name: 'Open Event Analysis Timeline' })).toHaveAttribute(
      'href',
      `/event-analysis?sessionId=${SESSION_SYNC_ID}&runId=${RUN_COMPLETED_ID}`,
    );
    second.unmount();
  });
});

describe('M1-D5 Synchronized Timeline, Navigation, Decimation & Scientific Honesty', () => {
  it('renders synchronized multi-track SVG, preserves null gaps, distinguishes unexposed HR/Annotations/audio-waveform, zooms to 1 Hz on Jump to Event, and updates cursor readout without calling simulator endpoints', async () => {
    const user = userEvent.setup();
    const seenUrls: string[] = [];
    const ev1 = makeEvent();
    const ev2 = makeEvent({
      intervalId: '99999999-2222-2222-2222-222222222222',
      onsetRelS: 600.0,
      offsetRelS: 618.0,
      durationS: 18.0,
      peakProb: 0.72,
      meanProb: 0.64,
      usedAudioBranch: false,
    });

    vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = extractUrl(input);
      seenUrls.push(url);
      expect(url).not.toMatch(/8090|8091|\/simulator/);

      if (url === '/api/v1/sessions') return Promise.resolve(jsonResponse([makeSession()]));
      if (url === `/api/v1/sessions/${SESSION_SYNC_ID}`) return Promise.resolve(jsonResponse(makeSession()));
      if (url === `/api/v1/sessions/${SESSION_SYNC_ID}/quality`) return Promise.resolve(jsonResponse([makeQc()]));
      if (url === `/api/v1/sessions/${SESSION_SYNC_ID}/runs`) return Promise.resolve(jsonResponse([makeRun()]));
      if (url.endsWith('/events')) return Promise.resolve(jsonResponse([ev1, ev2]));
      if (url.includes('/timeline')) {
        const parsed = new URL(url, 'http://localhost');
        const startS = Number(parsed.searchParams.get('startS') ?? '0');
        const endS = Number(parsed.searchParams.get('endS') ?? '3600');
        const df = Number(parsed.searchParams.get('downsampleFactor') ?? '1');
        return Promise.resolve(
          jsonResponse(
            makeSlice({
              startS,
              endS,
              downsampleFactor: df,
              nPoints: 4,
              tRelS: [startS, startS + df, startS + df * 2, startS + df * 3],
              spo21hz: [97.0, null, 93.0, 96.0],
              prob1hz: [0.2, null, 0.85, 0.3],
              abstainMask: [false, true, false, false],
              gatePhys: [1.1, 0.0, 1.5, 1.2],
              gateAudio: [0.9, 0.0, 1.7, 0.8],
              physMaskEffective: [true, false, true, true],
              audioMaskEffective: [true, false, true, true],
            }),
          ),
        );
      }
      return Promise.resolve(jsonResponse({}, 404));
    });

    renderAuthenticatedApp({
      initialRoute: `/event-analysis?sessionId=${SESSION_SYNC_ID}&runId=${RUN_COMPLETED_ID}`,
    });
    await authenticateViaDialog(user);

    // 1. Overview slice requested at stride downsampleFactor = 6 for 3600s
    expect(await screen.findByText('Overview · 1 sample / 6s')).toBeInTheDocument();
    expect(screen.getByText(/Display representation:/)).toBeInTheDocument();

    // 2. Unexposed / unavailable modality disclosures (no fabricated waveform/HR/annotations)
    expect(screen.getByText(/Raw PCM16 waveform belongs exclusively to the Virtual Simulator/)).toBeInTheDocument();
    expect(screen.getByText(/HR is never derived from SpO2/)).toBeInTheDocument();
    expect(screen.getByText(/AI intervals are never labeled as human annotations/)).toBeInTheDocument();

    // 3. Manual simulator link present for owning researcher (no auto simulator calls)
    expect(screen.getByRole('link', { name: /Open in Simulator \(Manual Seek: 120\.0 s\)/ })).toHaveAttribute(
      'href',
      `/simulator?sessionId=${SESSION_SYNC_ID}`,
    );

    // 4. Select second event and click Jump to Event -> switches to 1 Hz native resolution slice centered around 600-618s
    const inspectButtons = screen.getAllByRole('button', { name: 'Inspect' });
    await user.click(inspectButtons[0]);
    expect(screen.getByText(ev2.intervalId)).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Jump to Event' }));
    expect(await screen.findByText('1 Hz Native Resolution')).toBeInTheDocument();
    expect(seenUrls.some((u) => u.includes('downsampleFactor=1') && u.includes('startS=549'))).toBe(
      true,
    );

    // 5. Pointer telemetry readout updates on SVG interaction without crashing when rect.width=0 fallback or mocked rect
    const svg = screen.getByRole('group', { name: /Multi-track timeline/ });
    vi.spyOn(svg, 'getBoundingClientRect').mockReturnValue({
      left: 0,
      top: 0,
      right: 840,
      bottom: 430,
      width: 840,
      height: 430,
      x: 0,
      y: 0,
      toJSON: () => ({}),
    });
    fireEvent.mouseMove(svg, { clientX: 600, clientY: 120 });
    expect(await screen.findByText(/GatePhys=/)).toBeInTheDocument();

    // 6. Pan & Reset controls return cleanly to Overview
    await user.click(screen.getByRole('button', { name: 'Pan Right' }));
    await user.click(screen.getByRole('button', { name: 'Reset' }));
    expect(await screen.findByText('Overview · 1 sample / 6s')).toBeInTheDocument();
    expect(seenUrls.every((u) => !u.includes('/simulator/'))).toBe(true);
  });

  it('strictly blocks cross-modal synchronized timeline for SCIENCEDB_19070 and UNSYNCHRONIZED sessions', async () => {
    const user = userEvent.setup();
    let timelineCalls = 0;

    vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = extractUrl(input);
      if (url.includes('/timeline')) {
        timelineCalls += 1;
      }
      if (url === '/api/v1/sessions') {
        return Promise.resolve(
          jsonResponse([
            makeSession({
              sessionId: SESSION_SCIDB_ID,
              cohortOrigin: 'SCIENCEDB_19070',
              syncContract: 'CONTRACT_A_RETROSPECTIVE',
            }),
            makeSession({
              sessionId: SESSION_UNSYNC_ID,
              cohortOrigin: 'APSAA_V2',
              syncContract: 'UNSYNCHRONIZED',
            }),
          ]),
        );
      }
      if (url === `/api/v1/sessions/${SESSION_SCIDB_ID}`) {
        return Promise.resolve(
          jsonResponse(
            makeSession({
              sessionId: SESSION_SCIDB_ID,
              cohortOrigin: 'SCIENCEDB_19070',
              syncContract: 'CONTRACT_A_RETROSPECTIVE',
            }),
          ),
        );
      }
      if (url === `/api/v1/sessions/${SESSION_UNSYNC_ID}`) {
        return Promise.resolve(
          jsonResponse(
            makeSession({
              sessionId: SESSION_UNSYNC_ID,
              cohortOrigin: 'APSAA_V2',
              syncContract: 'UNSYNCHRONIZED',
            }),
          ),
        );
      }
      if (url.endsWith('/quality')) return Promise.resolve(jsonResponse([makeQc()]));
      if (url.endsWith('/runs')) {
        const sid = url.includes(SESSION_SCIDB_ID) ? SESSION_SCIDB_ID : SESSION_UNSYNC_ID;
        return Promise.resolve(
          jsonResponse([
            makeRun({
              sessionId: sid,
              syncContractUsed: sid === SESSION_SCIDB_ID ? 'CONTRACT_A_RETROSPECTIVE' : 'UNSYNCHRONIZED',
            }),
          ]),
        );
      }
      if (url.endsWith('/events')) return Promise.resolve(jsonResponse([makeEvent()]));
      return Promise.resolve(jsonResponse({}, 404));
    });

    // 1. SCIENCEDB_19070 must NOT call /timeline even under CONTRACT_A_RETROSPECTIVE
    renderAuthenticatedApp({
      initialRoute: `/event-analysis?sessionId=${SESSION_SCIDB_ID}`,
    });
    await authenticateViaDialog(user);

    expect(
      await screen.findByText('Cross-Modal Synchronization Not Verified — Displaying Event Intervals Only'),
    ).toBeInTheDocument();
    expect(screen.getAllByText(/0\/50 nights/).length).toBeGreaterThanOrEqual(1);
    expect(await screen.findByText('120.0')).toBeInTheDocument();
    expect(timelineCalls).toBe(0);

    // 2. Switch to UNSYNCHRONIZED APSAA -> still never calls /timeline
    const picker = screen.getByLabelText('Recording Session');
    await user.selectOptions(picker, SESSION_UNSYNC_ID);
    expect(
      await screen.findByText(/Synchronization unverified: session contract is UNSYNCHRONIZED/),
    ).toBeInTheDocument();
    expect(timelineCalls).toBe(0);
  });
});

describe('M1-D5 Abstention, Ineligible Runs, 501/500 Error Isolation & Bounded Large Collections', () => {
  it('handles ABSTAINED_FULL, UNCALIBRATED_RAW, and refuses /events or /timeline calls on QUEUED runs', async () => {
    const user = userEvent.setup();
    let eventCallsOnQueued = 0;
    let timelineCallsOnQueued = 0;

    vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = extractUrl(input);
      if (url === '/api/v1/sessions') return Promise.resolve(jsonResponse([makeSession()]));
      if (url === `/api/v1/sessions/${SESSION_SYNC_ID}`) return Promise.resolve(jsonResponse(makeSession()));
      if (url === `/api/v1/sessions/${SESSION_SYNC_ID}/quality`) return Promise.resolve(jsonResponse([makeQc()]));
      if (url === `/api/v1/sessions/${SESSION_SYNC_ID}/runs`) {
        return Promise.resolve(
          jsonResponse([
            makeRun({
              runId: RUN_ABSTAINED_ID,
              jobStatus: 'ABSTAINED_FULL',
              calibrationStatus: 'UNCALIBRATED_RAW',
              eventRatePerValidHour: 0.0,
              abstainPct: 100.0,
              calibratorSha256: null,
            }),
            makeRun({
              runId: RUN_QUEUED_ID,
              jobStatus: 'QUEUED',
              completedAt: null,
              eventRatePerValidHour: null,
            }),
          ]),
        );
      }
      if (url.includes(RUN_QUEUED_ID)) {
        if (url.endsWith('/events')) eventCallsOnQueued += 1;
        if (url.includes('/timeline')) timelineCallsOnQueued += 1;
      }
      if (url.endsWith(`${RUN_ABSTAINED_ID}/events`)) return Promise.resolve(jsonResponse([]));
      if (url.includes(`${RUN_ABSTAINED_ID}/timeline`)) {
        return Promise.resolve(
          jsonResponse(
            makeSlice({
              runId: RUN_ABSTAINED_ID,
              prob1hz: [null, null, null, null, null],
              abstainMask: [true, true, true, true, true],
            }),
          ),
        );
      }
      return Promise.resolve(jsonResponse({}, 404));
    });

    renderAuthenticatedApp({
      initialRoute: `/event-analysis?sessionId=${SESSION_SYNC_ID}&runId=${RUN_ABSTAINED_ID}`,
    });
    await authenticateViaDialog(user);

    expect(
      await screen.findByText(/Full Timeline Abstention \(ABSTAINED_FULL — Zero Intervals Reconstructed\)/),
    ).toBeInTheDocument();
    expect(screen.getByText('N/A — Full Abstention')).toBeInTheDocument();
    expect(screen.getByText(/NOT a negative or clinically normal recording/)).toBeInTheDocument();
    expect(screen.getByText(/Uncalibrated Raw Score \[0–1\] & Abstention/)).toBeInTheDocument();

    // Switch to QUEUED run -> refuses /events & /timeline requests and shows awaiting empty state
    await user.click(screen.getByRole('button', { name: new RegExp(RUN_QUEUED_ID.slice(0, 8)) }));
    expect(await screen.findByText('Run Not Eligible for Event Retrieval')).toBeInTheDocument();
    expect(screen.getByText(/Timeline Awaiting Completion \(QUEUED\)/)).toBeInTheDocument();
    expect(eventCallsOnQueued).toBe(0);
    expect(timelineCallsOnQueued).toBe(0);
  });

  it('keeps /events interactive when /timeline returns 501 INFERENCE_SERVICE_M1B_PENDING, flags 500 STORAGE_CHECKSUM_MISMATCH, bounds 320-event DOM rendering, and leaves storage clean on Sign Out', async () => {
    const user = userEvent.setup();
    window.localStorage.clear();
    window.sessionStorage.clear();
    let timelineErrorCode: '501' | 'checksum' = '501';

    const manyEvents: PredictedEventResponse[] = Array.from({ length: 320 }, (_, i) => ({
      intervalId: `99999999-0000-0000-0000-${String(i).padStart(12, '0')}`,
      runId: RUN_COMPLETED_ID,
      onsetRelS: i * 10,
      offsetRelS: i * 10 + 8,
      durationS: 8,
      peakProb: 0.75,
      meanProb: 0.68,
      usedAudioBranch: i % 2 === 0,
    }));

    vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = extractUrl(input);
      if (url === '/api/v1/sessions') return Promise.resolve(jsonResponse([makeSession()]));
      if (url === `/api/v1/sessions/${SESSION_SYNC_ID}`) return Promise.resolve(jsonResponse(makeSession()));
      if (url === `/api/v1/sessions/${SESSION_SYNC_ID}/quality`) return Promise.resolve(jsonResponse([makeQc()]));
      if (url === `/api/v1/sessions/${SESSION_SYNC_ID}/runs`) return Promise.resolve(jsonResponse([makeRun()]));
      if (url.endsWith('/events')) return Promise.resolve(jsonResponse(manyEvents));
      if (url.includes('/timeline')) {
        if (timelineErrorCode === '501') {
          return Promise.resolve(
            jsonResponse(
              {
                title: 'Inference Disabled',
                detail: 'Runtime disabled',
                status: 501,
                errorCode: 'INFERENCE_SERVICE_M1B_PENDING',
              },
              501,
            ),
          );
        }
        return Promise.resolve(
          jsonResponse(
            {
              title: 'Integrity Error',
              detail: 'Artifact tamper detected',
              status: 500,
              errorCode: 'STORAGE_CHECKSUM_MISMATCH',
            },
            500,
          ),
        );
      }
      return Promise.resolve(jsonResponse({}, 404));
    });

    const { queryClient } = renderAuthenticatedApp({
      initialRoute: `/event-analysis?sessionId=${SESSION_SYNC_ID}&runId=${RUN_COMPLETED_ID}`,
    });
    await authenticateViaDialog(user);

    // 1. 501 shows non-fatal disabled banner AND events stay paginated/interactive (50 per page, SVG <= 250)
    expect(
      await screen.findByText('1 Hz Timeline Slice Endpoint Unavailable on Backend Runtime'),
    ).toBeInTheDocument();
    expect(screen.getByText('INFERENCE_SERVICE_M1B_PENDING')).toBeInTheDocument();
    expect(screen.getByText('Showing 1–50 of 320')).toBeInTheDocument();
    expect(screen.getAllByRole('button', { name: /^(Inspect|Selected)$/ })).toHaveLength(50);

    const svg = screen.getByRole('group', { name: /Event-only timeline/ });
    expect(within(svg).getAllByRole('button').length).toBeLessThanOrEqual(250);
    expect(screen.queryByRole('button', { name: 'Jump to Event' })).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Next 50' }));
    expect(screen.getByText('Showing 51–100 of 320')).toBeInTheDocument();

    // 2. Checksum mismatch explicitly caught on 500 STORAGE_CHECKSUM_MISMATCH
    timelineErrorCode = 'checksum';
    await queryClient.invalidateQueries();
    expect(
      await screen.findByText('Timeline Artifact Integrity Verification Failed'),
    ).toBeInTheDocument();
    expect(screen.getByText('STORAGE_CHECKSUM_MISMATCH')).toBeInTheDocument();

    // 3. Sign Out purges cache & keeps Web Storage untouched
    await user.click(screen.getByRole('button', { name: 'Sign Out' }));
    await waitFor(() => {
      expect(screen.getByRole('heading', { level: 1, name: 'Authentication Required' })).toBeInTheDocument();
    });
    expect(queryClient.getQueryCache().getAll()).toHaveLength(0);
    expect(window.localStorage.length).toBe(0);
    expect(window.sessionStorage.length).toBe(0);
  });
});
