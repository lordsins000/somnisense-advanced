import type {
  AccountStatusUpdateRequest,
  ActuatorHealthResponse,
  AdminPatientUserLinkDetailResponse,
  AdminReviewerAssignmentResponse,
  AssignReviewerRequest,
  AuditLogFilterParams,
  AuditLogResponse,
  AuthTerminationReason,
  CohortOrigin,
  ControlPlaybackRequest,
  CreatePatientRequest,
  CreateRunRequest,
  CreateSessionRequest,
  CreateTenantRequest,
  CurrentAccountResponse,
  GrantTenantMembershipRequest,
  InitPlaybackRequest,
  ModelVersionResponse,
  PatientConsentStatusResponse,
  PatientPortalSummaryResponse,
  PatientRecordResponse,
  PatientSessionSummaryResponse,
  PatientUserLinkResponse,
  PlatformRoleName,
  PlaybackStateResponse,
  PlaybackWindowRequest,
  PlaybackWindowResponse,
  PredictedEventResponse,
  PredictionRunResponse,
  ProvisionUserRequest,
  QualityAssessmentResponse,
  QualityCheckRequest,
  RecordPatientConsentRequest,
  ReviewerAssignmentResponse,
  SessionFinalizeResponse,
  SessionResponse,
  StreamAssetResponse,
  StreamKind,
  TenantMembershipSummary,
  TenantResponse,
  TenantRole,
  TimelineSliceParams,
  TimelineSliceResponse,
  UserAccountDetailResponse,
  UserAccountResponse,
  WithdrawPatientConsentRequest,
} from '@/types/api';
import { buildRelativeEndpointUrl, resolveApiBaseUrl } from './env';
import { CSRF_HEADER_NAME, isUnsafeHttpMethod, readCsrfCookieToken } from './csrf';
import {
  ApiClientError,
  createAbortedError,
  createInvalidJsonError,
  createNetworkError,
  createTimeoutError,
  normalizeHttpErrorPayload,
  normalizeHttpErrorResponse,
} from './errors';
import { createCombinedRequestSignal } from './signals';

export type ControlPlanePath = '/dev-auth/token' | '/actuator/health';

export interface ApiClientDependencies {
  getAccessToken: () => string | null;
  isTokenExpired: () => boolean;
  onUnauthorized: (reason: AuthTerminationReason) => void;
  getActiveTenantId?: () => string | null;
  /** Only enabled in BFF cookie-session (OIDC) mode to refresh an expired XSRF-TOKEN once before unsafe calls. */
  shouldRefreshMissingCsrfCookie?: () => boolean;
  baseUrl?: string;
  defaultTimeoutMs?: number;
}

export interface RequestOptions<TBody = unknown> {
  method?: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
  body?: TBody;
  headers?: Readonly<Record<string, string>>;
  signal?: AbortSignal;
  timeoutMs?: number | null;
  expectEmptyResponse?: boolean;
  notifyOnUnauthorized?: boolean;
}

export interface UploadProgressEvent {
  loaded: number;
  total: number;
  percent: number | null;
  lengthComputable: boolean;
}

export interface UploadFormDataOptions {
  method?: 'PUT' | 'POST';
  formData: FormData;
  headers?: Readonly<Record<string, string>>;
  signal?: AbortSignal;
  timeoutMs?: number | null;
  onProgress?: (progress: UploadProgressEvent) => void;
}

const DEFAULT_TIMEOUT_MS = 15_000;
const DEFAULT_UPLOAD_TIMEOUT_MS = 600_000;
const DEFAULT_FINALIZE_TIMEOUT_MS = 120_000;
const DEFAULT_SIMULATOR_INIT_TIMEOUT_MS = 90_000;
const DEFAULT_SIMULATOR_OP_TIMEOUT_MS = 35_000;
export const DEFAULT_QUALITY_CHECK_TIMEOUT_MS = 150_000;
export const DEFAULT_INFERENCE_OP_TIMEOUT_MS = 30_000;
export const DEFAULT_TIMELINE_TIMEOUT_MS = 45_000;
const SAFE_UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

function validateUuid(value: string, code: string, title: string, message: string): string {
  const trimmed = value.trim();
  if (!SAFE_UUID_PATTERN.test(trimmed)) {
    throw new ApiClientError({
      kind: 'config',
      status: null,
      code,
      title,
      message,
      retryable: false,
    });
  }
  return trimmed;
}

function validateSessionUuid(sessionId: string): string {
  return validateUuid(
    sessionId,
    'INVALID_SESSION_ID',
    'Invalid Session Identifier',
    'Session identifier must be a valid UUID.',
  );
}

function validatePlaybackUuid(playbackId: string): string {
  return validateUuid(
    playbackId,
    'INVALID_PLAYBACK_ID',
    'Invalid Playback Identifier',
    'Playback identifier must be a valid UUID.',
  );
}

function validateRunUuid(runId: string): string {
  return validateUuid(
    runId,
    'INVALID_RUN_ID',
    'Invalid Prediction Run Identifier',
    'Prediction run identifier must be a valid UUID.',
  );
}

function validatePatientUuid(patientId: string): string {
  return validateUuid(
    patientId,
    'INVALID_PATIENT_ID',
    'Invalid Patient Identifier',
    'Patient identifier must be a valid UUID.',
  );
}

function validateUserUuid(userId: string): string {
  return validateUuid(
    userId,
    'INVALID_USER_ID',
    'Invalid User Identifier',
    'User identifier must be a valid UUID.',
  );
}

