import { describe, expect, it, vi } from 'vitest';
import { ApiClient, type UploadProgressEvent } from '@/lib/api';
import {
  formatDurationSeconds,
  MAX_AUDIO_BYTES,
  MAX_TEXT_ASSET_BYTES,
  preflightValidateStreamFile,
  validateCreateSessionDraft,
} from '@/lib/recordings';

interface FakeXhrInstance {
  method: string;
  url: string;
  headers: Record<string, string>;
  timeout: number;
  status: number;
  responseText: string;
  responseHeaders: Record<string, string>;
  sentBody: Document | XMLHttpRequestBodyInit | null;
  aborted: boolean;
  upload: {
    onprogress: ((e: ProgressEvent<EventTarget>) => void) | null;
  };
  onload: (() => void) | null;
  onerror: (() => void) | null;
  onabort: (() => void) | null;
  ontimeout: (() => void) | null;
  open: (method: string, url: string) => void;
  setRequestHeader: (k: string, v: string) => void;
  getResponseHeader: (k: string) => string | null;
  send: (body: Document | XMLHttpRequestBodyInit | null) => void;
  abort: () => void;
}

function makeFakeWav(chunksBeforeFmt: 'none' | 'junk' = 'none'): File {
  const buf = new ArrayBuffer(64);
  const view = new DataView(buf);
  const bytes = new Uint8Array(buf);
  const writeAscii = (offset: number, s: string) => {
    for (let i = 0; i < s.length; i += 1) bytes[offset + i] = s.charCodeAt(i);
  };
  writeAscii(0, 'RIFF');
  view.setUint32(4, 56, true);
  writeAscii(8, 'WAVE');
  if (chunksBeforeFmt === 'junk') {
    writeAscii(12, 'JUNK');
    view.setUint32(16, 4, true);
    writeAscii(24, 'fmt ');
    view.setUint32(28, 16, true);
  } else {
    writeAscii(12, 'fmt ');
    view.setUint32(16, 16, true);
    view.setUint16(20, 1, true);
    view.setUint16(22, 1, true);
    view.setUint32(24, 4000, true);
  }
  return new File([buf], 'night.wav', { type: 'audio/wav' });
}

