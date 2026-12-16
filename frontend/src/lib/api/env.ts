import { ApiClientError } from './errors';

const DEFAULT_API_BASE_PATH = '/api/v1';
const ENCODED_DOT_TRAVERSAL = /%2e%2e/i;

function hasControlChars(value: string): boolean {
  for (let i = 0; i < value.length; i += 1) {
    const code = value.charCodeAt(i);
    if (code <= 0x1f || code === 0x7f) {
      return true;
    }
  }
  return false;
}

export function resolveApiBaseUrl(rawValue: unknown = import.meta.env.VITE_API_BASE_URL): string {
  const trimmed = typeof rawValue === 'string' ? rawValue.trim() : '';
  if (trimmed.length === 0) {
    return DEFAULT_API_BASE_PATH;
  }

  if (
    !trimmed.startsWith('/') ||
    trimmed.startsWith('//') ||
    trimmed.includes('\\') ||
    trimmed.includes('://') ||
    /^[a-zA-Z][a-zA-Z\d+\-.]*:/.test(trimmed) ||
    /:\d+/.test(trimmed) ||
    trimmed.includes('..') ||
    ENCODED_DOT_TRAVERSAL.test(trimmed) ||
    trimmed.includes('?') ||
    trimmed.includes('#') ||
    /\s/.test(trimmed) ||
    hasControlChars(trimmed)
  ) {
    throw new ApiClientError({
      kind: 'config',
      status: null,
      code: 'INVALID_API_BASE_URL',
      title: 'Invalid API Base Configuration',
      message: 'API base URL must be a safe relative path (for example /api/v1).',
      retryable: false,
    });
  }

  const normalized = trimmed.replace(/\/+$/, '');
  return normalized.length > 0 ? normalized : DEFAULT_API_BASE_PATH;
}

export function buildRelativeEndpointUrl(basePath: string, endpointPath: string): string {
  const path = endpointPath.trim();
  if (
    !path.startsWith('/') ||
    path.startsWith('//') ||
    path.includes('\\') ||
    path.includes('://') ||
    path.includes('..') ||
    ENCODED_DOT_TRAVERSAL.test(path) ||
    hasControlChars(path)
  ) {
    throw new ApiClientError({
      kind: 'config',
      status: null,
      code: 'INVALID_ENDPOINT_PATH',
      title: 'Invalid Endpoint Path',
      message: 'API request path must be a relative gateway path.',
      retryable: false,
    });
  }

  return `${basePath}${path}`;
}