function validateReviewerSubject(raw: string): string {
  const trimmed = raw.trim();
  const hasControlChar = Array.from(trimmed).some((ch) => {
    const code = ch.charCodeAt(0);
    return code < 0x20 || code === 0x7f;
  });
  if (
    !trimmed ||
    trimmed.length > 255 ||
    hasControlChar ||
    trimmed === '.' ||
    trimmed === '..' ||
    trimmed.includes('..') ||
    trimmed.includes('/') ||
    trimmed.includes('\\') ||
    trimmed.includes('%')
  ) {
    throw new ApiClientError({
      kind: 'config',
      status: null,
      code: 'INVALID_REVIEWER_SUBJECT',
      title: 'Invalid Reviewer Subject',
      message:
        'Reviewer subject must be 1 to 255 characters without path or dot segments.',
      retryable: false,
    });
  }
  return trimmed;
}

export class ApiClient {
  private readonly baseUrl: string;
  private readonly defaultTimeoutMs: number;
  private readonly deps: ApiClientDependencies;
  private csrfRefreshInFlight: Promise<string | null> | null = null;

  constructor(deps: ApiClientDependencies) {
    this.deps = deps;
    this.baseUrl = resolveApiBaseUrl(deps.baseUrl);
    this.defaultTimeoutMs = deps.defaultTimeoutMs ?? DEFAULT_TIMEOUT_MS;
  }

  private needsCsrfCookieRefresh(
    token: string | null,
    method: string,
    explicitHeaderValue: string | undefined,
  ): boolean {
    if (!isUnsafeHttpMethod(method) || explicitHeaderValue || token !== null) {
      return false;
    }
    if (!this.deps.shouldRefreshMissingCsrfCookie?.()) {
      return false;
    }
    return readCsrfCookieToken() === null;
  }

  /**
   * Obtains a fresh CSRF token once before sending an unsafe BFF cookie-session request
   * when XSRF-TOKEN is absent/expired, without ever retrying a submitted mutation.
   */
  private resolveCsrfTokenForUnsafeRequest(
    token: string | null,
    method: string,
    explicitHeaderValue: string | undefined,
    signal?: AbortSignal,
  ): Promise<string | null> | string | null {
    if (!isUnsafeHttpMethod(method)) {
      return null;
    }
    if (explicitHeaderValue) {
      return explicitHeaderValue;
    }
    const existing = readCsrfCookieToken();
    if (existing !== null) {
      return existing;
    }
    if (!this.needsCsrfCookieRefresh(token, method, explicitHeaderValue)) {
      return null;
    }
    if (this.csrfRefreshInFlight === null) {
      const csrfUrl = buildRelativeEndpointUrl(this.baseUrl, '/auth/csrf');
      // Never couple a shared pre-flight CSRF refresh to one caller's AbortSignal.
      this.csrfRefreshInFlight = fetch(csrfUrl, {
        method: 'GET',
        headers: { Accept: 'application/json' },
        credentials: 'same-origin',
      })
        .then(async (res) => {
          const fromCookie = readCsrfCookieToken();
          if (fromCookie !== null) {
            return fromCookie;
          }
          if (!res.ok) {
            return null;
          }
          try {
            const payload = (await res.json()) as { token?: unknown };
            return typeof payload.token === 'string' && payload.token.length > 0 ? payload.token : null;
          } catch {
            return null;
          }
        })
        .catch(() => null)
        .finally(() => {
          this.csrfRefreshInFlight = null;
        });
    }
    if (!signal) {
      return this.csrfRefreshInFlight;
    }
    return new Promise<string | null>((resolve, reject) => {
      if (signal.aborted) {
        reject(createAbortedError());
        return;
      }
      const onAbort = () => {
        signal.removeEventListener('abort', onAbort);
        reject(createAbortedError());
      };
      signal.addEventListener('abort', onAbort, { once: true });
      this.csrfRefreshInFlight!.then(
        (csrfToken) => {
          signal.removeEventListener('abort', onAbort);
          if (signal.aborted) {
            reject(createAbortedError());
          } else {
            resolve(csrfToken);
          }
        },
        (err: unknown) => {
          signal.removeEventListener('abort', onAbort);
          if (signal.aborted) {
            reject(createAbortedError());
            return;
          }
          reject(
            err instanceof Error
              ? err
              : new ApiClientError({
                  kind: 'network',
                  status: null,
                  code: 'CSRF_BOOTSTRAP_FAILED',
                  title: 'CSRF Bootstrap Error',
                  message: 'Unable to initialize CSRF protection.',
                  retryable: false,
                }),
          );
        },
      );
    });
  }

  get<T>(path: string, options: Omit<RequestOptions<never>, 'method' | 'body'> = {}): Promise<T> {
    return this.request<T>(path, { ...options, method: 'GET' });
  }

  hasActiveSessionToken(): boolean {
    const token = this.deps.getAccessToken();
    return token !== null && !this.deps.isTokenExpired();
  }

  post<T, TBody = unknown>(
    path: string,
    body?: TBody,
    options: Omit<RequestOptions<TBody>, 'method' | 'body'> = {},
  ): Promise<T> {
    return this.request<T, TBody>(path, { ...options, method: 'POST', body });
  }

  put<T, TBody = unknown>(
    path: string,
    body?: TBody,
    options: Omit<RequestOptions<TBody>, 'method' | 'body'> = {},
  ): Promise<T> {
    return this.request<T, TBody>(path, { ...options, method: 'PUT', body });
  }

