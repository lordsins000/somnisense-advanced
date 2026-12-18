import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import axe from 'axe-core';
import { createMemoryRouter, RouterProvider } from 'react-router';
import type {
  ModelVersionResponse,
  PlaybackStateResponse,
  PlaybackWindowResponse,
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

const SESSION_ID = '11111111-1111-1111-1111-111111111111';
const SESSION_UNFINALIZED_ID = '22222222-2222-2222-2222-222222222222';
const PATIENT_ID = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa';
const PLAYBACK_ID = '33333333-3333-3333-3333-333333333333';
const QC_ID = '44444444-4444-4444-4444-444444444444';
const RUN_ID = '55555555-5555-5555-5555-555555555555';

function makeUnsignedJwt(sub: string, roles: readonly SomnisenseRole[]): string {
  const encode = (obj: unknown) =>
    globalThis
      .btoa(JSON.stringify(obj))
      .replace(/=+$/, '')
      .replace(/\+/g, '-')
      .replace(/\//g, '_');
  const nowSec = Math.floor(Date.now() / 1000);
  return `${encode({ alg: 'none', typ: 'JWT' })}.${encode({
    sub,
    roles,
    iat: nowSec,
    exp: nowSec + 3600,
  })}.sig`;
}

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

function makeAsset(streamKind: StreamAssetResponse['streamKind'], sessionId = SESSION_ID): StreamAssetResponse {
  return {
    assetId: `77777777-0000-0000-0000-00000000000${streamKind.length}`,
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
  const sid = overrides.sessionId ?? SESSION_ID;
  return {
    sessionId: sid,
    patientId: PATIENT_ID,
    patientPseudonym: 'ADV_SIM_0200',
    cohortOrigin: 'SYNTHETIC_SIM',
    ownerSubject: 'researcher.alpha',
    lifecycleStatus: 'READY',
    syncContract: 'CONTRACT_A_RETROSPECTIVE',
    syncSlope: 1.0,
    syncInterceptS: 0.0,
    durationSeconds: 600,
    ingestedAt: '2026-12-07T10:00:00Z',
    finalizedAt: '2026-12-07T10:05:00Z',
    researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
    streams: [makeAsset('RAW_AUDIO_WAV', sid), makeAsset('SPO2_1HZ_CSV', sid)],
    ...overrides,
  };
}

function makePlaybackState(): PlaybackStateResponse {
  return {
    playbackId: PLAYBACK_ID,
    sessionId: SESSION_ID,
    provenance: 'SYNTHETIC_FIXTURE',
    provenanceLabel: 'SYNTHETIC FIXTURE - NON-CLINICAL TEST DATA',
    syncContract: 'CONTRACT_A_RETROSPECTIVE',
    state: 'READY',
    positionS: 10,
    durationS: 600,
    speed: 1,
    hasAudio: true,
    hasSpo2: true,
    wav: {
      sampleRateHz: 4000,
      channels: 1,
      bitsPerSample: 16,
      frameCount: 2_400_000,
      durationS: 600,
      sha256Hex: 'w'.repeat(64),
    },
    csv: {
      columnNames: ['timestamp_s', 'spo2'],
      columnCount: 2,
      rowCount: 600,
      validSpo2Count: 590,
      missingSpo2Count: 10,
      firstTimestampS: 0,
      lastTimestampS: 599,
      sha256Hex: 'c'.repeat(64),
    },
    volatileInstanceNotice: 'Temporary simulator slot; recording stays immutable.',
    researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
  };
}

function makePlaybackWindow(): PlaybackWindowResponse {
  return {
    playbackId: PLAYBACK_ID,
    sessionId: SESSION_ID,
    provenanceLabel: 'SYNTHETIC FIXTURE - NON-CLINICAL TEST DATA',
    positionS: 10,
    state: 'READY',
    audio: {
      startS: 0,
      endS: 30,
      startFrame: 0,
      frameCount: 4,
      sampleRateHz: 4000,
      channels: 1,
      sourceSha256: 'w'.repeat(64),
      pcm16Base64: globalThis.btoa('\x00\x01\x00\xff\x00\x02\x00\xfe'),
    },
    spo2: {
      startS: 0,
      endS: 30,
      sourceSha256: 'c'.repeat(64),
      rows: [
        { timestampS: 0, spo2: 97, extraValues: [] },
        { timestampS: 10, spo2: null, extraValues: [] },
        { timestampS: 20, spo2: 95, extraValues: [] },
      ],
    },
    researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
  };
}

function makeQc(): QualityAssessmentResponse {
  return {
    qcId: QC_ID,
    sessionId: SESSION_ID,
    provenance: 'SYNTHETIC_FIXTURE',
    provenanceLabel: 'SYNTHETIC FIXTURE - NON-CLINICAL TEST DATA',
    syncContract: 'CONTRACT_A_RETROSPECTIVE',
    qcSchemaVersion: 'phase6b_qc_24_v1',
    validAudioPct: 91.5,
    validSpo2Pct: 97.0,
    clippedMaskedPct: 8.5,
    featureQuantiles: {
      snr_db: { support_s: 550, p0: 2.1, p50: 14.5, p95: 22.0, p99: 24.0, p100: 25.0 },
    },
    assessedAt: '2026-12-07T10:06:00Z',
    researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
  };
}

function makeModel(): ModelVersionResponse {
  return {
    modelVersionId: '66666666-6666-6666-6666-666666666666',
    modelTag: 'p6b_multimodal_v1',
    architecture: 'CNN-BiGRU-GatedFusion',
    calibrationKind: 'platt',
    bundleSha256: 'b'.repeat(64),
    calibratorSha256: 'c'.repeat(64),
    activeForResearch: true,
    createdAt: '2026-12-01T00:00:00Z',
  };
}

function makeRun(): PredictionRunResponse {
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
    audioActivePct: 89.0,
    spo2ActivePct: 97.0,
    meanGatePhys: 1.28,
    meanGateAudio: 0.86,
    maxGateAudioObserved: 1.61,
    eventRatePerValidHour: 4.5,
    errorCode: null,
    createdAt: '2026-12-07T10:07:00Z',
    completedAt: '2026-12-07T10:07:20Z',
    researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
  };
}

function makeEvent(): PredictedEventResponse {
  return {
    intervalId: '99999999-1111-1111-1111-111111111111',
    runId: RUN_ID,
    onsetRelS: 100,
    offsetRelS: 120,
    durationS: 20,
    peakProb: 0.85,
    meanProb: 0.72,
    usedAudioBranch: true,
  };
}

function makeTimelineSlice(): TimelineSliceResponse {
  return {
    runId: RUN_ID,
    sessionId: SESSION_ID,
    provenance: 'SYNTHETIC_FIXTURE',
    provenanceLabel: 'SYNTHETIC FIXTURE - NON-CLINICAL TEST DATA',
    modelTag: 'p6b_multimodal_v1',
    bundleSha256: 'b'.repeat(64),
    qualityAssessmentId: QC_ID,
    syncContractUsed: 'CONTRACT_A_RETROSPECTIVE',
    outputNpzSha256: 'd'.repeat(64),
    nPoints: 4,
    startS: 0,
    endS: 600,
    downsampleFactor: 2,
    tRelS: [0, 100, 200, 300],
    spo21hz: [97, null, 93, 96],
    prob1hz: [0.1, null, 0.82, 0.2],
    abstainMask: [false, true, false, false],
    gatePhys: [1.1, 0, 1.5, 1.2],
    gateAudio: [0.6, 0, 1.4, 0.7],
    physMaskEffective: [true, false, true, true],
    audioMaskEffective: [true, false, true, true],
    researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
  };
}

/**
 * Structural WCAG 2.0/2.1/2.2 A+AA audit in jsdom.
 * Color contrast is disabled in jsdom (no CSS layout engine) and checked in E5 live Chromium.
 */
async function expectZeroAxeViolations(target: Element): Promise<void> {
  const results = await axe.run(target, {
    runOnly: {
      type: 'tag',
      values: ['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa'],
    },
    rules: {
      'color-contrast': { enabled: false },
    },
  });

  if (results.violations.length > 0) {
    const formatted = results.violations
      .map(
        (v) =>
          `${v.id} (${v.impact ?? 'unknown'}): ${v.help} -> ${v.nodes.map((n) => n.target.join(' ')).join('; ')}`,
      )
      .join('\n');
    throw new Error(`Expected 0 axe violations, found:\n${formatted}`);
  }
}

async function signInAsResearcher(user: ReturnType<typeof userEvent.setup>, path = '/admin/login') {
  const queryClient = createAppQueryClient();
  const routes = createAppRoutes({
    queryClient,
    initialAuthMode: 'local-dev',
  });
  const router = createMemoryRouter(routes, { initialEntries: [path] });
  const renderResult = render(<RouterProvider router={router} />);

  await user.click(screen.getByRole('button', { name: /Sign In|Continue to sign in/ }));
  const dialog = await screen.findByRole('dialog');
  const subjectInput = within(dialog).getByLabelText(/Actor Subject/);
  await user.clear(subjectInput);
  await user.type(subjectInput, 'researcher.alpha');
  await user.click(within(dialog).getByRole('button', { name: 'Mint Local Token' }));
  await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

  return { router, ...renderResult };
}

describe('M1-E automated axe-core WCAG 2.2 AA & form accessibility checks', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('passes axe-core on Overview, PlannedModulePage, NotFoundPage, and LocalDevAuthDialog validation state', async () => {
    const user = userEvent.setup();
    const router = createMemoryRouter(createAppRoutes({ initialAuthMode: 'local-dev' }), {
      initialEntries: ['/'],
    });
    const { container, unmount } = render(<RouterProvider router={router} />);

    expect(screen.getByRole('heading', { level: 1, name: 'Welcome. Choose your portal.' })).toBeInTheDocument();
    await expectZeroAxeViolations(container);

    // Open the staff portal and verify aria-invalid + aria-describedby validation linkage.
    await user.click(screen.getByRole('link', { name: 'Continue to staff sign in' }));
    await user.click(screen.getByRole('button', { name: 'Continue to sign in' }));
    const dialog = await screen.findByRole('dialog');
    const subjectInput = within(dialog).getByLabelText(/Actor Subject/);
    await user.clear(subjectInput);
    await user.click(within(dialog).getByRole('button', { name: 'Mint Local Token' }));

    expect(subjectInput).toHaveAttribute('aria-invalid', 'true');
    expect(subjectInput).toHaveAttribute('aria-describedby', 'dev-auth-validation-error');
    const errAlert = document.getElementById('dev-auth-validation-error');
    expect(errAlert).toHaveTextContent('Subject identifier is required.');
    await expectZeroAxeViolations(dialog);

    await user.keyboard('{Escape}');
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

    // Protected Research route prompt (Authentication Required)
    await router.navigate('/research');
    await waitFor(() => expect(screen.getByRole('heading', { level: 1, name: 'Authentication Required' })).toBeInTheDocument());
    await expectZeroAxeViolations(container);

    // NotFoundPage (unmount prior shell instance to avoid duplicate #main-content landmarks)
    unmount();
    const notFoundRouter = createMemoryRouter(createAppRoutes(), { initialEntries: ['/unknown-e2-route'] });
    const notFoundView = render(<RouterProvider router={notFoundRouter} />);
    expect(screen.getByRole('heading', { level: 1, name: 'Route Not Found' })).toBeInTheDocument();
    await expectZeroAxeViolations(notFoundView.container);
  });

  it('passes axe-core and aria-describedby validation checks across Recordings, CreateSessionDialog, and RecordingDetail', async () => {
    const sessions = [
      makeSession({
        sessionId: SESSION_UNFINALIZED_ID,
        lifecycleStatus: 'CREATED',
        finalizedAt: null,
        streams: [],
      }),
    ];
    vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = extractUrl(input);
      if (url === '/dev-auth/token') {
        return Promise.resolve(
          jsonResponse({
            accessToken: makeUnsignedJwt('researcher.alpha', ['researcher_analyst']),
            tokenType: 'Bearer',
            expiresInSeconds: 3600,
          }),
        );
      }
      if (url === '/api/v1/sessions') {
        return Promise.resolve(jsonResponse(sessions));
      }
      if (url === `/api/v1/sessions/${SESSION_UNFINALIZED_ID}`) {
        return Promise.resolve(jsonResponse(sessions[0]));
      }
      return Promise.resolve(jsonResponse({}, 404));
    });

    const user = userEvent.setup();
    const { container } = await signInAsResearcher(user, '/recordings');

    expect(await screen.findByRole('heading', { level: 1, name: 'Recordings' })).toBeInTheDocument();
    await expectZeroAxeViolations(container);

    // Trigger CreateSessionDialog validation and assert aria-describedby linkage
    await user.click(screen.getByRole('button', { name: 'New Session' }));
    const createDialog = await screen.findByRole('dialog');
    await user.click(within(createDialog).getByRole('button', { name: 'Create Session' }));

    const pseudoInput = within(createDialog).getByLabelText(/Research Pseudonym/);
    const durInput = within(createDialog).getByLabelText(/Duration \(seconds\)/);
    expect(pseudoInput).toHaveAttribute('aria-invalid', 'true');
    expect(pseudoInput).toHaveAttribute('aria-describedby', 'session-pseudonym-error');
    expect(document.getElementById('session-pseudonym-error')).toBeInTheDocument();
    expect(durInput).toHaveAttribute('aria-invalid', 'true');
    expect(durInput).toHaveAttribute('aria-describedby', 'session-duration-error');
    expect(document.getElementById('session-duration-error')).toBeInTheDocument();
    await expectZeroAxeViolations(createDialog);

    await user.keyboard('{Escape}');
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

    // Open unfinalized RecordingDetailPage and verify preflight error aria-describedby
    await user.click(screen.getByRole('link', { name: /Inspect Session/ }));
    expect(
      await screen.findByRole('heading', { level: 2, name: 'Session Metadata & Alignment' }, { timeout: 4000 }),
    ).toBeInTheDocument();

    const csvInput = screen.getByLabelText('Select SPO2_1HZ_CSV file');
    const badFile = new File(['bad'], 'not_a_csv.txt', { type: 'text/plain' });
    fireEvent.change(csvInput, { target: { files: [badFile] } });

    await waitFor(() => expect(csvInput).toHaveAttribute('aria-invalid', 'true'));
    expect(csvInput).toHaveAttribute('aria-describedby', 'stream-preflight-SPO2_1HZ_CSV');
    expect(document.getElementById('stream-preflight-SPO2_1HZ_CSV')).toBeInTheDocument();
    await expectZeroAxeViolations(container);
  }, 15_000);

  it('passes axe-core across Simulator, SignalQuality, InferenceRuns (+ Dialog), and EventAnalysis SVG/table', async () => {
    const finalizedSession = makeSession();
    const playback = makePlaybackState();
    const playbackWin = makePlaybackWindow();
    const qc = makeQc();
    const model = makeModel();
    const run = makeRun();
    const ev = makeEvent();
    const slice = makeTimelineSlice();

    vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) => {
      const url = extractUrl(input);
      const method = (init?.method ?? 'GET').toUpperCase();
      if (url === '/dev-auth/token') {
        return Promise.resolve(
          jsonResponse({
            accessToken: makeUnsignedJwt('researcher.alpha', ['researcher_analyst']),
            tokenType: 'Bearer',
            expiresInSeconds: 3600,
          }),
        );
      }
      if (url === '/api/v1/sessions') {
        return Promise.resolve(jsonResponse([finalizedSession]));
      }
      if (url === `/api/v1/sessions/${SESSION_ID}`) {
        return Promise.resolve(jsonResponse(finalizedSession));
      }
      if (url === `/api/v1/sessions/${SESSION_ID}/simulator/playbacks` && method === 'POST') {
        return Promise.resolve(jsonResponse(playback, 201));
      }
      if (url.endsWith(`/simulator/playbacks/${PLAYBACK_ID}`) && method === 'DELETE') {
        return Promise.resolve(new Response(null, { status: 204 }));
      }
      if (url.includes(`/simulator/playbacks/${PLAYBACK_ID}/window`)) {
        return Promise.resolve(jsonResponse(playbackWin));
      }
      if (url === `/api/v1/sessions/${SESSION_ID}/quality`) {
        return Promise.resolve(jsonResponse([qc]));
      }
      if (url === '/api/v1/models') {
        return Promise.resolve(jsonResponse([model]));
      }
      if (url === `/api/v1/sessions/${SESSION_ID}/runs`) {
        return Promise.resolve(jsonResponse([run]));
      }
      if (url === `/api/v1/sessions/${SESSION_ID}/runs/${RUN_ID}/events`) {
        return Promise.resolve(jsonResponse([ev]));
      }
      if (url.startsWith(`/api/v1/sessions/${SESSION_ID}/runs/${RUN_ID}/timeline`)) {
        return Promise.resolve(jsonResponse(slice));
      }
      return Promise.resolve(jsonResponse({}, 404));
    });

    const user = userEvent.setup();
    const { container } = await signInAsResearcher(user, '/simulator');

    expect(
      await screen.findByRole('heading', { level: 1, name: 'Virtual Recording Simulator' }, { timeout: 4000 }),
    ).toBeInTheDocument();
    const initBtn = await screen.findByRole('button', { name: 'Initialize Playback Slot' }, { timeout: 4000 });
    await user.click(initBtn);

    // Trigger seek validation error and verify aria-describedby
    const seekInput = await screen.findByLabelText(/Exact Seek Position/, {}, { timeout: 4000 });
    await user.clear(seekInput);
    await user.type(seekInput, '-5');
    await user.click(screen.getByRole('button', { name: 'Seek' }));
    expect(seekInput).toHaveAttribute('aria-invalid', 'true');
    expect(seekInput).toHaveAttribute('aria-describedby', 'seek-target-error');
    expect(document.getElementById('seek-target-error')).toBeInTheDocument();
    await expectZeroAxeViolations(container);

    // Signal Quality
    const nav = screen.getByRole('navigation', { name: 'Primary workspace navigation' });
    await user.click(within(nav).getByRole('link', { name: /Signal Quality/ }));
    expect(
      await screen.findByRole('heading', { level: 1, name: 'Signal Quality Assessment' }, { timeout: 4000 }),
    ).toBeInTheDocument();
    await screen.findByText(/phase6b_qc_24_v1/);
    await expectZeroAxeViolations(container);

    // Inference Runs + Confirm Dialog
    await user.click(within(nav).getByRole('link', { name: /Inference Runs/ }));
    expect(
      await screen.findByRole('heading', { level: 1, name: 'AI Inference Runs & Predictions' }, { timeout: 4000 }),
    ).toBeInTheDocument();
    const dispatchBtn = await screen.findByRole('button', { name: 'Review & Initiate AI Inference' }, { timeout: 4000 });
    await expectZeroAxeViolations(container);
    await user.click(dispatchBtn);
    const confirmDialog = await screen.findByRole('dialog');
    await expectZeroAxeViolations(confirmDialog);
    await user.keyboard('{Escape}');
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

    // Event Analysis (Synchronized Timeline SVG + Intervals Table + Detail Panel)
    await user.click(within(nav).getByRole('link', { name: /Event Analysis/ }));
    expect(
      await screen.findByRole(
        'heading',
        { level: 1, name: 'Event Analysis & Synchronized Timeline' },
        { timeout: 4000 },
      ),
    ).toBeInTheDocument();
    await screen.findByRole(
      'heading',
      { level: 2, name: 'Synchronized Event & Signal Timeline' },
      { timeout: 4000 },
    );
    await screen.findByRole('group', { name: /Multi-track timeline/ }, { timeout: 4000 });
    await expectZeroAxeViolations(container);
  }, 20_000);
});
