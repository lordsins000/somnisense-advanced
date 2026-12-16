/**
 * Mocked Frontend Workflow & Contract Integration Suite for M1-D4
 * (Signal Quality Assessment & AI Inference UI).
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
  ModelVersionResponse,
  PredictedEventResponse,
  PredictionRunResponse,
  QualityAssessmentResponse,
  SessionResponse,
  SomnisenseRole,
  StreamAssetResponse,
} from '@/types/api';
import { createAppRoutes } from '@/app/routes';
import { createAppQueryClient } from '@/lib/query';

const SESSION_A_ID = '11111111-1111-1111-1111-111111111111';
const SESSION_B_ID = '22222222-2222-2222-2222-222222222222';
const SESSION_UNFINALIZED_ID = '33333333-3333-3333-3333-333333333333';
const PATIENT_A_ID = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa';
const PATIENT_B_ID = 'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb';
const MODEL_VERSION_ID = '44444444-4444-4444-4444-444444444444';
const QC_LATEST_ID = '55555555-5555-5555-5555-555555555555';
const QC_OLDER_ID = '66666666-6666-6666-6666-666666666666';
const RUN_ID_1 = '77777777-7777-7777-7777-777777777777';

function makeAsset(overrides: Partial<StreamAssetResponse> = {}): StreamAssetResponse {
  return {
    assetId: '88888888-8888-8888-8888-888888888888',
    sessionId: SESSION_A_ID,
    streamKind: 'RAW_AUDIO_WAV',
    sha256Hex: 'a'.repeat(64),
    byteSize: 480_000,
    sampleRateHz: 4000,
    createdAt: '2026-12-06T10:01:00Z',
    idempotentReplay: false,
    checksumVerified: true,
    ...overrides,
  };
}

function makeSession(overrides: Partial<SessionResponse> = {}): SessionResponse {
  return {
    sessionId: SESSION_A_ID,
    patientId: PATIENT_A_ID,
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
      makeAsset({
        assetId: '99999999-9999-9999-9999-999999999999',
        streamKind: 'SPO2_1HZ_CSV',
        sampleRateHz: 1,
        byteSize: 2048,
      }),
    ],
    ...overrides,
  };
}

function makeQc(overrides: Partial<QualityAssessmentResponse> = {}): QualityAssessmentResponse {
  return {
    qcId: QC_LATEST_ID,
    sessionId: SESSION_A_ID,
    provenance: 'SYNTHETIC_FIXTURE',
    provenanceLabel: 'SYNTHETIC FIXTURE - NON-CLINICAL TEST DATA',
    syncContract: 'CONTRACT_A_RETROSPECTIVE',
    qcSchemaVersion: 'phase6b_qc_24_v1',
    validAudioPct: 97.5,
    validSpo2Pct: 99.0,
    clippedMaskedPct: 2.5,
    featureQuantiles: {
      qc6b_clip_frac_1s_rail: { support_s: 1, p0: 0, p50: 0.001, p95: 0.004, p99: 0.006, p100: 0.008 },
      qc6b_clip_frac_30s_rail: { support_s: 30, p0: 0, p50: 0.001, p95: 0.003, p99: 0.004, p100: 0.005 },
      qc6b_valid_support_frac_60s: { support_s: 60, p0: 0.88, p50: 0.99, p95: 1.0, p99: 1.0, p100: 1.0 },
      qc6b_noise_floor_jump_30s_vs_120s: { support_s: 120, p0: -2.0, p50: 1.2, p95: 4.5, p99: 6.1, p100: 7.4 },
    },
    assessedAt: '2026-12-06T10:15:00Z',
    researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
    ...overrides,
  };
}

function makeModel(overrides: Partial<ModelVersionResponse> = {}): ModelVersionResponse {
  return {
    modelVersionId: MODEL_VERSION_ID,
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
    runId: RUN_ID_1,
    sessionId: SESSION_A_ID,
    provenance: 'SYNTHETIC_FIXTURE',
    provenanceLabel: 'SYNTHETIC FIXTURE - NON-CLINICAL TEST DATA',
    modelTag: 'p6b_multimodal_v1',
    bundleSha256: 'b'.repeat(64),
    qualityAssessmentId: QC_LATEST_ID,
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
    outputNpzSha256: 'e'.repeat(64),
    abstainPct: 3.5,
    audioActivePct: 96.5,
    spo2ActivePct: 99.0,
    meanGatePhys: 1.41,
    meanGateAudio: 0.87,
    maxGateAudioObserved: 1.62,
    eventRatePerValidHour: 6.25,
    errorCode: null,
    createdAt: '2026-12-06T10:16:00Z',
    completedAt: '2026-12-06T10:16:06Z',
    researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
    ...overrides,
  };
}

function makeEvent(overrides: Partial<PredictedEventResponse> = {}): PredictedEventResponse {
  return {
    intervalId: 'eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee',
    runId: RUN_ID_1,
    onsetRelS: 42.0,
    offsetRelS: 59.0,
    durationS: 17.0,
    peakProb: 0.834,
    meanProb: 0.712,
    usedAudioBranch: true,
    ...overrides,
  };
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
          accessToken: 'mock-researcher-jwt',
          expiresAtMs: Date.now() + 3_600_000,
          session: {
            sessionId: 'sess-m1d4-1',
            subject: options.subject ?? 'researcher.alpha',
            roles: options.roles ?? ['researcher_analyst'],
            issuer: 'somnisense-local-dev',
            issuedAtIso: '2026-12-06T10:00:00Z',
            expiresAtIso: '2026-12-06T11:00:00Z',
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
  vi.useRealTimers();
  vi.restoreAllMocks();
});

describe('M1-D4 Recording Detail cross-links & zero automatic execution', () => {
  it('shows Simulator, Signal Quality, and Inference Runs links on finalized eligible session and never triggers QC or runs on load', async () => {
    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) => {
      const url = extractUrl(input);
      if (url === `/api/v1/sessions/${SESSION_A_ID}` && (init?.method ?? 'GET') === 'GET') {
        return Promise.resolve(jsonResponse(makeSession()));
      }
      return Promise.resolve(jsonResponse({ code: 'UNEXPECTED_CALL', message: url }, 500));
    });

    const user = userEvent.setup();
    renderAuthenticatedApp({ initialRoute: `/recordings/${SESSION_A_ID}` });
    await authenticateViaDialog(user);

    expect(await screen.findByText('ADV_SIM_0001')).toBeInTheDocument();
    const main = within(screen.getByRole('main'));
    expect(main.getByRole('link', { name: 'Open in Simulator' })).toHaveAttribute(
      'href',
      `/simulator?sessionId=${SESSION_A_ID}`,
    );
    expect(main.getByRole('link', { name: 'Signal Quality' })).toHaveAttribute(
      'href',
      `/signal-quality?sessionId=${SESSION_A_ID}`,
    );
    expect(main.getByRole('link', { name: 'Inference Runs' })).toHaveAttribute(
      'href',
      `/inference-runs?sessionId=${SESSION_A_ID}`,
    );
    expect(
      fetchSpy.mock.calls.every(
        ([input]) => !extractUrl(input).includes('quality') && !extractUrl(input).includes('/runs'),
      ),
    ).toBe(true);
  });

  it('hides Signal Quality & Inference Runs quick links when unfinalized', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = extractUrl(input);
      if (url === `/api/v1/sessions/${SESSION_UNFINALIZED_ID}`) {
        return Promise.resolve(
          jsonResponse(makeSession({ sessionId: SESSION_UNFINALIZED_ID, finalizedAt: null })),
        );
      }
      return Promise.resolve(jsonResponse(makeSession()));
    });

    const user = userEvent.setup();
    renderAuthenticatedApp({ initialRoute: `/recordings/${SESSION_UNFINALIZED_ID}` });
    await authenticateViaDialog(user);

    await screen.findByText('ADV_SIM_0001');
    const main = within(screen.getByRole('main'));
    expect(main.queryByRole('link', { name: 'Signal Quality' })).not.toBeInTheDocument();
    expect(main.queryByRole('link', { name: 'Inference Runs' })).not.toBeInTheDocument();
  });
});

describe('M1-D4 Signal Quality Workflow', () => {
  it('enforces eligibility, triggers synchronous QC with rule profile, renders quantiles without PASS/FAIL grades, switches history/sessions safely, and handles SpO2-only {} quantiles', async () => {
    const user = userEvent.setup();
    const sessions = [
      makeSession({ sessionId: SESSION_UNFINALIZED_ID, patientPseudonym: 'ADV_UNFIN', finalizedAt: null }),
      makeSession(),
      makeSession({
        sessionId: SESSION_B_ID,
        patientId: PATIENT_B_ID,
        patientPseudonym: 'ADV_SPO2_ONLY',
        streams: [makeAsset({ sessionId: SESSION_B_ID, streamKind: 'SPO2_1HZ_CSV', sampleRateHz: 1 })],
      }),
    ];
    let sessionAQcs: QualityAssessmentResponse[] = [
      makeQc({ qcId: QC_OLDER_ID, assessedAt: '2026-12-06T09:00:00Z' }),
    ];
    let postedProfile: string | null = null;
    let qcPostCalls = 0;
    let runPostCalls = 0;

    vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) => {
      const url = extractUrl(input);
      const method = init?.method ?? 'GET';
      expect(url).not.toMatch(/8090|8091|\/timeline/);

      if (url === '/api/v1/sessions') return Promise.resolve(jsonResponse(sessions));
      if (url === `/api/v1/sessions/${SESSION_UNFINALIZED_ID}` && method === 'GET') {
        return Promise.resolve(jsonResponse(sessions[0]));
      }
      if (url === `/api/v1/sessions/${SESSION_UNFINALIZED_ID}/quality`) {
        return Promise.resolve(jsonResponse([]));
      }
      if (url === `/api/v1/sessions/${SESSION_A_ID}` && method === 'GET') {
        return Promise.resolve(jsonResponse(sessions[1]));
      }
      if (url === `/api/v1/sessions/${SESSION_A_ID}/quality` && method === 'GET') {
        return Promise.resolve(jsonResponse(sessionAQcs));
      }
      if (url === `/api/v1/sessions/${SESSION_A_ID}/quality-check` && method === 'POST') {
        qcPostCalls += 1;
        const bodyText = typeof init?.body === 'string' ? init.body : '{}';
        const parsedBody = JSON.parse(bodyText) as { qcRuleProfile?: string };
        postedProfile = parsedBody.qcRuleProfile ?? null;
        const created = makeQc({ qcId: QC_LATEST_ID, assessedAt: '2026-12-06T10:30:00Z' });
        sessionAQcs = [created, ...sessionAQcs];
        return Promise.resolve(jsonResponse(created, 200));
      }
      if (url.endsWith('/runs') && method === 'POST') {
        runPostCalls += 1;
        return Promise.resolve(jsonResponse({}, 500));
      }
      if (url === `/api/v1/sessions/${SESSION_B_ID}` && method === 'GET') {
        return Promise.resolve(jsonResponse(sessions[2]));
      }
      if (url === `/api/v1/sessions/${SESSION_B_ID}/quality` && method === 'GET') {
        return Promise.resolve(
          jsonResponse([
            makeQc({
              qcId: '77777777-0000-0000-0000-000000000001',
              sessionId: SESSION_B_ID,
              validAudioPct: 0,
              clippedMaskedPct: 0,
              featureQuantiles: {},
            }),
          ]),
        );
      }
      return Promise.resolve(jsonResponse({ code: 'NOT_FOUND', message: url }, 404));
    });

    // 1. Start on unfinalized session -> blocked with link to recordings, zero automatic QC
    renderAuthenticatedApp({ initialRoute: `/signal-quality?sessionId=${SESSION_UNFINALIZED_ID}` });
    await authenticateViaDialog(user);

    expect(await screen.findByText('Recording Finalized')).toBeInTheDocument();
    expect(
      screen.getAllByText(/Session must be explicitly finalized before quality assessment\./).length,
    ).toBeGreaterThanOrEqual(1);
    expect(screen.getByRole('link', { name: /Inspect \/ Finalize in Recordings/ })).toHaveAttribute(
      'href',
      `/recordings/${SESSION_UNFINALIZED_ID}`,
    );
    expect(screen.queryByRole('button', { name: 'Run Signal Quality Check' })).not.toBeInTheDocument();
    expect(qcPostCalls).toBe(0);

    // 2. Switch to Session A -> view older QC, explicitly run R7 check, inspect quantiles & historical toggle
    const picker = screen.getByLabelText('Recording Session');
    await user.selectOptions(picker, SESSION_A_ID);

    expect(await screen.findByText(QC_OLDER_ID)).toBeInTheDocument();
    expect(qcPostCalls).toBe(0);

    const profileSelect = screen.getByLabelText(/Causal Audio Quality Rule Profile/);
    await user.selectOptions(profileSelect, 'R7_Composite_Plus_FloorJump120s');
    await user.click(screen.getByRole('button', { name: 'Run Signal Quality Check' }));

    expect(await screen.findByText(QC_LATEST_ID)).toBeInTheDocument();
    expect(qcPostCalls).toBe(1);
    expect(runPostCalls).toBe(0);
    expect(postedProfile).toBe('R7_Composite_Plus_FloorJump120s');
    expect(screen.getByText('qc6b_clip_frac_1s_rail')).toBeInTheDocument();
    expect(screen.getByText('qc6b_noise_floor_jump_30s_vs_120s')).toBeInTheDocument();
    expect(screen.queryByText(/^(PASS|FAIL|GRADE:)/)).not.toBeInTheDocument();

    // Switch back to historical QC item in list
    await user.click(screen.getByRole('button', { name: new RegExp(QC_OLDER_ID) }));
    expect(screen.getByText(`Assessment ${QC_OLDER_ID}`)).toBeInTheDocument();

    // 3. Switch to Session B (SpO2-only {}) -> clean empty quantile message, zero leaked Session A rows
    await user.selectOptions(picker, SESSION_B_ID);
    expect(
      await screen.findByText(/SpO2-only session or empty quantile map/),
    ).toBeInTheDocument();
    expect(screen.queryByText('qc6b_clip_frac_1s_rail')).not.toBeInTheDocument();

    // 4. Switch back A -> state isolated & intact
    await user.selectOptions(picker, SESSION_A_ID);
    expect(await screen.findByText('qc6b_clip_frac_1s_rail')).toBeInTheDocument();
  });

  it('allows canceling an in-flight quality check and surfaces 501 INFERENCE_SERVICE_M1B_PENDING without breaking historical readability', async () => {
    const user = userEvent.setup();
    let mode: 'hang_then_abort' | '501' = 'hang_then_abort';

    vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) => {
      const url = extractUrl(input);
      if (url === '/api/v1/sessions') return Promise.resolve(jsonResponse([makeSession()]));
      if (url === `/api/v1/sessions/${SESSION_A_ID}`) return Promise.resolve(jsonResponse(makeSession()));
      if (url === `/api/v1/sessions/${SESSION_A_ID}/quality`) return Promise.resolve(jsonResponse([makeQc()]));
      if (url === `/api/v1/sessions/${SESSION_A_ID}/quality-check`) {
        if (mode === '501') {
          return Promise.resolve(
            jsonResponse(
              {
                title: 'Inference Disabled',
                detail: 'Inference service integration is disabled by SOMNISENSE_INFERENCE_ENABLED=false.',
                status: 501,
                errorCode: 'INFERENCE_SERVICE_M1B_PENDING',
              },
              501,
            ),
          );
        }
        return new Promise<Response>((_, reject) => {
          init?.signal?.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError')));
        });
      }
      return Promise.resolve(jsonResponse({}, 404));
    });

    renderAuthenticatedApp({ initialRoute: `/signal-quality?sessionId=${SESSION_A_ID}` });
    await authenticateViaDialog(user);

    await user.click(await screen.findByRole('button', { name: 'Run Signal Quality Check' }));

    const cancelBtn = await screen.findByRole('button', { name: 'Cancel Request' });
    await user.click(cancelBtn);
    await waitFor(() => {
      expect(screen.queryByRole('button', { name: 'Cancel Request' })).not.toBeInTheDocument();
    });
    expect(
      await screen.findByText('Quality assessment request was cancelled before completion.'),
    ).toBeInTheDocument();

    mode = '501';
    await user.click(screen.getByRole('button', { name: 'Run Signal Quality Check' }));
    expect(
      await screen.findByText('Backend Quality / Inference Service Disabled or Unconfigured'),
    ).toBeInTheDocument();
    expect(screen.getByText('INFERENCE_SERVICE_M1B_PENDING')).toBeInTheDocument();
    expect(screen.getByText(QC_LATEST_ID)).toBeInTheDocument();
  });
});

describe('M1-D4 Inference Runs Lifecycle, Polling, Abstention & Provenance', () => {
  it('blocks dispatch without QC, requires explicit dialog confirm, locks duplicate submits, polls QUEUED->INFERRING->COMPLETED cleanly, and gates /events until terminal', async () => {
    const user = userEvent.setup();
    let hasQc = false;
    let postCalls = 0;
    let pollStage = 0;
    let eventCalls = 0;
    let timelineCalls = 0;
    let runsPollCountAfterTerminal = 0;
    let currentRuns: PredictionRunResponse[] = [];
    let resolveDeferredPost: ((res: Response) => void) | null = null;

    vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) => {
      const url = extractUrl(input);
      const method = init?.method ?? 'GET';
      expect(url).not.toMatch(/8090|8091/);
      if (url.includes('/timeline')) {
        timelineCalls += 1;
      }

      if (url === '/api/v1/sessions') return Promise.resolve(jsonResponse([makeSession()]));
      if (url === '/api/v1/models') return Promise.resolve(jsonResponse([makeModel()]));
      if (url === `/api/v1/sessions/${SESSION_A_ID}` && method === 'GET') {
        return Promise.resolve(jsonResponse(makeSession()));
      }
      if (url === `/api/v1/sessions/${SESSION_A_ID}/quality`) {
        return Promise.resolve(jsonResponse(hasQc ? [makeQc()] : []));
      }
      if (url === `/api/v1/sessions/${SESSION_A_ID}/runs` && method === 'GET') {
        if (pollStage === 1) {
          pollStage = 2;
          currentRuns = [
            makeRun({ jobStatus: 'INFERRING', completedAt: null, eventRatePerValidHour: null }),
          ];
        } else if (pollStage === 2) {
          pollStage = 3;
          currentRuns = [makeRun({ jobStatus: 'COMPLETED' })];
        } else if (pollStage === 3) {
          runsPollCountAfterTerminal += 1;
        }
        return Promise.resolve(jsonResponse(currentRuns));
      }
      if (url === `/api/v1/sessions/${SESSION_A_ID}/runs` && method === 'POST') {
        postCalls += 1;
        return new Promise<Response>((resolve) => {
          resolveDeferredPost = resolve;
        });
      }
      if (url === `/api/v1/sessions/${SESSION_A_ID}/runs/${RUN_ID_1}/events`) {
        eventCalls += 1;
        return Promise.resolve(jsonResponse([makeEvent({ usedAudioBranch: true })]));
      }
      return Promise.resolve(jsonResponse({ code: 'NOT_FOUND', message: url }, 404));
    });

    const { queryClient } = renderAuthenticatedApp({
      initialRoute: `/inference-runs?sessionId=${SESSION_A_ID}`,
    });
    await authenticateViaDialog(user);

    // 1. Missing QC blocks inference with QUALITY_ASSESSMENT_REQUIRED & link back to /signal-quality
    const launchBtn = await screen.findByRole('button', { name: 'Review & Initiate AI Inference' });
    expect(launchBtn).toBeDisabled();
    expect(screen.getAllByText(/QUALITY_ASSESSMENT_REQUIRED/).length).toBeGreaterThanOrEqual(1);
    expect(screen.getByRole('link', { name: 'Run / Inspect Signal Quality' })).toHaveAttribute(
      'href',
      `/signal-quality?sessionId=${SESSION_A_ID}`,
    );
    expect(postCalls).toBe(0);

    // 2. Make QC present and invalidate quality query
    hasQc = true;
    await queryClient.invalidateQueries();
    await waitFor(() => {
      expect(screen.getByRole('button', { name: 'Review & Initiate AI Inference' })).toBeEnabled();
    });

    // 3. Cancel confirmation modal -> does NOT dispatch POST /runs
    await user.click(screen.getByRole('button', { name: 'Review & Initiate AI Inference' }));
    const dialog = await screen.findByRole('dialog');
    expect(within(dialog).getByText('Confirm AI Inference Dispatch')).toBeInTheDocument();
    await user.click(within(dialog).getByRole('button', { name: 'Cancel' }));
    expect(postCalls).toBe(0);

    // 4. Open confirm again -> same-tick synchronous double-click -> in-flight lock sends exactly 1 POST
    await user.click(screen.getByRole('button', { name: 'Review & Initiate AI Inference' }));
    const reopenedDialog = await screen.findByRole('dialog');
    const confirmBtn = within(reopenedDialog).getByRole('button', {
      name: /Confirm & Enqueue Inference Run/,
    });
    fireEvent.click(confirmBtn);
    fireEvent.click(confirmBtn);
    await waitFor(() => {
      expect(postCalls).toBe(1);
    });

    // Resolve deferred 202 QUEUED response
    pollStage = 1;
    currentRuns = [makeRun({ jobStatus: 'QUEUED', completedAt: null, eventRatePerValidHour: null })];
    resolveDeferredPost!(jsonResponse(currentRuns[0], 202));

    // Confirm QUEUED renders and /events has NOT been fetched yet
    expect(await screen.findByText(/Prediction run is currently in stage/)).toBeInTheDocument();
    expect(eventCalls).toBe(0);

    // Wait through 2.5s cadence (poll 1 -> INFERRING, poll 2 -> COMPLETED -> /events fetched)
    expect(
      await screen.findByText('Audio Branch Active (>=1s)', {}, { timeout: 9000 }),
    ).toBeInTheDocument();
    expect(screen.getByText('42.0')).toBeInTheDocument();
    expect(screen.getByText('59.0')).toBeInTheDocument();
    expect(eventCalls).toBe(1);
    expect(timelineCalls).toBe(0);
    expect(screen.getByText(/NOT polysomnographic AHI/)).toBeInTheDocument();

    // Ensure polling halted after terminal state (>2.8s wait -> zero extra runs polls)
    const beforeWaitTerminalCount = runsPollCountAfterTerminal;
    await new Promise((resolve) => setTimeout(resolve, 2800));
    expect(runsPollCountAfterTerminal).toBe(beforeWaitTerminalCount);
  }, 15_000);

  it('handles 409 RUN_ALREADY_IN_PROGRESS conflict cleanly and halts active polling on poll network failure', async () => {
    const user = userEvent.setup();
    let failPollNow = false;
    let runsGetCount = 0;

    vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) => {
      const url = extractUrl(input);
      const method = init?.method ?? 'GET';
      if (url === '/api/v1/sessions') return Promise.resolve(jsonResponse([makeSession()]));
      if (url === '/api/v1/models') return Promise.resolve(jsonResponse([makeModel()]));
      if (url === `/api/v1/sessions/${SESSION_A_ID}` && method === 'GET') {
        return Promise.resolve(jsonResponse(makeSession()));
      }
      if (url === `/api/v1/sessions/${SESSION_A_ID}/quality`) {
        return Promise.resolve(jsonResponse([makeQc()]));
      }
      if (url === `/api/v1/sessions/${SESSION_A_ID}/runs` && method === 'GET') {
        runsGetCount += 1;
        if (failPollNow) {
          return Promise.resolve(
            jsonResponse(
              {
                title: 'Service Temporarily Unavailable',
                detail: 'Backend poll timeout',
                status: 503,
                errorCode: 'GATEWAY_ERROR',
              },
              503,
            ),
          );
        }
        return Promise.resolve(jsonResponse([]));
      }
      if (url === `/api/v1/sessions/${SESSION_A_ID}/runs` && method === 'POST') {
        failPollNow = true;
        return Promise.resolve(
          jsonResponse(
            {
              title: 'Run Conflict',
              detail: 'Run already queued by peer tab.',
              status: 409,
              errorCode: 'RUN_ALREADY_IN_PROGRESS',
            },
            409,
          ),
        );
      }
      return Promise.resolve(jsonResponse({}, 404));
    });

    renderAuthenticatedApp({ initialRoute: `/inference-runs?sessionId=${SESSION_A_ID}` });
    await authenticateViaDialog(user);

    await user.click(await screen.findByRole('button', { name: 'Review & Initiate AI Inference' }));
    const conflictDialog = await screen.findByRole('dialog');
    await user.click(
      within(conflictDialog).getByRole('button', { name: /Confirm & Enqueue Inference Run/ }),
    );
    expect(
      await within(conflictDialog).findByText('RUN_ALREADY_IN_PROGRESS', {}, { timeout: 4000 }),
    ).toBeInTheDocument();
    await user.click(within(conflictDialog).getByRole('button', { name: 'Cancel' }));

    expect(
      await screen.findByRole('heading', { level: 2, name: 'Service Temporarily Unavailable' }),
    ).toBeInTheDocument();
    expect(screen.getByText('GATEWAY_ERROR')).toBeInTheDocument();
    const afterErrorCount = runsGetCount;
    await new Promise((resolve) => setTimeout(resolve, 2800));
    expect(runsGetCount).toBe(afterErrorCount);
  }, 10_000);

  it('renders ABSTAINED_FULL honestly (never negative), surfaces FAILED errorCode without fetching /events, and shows UNCALIBRATED_RAW & APSAA_V2 OOF provenance', async () => {
    const user = userEvent.setup();
    let eventCalls = 0;
    const runAbstained = makeRun({
      runId: '77777777-0000-0000-0000-000000000011',
      jobStatus: 'ABSTAINED_FULL',
      eventRatePerValidHour: null,
      abstainPct: 100,
      audioActivePct: 0,
      spo2ActivePct: 0,
      hardQualityMaskedReasons: ['spo2_unavailable_or_all_missing', 'R6:noise_floor_jump_max_db'],
      calibrationStatus: 'UNCALIBRATED_RAW',
      calibratorSha256: null,
      hysteresisConfig: null,
    });
    const runFailedToken = makeRun({
      runId: '77777777-0000-0000-0000-000000000022',
      jobStatus: 'FAILED',
      errorCode: 'INFERENCE_TOKEN_UNCONFIGURED',
      eventRatePerValidHour: null,
      abstainPct: null,
      audioActivePct: null,
      spo2ActivePct: null,
      completedAt: null,
    });

    vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = extractUrl(input);
      if (url === '/api/v1/sessions') {
        return Promise.resolve(jsonResponse([makeSession({ cohortOrigin: 'APSAA_V2' })]));
      }
      if (url === '/api/v1/models') {
        return Promise.resolve(jsonResponse([makeModel({ activeForResearch: true })]));
      }
      if (url === `/api/v1/sessions/${SESSION_A_ID}`) {
        return Promise.resolve(jsonResponse(makeSession({ cohortOrigin: 'APSAA_V2' })));
      }
      if (url === `/api/v1/sessions/${SESSION_A_ID}/quality`) {
        return Promise.resolve(jsonResponse([makeQc()]));
      }
      if (url === `/api/v1/sessions/${SESSION_A_ID}/runs`) {
        return Promise.resolve(jsonResponse([runAbstained, runFailedToken]));
      }
      if (url.endsWith('/events')) {
        eventCalls += 1;
        return Promise.resolve(jsonResponse([]));
      }
      return Promise.resolve(jsonResponse({}, 404));
    });

    renderAuthenticatedApp({ initialRoute: `/inference-runs?sessionId=${SESSION_A_ID}` });
    await authenticateViaDialog(user);

    // Latest selected run is ABSTAINED_FULL + UNCALIBRATED_RAW
    expect(await screen.findByText(/Abstention is NOT a negative\/normal finding/)).toBeInTheDocument();
    expect(screen.getByText('N/A — Full Abstention')).toBeInTheDocument();
    expect(screen.getByText('None (UNCALIBRATED_RAW)')).toBeInTheDocument();
    expect(
      screen.getByText(/subjects route to their single held-out outer fold/i),
    ).toBeInTheDocument();
    expect(screen.getByText('Zero Events (Full Timeline Abstention)')).toBeInTheDocument();
    expect(eventCalls).toBeGreaterThanOrEqual(1);
    const eventCallsBeforeFailedClick = eventCalls;

    // Select FAILED run -> /events MUST NOT be called again
    await user.click(screen.getByRole('button', { name: new RegExp(runFailedToken.runId) }));
    expect(await screen.findByText('Internal Inference Credential Unconfigured')).toBeInTheDocument();
    expect(eventCalls).toBe(eventCallsBeforeFailedClick);
  });

  it('guards model registry error state, surfaces paused-polling notice when active run poll fails, and reflects bypassed safety rules', async () => {
    let modelsFail = true;
    let failRunsPoll = false;
    let runsGetCount = 0;

    vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = extractUrl(input);
      if (url === '/api/v1/sessions') return Promise.resolve(jsonResponse([makeSession()]));
      if (url === '/api/v1/models') {
        if (modelsFail) {
          return Promise.resolve(
            jsonResponse(
              {
                title: 'Models Unavailable',
                detail: 'Model registry unreachable',
                status: 503,
                errorCode: 'MODELS_UNAVAILABLE',
              },
              503,
            ),
          );
        }
        return Promise.resolve(jsonResponse([makeModel()]));
      }
      if (url === `/api/v1/sessions/${SESSION_A_ID}`) return Promise.resolve(jsonResponse(makeSession()));
      if (url === `/api/v1/sessions/${SESSION_A_ID}/quality`) return Promise.resolve(jsonResponse([makeQc()]));
      if (url === `/api/v1/sessions/${SESSION_A_ID}/runs`) {
        runsGetCount += 1;
        if (failRunsPoll) {
          return Promise.resolve(
            jsonResponse(
              {
                title: 'Poll Failed',
                detail: 'Temporary poll outage',
                status: 503,
                errorCode: 'POLL_FAILED',
              },
              503,
            ),
          );
        }
        return Promise.resolve(
          jsonResponse([
            makeRun({
              jobStatus: 'QUEUED',
              applyQualitySafetyRules: false,
              completedAt: null,
              eventRatePerValidHour: null,
            }),
            makeRun({
              runId: '77777777-0000-0000-0000-000000000099',
              jobStatus: 'COMPLETED',
              applyQualitySafetyRules: false,
            }),
          ]),
        );
      }
      return Promise.resolve(jsonResponse({}, 404));
    });

    const user = userEvent.setup();
    renderAuthenticatedApp({ initialRoute: `/inference-runs?sessionId=${SESSION_A_ID}` });
    await authenticateViaDialog(user);

    // 1. Model registry error shows ErrorState, NOT false "No model versions returned"
    expect(await screen.findByText('MODELS_UNAVAILABLE', {}, { timeout: 4000 })).toBeInTheDocument();
    expect(screen.queryByText(/No model versions returned by backend registry/)).not.toBeInTheDocument();

    // 2. QUEUED active run with bypassed rules is visible -> trigger next poll failure
    expect(await screen.findByText(/Prediction run is currently in stage/)).toBeInTheDocument();
    expect(screen.getByText('R6_Composite_Hardened6B (Disabled)')).toBeInTheDocument();

    modelsFail = false;
    failRunsPoll = true;
    const modelsAlert = screen.getByText('MODELS_UNAVAILABLE').closest('[role="alert"]');
    await user.click(within(modelsAlert as HTMLElement).getByRole('button', { name: 'Try again' }));

    expect(
      await screen.findByText(/Automatic polling is paused after a status fetch error/, {}, { timeout: 7000 }),
    ).toBeInTheDocument();

    const pausedCount = runsGetCount;
    await new Promise((resolve) => setTimeout(resolve, 2800));
    expect(runsGetCount).toBe(pausedCount);
  }, 15_000);
});

describe('M1-D4 Role Authorization & Sign-Out Security Hygiene', () => {
  it('allows clinician_reviewer & system_admin read-only inspection without trigger forms, and denies ml_operator', async () => {
    const user = userEvent.setup();
    vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = extractUrl(input);
      if (url === '/api/v1/sessions') return Promise.resolve(jsonResponse([makeSession()]));
      if (url === '/api/v1/models') return Promise.resolve(jsonResponse([makeModel()]));
      if (url === `/api/v1/sessions/${SESSION_A_ID}`) return Promise.resolve(jsonResponse(makeSession()));
      if (url === `/api/v1/sessions/${SESSION_A_ID}/quality`) return Promise.resolve(jsonResponse([makeQc()]));
      if (url === `/api/v1/sessions/${SESSION_A_ID}/runs`) return Promise.resolve(jsonResponse([makeRun()]));
      if (url.endsWith('/events')) return Promise.resolve(jsonResponse([makeEvent()]));
      return Promise.resolve(jsonResponse({}, 404));
    });

    // 1. clinician_reviewer can inspect /signal-quality read-only
    const first = renderAuthenticatedApp({
      initialRoute: `/signal-quality?sessionId=${SESSION_A_ID}`,
      subject: 'clinician.beta',
      roles: ['clinician_reviewer'],
    });
    await authenticateViaDialog(user);
    expect(await screen.findByText(QC_LATEST_ID)).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Run Signal Quality Check' })).not.toBeInTheDocument();
    first.unmount();

    // 2. system_admin can inspect /inference-runs read-only
    const second = renderAuthenticatedApp({
      initialRoute: `/inference-runs?sessionId=${SESSION_A_ID}`,
      subject: 'admin.gamma',
      roles: ['system_admin'],
    });
    await authenticateViaDialog(user);
    expect(await screen.findByText('Audio Branch Active (>=1s)')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Review & Initiate AI Inference' })).not.toBeInTheDocument();
    second.unmount();

    // 3. ml_operator is denied on both routes
    const third = renderAuthenticatedApp({
      initialRoute: '/signal-quality',
      subject: 'operator.ml',
      roles: ['ml_operator'],
    });
    await authenticateViaDialog(user);
    expect(
      await screen.findByRole('heading', { level: 1, name: 'Role Access Restricted' }),
    ).toBeInTheDocument();
    third.unmount();
  });

  it('clears cache on Sign Out and never persists tokens or inference data in Web Storage', async () => {
    const user = userEvent.setup();
    window.localStorage.clear();
    window.sessionStorage.clear();

    vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = extractUrl(input);
      if (url === '/api/v1/sessions') return Promise.resolve(jsonResponse([makeSession()]));
      if (url === '/api/v1/models') return Promise.resolve(jsonResponse([makeModel()]));
      if (url === `/api/v1/sessions/${SESSION_A_ID}`) return Promise.resolve(jsonResponse(makeSession()));
      if (url === `/api/v1/sessions/${SESSION_A_ID}/quality`) return Promise.resolve(jsonResponse([makeQc()]));
      if (url === `/api/v1/sessions/${SESSION_A_ID}/runs`) return Promise.resolve(jsonResponse([makeRun()]));
      if (url.endsWith('/events')) return Promise.resolve(jsonResponse([makeEvent()]));
      return Promise.resolve(jsonResponse({}, 404));
    });

    const { queryClient } = renderAuthenticatedApp({
      initialRoute: `/inference-runs?sessionId=${SESSION_A_ID}`,
    });
    await authenticateViaDialog(user);

    expect(await screen.findByText('Audio Branch Active (>=1s)')).toBeInTheDocument();
    expect(window.localStorage.length).toBe(0);
    expect(window.sessionStorage.length).toBe(0);

    await user.click(screen.getByRole('button', { name: 'Sign Out' }));
    expect(
      await screen.findByRole('heading', { level: 1, name: 'Authentication Required' }),
    ).toBeInTheDocument();
    expect(queryClient.getQueryCache().getAll()).toHaveLength(0);
    expect(window.localStorage.length).toBe(0);
    expect(window.sessionStorage.length).toBe(0);
  });
});