  patch<T, TBody = unknown>(
    path: string,
    body?: TBody,
    options: Omit<RequestOptions<TBody>, 'method' | 'body'> = {},
  ): Promise<T> {
    return this.request<T, TBody>(path, { ...options, method: 'PATCH', body });
  }

  del<T = void>(path: string, options: Omit<RequestOptions<never>, 'method' | 'body'> = {}): Promise<T> {
    return this.request<T>(path, { ...options, method: 'DELETE' });
  }

  private assertActiveTokenOrThrow(): string | null {
    const token = this.deps.getAccessToken();
    if (token !== null && this.deps.isTokenExpired()) {
      this.deps.onUnauthorized('SESSION_EXPIRED');
      throw new ApiClientError({
        kind: 'http',
        status: 401,
        code: 'SESSION_EXPIRED',
        title: 'Session Expired',
        message: 'Your active authentication token has expired. Please authenticate again.',
        retryable: false,
      });
    }
    return token;
  }

  private notifyUnauthorizedIfMatching(dispatchedToken: string | null): void {
    if (this.deps.getAccessToken() === dispatchedToken) {
      this.deps.onUnauthorized('UNAUTHORIZED_401');
    }
  }

  async request<T, TBody = unknown>(
    endpointPath: string,
    options: RequestOptions<TBody> = {},
  ): Promise<T> {
    const url = buildRelativeEndpointUrl(this.baseUrl, endpointPath);
    const token = this.assertActiveTokenOrThrow();

    const headers: Record<string, string> = {
      ...(options.headers ?? {}),
    };
    const activeTenantId = this.deps.getActiveTenantId?.() ?? null;
    if (
      activeTenantId !== null &&
      SAFE_UUID_PATTERN.test(activeTenantId.trim()) &&
      !Object.keys(headers).some((k) => k.toLowerCase() === 'x-tenant-id')
    ) {
      headers['X-Tenant-ID'] = activeTenantId.trim();
    }
    if (token !== null) {
      headers.Authorization = `Bearer ${token}`;
    }

    return this.executeFetch<T, TBody>(url, {
      ...options,
      headers,
      dispatchedToken: token,
      notifyOnUnauthorized: options.notifyOnUnauthorized ?? true,
    });
  }

  uploadFormData<T>(endpointPath: string, options: UploadFormDataOptions): Promise<T> {
    const method = options.method ?? 'PUT';
    const url = buildRelativeEndpointUrl(this.baseUrl, endpointPath);
    let token: string | null;
    try {
      token = this.assertActiveTokenOrThrow();
    } catch (err) {
      return Promise.reject(err instanceof Error ? err : new Error('Session expired'));
    }

    if (options.signal?.aborted) {
      return Promise.reject(createAbortedError());
    }

    const explicitCsrfHeader = options.headers?.[CSRF_HEADER_NAME];
    if (this.needsCsrfCookieRefresh(token, method, explicitCsrfHeader)) {
      return Promise.resolve(
        this.resolveCsrfTokenForUnsafeRequest(token, method, explicitCsrfHeader, options.signal),
      ).then(
        (refreshedCsrf) => this.dispatchUploadXhr<T>(url, method, token, refreshedCsrf, options),
        (err) => {
          throw this.mapCaughtFailure(err, method, options.signal, () => false);
        },
      );
    }

    const immediateCsrf = explicitCsrfHeader ?? (isUnsafeHttpMethod(method) ? readCsrfCookieToken() : null);
    return this.dispatchUploadXhr<T>(url, method, token, immediateCsrf, options);
  }

