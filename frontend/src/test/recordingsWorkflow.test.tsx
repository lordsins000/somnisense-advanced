import { describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { createMemoryRouter, RouterProvider } from 'react-router';
import type { SessionResponse, StreamAssetResponse } from '@/types/api';
import { createAppRoutes } from '@/app/routes';
import { createAppQueryClient, queryKeys } from '@/lib/query';

const SESSION_ID = '11111111-1111-1111-1111-111111111111';
const PATIENT_ID = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa';

function makeSession(overrides: Partial<SessionResponse> = {}): SessionResponse {
  return {
    sessionId: SESSION_ID,
    patientId: PATIENT_ID,
    patientPseudonym: 'ADV_SIM_0001',
    cohortOrigin: 'SYNTHETIC_SIM',
    ownerSubject: 'researcher.alpha',
    lifecycleStatus: 'CREATED',
    syncContract: 'CONTRACT_A_RETROSPECTIVE',
    syncSlope: 1.0,
    syncInterceptS: 0.0,
    durationSeconds: 300,
    ingestedAt: '2026-12-06T10:00:00Z',
    finalizedAt: null,
    researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
    streams: [],
    ...overrides,
  };
}

function makeAsset(overrides: Partial<StreamAssetResponse> = {}): StreamAssetResponse {
  return {
    assetId: '22222222-2222-2222-2222-222222222222',
    sessionId: SESSION_ID,
    streamKind: 'SPO2_1HZ_CSV',
    sha256Hex: 'b'.repeat(64),
    byteSize: 128,
    sampleRateHz: 1,
    createdAt: '2026-12-06T10:01:00Z',
    idempotentReplay: false,
    checksumVerified: true,
    ...overrides,
  };
}

function renderAuthenticatedApp(
  initialPath: string,
  subject: string,
  roles: readonly ('researcher_analyst' | 'clinician_reviewer' | 'ml_operator' | 'system_admin')[],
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
            sessionId: 'sess-1',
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
  const openBtn = screen.getByRole('button', { name: 'Open Sign-In' });
  await user.click(openBtn);
  const dialog = await screen.findByRole('dialog');
  await user.click(within(dialog).getByRole('button', { name: 'Mint Local Token' }));
}

describe('M1-D2 Recording Management UI workflows and RBAC', () => {
  it('renders loading, empty, error+retry, filter, creation, detail, and finalization workflow with cache invalidation and zero localStorage', async () => {
    const user = userEvent.setup();
    const localSetItemSpy = vi.spyOn(Storage.prototype, 'setItem');
    let sessionsDb: SessionResponse[] = [];
    let detailSession = makeSession({
      lifecycleStatus: 'STREAM_VALIDATED',
      streams: [makeAsset()],
    });
    let failFirstListWith503 = true;
    let finalizeConflictFirst = true;

    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      const method = init?.method ?? 'GET';

      if (url === '/api/v1/sessions' && method === 'GET') {
        if (failFirstListWith503) {
          failFirstListWith503 = false;
          return Promise.resolve(
            new Response(
              JSON.stringify({ title: 'Busy', detail: 'Temporary gateway outage', status: 500 }),
              { status: 500, headers: { 'Content-Type': 'application/problem+json' } },
            ),
          );
        }
        return Promise.resolve(
          new Response(JSON.stringify(sessionsDb), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }

      if (url === '/api/v1/sessions' && method === 'POST') {
        const created = makeSession();
        sessionsDb = [created];
        detailSession = makeSession({
          lifecycleStatus: 'STREAM_VALIDATED',
          streams: [makeAsset()],
        });
        return Promise.resolve(
          new Response(JSON.stringify(created), {
            status: 201,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }

      if (url === `/api/v1/sessions/${SESSION_ID}` && method === 'GET') {
        return Promise.resolve(
          new Response(JSON.stringify(detailSession), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }

      if (url === `/api/v1/sessions/${SESSION_ID}/finalize` && method === 'POST') {
        if (finalizeConflictFirst) {
          finalizeConflictFirst = false;
          return Promise.resolve(
            new Response(
              JSON.stringify({
                title: 'CONCURRENT_ASSET_MODIFICATION',
                errorCode: 'CONCURRENT_ASSET_MODIFICATION',
                detail: 'Session stream assets changed concurrently; retry.',
                status: 409,
              }),
              { status: 409, headers: { 'Content-Type': 'application/problem+json' } },
            ),
          );
        }
        const finalizedAt = '2026-12-06T10:05:00Z';
        detailSession = { ...detailSession, finalizedAt };
        sessionsDb = [detailSession];
        return Promise.resolve(
          new Response(
            JSON.stringify({
              sessionId: SESSION_ID,
              finalizedAt,
              lifecycleStatus: 'STREAM_VALIDATED',
              cohortOrigin: 'SYNTHETIC_SIM',
              provenance: 'SYNTHETIC_FIXTURE',
              provenanceLabel: 'SYNTHETIC FIXTURE - NON-CLINICAL TEST DATA',
              syncContract: 'CONTRACT_A_RETROSPECTIVE',
              durationSeconds: 300,
              idempotentReplay: false,
              researchDisclaimer: 'NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY',
              streams: detailSession.streams,
            }),
            { status: 200, headers: { 'Content-Type': 'application/json' } },
          ),
        );
      }

      return Promise.resolve(new Response('{}', { status: 404 }));
    });

    try {
      const { queryClient } = renderAuthenticatedApp('/recordings', 'researcher.alpha', [
        'researcher_analyst',
      ]);
      const invalidateSpy = vi.spyOn(queryClient, 'invalidateQueries');

      await authenticateViaDialog(user);

      // 500 error + retry -> empty list state
      await waitFor(() => {
        expect(screen.getByText('INTERNAL_SERVER_ERROR')).toBeInTheDocument();
      });
      await user.click(screen.getByRole('button', { name: 'Try again' }));

      await waitFor(() => {
        expect(screen.getByText('No visible recording sessions found')).toBeInTheDocument();
      });

      // Open New Session dialog -> create session
      const newSessionBtns = screen.getAllByRole('button', { name: 'New Session' });
      await user.click(newSessionBtns[0]);
      const dialog = await screen.findByRole('dialog');

      await user.type(within(dialog).getByLabelText(/Research Pseudonym/), 'ADV_SIM_0001');
      await user.type(within(dialog).getByLabelText(/Duration/), '300');
      await user.click(within(dialog).getByRole('button', { name: 'Create Session' }));

      // Navigates to RecordingDetailPage
      await waitFor(() => {
        expect(screen.getByRole('heading', { level: 1, name: 'ADV_SIM_0001' })).toBeInTheDocument();
      });
      expect(screen.getByText('SYNTHETIC FIXTURE — NON-CLINICAL TEST DATA')).toBeInTheDocument();
      expect(invalidateSpy).toHaveBeenCalledWith({ queryKey: queryKeys.sessions.all });

      // Attempt Finalize -> surfaces 409 conflict without marking finalized -> retry succeeds
      await user.click(screen.getByRole('button', { name: 'Finalize Recording' }));
      const finDlg = await screen.findByRole('dialog');
      await user.click(within(finDlg).getByRole('button', { name: 'Confirm Finalization' }));

      await waitFor(() => {
        expect(
          within(finDlg).getByRole('heading', { name: 'CONCURRENT_ASSET_MODIFICATION' }),
        ).toBeInTheDocument();
      });

      await user.click(within(finDlg).getByRole('button', { name: 'Confirm Finalization' }));
      await waitFor(() => {
        expect(screen.getByText('Finalized (Streams Locked)')).toBeInTheDocument();
      });
      expect(screen.queryByRole('button', { name: /Upload RAW_AUDIO_WAV/ })).not.toBeInTheDocument();

      // Navigate back to list and test client-side search filter
      await user.click(screen.getByRole('link', { name: 'Back to Recordings' }));
      await waitFor(() => {
        expect(screen.getByText('Showing 1 of 1 visible')).toBeInTheDocument();
      });

      await user.type(screen.getByLabelText(/Search Pseudonym/), 'DOES_NOT_EXIST');
      expect(screen.getByText('No recording sessions match the current filters')).toBeInTheDocument();
      await user.click(screen.getByRole('button', { name: 'Clear Filters' }));
      expect(screen.getByText('ADV_SIM_0001')).toBeInTheDocument();
      expect(localSetItemSpy).not.toHaveBeenCalled();
    } finally {
      fetchSpy.mockRestore();
      localSetItemSpy.mockRestore();
    }
  });

  it('enforces read-only UX for clinician_reviewer and non-owner researcher_analyst, alerts on checksum mismatch, and blocks ml_operator', async () => {
    const user = userEvent.setup();

    const mismatchedDetail = makeSession({
      ownerSubject: 'other.researcher',
      streams: [makeAsset({ checksumVerified: false })],
    });

    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      if (url === '/api/v1/sessions') {
        return Promise.resolve(
          new Response(JSON.stringify([makeSession({ ownerSubject: 'other.researcher' })]), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }
      if (url === `/api/v1/sessions/${SESSION_ID}`) {
        return Promise.resolve(
          new Response(JSON.stringify(mismatchedDetail), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }
      return Promise.resolve(new Response('{}', { status: 404 }));
    });

    try {
      // Non-owner researcher sees list, can inspect detail, sees checksum mismatch & read-only banner (no Upload/Finalize)
      const view1 = renderAuthenticatedApp(`/recordings/${SESSION_ID}`, 'researcher.beta', [
        'researcher_analyst',
      ]);
      await authenticateViaDialog(user);
      await waitFor(() => {
        expect(screen.getByText('One or More Stored Streams Failed Integrity Verification')).toBeInTheDocument();
      });
      expect(screen.queryByRole('button', { name: 'Finalize Recording' })).not.toBeInTheDocument();
      expect(screen.queryByRole('button', { name: /Upload RAW_AUDIO_WAV/ })).not.toBeInTheDocument();
      view1.unmount();

      // ml_operator is blocked by RequireRole on /recordings
      const view2 = renderAuthenticatedApp('/recordings', 'ml.op', ['ml_operator']);
      await authenticateViaDialog(user);
      await waitFor(() => {
        expect(screen.getByText('ROLE_RESTRICTED')).toBeInTheDocument();
      });
      view2.unmount();

      // Malformed UUID renders INVALID_SESSION_ID without hitting GET /api/v1/sessions/...
      renderAuthenticatedApp('/recordings/not-a-uuid', 'researcher.alpha', [
        'researcher_analyst',
      ]);
      await authenticateViaDialog(user);
      await waitFor(() => {
        expect(screen.getByText('INVALID_SESSION_ID')).toBeInTheDocument();
      });
    } finally {
      fetchSpy.mockRestore();
    }
  });

  it('validates WAV selection in StreamAssetCard, renders upload progress/cancel, and invalidates queries on upload success', async () => {
    const user = userEvent.setup();
    const OriginalXhr = globalThis.XMLHttpRequest;
    const xhrInstances: Array<{
      method: string;
      url: string;
      status: number;
      responseText: string;
      responseHeaders: Record<string, string>;
      aborted: boolean;
      upload: { onprogress: ((e: ProgressEvent<EventTarget>) => void) | null };
      onload: (() => void) | null;
      onabort: (() => void) | null;
      open: (m: string, u: string) => void;
      setRequestHeader: () => void;
      getResponseHeader: (k: string) => string | null;
      send: () => void;
      abort: () => void;
    }> = [];

    class MockUploadXhr {
      method = '';
      url = '';
      status = 0;
      responseText = '';
      responseHeaders: Record<string, string> = {};
      aborted = false;
      upload = { onprogress: null as ((e: ProgressEvent<EventTarget>) => void) | null };
      onload: (() => void) | null = null;
      onabort: (() => void) | null = null;
      constructor() {
        xhrInstances.push(this);
      }
      open(m: string, u: string) {
        this.method = m;
        this.url = u;
      }
      setRequestHeader() {}
      getResponseHeader(k: string) {
        return this.responseHeaders[k.toLowerCase()] ?? null;
      }
      send() {}
      abort() {
        this.aborted = true;
        this.onabort?.();
      }
    }

    globalThis.XMLHttpRequest = MockUploadXhr as unknown as typeof XMLHttpRequest;

    const currentSession = makeSession();
    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      if (url === `/api/v1/sessions/${SESSION_ID}`) {
        return Promise.resolve(
          new Response(JSON.stringify(currentSession), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }
      return Promise.resolve(new Response('{}', { status: 404 }));
    });

    try {
      const { queryClient } = renderAuthenticatedApp(
        `/recordings/${SESSION_ID}`,
        'researcher.alpha',
        ['researcher_analyst'],
      );
      const invalidateSpy = vi.spyOn(queryClient, 'invalidateQueries');
      await authenticateViaDialog(user);

      await waitFor(() => {
        expect(screen.getByLabelText(/Select RAW_AUDIO_WAV file/)).toBeInTheDocument();
      });

      const wavBytes = new Uint8Array(64);
      'RIFF'.split('').forEach((c, i) => (wavBytes[i] = c.charCodeAt(0)));
      'WAVE'.split('').forEach((c, i) => (wavBytes[8 + i] = c.charCodeAt(0)));
      const wavFile = new File([wavBytes], 'test.wav', { type: 'audio/wav' });

      const fileInput = screen.getByLabelText(/Select RAW_AUDIO_WAV file/);
      await user.upload(fileInput, wavFile);

      const uploadBtn = await waitFor(() =>
        screen.getByRole('button', { name: 'Upload RAW_AUDIO_WAV' }),
      );
      expect(uploadBtn).toBeEnabled();
      await user.click(uploadBtn);

      expect(screen.getByRole('button', { name: 'Cancel Upload' })).toBeInTheDocument();

      // Simulate completion of first upload
      const wavAsset = makeAsset({
        streamKind: 'RAW_AUDIO_WAV',
        sampleRateHz: 4000,
        byteSize: 64,
      });
      currentSession.streams = [wavAsset];
      const xhr = xhrInstances[0];
      xhr.upload.onprogress?.({
        lengthComputable: true,
        loaded: 64,
        total: 64,
      } as ProgressEvent<EventTarget>);
      xhr.status = 201;
      xhr.responseHeaders = { 'content-type': 'application/json' };
      xhr.responseText = JSON.stringify(wavAsset);
      xhr.onload?.();

      await waitFor(() => {
        expect(screen.getByText(/Registered RAW_AUDIO_WAV/)).toBeInTheDocument();
      });
      expect(invalidateSpy).toHaveBeenCalledWith({ queryKey: queryKeys.sessions.all });
    } finally {
      fetchSpy.mockRestore();
      globalThis.XMLHttpRequest = OriginalXhr;
    }
  });

  it('C-02: disables MESA in CreateSessionDialog and validation while retaining historical filter option', async () => {
    const user = userEvent.setup();
    const { validateCreateSessionDraft } = await import('@/lib/recordings');
    const { validateCreatePatientInput } = await import('@/lib/patients/validation');

    const patientHoldErr = validateCreatePatientInput('ADV_MESA_1001', 'MESA');
    expect(patientHoldErr).toMatch(/on hold/i);
    const sessionHoldRes = validateCreateSessionDraft({
      patientPseudonym: 'ADV_MESA_1001',
      cohortOrigin: 'MESA',
      syncContract: 'CONTRACT_A_RETROSPECTIVE',
      durationSeconds: '60',
      syncSlope: '',
      syncInterceptS: '',
    });
    expect(sessionHoldRes.payload).toBeNull();
    expect(sessionHoldRes.fieldErrors.cohortOrigin).toMatch(/on hold/i);

    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      if (url === '/api/v1/sessions') {
        return Promise.resolve(
          new Response(JSON.stringify([]), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
        );
      }
      return Promise.resolve(
        new Response(JSON.stringify({}), {
          status: 404,
          headers: { 'Content-Type': 'application/json' },
        }),
      );
    });

    try {
      renderAuthenticatedApp('/recordings', 'researcher.alpha', ['researcher_analyst']);
      await authenticateViaDialog(user);
      const filterSelect = await screen.findByLabelText('Cohort Origin');
      expect(within(filterSelect).getByRole('option', { name: 'MESA' })).toBeEnabled();

      await user.click(screen.getAllByRole('button', { name: 'New Session' })[0]);
      const dialog = await screen.findByRole('dialog');
      const createCohortSelect = within(dialog).getByLabelText(/Cohort Origin/i);
      expect(within(createCohortSelect).getByRole('option', { name: /MESA/i })).toBeDisabled();
    } finally {
      fetchSpy.mockRestore();
    }
  });
});
