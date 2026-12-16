import type { ProblemDetailPayload } from '@/types/api';

export type ApiErrorKind = 'http' | 'network' | 'timeout' | 'aborted' | 'parse' | 'config';

export interface ApiClientErrorInit {
  kind: ApiErrorKind;
  status: number | null;
  code: string;
  title: string;
  message: string;
  instance?: string;
  retryable: boolean;
}

export class ApiClientError extends Error {
  readonly kind: ApiErrorKind;
  readonly status: number | null;
  readonly code: string;
  readonly title: string;
  readonly instance?: string;
  readonly retryable: boolean;

  constructor(init: ApiClientErrorInit) {
    super(init.message);
    this.name = 'ApiClientError';
    this.kind = init.kind;
    this.status = init.status;
    this.code = init.code;
    this.title = init.title;
    this.instance = init.instance;
    this.retryable = init.retryable;
  }
}

interface HttpStatusMeta {
  code: string;
  title: string;
  message: string;
  retryableOnIdempotent: boolean;
}

const HTTP_STATUS_MAP: Record<number, HttpStatusMeta> = {
  400: {
    code: 'VALIDATION_ERROR',
    title: 'Validation Error',
    message: 'The submitted request parameters failed backend validation.',
    retryableOnIdempotent: false,
  },
  401: {
    code: 'UNAUTHORIZED',
    title: 'Authentication Required',
    message: 'Authentication credentials are missing, expired, or no longer valid.',
    retryableOnIdempotent: false,
  },
  403: {
    code: 'FORBIDDEN',
    title: 'Access Denied',
    message: 'Your current role or session assignment is not authorized for this resource.',
    retryableOnIdempotent: false,
  },
  404: {
    code: 'NOT_FOUND',
    title: 'Resource Not Found',
    message: 'The requested research resource could not be found.',
    retryableOnIdempotent: false,
  },
  409: {
    code: 'CONFLICT',
    title: 'State Conflict',
    message: 'The operation conflicts with the current resource lifecycle state.',
    retryableOnIdempotent: false,
  },
  413: {
    code: 'PAYLOAD_TOO_LARGE',
    title: 'Payload Exceeds Limit',
    message: 'The request payload or stream workload exceeds configured server limits.',
    retryableOnIdempotent: false,
  },
  422: {
    code: 'INVALID_CONTENT',
    title: 'Unprocessable Content',
    message: 'The provided signal data or metadata could not be processed safely.',
    retryableOnIdempotent: false,
  },
  429: {
    code: 'RATE_LIMITED',
    title: 'Too Many Requests',
    message: 'The request rate limit was reached. Please wait briefly before retrying.',
    retryableOnIdempotent: true,
  },
  500: {
    code: 'INTERNAL_SERVER_ERROR',
    title: 'Server Error',
    message: 'The backend encountered an unexpected server error.',
    retryableOnIdempotent: false,
  },
  501: {
    code: 'NOT_IMPLEMENTED',
    title: 'Capability Unavailable',
    message: 'The requested backend capability is not enabled in this runtime.',
    retryableOnIdempotent: false,
  },
  502: {
    code: 'BAD_GATEWAY',
    title: 'Upstream Service Error',
    message: 'An upstream internal service returned an invalid response.',
    retryableOnIdempotent: true,
  },
  503: {
    code: 'SERVICE_UNAVAILABLE',
    title: 'Service Temporarily Unavailable',
    message: 'The backend or worker capacity is temporarily unavailable.',
    retryableOnIdempotent: true,
  },
  504: {
    code: 'GATEWAY_TIMEOUT',
    title: 'Upstream Timeout',
    message: 'The backend timed out waiting for a downstream operation.',
    retryableOnIdempotent: true,
  },
};