  private dispatchUploadXhr<T>(
    url: string,
    method: 'PUT' | 'POST',
    token: string | null,
    resolvedCsrfToken: string | null,
    options: UploadFormDataOptions,
  ): Promise<T> {
    if (options.signal?.aborted) {
      return Promise.reject(createAbortedError());
    }

    const dispatchedToken = token;
    const timeoutMs =
      options.timeoutMs === undefined ? DEFAULT_UPLOAD_TIMEOUT_MS : options.timeoutMs;

    return new Promise<T>((resolve, reject) => {
      const xhr = new XMLHttpRequest();
      let settled = false;

      const cleanup = () => {
        if (options.signal) {
          options.signal.removeEventListener('abort', handleCallerAbort);
        }
        xhr.upload.onprogress = null;
        xhr.onload = null;
        xhr.onerror = null;
        xhr.onabort = null;
        xhr.ontimeout = null;
      };

      const settleResolve = (value: T) => {
        if (settled) {
          return;
        }
        settled = true;
        cleanup();
        resolve(value);
      };

      const settleReject = (err: ApiClientError) => {
        if (settled) {
          return;
        }
        settled = true;
        cleanup();
        reject(err);
      };

      const handleCallerAbort = () => {
        xhr.abort();
        settleReject(createAbortedError());
      };

      xhr.open(method, url, true);
      if (typeof timeoutMs === 'number' && timeoutMs > 0) {
        xhr.timeout = timeoutMs;
      }

      xhr.setRequestHeader('Accept', 'application/json');
      const activeTenantId = this.deps.getActiveTenantId?.() ?? null;
      const callerHasTenantHeader = Boolean(
        options.headers &&
          Object.keys(options.headers).some((k) => k.toLowerCase() === 'x-tenant-id'),
      );
      if (
        !callerHasTenantHeader &&
        activeTenantId !== null &&
        SAFE_UUID_PATTERN.test(activeTenantId.trim())
      ) {
        xhr.setRequestHeader('X-Tenant-ID', activeTenantId.trim());
      }
      if (token !== null) {
        xhr.setRequestHeader('Authorization', `Bearer ${token}`);
      }
      if (isUnsafeHttpMethod(method) && resolvedCsrfToken !== null) {
        xhr.setRequestHeader(CSRF_HEADER_NAME, resolvedCsrfToken);
      }
      if (options.headers) {
        for (const [key, value] of Object.entries(options.headers)) {
          // Never manually override Content-Type; FormData requires the browser boundary
          if (key.toLowerCase() === 'content-type' || key.toLowerCase() === 'authorization') {
            continue;
          }
          xhr.setRequestHeader(key, value);
        }
      }

      if (options.signal) {
        options.signal.addEventListener('abort', handleCallerAbort, { once: true });
      }

      xhr.upload.onprogress = (event: ProgressEvent<EventTarget>) => {
        if (!options.onProgress) {
          return;
        }
        const lengthComputable = Boolean(event.lengthComputable && event.total > 0);
        const percent = lengthComputable
          ? Math.min(100, Math.max(0, Math.round((event.loaded / event.total) * 100)))
          : null;
        options.onProgress({
          loaded: event.loaded,
          total: event.total,
          percent,
          lengthComputable,
        });
      };

      xhr.onabort = () => {
        settleReject(createAbortedError());
      };

      xhr.ontimeout = () => {
        settleReject(createTimeoutError(method));
      };

      xhr.onerror = () => {
        settleReject(createNetworkError(method));
      };

      xhr.onload = () => {
        const status = xhr.status;
        const rawBody = typeof xhr.responseText === 'string' ? xhr.responseText : '';
        const contentType = xhr.getResponseHeader('content-type') ?? '';

        if (status < 200 || status >= 300) {
          const normalized = normalizeHttpErrorPayload({
            status,
            contentType,
            rawBody,
            method,
          });
          if (status === 401) {
            this.notifyUnauthorizedIfMatching(dispatchedToken);
          }
          settleReject(normalized);
          return;
        }

        if (status === 204 || rawBody.trim().length === 0) {
          settleResolve(undefined as T);
          return;
        }

        try {
          settleResolve(JSON.parse(rawBody) as T);
        } catch {
          settleReject(createInvalidJsonError());
        }
      };

      xhr.send(options.formData);
    });
  }

  async requestControlPlane<T, TBody = unknown>(
    path: ControlPlanePath,
    options: RequestOptions<TBody> = {},
  ): Promise<T> {
    return this.executeFetch<T, TBody>(path, {
      ...options,
      dispatchedToken: null,
      notifyOnUnauthorized: false,
    });
  }

  getGatewayHealth(signal?: AbortSignal): Promise<ActuatorHealthResponse> {
    return this.requestControlPlane<ActuatorHealthResponse>('/actuator/health', {
      method: 'GET',
      signal,
      timeoutMs: 5_000,
    });
  }

  listModels(signal?: AbortSignal): Promise<ModelVersionResponse[]> {
    return this.get<ModelVersionResponse[]>('/models', { signal });
  }

  listAuditLogs(
    limitOrFilters: number | AuditLogFilterParams = 50,
    signal?: AbortSignal,
  ): Promise<AuditLogResponse[]> {
    const filters: AuditLogFilterParams =
      typeof limitOrFilters === 'number' ? { limit: limitOrFilters } : limitOrFilters;
    const rawLimit = filters.limit ?? 50;
    const safeLimit = Number.isFinite(rawLimit)
      ? Math.max(1, Math.min(500, Math.trunc(rawLimit)))
      : 50;
    const search = new URLSearchParams();
    search.set('limit', String(safeLimit));
    if (filters.outcome) {
      search.set('outcome', filters.outcome);
    }
    if (filters.actionType && filters.actionType.trim().length > 0) {
      search.set('actionType', filters.actionType.trim());
    }
    if (filters.actorSubject && filters.actorSubject.trim().length > 0) {
      search.set('actorSubject', filters.actorSubject.trim());
    }
    return this.get<AuditLogResponse[]>(`/audit-logs?${search.toString()}`, { signal });
  }

  getCurrentAccount(signal?: AbortSignal): Promise<CurrentAccountResponse> {
    return this.get<CurrentAccountResponse>('/auth/me', { signal });
  }

  listAdminUsers(signal?: AbortSignal): Promise<UserAccountResponse[]> {
    return this.get<UserAccountResponse[]>('/admin/users', { signal });
  }

  getAdminUser(userId: string, signal?: AbortSignal): Promise<UserAccountDetailResponse> {
    const validId = validateUuid(
      userId,
      'INVALID_USER_ID',
      'Invalid User Identifier',
      'User identifier must be a valid UUID.',
    );
    return this.get<UserAccountDetailResponse>(`/admin/users/${encodeURIComponent(validId)}`, {
      signal,
    });
  }

  provisionAdminUser(
    payload: ProvisionUserRequest,
    signal?: AbortSignal,
  ): Promise<UserAccountDetailResponse> {
    return this.post<UserAccountDetailResponse, ProvisionUserRequest>('/admin/users', payload, {
      signal,
    });
  }

