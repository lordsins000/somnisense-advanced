/**
 * Mocked Frontend Workflow & Contract Integration Suite for M1-D3 (Virtual Simulator UI).
 * Note: All HTTP transport is mocked via `globalThis.fetch` inside jsdom; live Spring Boot +
 * FastAPI :8091 runtime checks are tracked separately from mocked unit/integration tests.
 */
import { StrictMode } from 'react';
import { describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { createMemoryRouter, RouterProvider } from 'react-router';
import type {
  ControlPlaybackRequest,
  PlaybackStateResponse,
  PlaybackWindowResponse,
  SessionResponse,
  SimulatorPlaybackState,
  SomnisenseRole,
  StreamAssetResponse,
} from '@/types/api';
import { createAppRoutes } from '@/app/routes';
import { createAppQueryClient } from '@/lib/query';

const SESSION_ELIGIBLE_ID = '11111111-1111-1111-1111-111111111111';
const SESSION_UNFINALIZED_ID = '22222222-2222-2222-2222-222222222222';
const SESSION_HR_ONLY_ID = '33333333-3333-3333-3333-333333333333';
const PLAYBACK_ID = '44444444-4444-4444-4444-444444444444';
const PATIENT_ID = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa';

function encodePcm16Base64(samples: readonly number[]): string {
  const bytes = new Uint8Array(samples.length * 2);
  const view = new DataView(bytes.buffer);
  samples.forEach((s, i) => view.setInt16(i * 2, s, true));
  let bin = '';
  for (let i = 0; i < bytes.length; i += 1) {
    bin += String.fromCharCode(bytes[i]);
  }
  return globalThis.btoa(bin);
}

function makeAsset(overrides: Partial<StreamAssetResponse> = {}): StreamAssetResponse {
  return {
    assetId: '55555555-5555-5555-5555-555555555555',
    sessionId: SESSION_ELIGIBLE_ID,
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
    sessionId: SESSION_ELIGIBLE_ID,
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
    streams: [],
    ...overrides,
  };
}

function makePlaybackState(overrides: Partial<PlaybackStateResponse> = {}): PlaybackStateResponse {
  return {
    playbackId: PLAYBACK_ID,
    sessionId: SESSION_ELIGIBLE_ID,
    provenance: 'SYNTHETIC_FIXTURE',
    provenanceLabel: 'SYNTHETIC FIXTURE - NON-CLINICAL TEST DATA',
    syncContract: 'CONTRACT_A_RETROSPECTIVE',
    state: 'READY',
    positionS: 0,
    durationS: 300,
    speed: 1,
    hasAudio: true,
    hasSpo2: true,
    wav: {
      sampleRateHz: 4000,
      channels: 1,
      bitsPerSample: 16,
      frameCount: 1_200_000,
      durationS: 300,
      sha256Hex: 'w'.repeat(64),
    },
    csv: {
      columnNames: ['timestamp_s', 'spo2', 'hr_bpm'],
      columnCount: 3,
      rowCount: 300,
      validSpo2Count: 290,
      missingSpo2Count: 10,
      firstTimestampS: 0,
      lastTimestampS: 299,
      sha256Hex: 'c'.repeat(64),
    },
    volatileInstanceNotice:
      'In-memory volatile simulator instance (expires after 1800s inactivity or service restart).',
    researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
    ...overrides,
  };
}

function makeWindowResponse(
  state: SimulatorPlaybackState,
  positionS: number,
): PlaybackWindowResponse {
  return {
    playbackId: PLAYBACK_ID,
    sessionId: SESSION_ELIGIBLE_ID,
    provenanceLabel: 'SYNTHETIC FIXTURE - NON-CLINICAL TEST DATA',
    positionS,
    state,
    audio: {
      startS: positionS,
      endS: Math.min(300, positionS + 5),
      startFrame: Math.floor(positionS * 4000),
      frameCount: 4,
      sampleRateHz: 4000,
      channels: 1,
      sourceSha256: 'w'.repeat(64),
      pcm16Base64: encodePcm16Base64([0, 16000, -16000, 8000]),
    },
    spo2: {
      startS: positionS,
      endS: Math.min(300, positionS + 5),
      rows: [
        { timestampS: positionS, spo2: 96, extraValues: [72] },
        { timestampS: positionS + 1, spo2: 95, extraValues: [73] },
        { timestampS: positionS + 2, spo2: null, extraValues: [74] },
        { timestampS: positionS + 3, spo2: 94, extraValues: [75] },
        { timestampS: positionS + 4, spo2: 95, extraValues: [74] },
      ],
      sourceSha256: 'c'.repeat(64),
    },
    researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
  };
}

function renderAuthenticatedApp(
  initialPath: string,
  subject: string,
  roles: readonly SomnisenseRole[],
) {
  const queryClient = createAppQueryClient();
  const routes = createAppRoutes({
    queryClient,
    authAdapterOverride: {
      mode: 'local-dev',
      label: 'Local Dev Auth',
      signIn: () =>
        Promise.resolve({
          accessToken: 'header.payload.sig',
          expiresAtMs: Date.now() + 600_000,
          session: {
            sessionId: 'sess-sim-1',
            subject,
            roles,
            issuer: 'somnisense-local-dev',
            issuedAtIso: new Date().toISOString(),
            expiresAtIso: new Date(Date.now() + 600_000).toISOString(),
            authMode: 'local-dev',
          },
        }),
      signOut: () => {},
    },
  });
  const router = createMemoryRouter(routes, { initialEntries: [initialPath] });
  return { queryClient, router, ...render(<RouterProvider router={router} />) };
}

async function authenticateViaDialog(user: ReturnType<typeof userEvent.setup>) {
  await user.click(screen.getByRole('button', { name: 'Open Sign-In' }));
  const dialog = await screen.findByRole('dialog');
  await user.click(within(dialog).getByRole('button', { name: 'Mint Local Token' }));
}

describe('M1-D3 Simulator UI & Playback Controls (Mocked HTTP / jsdom)', () => {
  it('checks session eligibility, enforces lifecycle play/pause/resume/speed/seek/hold/stop/finalize/delete, and renders PCM16 + gap-preserving SpO2 windows', async () => {
    const user = userEvent.setup();
    const controlHistory: ControlPlaybackRequest[] = [];
    const seenUrls: string[] = [];

    let serverState: PlaybackStateResponse = makePlaybackState();
    let deleteCount = 0;

    const sessionsList: SessionResponse[] = [
      makeSession({ sessionId: SESSION_ELIGIBLE_ID, patientPseudonym: 'ADV_SIM_0001' }),
      makeSession({
        sessionId: SESSION_UNFINALIZED_ID,
        patientPseudonym: 'ADV_SIM_0002',
        finalizedAt: null,
        lifecycleStatus: 'STREAM_VALIDATED',
      }),
      makeSession({
        sessionId: SESSION_HR_ONLY_ID,
        patientPseudonym: 'ADV_SIM_0003',
        finalizedAt: '2026-12-06T10:05:00Z',
      }),
    ];

    const detailMap = new Map<string, SessionResponse>([
      [
        SESSION_ELIGIBLE_ID,
        makeSession({
          sessionId: SESSION_ELIGIBLE_ID,
          streams: [
            makeAsset({ streamKind: 'RAW_AUDIO_WAV', sampleRateHz: 4000 }),
            makeAsset({ streamKind: 'SPO2_1HZ_CSV' }),
            makeAsset({ streamKind: 'HR_1HZ_CSV' }),
          ],
        }),
      ],
      [
        SESSION_UNFINALIZED_ID,
        makeSession({
          sessionId: SESSION_UNFINALIZED_ID,
          patientPseudonym: 'ADV_SIM_0002',
          finalizedAt: null,
          streams: [makeAsset({ streamKind: 'SPO2_1HZ_CSV', sessionId: SESSION_UNFINALIZED_ID })],
        }),
      ],
      [
        SESSION_HR_ONLY_ID,
        makeSession({
          sessionId: SESSION_HR_ONLY_ID,
          patientPseudonym: 'ADV_SIM_0003',
          streams: [makeAsset({ streamKind: 'HR_1HZ_CSV', sessionId: SESSION_HR_ONLY_ID })],
        }),
      ],
    ]);

    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      seenUrls.push(url);
      const method = init?.method ?? 'GET';

      if (url === '/api/v1/sessions' && method === 'GET') {
        return Promise.resolve(
          new Response(JSON.stringify(sessionsList), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }

      const detailMatch = url.match(/^\/api\/v1\/sessions\/([0-9a-f-]+)$/i);
      if (detailMatch && method === 'GET') {
        return Promise.resolve(
          new Response(JSON.stringify(detailMap.get(detailMatch[1])), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }

      if (url === `/api/v1/sessions/${SESSION_ELIGIBLE_ID}/simulator/playbacks` && method === 'POST') {
        const body =
          typeof init?.body === 'string'
            ? (JSON.parse(init.body) as { speed?: number })
            : {};
        serverState = makePlaybackState({ speed: body.speed ?? 1 });
        return Promise.resolve(
          new Response(JSON.stringify(serverState), {
            status: 201,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }

      if (
        url === `/api/v1/sessions/${SESSION_ELIGIBLE_ID}/simulator/playbacks/${PLAYBACK_ID}/control` &&
        method === 'POST'
      ) {
        const req = JSON.parse(
          typeof init?.body === 'string' ? init.body : '{}',
        ) as ControlPlaybackRequest;
        controlHistory.push(req);
        if (req.action === 'play') {
          serverState = { ...serverState, state: 'PLAYING' };
        } else if (req.action === 'pause') {
          serverState = { ...serverState, state: 'PAUSED', positionS: 25 };
        } else if (req.action === 'resume') {
          serverState = { ...serverState, state: 'PLAYING' };
        } else if (req.action === 'seek') {
          serverState = { ...serverState, positionS: req.targetS };
        } else if (req.action === 'set_speed') {
          serverState = { ...serverState, speed: req.speed };
        } else if (req.action === 'stop') {
          serverState = { ...serverState, state: 'STOPPED', positionS: 0 };
        } else if (req.action === 'finalize') {
          serverState = { ...serverState, state: 'FINALIZED' };
        }
        return Promise.resolve(
          new Response(JSON.stringify(serverState), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }

      if (
        url === `/api/v1/sessions/${SESSION_ELIGIBLE_ID}/simulator/playbacks/${PLAYBACK_ID}/window` &&
        method === 'POST'
      ) {
        return Promise.resolve(
          new Response(JSON.stringify(makeWindowResponse(serverState.state, serverState.positionS)), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }

      if (
        url === `/api/v1/sessions/${SESSION_ELIGIBLE_ID}/simulator/playbacks/${PLAYBACK_ID}` &&
        method === 'DELETE'
      ) {
        deleteCount += 1;
        return Promise.resolve(new Response(null, { status: 204 }));
      }

      return Promise.resolve(new Response(null, { status: 404 }));
    });

    try {
      renderAuthenticatedApp('/simulator', 'researcher.alpha', ['researcher_analyst']);
      await authenticateViaDialog(user);

      // Select unfinalized session and verify explicit blocking + link to Recordings
      const sessionSelect = await screen.findByLabelText('Recording Session');
      await user.selectOptions(sessionSelect, SESSION_UNFINALIZED_ID);
      await waitFor(() => {
        expect(screen.getByText('Playback Blocked')).toBeInTheDocument();
      });
      expect(screen.getByRole('link', { name: /Inspect \/ Finalize in Recordings/ })).toHaveAttribute(
        'href',
        `/recordings/${SESSION_UNFINALIZED_ID}`,
      );

      // Select HR_1HZ_CSV-only session and confirm blocked
      await user.selectOptions(sessionSelect, SESSION_HR_ONLY_ID);
      await waitFor(() => {
        expect(
          screen.getAllByText(/HR_1HZ_CSV and ANNOTATIONS_JSON cannot initiate playback/).length,
        ).toBeGreaterThanOrEqual(1);
      });

      // Switch to eligible session -> sees SYNTHETIC_SIM provenance & non-streamed HR disclosure
      await user.selectOptions(sessionSelect, SESSION_ELIGIBLE_ID);
      await waitFor(() => {
        expect(screen.getByText('Simulator Eligible')).toBeInTheDocument();
      });
      expect(screen.getByText(/are not loaded or streamed by the simulator/)).toBeInTheDocument();

      // Initialize slot
      await user.click(screen.getByRole('button', { name: 'Initialize Playback Slot' }));
      await waitFor(() => {
        expect(screen.getByText('Virtual Playback Transport')).toBeInTheDocument();
      });

      // Window SVG + gap-preserving SpO2 table rendered
      await waitFor(() => {
        expect(screen.getByText('PCM16 Acoustic Amplitude Envelope Preview')).toBeInTheDocument();
        expect(screen.getAllByTestId('spo2-segment-path')).toHaveLength(2);
        expect(screen.getAllByTestId('spo2-missing-marker')).toHaveLength(1);
        expect(screen.getByText('Missing (null)')).toBeInTheDocument();
        expect(screen.getByRole('columnheader', { name: 'hr_bpm' })).toBeInTheDocument();
      });

      // Play -> PAUSED -> Resume (never sends 'play' in PAUSED!)
      await user.click(screen.getByRole('button', { name: 'Play' }));
      await waitFor(() => {
        expect(screen.getByRole('button', { name: 'Pause' })).toBeInTheDocument();
      });

      await user.click(screen.getByRole('button', { name: 'Pause' }));
      await waitFor(() => {
        expect(screen.getByRole('button', { name: 'Resume' })).toBeInTheDocument();
      });

      // Reject invalid client speed (> 16) before network call
      const speedInput = screen.getByLabelText(/Playback Speed/);
      await user.clear(speedInput);
      await user.type(speedInput, '20');
      await user.click(screen.getByRole('button', { name: 'Apply Speed' }));
      expect(await screen.findByText(/must stay within \[0.125, 16\]x/)).toBeInTheDocument();

      // Valid preset speed 2x
      await user.click(screen.getByRole('button', { name: '2x' }));
      await waitFor(() => {
        expect(screen.getByText('2x speed')).toBeInTheDocument();
      });

      // Resume -> PLAYING
      await user.click(screen.getByRole('button', { name: 'Resume' }));
      await waitFor(() => {
        expect(screen.getByRole('button', { name: 'Pause' })).toBeInTheDocument();
      });

      // Simulate end-of-recording hold via seek to 300s and Refresh Window after pause
      await user.click(screen.getByRole('button', { name: 'Pause' }));
      const seekInput = screen.getByLabelText(/Exact Seek Position/);
      await user.clear(seekInput);
      await user.type(seekInput, '300');
      await user.click(screen.getByRole('button', { name: 'Seek' }));

      await waitFor(() => {
        expect(screen.getByText(/End of recording reached/)).toBeInTheDocument();
        expect(screen.getByRole('button', { name: 'Resume' })).toBeDisabled();
      });

      // Stop rewinds to 0 and disables Stop button in STOPPED state
      await user.click(screen.getByRole('button', { name: /Stop \(Rewind 0s\)/ }));
      await waitFor(() => {
        expect(screen.getByRole('button', { name: /Stop \(Rewind 0s\)/ })).toBeDisabled();
        expect(screen.getByRole('button', { name: 'Play' })).toBeEnabled();
      });

      // Terminal slot freeze confirmation dialog
      await user.click(screen.getByRole('button', { name: 'Freeze Playback Slot' }));
      const freezeDialog = await screen.findByRole('dialog');
      await user.click(within(freezeDialog).getByRole('button', { name: 'Confirm Freeze Slot' }));

      await waitFor(() => {
        expect(screen.getByText(/This playback instance is/)).toBeInTheDocument();
        expect(screen.getByRole('button', { name: 'Play' })).toBeDisabled();
      });

      // Explicit Release Slot calls DELETE
      await user.click(screen.getByRole('button', { name: 'Release Slot' }));
      await waitFor(() => {
        expect(screen.queryByText('Virtual Playback Transport')).not.toBeInTheDocument();
        expect(deleteCount).toBe(1);
      });

      expect(controlHistory.map((c) => c.action)).toEqual([
        'play',
        'pause',
        'set_speed',
        'resume',
        'pause',
        'seek',
        'stop',
        'finalize',
      ]);
      seenUrls.forEach((u) => {
        expect(u).not.toContain('8091');
        expect(u).not.toContain('8090');
      });
    } finally {
      fetchSpy.mockRestore();
    }
  });

  it('handles 501 SIMULATOR_SERVICE_DISABLED, 404 PLAYBACK_INSTANCE_EXPIRED reset without redundant DELETE, and stale /window cancellation', async () => {
    const user = userEvent.setup();
    let failInit501 = true;
    let expireNextWindow = false;
    let deleteCount = 0;
    let serverState = makePlaybackState();
    const deferredWindow: { resolve: ((res: Response) => void) | null } = { resolve: null };
    let firstWindowAborted = false;
    let windowCallCount = 0;

    const session = makeSession({
      streams: [makeAsset({ streamKind: 'SPO2_1HZ_CSV' })],
    });

    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      const method = init?.method ?? 'GET';

      if (url === '/api/v1/sessions' && method === 'GET') {
        return Promise.resolve(
          new Response(JSON.stringify([session]), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }
      if (url === `/api/v1/sessions/${SESSION_ELIGIBLE_ID}` && method === 'GET') {
        return Promise.resolve(
          new Response(JSON.stringify(session), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }
      if (url.endsWith('/simulator/playbacks') && method === 'POST') {
        if (failInit501) {
          failInit501 = false;
          return Promise.resolve(
            new Response(
              JSON.stringify({
                title: 'SIMULATOR_SERVICE_DISABLED',
                detail: 'Simulator service is disabled.',
                status: 501,
                errorCode: 'SIMULATOR_SERVICE_DISABLED',
              }),
              { status: 501, headers: { 'Content-Type': 'application/problem+json' } },
            ),
          );
        }
        serverState = makePlaybackState({ hasAudio: false, wav: null });
        return Promise.resolve(
          new Response(JSON.stringify(serverState), {
            status: 201,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }
      if (url.endsWith('/control') && method === 'POST') {
        serverState = { ...serverState, state: 'STOPPED', positionS: 50 };
        return Promise.resolve(
          new Response(JSON.stringify(serverState), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }
      if (url.endsWith('/window') && method === 'POST') {
        windowCallCount += 1;
        if (expireNextWindow) {
          return Promise.resolve(
            new Response(
              JSON.stringify({
                title: 'PLAYBACK_INSTANCE_EXPIRED',
                detail: 'Playback slot expired.',
                status: 404,
                errorCode: 'PLAYBACK_INSTANCE_EXPIRED',
              }),
              { status: 404, headers: { 'Content-Type': 'application/problem+json' } },
            ),
          );
        }
        if (windowCallCount === 1) {
          init?.signal?.addEventListener('abort', () => {
            firstWindowAborted = true;
          });
          return new Promise<Response>((resolve) => {
            deferredWindow.resolve = resolve;
          });
        }
        return Promise.resolve(
          new Response(JSON.stringify(makeWindowResponse(serverState.state, 50)), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }
      if (url.includes('/simulator/playbacks/') && method === 'DELETE') {
        deleteCount += 1;
        return Promise.resolve(new Response(null, { status: 204 }));
      }
      return Promise.resolve(new Response(null, { status: 404 }));
    });

    try {
      renderAuthenticatedApp('/simulator', 'researcher.alpha', ['researcher_analyst']);
      await authenticateViaDialog(user);

      const initBtn = await screen.findByRole('button', { name: 'Initialize Playback Slot' });
      await user.click(initBtn);

      await waitFor(() => {
        expect(
          screen.getByRole('heading', { level: 2, name: 'SIMULATOR_SERVICE_DISABLED' }),
        ).toBeInTheDocument();
      });

      // Retry init -> succeeds; initial /window stays in-flight
      await user.click(screen.getByRole('button', { name: 'Retry Initialization' }));
      await waitFor(() => {
        expect(screen.getByText('Virtual Playback Transport')).toBeInTheDocument();
      });

      // Trigger control Stop while first /window is in flight -> aborts stale window and ignores it
      await user.click(screen.getByRole('button', { name: /Stop \(Rewind 0s\)/ }));
      await waitFor(() => {
        expect(firstWindowAborted).toBe(true);
        expect(screen.getByText(/50\.00 s/)).toBeInTheDocument();
      });

      // Even if deferred older promise manually resolves with position 0, newer state stays 50.00 s
      deferredWindow.resolve?.(
        new Response(JSON.stringify(makeWindowResponse('READY', 0)), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      );
      expect(screen.getByText(/50\.00 s/)).toBeInTheDocument();

      // Now expire the backend slot and refresh window -> 404 resets slot WITHOUT redundant DELETE
      expireNextWindow = true;
      await user.click(screen.getByRole('button', { name: 'Refresh Window' }));
      await waitFor(() => {
        expect(screen.getByText('Volatile Playback Slot Expired or Missing')).toBeInTheDocument();
      });
      expect(deleteCount).toBe(0);
    } finally {
      fetchSpy.mockRestore();
    }
  });

  it('cleans up active slot via DELETE on unmount and aborts without leaked storage on Sign Out', async () => {
    const user = userEvent.setup();
    let deleteCount = 0;
    const session = makeSession({ streams: [makeAsset({ streamKind: 'SPO2_1HZ_CSV' })] });
    const localSetItemSpy = vi.spyOn(Storage.prototype, 'setItem');

    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      const method = init?.method ?? 'GET';
      if (url === '/api/v1/sessions') {
        return Promise.resolve(
          new Response(JSON.stringify([session]), { status: 200, headers: { 'Content-Type': 'application/json' } }),
        );
      }
      if (url === `/api/v1/sessions/${SESSION_ELIGIBLE_ID}`) {
        return Promise.resolve(
          new Response(JSON.stringify(session), { status: 200, headers: { 'Content-Type': 'application/json' } }),
        );
      }
      if (url.endsWith('/simulator/playbacks') && method === 'POST') {
        return Promise.resolve(
          new Response(JSON.stringify(makePlaybackState({ hasAudio: false })), {
            status: 201,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }
      if (url.endsWith('/window')) {
        return Promise.resolve(
          new Response(JSON.stringify(makeWindowResponse('READY', 0)), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }
      if (method === 'DELETE') {
        deleteCount += 1;
        return Promise.resolve(new Response(null, { status: 204 }));
      }
      return Promise.resolve(new Response(null, { status: 404 }));
    });

    try {
      renderAuthenticatedApp('/simulator', 'researcher.alpha', ['researcher_analyst']);
      await authenticateViaDialog(user);
      await user.click(await screen.findByRole('button', { name: 'Initialize Playback Slot' }));
      await waitFor(() => {
        expect(screen.getByText('Virtual Playback Transport')).toBeInTheDocument();
      });

      // Navigate to Overview -> unmount releases active slot cleanly via DELETE
      await user.click(screen.getByRole('link', { name: 'Overview' }));
      await waitFor(() => {
        expect(screen.getByRole('heading', { level: 1, name: /here’s your workspace/i })).toBeInTheDocument();
        expect(deleteCount).toBe(1);
      });

      // Navigate back, re-init, then Sign Out -> clears local state cleanly without sending DELETE with cleared token
      await user.click(screen.getByRole('link', { name: /Virtual Simulator/ }));
      await user.click(await screen.findByRole('button', { name: 'Initialize Playback Slot' }));
      await waitFor(() => {
        expect(screen.getByText('Virtual Playback Transport')).toBeInTheDocument();
      });
      fireEvent.click(screen.getByRole('button', { name: 'Sign Out' }));
      await waitFor(() => {
        expect(screen.getByRole('heading', { level: 1, name: 'Authentication Required' })).toBeInTheDocument();
      });
      expect(deleteCount).toBe(1);
      expect(localSetItemSpy).not.toHaveBeenCalled();
    } finally {
      fetchSpy.mockRestore();
      localSetItemSpy.mockRestore();
    }
  });

  it('blocks clinician_reviewer and system_admin (without researcher_analyst) cleanly with Role Access Restricted', async () => {
    const user = userEvent.setup();
    const fetchSpy = vi.spyOn(globalThis, 'fetch');

    try {
      renderAuthenticatedApp('/simulator', 'reviewer.one', ['clinician_reviewer', 'system_admin']);
      await authenticateViaDialog(user);

      await waitFor(() => {
        expect(screen.getByRole('heading', { level: 1, name: 'Role Access Restricted' })).toBeInTheDocument();
      });
      expect(fetchSpy).not.toHaveBeenCalled();
    } finally {
      fetchSpy.mockRestore();
    }
  });

  it('prevents A->B->A zombie slots, preserves seek input across 500ms polling, recovers polling after failed control, and surfaces modal/DELETE errors', async () => {
    const user = userEvent.setup();
    let deleteAttempt = 0;
    let windowCallCount = 0;
    let initCallCount = 0;
    let serverPosition = 0;
    let serverState: SimulatorPlaybackState = 'READY';
    let failControlOnce = false;
    let failFinalizeOnce = false;
    let failFirstDelete = true;

    const sessionA = makeSession({
      sessionId: SESSION_ELIGIBLE_ID,
      patientPseudonym: 'ADV_SIM_0001',
      streams: [
        makeAsset({ streamKind: 'RAW_AUDIO_WAV', sampleRateHz: 4000 }),
        makeAsset({ streamKind: 'SPO2_1HZ_CSV' }),
      ],
    });
    const sessionB = makeSession({
      sessionId: SESSION_UNFINALIZED_ID,
      patientPseudonym: 'ADV_SIM_0002',
      streams: [makeAsset({ streamKind: 'SPO2_1HZ_CSV', sessionId: SESSION_UNFINALIZED_ID })],
    });

    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      const method = init?.method ?? 'GET';

      if (url === '/api/v1/sessions' && method === 'GET') {
        return Promise.resolve(
          new Response(JSON.stringify([sessionA, sessionB]), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }
      if (url === `/api/v1/sessions/${SESSION_ELIGIBLE_ID}` && method === 'GET') {
        return Promise.resolve(
          new Response(JSON.stringify(sessionA), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }
      if (url === `/api/v1/sessions/${SESSION_UNFINALIZED_ID}` && method === 'GET') {
        return Promise.resolve(
          new Response(JSON.stringify(sessionB), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }
      if (url.endsWith('/simulator/playbacks') && method === 'POST') {
        initCallCount += 1;
        serverPosition = 0;
        serverState = 'READY';
        return Promise.resolve(
          new Response(
            JSON.stringify(
              makePlaybackState({
                wav: {
                  sampleRateHz: 4000,
                  channels: 2,
                  bitsPerSample: 16,
                  frameCount: 1_200_000,
                  durationS: 300,
                  sha256Hex: 'w'.repeat(64),
                },
              }),
            ),
            { status: 201, headers: { 'Content-Type': 'application/json' } },
          ),
        );
      }
      if (url.endsWith('/control') && method === 'POST') {
        const req = JSON.parse(typeof init?.body === 'string' ? init.body : '{}') as ControlPlaybackRequest;
        if (req.action === 'seek' && failControlOnce) {
          failControlOnce = false;
          return Promise.resolve(
            new Response(
              JSON.stringify({
                title: 'SEEK_OUT_OF_RANGE',
                detail: 'Seek rejected on simulated transient fault.',
                status: 400,
                errorCode: 'SEEK_OUT_OF_RANGE',
              }),
              { status: 400, headers: { 'Content-Type': 'application/problem+json' } },
            ),
          );
        }
        if (req.action === 'finalize' && failFinalizeOnce) {
          failFinalizeOnce = false;
          return Promise.resolve(
            new Response(
              JSON.stringify({
                title: 'CONFLICT',
                detail: 'Transient finalize conflict.',
                status: 409,
                errorCode: 'INVALID_LIFECYCLE_TRANSITION',
              }),
              { status: 409, headers: { 'Content-Type': 'application/problem+json' } },
            ),
          );
        }
        if (req.action === 'play') serverState = 'PLAYING';
        if (req.action === 'pause') serverState = 'PAUSED';
        if (req.action === 'finalize') serverState = 'FINALIZED';
        return Promise.resolve(
          new Response(JSON.stringify(makePlaybackState({ state: serverState, positionS: serverPosition })), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }
      if (url.endsWith('/window') && method === 'POST') {
        windowCallCount += 1;
        if (serverState === 'PLAYING') {
          serverPosition += 0.5;
        }
        const stereoWin = makeWindowResponse(serverState, serverPosition);
        stereoWin.audio = {
          startS: serverPosition,
          endS: serverPosition + 5,
          startFrame: Math.floor(serverPosition * 4000),
          frameCount: 2,
          sampleRateHz: 4000,
          channels: 2,
          sourceSha256: 'w'.repeat(64),
          pcm16Base64: encodePcm16Base64([1000, -1000, 2000, -2000]),
        };
        return Promise.resolve(
          new Response(JSON.stringify(stereoWin), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }
      if (method === 'DELETE') {
        deleteAttempt += 1;
        if (failFirstDelete) {
          failFirstDelete = false;
          return Promise.resolve(
            new Response(
              JSON.stringify({ title: 'Busy', detail: 'Delete temporarily failed', status: 503 }),
              { status: 503, headers: { 'Content-Type': 'application/problem+json' } },
            ),
          );
        }
        return Promise.resolve(new Response(null, { status: 204 }));
      }
      return Promise.resolve(new Response(null, { status: 404 }));
    });

    try {
      // Mount inside StrictMode to confirm zero automatic slot initialization on double-mount
      const queryClient = createAppQueryClient();
      const routes = createAppRoutes({
        queryClient,
        authAdapterOverride: {
          mode: 'local-dev',
          label: 'Local Dev Auth',
          signIn: () =>
            Promise.resolve({
              accessToken: 'header.payload.sig',
              expiresAtMs: Date.now() + 600_000,
              session: {
                sessionId: 'sess-sim-strict',
                subject: 'researcher.alpha',
                roles: ['researcher_analyst'],
                issuer: 'somnisense-local-dev',
                issuedAtIso: new Date().toISOString(),
                expiresAtIso: new Date(Date.now() + 600_000).toISOString(),
                authMode: 'local-dev',
              },
            }),
          signOut: () => {},
        },
      });
      const router = createMemoryRouter(routes, { initialEntries: ['/simulator'] });
      render(
        <StrictMode>
          <RouterProvider router={router} />
        </StrictMode>,
      );

      await authenticateViaDialog(user);
      expect(await screen.findByRole('button', { name: 'Initialize Playback Slot' })).toBeInTheDocument();
      expect(initCallCount).toBe(0);

      await user.click(screen.getByRole('button', { name: 'Initialize Playback Slot' }));
      await waitFor(() => {
        expect(screen.getByText('Channel 1')).toBeInTheDocument();
        expect(screen.getByText('Channel 2')).toBeInTheDocument();
      });

      // Switch A -> B -> A must release A cleanly and never resurrect a zombie slot for A
      const selectEl = screen.getByLabelText('Recording Session');
      await user.selectOptions(selectEl, SESSION_UNFINALIZED_ID);
      await waitFor(() => {
        expect(deleteAttempt).toBe(1);
      });
      await user.selectOptions(selectEl, SESSION_ELIGIBLE_ID);
      expect(await screen.findByRole('button', { name: 'Initialize Playback Slot' })).toBeInTheDocument();
      expect(screen.queryByText('Virtual Playback Transport')).not.toBeInTheDocument();

      // Re-init on A, start PLAYING -> verify 500ms polling advances AND user's seek input stays intact
      failFirstDelete = true;
      await user.click(screen.getByRole('button', { name: 'Initialize Playback Slot' }));
      await user.click(await screen.findByRole('button', { name: 'Play' }));

      const seekInput = screen.getByLabelText(/Exact Seek Position/);
      await user.clear(seekInput);
      await user.type(seekInput, '142');

      const callsBeforePoll = windowCallCount;
      await waitFor(
        () => {
          expect(windowCallCount).toBeGreaterThanOrEqual(callsBeforePoll + 2);
        },
        { timeout: 2500 },
      );
      expect((seekInput as HTMLInputElement).value).toBe('142');

      // Failed sendControl while PLAYING restarts polling instead of freezing it
      failControlOnce = true;
      const callsBeforeFailedSeek = windowCallCount;
      await user.click(screen.getByRole('button', { name: 'Seek' }));
      expect(
        await screen.findByRole('heading', { level: 2, name: 'SEEK_OUT_OF_RANGE' }),
      ).toBeInTheDocument();
      await waitFor(
        () => {
          expect(windowCallCount).toBeGreaterThan(callsBeforeFailedSeek);
        },
        { timeout: 2500 },
      );

      // Failed Release Slot DELETE keeps transport mounted and shows error; retry DELETE succeeds
      await user.click(screen.getByRole('button', { name: 'Release Slot' }));
      expect(await screen.findByText('SERVICE_UNAVAILABLE')).toBeInTheDocument();
      expect(screen.getByText('Virtual Playback Transport')).toBeInTheDocument();

      // Test Finalize modal surfaces error inside modal before succeeding on second click
      failFinalizeOnce = true;
      await user.click(screen.getByRole('button', { name: 'Freeze Playback Slot' }));
      const modal = await screen.findByRole('dialog');
      await user.click(within(modal).getByRole('button', { name: 'Confirm Freeze Slot' }));
      expect(
        await within(modal).findByRole('heading', {
          level: 2,
          name: /CONFLICT|INVALID_LIFECYCLE_TRANSITION/,
        }),
      ).toBeInTheDocument();

      await user.click(screen.getByRole('button', { name: 'Cancel' }));
      await user.click(screen.getByRole('button', { name: 'Release Slot' }));
      await waitFor(() => {
        expect(screen.queryByText('Virtual Playback Transport')).not.toBeInTheDocument();
      });
    } finally {
      fetchSpy.mockRestore();
    }
  });
});
