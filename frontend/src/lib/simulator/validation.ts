import type { SimulatorControlAction, SimulatorPlaybackState } from '@/types/api';
import { ApiClientError } from '@/lib/api';

export const MIN_PLAYBACK_SPEED = 0.125;
export const MAX_PLAYBACK_SPEED = 16.0;
export const DEFAULT_PLAYBACK_SPEED = 1.0;
export const PLAYBACK_SPEED_PRESETS: readonly number[] = [
  0.125,
  0.25,
  0.5,
  1,
  2,
  4,
  8,
  16,
] as const;

export const MAX_WINDOW_SECONDS = 10.0;
export const DEFAULT_WINDOW_SECONDS = 5.0;
export const WINDOW_DURATION_PRESETS: readonly number[] = [1, 2, 5, 10] as const;

export const PLAYBACK_POLL_INTERVAL_MS = 500;
export const MAX_WINDOW_AUDIO_FRAMES = 480_000;
export const MAX_WINDOW_CSV_ROWS = 10_000;

export const TRANSITION_TABLE: Readonly<
  Record<SimulatorPlaybackState, readonly SimulatorControlAction[]>
> = {
  READY: ['play', 'seek', 'set_speed', 'stop', 'finalize'],
  PLAYING: ['pause', 'seek', 'set_speed', 'stop', 'finalize'],
  PAUSED: ['resume', 'seek', 'set_speed', 'stop', 'finalize'],
  STOPPED: ['play', 'seek', 'set_speed', 'finalize'],
  FINALIZED: [],
};

export function getAllowedActionsForState(
  state: SimulatorPlaybackState,
): readonly SimulatorControlAction[] {
  return TRANSITION_TABLE[state];
}

export function isActionAllowedInState(
  state: SimulatorPlaybackState,
  action: SimulatorControlAction,
): boolean {
  return TRANSITION_TABLE[state].includes(action);
}

export interface NumericValidationResult {
  valid: boolean;
  value: number | null;
  error: string | null;
}

function parseNumericInput(raw: number | string): number | null {
  if (typeof raw === 'string') {
    const trimmed = raw.trim();
    if (trimmed.length === 0) {
      return null;
    }
    const num = Number(trimmed);
    return Number.isFinite(num) ? num : null;
  }
  return Number.isFinite(raw) ? raw : null;
}

export function validatePlaybackSpeed(raw: number | string): NumericValidationResult {
  const num = parseNumericInput(raw);
  if (num === null) {
    return {
      valid: false,
      value: null,
      error: 'Playback speed must be a finite numeric multiplier.',
    };
  }
  if (num < MIN_PLAYBACK_SPEED || num > MAX_PLAYBACK_SPEED) {
    return {
      valid: false,
      value: null,
      error: `Playback speed must stay within [${MIN_PLAYBACK_SPEED}, ${MAX_PLAYBACK_SPEED}]x.`,
    };
  }
  return { valid: true, value: num, error: null };
}

export function validateSeekTarget(
  raw: number | string,
  durationS: number,
): NumericValidationResult {
  const num = parseNumericInput(raw);
  if (num === null) {
    return {
      valid: false,
      value: null,
      error: 'Seek target must be a finite timestamp in seconds.',
    };
  }
  if (num < 0 || num > durationS) {
    return {
      valid: false,
      value: null,
      error: `Seek target must stay within [0, ${durationS.toFixed(2)}] s.`,
    };
  }
  return { valid: true, value: num, error: null };
}

export function validateWindowDuration(raw: number | string): NumericValidationResult {
  const num = parseNumericInput(raw);
  if (num === null) {
    return {
      valid: false,
      value: null,
      error: 'Window duration must be a finite positive number of seconds.',
    };
  }
  if (num <= 0 || num > MAX_WINDOW_SECONDS) {
    return {
      valid: false,
      value: null,
      error: `Window duration must satisfy 0 < windowS <= ${MAX_WINDOW_SECONDS} s.`,
    };
  }
  return { valid: true, value: num, error: null };
}

export function formatPlaybackTimestamp(seconds: number): string {
  if (!Number.isFinite(seconds) || seconds < 0) {
    return '00:00.0';
  }
  const totalTenths = Math.round(seconds * 10);
  const tenths = totalTenths % 10;
  const totalWholeSeconds = Math.floor(totalTenths / 10);
  const secs = totalWholeSeconds % 60;
  const totalMinutes = Math.floor(totalWholeSeconds / 60);
  const mins = totalMinutes % 60;
  const hours = Math.floor(totalMinutes / 60);
  const pad = (n: number) => String(n).padStart(2, '0');
  if (hours > 0) {
    return `${pad(hours)}:${pad(mins)}:${pad(secs)}.${tenths}`;
  }
  return `${pad(mins)}:${pad(secs)}.${tenths}`;
}

export function isPlaybackSlotGoneError(error: unknown): boolean {
  if (!(error instanceof ApiClientError)) {
    return false;
  }
  return (
    error.status === 404 ||
    error.code === 'PLAYBACK_INSTANCE_NOT_FOUND' ||
    error.code === 'PLAYBACK_INSTANCE_EXPIRED'
  );
}

export function isEndOfRecordingReached(
  state: SimulatorPlaybackState | undefined,
  positionS: number | undefined,
  durationS: number | undefined,
): boolean {
  if (
    state === undefined ||
    positionS === undefined ||
    durationS === undefined ||
    !Number.isFinite(positionS) ||
    !Number.isFinite(durationS)
  ) {
    return false;
  }
  return (
    (state === 'PAUSED' || state === 'READY' || state === 'STOPPED') &&
    durationS > 0 &&
    positionS >= durationS - 1e-6
  );
}