  updateUserAccountStatus(
    userId: string,
    payload: AccountStatusUpdateRequest,
    signal?: AbortSignal,
  ): Promise<UserAccountResponse> {
    const validId = validateUuid(
      userId,
      'INVALID_USER_ID',
      'Invalid User Identifier',
      'User identifier must be a valid UUID.',
    );
    return this.patch<UserAccountResponse, AccountStatusUpdateRequest>(
      `/admin/users/${encodeURIComponent(validId)}/status`,
      payload,
      { signal },
    );
  }

  grantPlatformRole(
    userId: string,
    roleName: PlatformRoleName,
    signal?: AbortSignal,
  ): Promise<UserAccountDetailResponse> {
    const validId = validateUuid(
      userId,
      'INVALID_USER_ID',
      'Invalid User Identifier',
      'User identifier must be a valid UUID.',
    );
    return this.put<UserAccountDetailResponse>(
      `/admin/users/${encodeURIComponent(validId)}/platform-roles/${encodeURIComponent(roleName)}`,
      undefined,
      { signal },
    );
  }

  revokePlatformRole(
    userId: string,
    roleName: PlatformRoleName,
    signal?: AbortSignal,
  ): Promise<UserAccountDetailResponse> {
    const validId = validateUuid(
      userId,
      'INVALID_USER_ID',
      'Invalid User Identifier',
      'User identifier must be a valid UUID.',
    );
    return this.del<UserAccountDetailResponse>(
      `/admin/users/${encodeURIComponent(validId)}/platform-roles/${encodeURIComponent(roleName)}`,
      { signal },
    );
  }

  listAdminTenants(signal?: AbortSignal): Promise<TenantResponse[]> {
    return this.get<TenantResponse[]>('/admin/tenants', { signal });
  }

  createAdminTenant(payload: CreateTenantRequest, signal?: AbortSignal): Promise<TenantResponse> {
    return this.post<TenantResponse, CreateTenantRequest>('/admin/tenants', payload, { signal });
  }

  grantTenantMembership(
    tenantId: string,
    payload: GrantTenantMembershipRequest,
    signal?: AbortSignal,
  ): Promise<TenantMembershipSummary> {
    const validTenantId = validateUuid(
      tenantId,
      'INVALID_TENANT_ID',
      'Invalid Tenant Identifier',
      'Tenant identifier must be a valid UUID.',
    );
    const validUserId = validateUuid(
      payload.userId,
      'INVALID_USER_ID',
      'Invalid User Identifier',
      'User identifier must be a valid UUID.',
    );
    return this.put<TenantMembershipSummary, GrantTenantMembershipRequest>(
      `/admin/tenants/${encodeURIComponent(validTenantId)}/memberships`,
      { userId: validUserId, tenantRole: payload.tenantRole },
      { signal },
    );
  }

  revokeTenantMembership(
    tenantId: string,
    userId: string,
    tenantRole: TenantRole,
    signal?: AbortSignal,
  ): Promise<void> {
    const validTenantId = validateUuid(
      tenantId,
      'INVALID_TENANT_ID',
      'Invalid Tenant Identifier',
      'Tenant identifier must be a valid UUID.',
    );
    const validUserId = validateUuid(
      userId,
      'INVALID_USER_ID',
      'Invalid User Identifier',
      'User identifier must be a valid UUID.',
    );
    return this.del<void>(
      `/admin/tenants/${encodeURIComponent(validTenantId)}/memberships/${encodeURIComponent(validUserId)}/${encodeURIComponent(tenantRole)}`,
      { signal },
    );
  }

  listAdminAssignments(signal?: AbortSignal): Promise<AdminReviewerAssignmentResponse[]> {
    return this.get<AdminReviewerAssignmentResponse[]>('/admin/assignments', { signal });
  }

  assignSessionReviewer(
    sessionId: string,
    payload: AssignReviewerRequest,
    signal?: AbortSignal,
  ): Promise<ReviewerAssignmentResponse> {
    const validId = validateSessionUuid(sessionId);
    const trimmedSubject = validateReviewerSubject(payload.reviewerSubject);
    return this.put<ReviewerAssignmentResponse, AssignReviewerRequest>(
      `/sessions/${encodeURIComponent(validId)}/assignments`,
      { reviewerSubject: trimmedSubject },
      { signal },
    );
  }

  revokeSessionReviewer(
    sessionId: string,
    reviewerSubject: string,
    signal?: AbortSignal,
  ): Promise<void> {
    const validId = validateSessionUuid(sessionId);
    const trimmedSubject = validateReviewerSubject(reviewerSubject);
    return this.del<void>(
      `/sessions/${encodeURIComponent(validId)}/assignments/${encodeURIComponent(trimmedSubject)}`,
      { signal },
    );
  }

  listSessions(signal?: AbortSignal): Promise<SessionResponse[]> {
    return this.get<SessionResponse[]>('/sessions', { signal });
  }

  createSession(payload: CreateSessionRequest, signal?: AbortSignal): Promise<SessionResponse> {
    return this.post<SessionResponse, CreateSessionRequest>('/sessions', payload, { signal });
  }

  getSessionDetail(sessionId: string, signal?: AbortSignal): Promise<SessionResponse> {
    const validId = validateSessionUuid(sessionId);
    return this.get<SessionResponse>(`/sessions/${encodeURIComponent(validId)}`, { signal });
  }

