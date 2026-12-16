// Module-private in-memory token store (never persisted to localStorage, sessionStorage, or cookies).

const DEFAULT_CLOCK_SKEW_MS = 5_000;

export interface InMemoryTokenStore {
  setToken: (token: string, expiresAtMs: number) => void;
  getToken: () => string | null;
  getExpiresAtMs: () => number | null;
  isExpired: (skewMs?: number) => boolean;
  clear: () => void;
}

export interface ExpiryTimerController {
  schedule: (expiresAtMs: number, onExpire: () => void) => void;
  clear: () => void;
}

export function createExpiryTimerController(): ExpiryTimerController {
  let timerId: ReturnType<typeof setTimeout> | null = null;

  return {
    schedule(expiresAtMs: number, onExpire: () => void): void {
      if (timerId !== null) {
        clearTimeout(timerId);
        timerId = null;
      }
      const remainingMs = Math.max(0, expiresAtMs - Date.now());
      const safeDelayMs = Math.min(remainingMs, 2_147_000_000);
      timerId = setTimeout(() => {
        timerId = null;
        onExpire();
      }, safeDelayMs);
    },

    clear(): void {
      if (timerId !== null) {
        clearTimeout(timerId);
        timerId = null;
      }
    },
  };
}

export function createInMemoryTokenStore(): InMemoryTokenStore {
  let accessToken: string | null = null;
  let expiresAtMs: number | null = null;

  return {
    setToken(token: string, nextExpiresAtMs: number): void {
      const trimmed = token.trim();
      if (trimmed.length === 0) {
        accessToken = null;
        expiresAtMs = null;
        return;
      }
      accessToken = trimmed;
      expiresAtMs = nextExpiresAtMs;
    },

    getToken(): string | null {
      return accessToken;
    },

    getExpiresAtMs(): number | null {
      return expiresAtMs;
    },

    isExpired(skewMs = DEFAULT_CLOCK_SKEW_MS): boolean {
      if (accessToken === null || expiresAtMs === null) {
        return true;
      }
      return Date.now() + skewMs >= expiresAtMs;
    },

    clear(): void {
      accessToken = null;
      expiresAtMs = null;
    },
  };
}