const SENSITIVE_TEXT_PATTERN =
  /(https?:\/\/|\blocalhost\b|127\.0\.0\.1|:\d{4,5}\b|bearer\s+|[A-Za-z]:\\|\/var\/|java\.|org\.springframework\.|[\r\n]\s*at\s+|(?:^|\s)at\s+[\w.$]+\(|<|>)/i;

export function sanitizeUserMessage(raw: unknown, fallback: string): string {
  if (typeof raw !== 'string') {
    return fallback;
  }
  // Check sensitive stack-trace / URL / newline patterns BEFORE collapsing whitespace
  if (SENSITIVE_TEXT_PATTERN.test(raw)) {
    return fallback;
  }
  const normalized = raw.replace(/\s+/g, ' ').trim();
  if (normalized.length === 0 || normalized.length > 280) {
    return fallback;
  }
  return normalized;
}

function sanitizeInstancePath(raw: unknown): string | undefined {
  if (typeof raw !== 'string') {
    return undefined;
  }
  const trimmed = raw.trim();
  if (
    !trimmed.startsWith('/') ||
    trimmed.length > 160 ||
    SENSITIVE_TEXT_PATTERN.test(trimmed)
  ) {
    return undefined;
  }
  return trimmed;
}

function extractProblemDetail(parsed: unknown): ProblemDetailPayload | null {
  if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) {
    return null;
  }
  const record = parsed as Record<string, unknown>;
  return {
    title: typeof record.title === 'string' ? record.title : undefined,
    detail: typeof record.detail === 'string' ? record.detail : undefined,
    status: typeof record.status === 'number' ? record.status : undefined,
    instance: typeof record.instance === 'string' ? record.instance : undefined,
    errorCode: typeof record.errorCode === 'string' ? record.errorCode : undefined,
  };
}

export function isIdempotentMethod(method: string): boolean {
  const upper = method.toUpperCase();
  return upper === 'GET' || upper === 'HEAD';
}

export interface HttpErrorPayloadInput {
  status: number;
  contentType: string;
  rawBody: string;
  method: string;
}

export function normalizeHttpErrorPayload({
  status,
  contentType,
  rawBody,
  method,
}: HttpErrorPayloadInput): ApiClientError {
  const fallbackMeta: HttpStatusMeta = HTTP_STATUS_MAP[status] ?? {
    code: `HTTP_${status}`,
    title: status >= 500 ? 'Server Error' : 'Request Error',
    message:
      status >= 500
        ? 'The backend encountered an unexpected server error.'
        : 'The request could not be completed.',
    retryableOnIdempotent: status === 429 || status === 502 || status === 503 || status === 504,
  };

  let problem: ProblemDetailPayload | null = null;
  if (contentType.toLowerCase().includes('json') && rawBody.trim().length > 0) {
    try {
      problem = extractProblemDetail(JSON.parse(rawBody) as unknown);
    } catch {
      problem = null;
    }
  }

  const sanitizedCode = sanitizeUserMessage(problem?.errorCode, '').replace(/[^A-Z0-9_:-]/gi, '');
  const code = sanitizedCode.length > 0 ? sanitizedCode : fallbackMeta.code;
  const title = sanitizeUserMessage(problem?.title, fallbackMeta.title);
  // Never surface raw 500 detail text even if present
  const message =
    status === 500
      ? fallbackMeta.message
      : sanitizeUserMessage(problem?.detail, fallbackMeta.message);

  return new ApiClientError({
    kind: 'http',
    status,
    code,
    title,
    message,
    instance: sanitizeInstancePath(problem?.instance),
    retryable: isIdempotentMethod(method) && fallbackMeta.retryableOnIdempotent,
  });
}

export async function normalizeHttpErrorResponse(
  response: Response,
  method: string,
): Promise<ApiClientError> {
  const contentType = response.headers.get('content-type') ?? '';
  let rawBody = '';
  if (contentType.toLowerCase().includes('json')) {
    try {
      rawBody = await response.text();
    } catch {
      rawBody = '';
    }
  }
  return normalizeHttpErrorPayload({
    status: response.status,
    contentType,
    rawBody,
    method,
  });
}

export function createNetworkError(method: string): ApiClientError {
  return new ApiClientError({
    kind: 'network',
    status: null,
    code: 'NETWORK_ERROR',
    title: 'Gateway Unreachable',
    message: 'Unable to reach the Spring Boot API gateway. Verify connectivity and retry.',
    retryable: isIdempotentMethod(method),
  });
}

export function createTimeoutError(method: string): ApiClientError {
  return new ApiClientError({
    kind: 'timeout',
    status: null,
    code: 'REQUEST_TIMEOUT',
    title: 'Request Timed Out',
    message: 'The API request exceeded the client timeout window.',
    retryable: isIdempotentMethod(method),
  });
}

export function createAbortedError(): ApiClientError {
  return new ApiClientError({
    kind: 'aborted',
    status: null,
    code: 'REQUEST_ABORTED',
    title: 'Request Cancelled',
    message: 'The API request was cancelled.',
    retryable: false,
  });
}

export function createInvalidJsonError(): ApiClientError {
  return new ApiClientError({
    kind: 'parse',
    status: null,
    code: 'INVALID_JSON_RESPONSE',
    title: 'Malformed Gateway Response',
    message: 'The gateway returned a malformed JSON payload.',
    retryable: false,
  });
}