  uploadSessionStream(
    sessionId: string,
    streamKind: StreamKind,
    file: File,
    options: {
      signal?: AbortSignal;
      timeoutMs?: number | null;
      onProgress?: (progress: UploadProgressEvent) => void;
    } = {},
  ): Promise<StreamAssetResponse> {
    const validId = validateSessionUuid(sessionId);
    const formData = new FormData();
    formData.append('file', file);
    return this.uploadFormData<StreamAssetResponse>(
      `/sessions/${encodeURIComponent(validId)}/streams/${encodeURIComponent(streamKind)}`,
      {
        method: 'PUT',
        formData,
        signal: options.signal,
        timeoutMs: options.timeoutMs,
        onProgress: options.onProgress,
      },
    );
  }

  finalizeSession(sessionId: string, signal?: AbortSignal): Promise<SessionFinalizeResponse> {
    const validId = validateSessionUuid(sessionId);
    return this.post<SessionFinalizeResponse>(
      `/sessions/${encodeURIComponent(validId)}/finalize`,
      undefined,
      { signal, timeoutMs: DEFAULT_FINALIZE_TIMEOUT_MS },
    );
  }

  async initSimulatorPlayback(
    sessionId: string,
    payload?: InitPlaybackRequest,
    signal?: AbortSignal,
  ): Promise<PlaybackStateResponse> {
    const validSessionId = validateSessionUuid(sessionId);
    return this.post<PlaybackStateResponse, InitPlaybackRequest>(
      `/sessions/${encodeURIComponent(validSessionId)}/simulator/playbacks`,
      payload ?? {},
      { signal, timeoutMs: DEFAULT_SIMULATOR_INIT_TIMEOUT_MS },
    );
  }

  async getSimulatorPlaybackState(
    sessionId: string,
    playbackId: string,
    signal?: AbortSignal,
  ): Promise<PlaybackStateResponse> {
    const validSessionId = validateSessionUuid(sessionId);
    const validPlaybackId = validatePlaybackUuid(playbackId);
    return this.get<PlaybackStateResponse>(
      `/sessions/${encodeURIComponent(validSessionId)}/simulator/playbacks/${encodeURIComponent(validPlaybackId)}`,
      { signal, timeoutMs: DEFAULT_SIMULATOR_OP_TIMEOUT_MS },
    );
  }

  async controlSimulatorPlayback(
    sessionId: string,
    playbackId: string,
    payload: ControlPlaybackRequest,
    signal?: AbortSignal,
  ): Promise<PlaybackStateResponse> {
    const validSessionId = validateSessionUuid(sessionId);
    const validPlaybackId = validatePlaybackUuid(playbackId);
    return this.post<PlaybackStateResponse, ControlPlaybackRequest>(
      `/sessions/${encodeURIComponent(validSessionId)}/simulator/playbacks/${encodeURIComponent(validPlaybackId)}/control`,
      payload,
      { signal, timeoutMs: DEFAULT_SIMULATOR_OP_TIMEOUT_MS },
    );
  }

  async readSimulatorPlaybackWindow(
    sessionId: string,
    playbackId: string,
    payload: PlaybackWindowRequest,
    signal?: AbortSignal,
  ): Promise<PlaybackWindowResponse> {
    const validSessionId = validateSessionUuid(sessionId);
    const validPlaybackId = validatePlaybackUuid(playbackId);
    return this.post<PlaybackWindowResponse, PlaybackWindowRequest>(
      `/sessions/${encodeURIComponent(validSessionId)}/simulator/playbacks/${encodeURIComponent(validPlaybackId)}/window`,
      payload,
      { signal, timeoutMs: DEFAULT_SIMULATOR_OP_TIMEOUT_MS },
    );
  }

  async deleteSimulatorPlayback(
    sessionId: string,
    playbackId: string,
    signal?: AbortSignal,
  ): Promise<void> {
    const validSessionId = validateSessionUuid(sessionId);
    const validPlaybackId = validatePlaybackUuid(playbackId);
    return this.del<void>(
      `/sessions/${encodeURIComponent(validSessionId)}/simulator/playbacks/${encodeURIComponent(validPlaybackId)}`,
      { signal, timeoutMs: DEFAULT_SIMULATOR_OP_TIMEOUT_MS, expectEmptyResponse: true },
    );
  }

  async listQualityAssessments(
    sessionId: string,
    signal?: AbortSignal,
  ): Promise<QualityAssessmentResponse[]> {
    const validSessionId = validateSessionUuid(sessionId);
    return this.get<QualityAssessmentResponse[]>(
      `/sessions/${encodeURIComponent(validSessionId)}/quality`,
      { signal, timeoutMs: DEFAULT_INFERENCE_OP_TIMEOUT_MS },
    );
  }

  async runQualityCheck(
    sessionId: string,
    payload?: QualityCheckRequest,
    signal?: AbortSignal,
  ): Promise<QualityAssessmentResponse> {
    const validSessionId = validateSessionUuid(sessionId);
    return this.post<QualityAssessmentResponse, QualityCheckRequest>(
      `/sessions/${encodeURIComponent(validSessionId)}/quality-check`,
      payload ?? {},
      { signal, timeoutMs: DEFAULT_QUALITY_CHECK_TIMEOUT_MS },
    );
  }

  async listPredictionRuns(
    sessionId: string,
    signal?: AbortSignal,
  ): Promise<PredictionRunResponse[]> {
    const validSessionId = validateSessionUuid(sessionId);
    return this.get<PredictionRunResponse[]>(
      `/sessions/${encodeURIComponent(validSessionId)}/runs`,
      { signal, timeoutMs: DEFAULT_INFERENCE_OP_TIMEOUT_MS },
    );
  }

