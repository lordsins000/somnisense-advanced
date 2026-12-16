export const CSRF_COOKIE_NAME = 'XSRF-TOKEN';
export const CSRF_HEADER_NAME = 'X-XSRF-TOKEN';

const SAFE_HTTP_METHODS = new Set(['GET', 'HEAD', 'OPTIONS', 'TRACE']);

export function isUnsafeHttpMethod(method: string | undefined): boolean {
  return !SAFE_HTTP_METHODS.has((method ?? 'GET').toUpperCase());
}

export function readCsrfCookieToken(cookieName: string = CSRF_COOKIE_NAME): string | null {
  if (typeof document === 'undefined' || !document.cookie) {
    return null;
  }
  const cookies = document.cookie.split(';');
  const prefix = `${cookieName}=`;
  for (const rawEntry of cookies) {
    const trimmed = rawEntry.trim();
    if (!trimmed.startsWith(prefix)) {
      continue;
    }
    const rawValue = trimmed.slice(prefix.length);
    if (!rawValue) {
      return null;
    }
    try {
      const decoded = decodeURIComponent(rawValue);
      return decoded.length > 0 ? decoded : null;
    } catch {
      return rawValue;
    }
  }
  return null;
}