describe('M1-D2 session validation, file pre-checks, and FormData XHR uploads', () => {
  it('validates CreateSessionRequest drafts including cohort-pseudonym coupling', () => {
    const valid = validateCreateSessionDraft({
      patientPseudonym: 'ADV_SIM_0001',
      cohortOrigin: 'SYNTHETIC_SIM',
      syncContract: 'CONTRACT_A_RETROSPECTIVE',
      durationSeconds: '600',
      syncSlope: '1.0',
      syncInterceptS: '0',
    });
    expect(valid.payload).toEqual({
      patientPseudonym: 'ADV_SIM_0001',
      cohortOrigin: 'SYNTHETIC_SIM',
      syncContract: 'CONTRACT_A_RETROSPECTIVE',
      durationSeconds: 600,
      syncSlope: 1,
      syncInterceptS: 0,
    });
    expect(valid.warnings).toEqual([]);

    const mismatch = validateCreateSessionDraft({
      patientPseudonym: 'ADV_APSAA_0001',
      cohortOrigin: 'SYNTHETIC_SIM',
      syncContract: 'CONTRACT_B_STREAMING',
      durationSeconds: '0',
      syncSlope: '20',
      syncInterceptS: '',
    });
    expect(mismatch.payload).toBeNull();
    expect(mismatch.fieldErrors.patientPseudonym).toContain('ADV_SIM_');
    expect(mismatch.fieldErrors.syncSlope).toBeDefined();
    expect(mismatch.warnings).toHaveLength(2);
    expect(formatDurationSeconds(119.99)).toBe('2m 0s (119.99 s)');
  });

  it('pre-flight validates WAV headers (allowing JUNK chunks), CSV columns, JSON prefix, and size caps', async () => {
    const emptyFile = new File([], 'empty.wav');
    expect((await preflightValidateStreamFile('RAW_AUDIO_WAV', emptyFile)).valid).toBe(false);

    const badWav = new File([new Uint8Array(64)], 'bad.wav');
    expect((await preflightValidateStreamFile('RAW_AUDIO_WAV', badWav)).valid).toBe(false);

    const junkWav = makeFakeWav('junk');
    expect((await preflightValidateStreamFile('RAW_AUDIO_WAV', junkWav)).valid).toBe(true);

    const goodCsv = new File(['t_rel_s,spo2\n0,97\n1,96\n'], 'spo2.csv');
    const csvRes = await preflightValidateStreamFile('SPO2_1HZ_CSV', goodCsv);
    expect(csvRes.valid).toBe(true);
    expect(csvRes.warnings).toHaveLength(0);

    const numericHdrCsv = new File(['0,97\n1,96\n'], 'nohdr.csv');
    const numCsvRes = await preflightValidateStreamFile('SPO2_1HZ_CSV', numericHdrCsv);
    expect(numCsvRes.valid).toBe(true);
    expect(numCsvRes.warnings[0]).toContain('non-numeric header');

    const oneColCsv = new File(['spo2\n97\n'], 'bad.csv');
    expect((await preflightValidateStreamFile('SPO2_1HZ_CSV', oneColCsv)).valid).toBe(false);

    const badJson = new File(['not-json'], 'ann.json');
    expect((await preflightValidateStreamFile('ANNOTATIONS_JSON', badJson)).valid).toBe(false);

    const oversizedCsv = {
      name: 'huge.csv',
      size: MAX_TEXT_ASSET_BYTES + 1,
      slice: () => new Blob([]),
    } as unknown as File;
    expect((await preflightValidateStreamFile('SPO2_1HZ_CSV', oversizedCsv)).valid).toBe(false);

    const nearLimitWav = {
      name: 'max.wav',
      size: MAX_AUDIO_BYTES - 10,
      slice: () => makeFakeWav().slice(0, 44),
    } as unknown as File;
    const nearRes = await preflightValidateStreamFile('RAW_AUDIO_WAV', nearLimitWav);
    expect(nearRes.valid).toBe(true);
    expect(nearRes.warnings[0]).toContain('413');
  });

  it('sends FormData via XHR PUT without manual Content-Type, emits progress, handles cancel, and guards stale 401', async () => {
    const OriginalXhr = globalThis.XMLHttpRequest;
    const instances: FakeXhrInstance[] = [];

    class MockXhr implements FakeXhrInstance {
      method = '';
      url = '';
      headers: Record<string, string> = {};
      timeout = 0;
      status = 0;
      responseText = '';
      responseHeaders: Record<string, string> = {};
      sentBody: Document | XMLHttpRequestBodyInit | null = null;
      aborted = false;
      upload = { onprogress: null as ((e: ProgressEvent<EventTarget>) => void) | null };
      onload: (() => void) | null = null;
      onerror: (() => void) | null = null;
      onabort: (() => void) | null = null;
      ontimeout: (() => void) | null = null;

      constructor() {
        instances.push(this);
      }
      open(method: string, url: string) {
        this.method = method;
        this.url = url;
      }
      setRequestHeader(k: string, v: string) {
        this.headers[k] = v;
      }
      getResponseHeader(k: string) {
        return this.responseHeaders[k.toLowerCase()] ?? null;
      }
      send(body: Document | XMLHttpRequestBodyInit | null) {
        this.sentBody = body;
      }
      abort() {
        this.aborted = true;
        this.onabort?.();
      }
    }

    globalThis.XMLHttpRequest = MockXhr as unknown as typeof XMLHttpRequest;

    try {
      let currentToken: string | null = 'tok-1';
      const onUnauthorized = vi.fn();
      const client = new ApiClient({
        getAccessToken: () => currentToken,
        isTokenExpired: () => false,
        onUnauthorized,
      });

      const progressEvents: UploadProgressEvent[] = [];
      const wavFile = makeFakeWav();
      const sid = '11111111-1111-1111-1111-111111111111';
      const uploadPromise = client.uploadSessionStream(sid, 'RAW_AUDIO_WAV', wavFile, {
        onProgress: (ev) => progressEvents.push(ev),
      });

      const xhr1 = instances[0];
      expect(xhr1.method).toBe('PUT');
      expect(xhr1.url).toBe(`/api/v1/sessions/${sid}/streams/RAW_AUDIO_WAV`);
      expect(xhr1.headers.Authorization).toBe('Bearer tok-1');
      expect(Object.keys(xhr1.headers).some((k) => k.toLowerCase() === 'content-type')).toBe(false);
      expect(xhr1.sentBody).toBeInstanceOf(FormData);
      expect((xhr1.sentBody as FormData).get('file')).toBe(wavFile);

      xhr1.upload.onprogress?.({
        lengthComputable: true,
        loaded: 32,
        total: 64,
      } as ProgressEvent<EventTarget>);
      expect(progressEvents).toEqual([
        { loaded: 32, total: 64, percent: 50, lengthComputable: true },
      ]);

      xhr1.status = 201;
      xhr1.responseHeaders = { 'content-type': 'application/json' };
      xhr1.responseText = JSON.stringify({
        assetId: '22222222-2222-2222-2222-222222222222',
        sessionId: sid,
        streamKind: 'RAW_AUDIO_WAV',
        sha256Hex: 'a'.repeat(64),
        byteSize: 64,
        sampleRateHz: 4000,
        createdAt: '2026-12-06T00:00:00Z',
        idempotentReplay: false,
        checksumVerified: true,
      });
      xhr1.onload?.();

      const asset = await uploadPromise;
      expect(asset.streamKind).toBe('RAW_AUDIO_WAV');

      // Abort cancels upload cleanly
      const abortCtrl = new AbortController();
      const canceledPromise = client.uploadSessionStream(sid, 'SPO2_1HZ_CSV', wavFile, {
        signal: abortCtrl.signal,
      });
      abortCtrl.abort();
      await expect(canceledPromise).rejects.toMatchObject({
        kind: 'aborted',
        code: 'REQUEST_ABORTED',
      });
      expect(instances[1].aborted).toBe(true);

      // Stale-token 401 on XHR does not clear newer token
      const stalePromise = client.uploadSessionStream(sid, 'SPO2_1HZ_CSV', wavFile);
      const xhr3 = instances[2];
      currentToken = 'tok-2';
      xhr3.status = 401;
      xhr3.responseHeaders = { 'content-type': 'application/problem+json' };
      xhr3.responseText = JSON.stringify({
        title: 'Authentication required',
        detail: 'http://127.0.0.1:8090 expired',
        status: 401,
      });
      xhr3.onload?.();

      await expect(stalePromise).rejects.toMatchObject({ status: 401 });
      expect(onUnauthorized).not.toHaveBeenCalled();
    } finally {
      globalThis.XMLHttpRequest = OriginalXhr;
    }
  });
});