  async enqueuePredictionRun(
    sessionId: string,
    payload?: CreateRunRequest,
    signal?: AbortSignal,
  ): Promise<PredictionRunResponse> {
    const validSessionId = validateSessionUuid(sessionId);
    return this.post<PredictionRunResponse, CreateRunRequest>(
      `/sessions/${encodeURIComponent(validSessionId)}/runs`,
      payload ?? {},
      { signal, timeoutMs: DEFAULT_INFERENCE_OP_TIMEOUT_MS },
    );
  }

  async getPredictionRun(
    sessionId: string,
    runId: string,
    signal?: AbortSignal,
  ): Promise<PredictionRunResponse> {
    const validSessionId = validateSessionUuid(sessionId);
    const validRunId = validateRunUuid(runId);
    return this.get<PredictionRunResponse>(
      `/sessions/${encodeURIComponent(validSessionId)}/runs/${encodeURIComponent(validRunId)}`,
      { signal, timeoutMs: DEFAULT_INFERENCE_OP_TIMEOUT_MS },
    );
  }

  async getPredictionRunEvents(
    sessionId: string,
    runId: string,
    signal?: AbortSignal,
  ): Promise<PredictedEventResponse[]> {
    const validSessionId = validateSessionUuid(sessionId);
    const validRunId = validateRunUuid(runId);
    return this.get<PredictedEventResponse[]>(
      `/sessions/${encodeURIComponent(validSessionId)}/runs/${encodeURIComponent(validRunId)}/events`,
      { signal, timeoutMs: DEFAULT_INFERENCE_OP_TIMEOUT_MS },
    );
  }

  async getPredictionRunTimeline(
    sessionId: string,
    runId: string,
    params: TimelineSliceParams = {},
    signal?: AbortSignal,
  ): Promise<TimelineSliceResponse> {
    const validSessionId = validateSessionUuid(sessionId);
    const validRunId = validateRunUuid(runId);
    const startS = params.startS ?? 0;
    const endS = params.endS;
    const downsampleFactor = params.downsampleFactor ?? 1;

    if (!Number.isFinite(startS) || startS < 0) {
      throw new ApiClientError({
        kind: 'config',
        status: null,
        code: 'INVALID_TIME_RANGE',
        title: 'Invalid Timeline Range',
        message: 'Timeline startS must be a finite number >= 0.',
        retryable: false,
      });
    }
    if (
      endS !== undefined &&
      endS !== null &&
      (!Number.isFinite(endS) || endS <= startS)
    ) {
      throw new ApiClientError({
        kind: 'config',
        status: null,
        code: 'INVALID_TIME_RANGE',
        title: 'Invalid Timeline Range',
        message: 'Timeline endS must be a finite number strictly greater than startS.',
        retryable: false,
      });
    }
    if (
      !Number.isInteger(downsampleFactor) ||
      downsampleFactor < 1 ||
      downsampleFactor > 60
    ) {
      throw new ApiClientError({
        kind: 'config',
        status: null,
        code: 'INVALID_DOWNSAMPLE',
        title: 'Invalid Downsample Factor',
        message: 'Timeline downsampleFactor must be an integer within [1, 60].',
        retryable: false,
      });
    }

    const search = new URLSearchParams();
    search.set('startS', String(startS));
    if (endS !== undefined && endS !== null) {
      search.set('endS', String(endS));
    }
    search.set('downsampleFactor', String(downsampleFactor));

    return this.get<TimelineSliceResponse>(
      `/sessions/${encodeURIComponent(validSessionId)}/runs/${encodeURIComponent(validRunId)}/timeline?${search.toString()}`,
      { signal, timeoutMs: DEFAULT_TIMELINE_TIMEOUT_MS },
    );
  }

  listPatients(
    cohortOrigin?: CohortOrigin | null,
    signal?: AbortSignal,
  ): Promise<PatientRecordResponse[]> {
    const query = cohortOrigin ? `?cohortOrigin=${encodeURIComponent(cohortOrigin)}` : '';
    return this.get<PatientRecordResponse[]>(`/patients${query}`, { signal });
  }

  createPatient(
    payload: CreatePatientRequest,
    signal?: AbortSignal,
  ): Promise<PatientRecordResponse> {
    return this.post<PatientRecordResponse, CreatePatientRequest>('/patients', payload, {
      signal,
    });
  }

  async getPatient(patientId: string, signal?: AbortSignal): Promise<PatientRecordResponse> {
    const validPatientId = validatePatientUuid(patientId);
    return this.get<PatientRecordResponse>(`/patients/${encodeURIComponent(validPatientId)}`, {
      signal,
    });
  }

  async getPatientConsentGovernance(
    patientId: string,
    signal?: AbortSignal,
  ): Promise<PatientConsentStatusResponse> {
    const validPatientId = validatePatientUuid(patientId);
    return this.get<PatientConsentStatusResponse>(
      `/patients/${encodeURIComponent(validPatientId)}/consent`,
      { signal },
    );
  }

  async recordPatientConsentGovernance(
    patientId: string,
    payload: RecordPatientConsentRequest,
    signal?: AbortSignal,
  ): Promise<PatientConsentStatusResponse> {
    const validPatientId = validatePatientUuid(patientId);
    return this.post<PatientConsentStatusResponse, RecordPatientConsentRequest>(
      `/patients/${encodeURIComponent(validPatientId)}/consent`,
      payload,
      { signal },
    );
  }

  listAllAdminPatientLinks(
    signal?: AbortSignal,
  ): Promise<AdminPatientUserLinkDetailResponse[]> {
    return this.get<AdminPatientUserLinkDetailResponse[]>('/admin/patient-links', { signal });
  }

  async listAdminPatientUserLinks(
    patientId: string,
    signal?: AbortSignal,
  ): Promise<AdminPatientUserLinkDetailResponse[]> {
    const validPatientId = validatePatientUuid(patientId);
    return this.get<AdminPatientUserLinkDetailResponse[]>(
      `/admin/patients/${encodeURIComponent(validPatientId)}/user-links`,
      { signal },
    );
  }

  async linkPatientPortalUser(
    patientId: string,
    userId: string,
    signal?: AbortSignal,
  ): Promise<PatientUserLinkResponse> {
    const validPatientId = validatePatientUuid(patientId);
    const validUserId = validateUserUuid(userId);
    return this.put<PatientUserLinkResponse>(
      `/admin/patients/${encodeURIComponent(validPatientId)}/user-links/${encodeURIComponent(validUserId)}`,
      undefined,
      { signal },
    );
  }

  async revokePatientPortalUser(
    patientId: string,
    userId: string,
    signal?: AbortSignal,
  ): Promise<void> {
    const validPatientId = validatePatientUuid(patientId);
    const validUserId = validateUserUuid(userId);
    return this.del<void>(
      `/admin/patients/${encodeURIComponent(validPatientId)}/user-links/${encodeURIComponent(validUserId)}`,
      { signal, expectEmptyResponse: true },
    );
  }

  getOwnPatientConsent(signal?: AbortSignal): Promise<PatientConsentStatusResponse> {
    return this.get<PatientConsentStatusResponse>('/patient/consent', { signal });
  }

  withdrawOwnPatientConsent(
    payload?: WithdrawPatientConsentRequest,
    signal?: AbortSignal,
  ): Promise<PatientConsentStatusResponse> {
    return this.post<PatientConsentStatusResponse, WithdrawPatientConsentRequest>(
      '/patient/consent/withdraw',
      payload ?? {},
      { signal },
    );
  }

  getOwnPatientSummary(signal?: AbortSignal): Promise<PatientPortalSummaryResponse> {
    return this.get<PatientPortalSummaryResponse>('/patient/summary', { signal });
  }

  async getOwnPatientSessionSummary(
    sessionId: string,
    signal?: AbortSignal,
  ): Promise<PatientSessionSummaryResponse> {
    const validSessionId = validateSessionUuid(sessionId);
    return this.get<PatientSessionSummaryResponse>(
      `/patient/summary/sessions/${encodeURIComponent(validSessionId)}`,
      { signal },
    );
  }

  private mapCaughtFailure(
    error: unknown,
    method: string,
    callerSignal: AbortSignal | undefined,
    isTimedOut: () => boolean,
  ): ApiClientError {
    if (error instanceof ApiClientError) {
      return error;
    }
    if (callerSignal?.aborted) {
      return createAbortedError();
    }
    if (isTimedOut()) {
      return createTimeoutError(method);
    }
    return createNetworkError(method);
  }

  private async executeFetch<T, TBody>(
    url: string,
    options: RequestOptions<TBody> & {
      dispatchedToken: string | null;
      notifyOnUnauthorized: boolean;
    },
  ): Promise<T> {
    const method = options.method ?? 'GET';
    const timeoutMs = options.timeoutMs === undefined ? this.defaultTimeoutMs : options.timeoutMs;
    const { signal, isTimedOut, cleanup } = createCombinedRequestSignal(options.signal, timeoutMs);

    try {
      const headers: Record<string, string> = {
        Accept: 'application/json',
        ...(options.headers ?? {}),
      };
      if (this.needsCsrfCookieRefresh(options.dispatchedToken, method, headers[CSRF_HEADER_NAME])) {
        const refreshedCsrf = await this.resolveCsrfTokenForUnsafeRequest(
          options.dispatchedToken,
          method,
          headers[CSRF_HEADER_NAME],
          signal,
        );
        if (refreshedCsrf !== null) {
          headers[CSRF_HEADER_NAME] = refreshedCsrf;
        }
      } else if (isUnsafeHttpMethod(method) && !headers[CSRF_HEADER_NAME]) {
        const csrfToken = readCsrfCookieToken();
        if (csrfToken !== null) {
          headers[CSRF_HEADER_NAME] = csrfToken;
        }
      }

      let serializedBody: BodyInit | undefined;
      if (options.body !== undefined) {
        if (!headers['Content-Type']) {
          headers['Content-Type'] = 'application/json';
        }
        serializedBody = JSON.stringify(options.body);
      }

      const response = await fetch(url, {
        method,
        headers,
        body: serializedBody,
        signal,
        credentials: 'same-origin',
      });

      if (!response.ok) {
        const normalized = await normalizeHttpErrorResponse(response, method);
        if (response.status === 401 && options.notifyOnUnauthorized) {
          this.notifyUnauthorizedIfMatching(options.dispatchedToken);
        }
        throw normalized;
      }

      if (response.status === 204 || options.expectEmptyResponse) {
        return undefined as T;
      }

      const rawText = await response.text();
      if (rawText.trim().length === 0) {
        return undefined as T;
      }

      try {
        return JSON.parse(rawText) as T;
      } catch {
        throw createInvalidJsonError();
      }
    } catch (error) {
      throw this.mapCaughtFailure(error, method, options.signal, isTimedOut);
    } finally {
      cleanup();
    }
  }
}
