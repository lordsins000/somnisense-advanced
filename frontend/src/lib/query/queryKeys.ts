import type { AuditLogFilterParams, TimelineSliceParams } from '@/types/api';

export const queryKeys = {
  all: ['somnisense'] as const,
  system: {
    all: ['somnisense', 'system'] as const,
    health: () => ['somnisense', 'system', 'health'] as const,
  },
  models: {
    all: ['somnisense', 'models'] as const,
    list: () => ['somnisense', 'models', 'list'] as const,
  },
  sessions: {
    all: ['somnisense', 'sessions'] as const,
    lists: () => ['somnisense', 'sessions', 'list'] as const,
    detail: (sessionId: string) => ['somnisense', 'sessions', 'detail', sessionId] as const,
  },
  auditLogs: {
    all: ['somnisense', 'audit-logs'] as const,
    list: (filters: number | AuditLogFilterParams = 50) =>
      typeof filters === 'number'
        ? (['somnisense', 'audit-logs', 'list', { limit: filters }] as const)
        : ([
            'somnisense',
            'audit-logs',
            'list',
            {
              limit: filters.limit ?? 50,
              outcome: filters.outcome ?? null,
              actionType: filters.actionType ?? '',
              actorSubject: filters.actorSubject ?? '',
            },
          ] as const),
  },
  account: {
    all: ['somnisense', 'account'] as const,
    me: () => ['somnisense', 'account', 'me'] as const,
  },
  admin: {
    all: ['somnisense', 'admin'] as const,
    users: () => ['somnisense', 'admin', 'users'] as const,
    userDetail: (userId: string) => ['somnisense', 'admin', 'users', userId] as const,
    tenants: () => ['somnisense', 'admin', 'tenants'] as const,
    assignments: (activeTenantId: string | null) =>
      ['somnisense', 'admin', 'assignments', activeTenantId] as const,
    allPatientLinks: (activeTenantId: string | null) =>
      ['somnisense', 'admin', 'patient-links', activeTenantId] as const,
    patientLinks: (activeTenantId: string | null, patientId: string) =>
      ['somnisense', 'admin', 'patients', activeTenantId, patientId, 'user-links'] as const,
  },
  patients: {
    all: ['somnisense', 'patients'] as const,
    list: (activeTenantId: string | null, cohortOrigin: string | null = null) =>
      ['somnisense', 'patients', 'list', activeTenantId, cohortOrigin ?? 'ALL'] as const,
    detail: (activeTenantId: string | null, patientId: string) =>
      ['somnisense', 'patients', 'detail', activeTenantId, patientId] as const,
    consent: (activeTenantId: string | null, patientId: string) =>
      ['somnisense', 'patients', 'consent', activeTenantId, patientId] as const,
  },
  portal: {
    all: ['somnisense', 'portal'] as const,
    consent: (activeTenantId: string | null) =>
      ['somnisense', 'portal', 'consent', activeTenantId] as const,
    summary: (activeTenantId: string | null) =>
      ['somnisense', 'portal', 'summary', activeTenantId] as const,
    sessionSummary: (activeTenantId: string | null, sessionId: string) =>
      ['somnisense', 'portal', 'session-summary', activeTenantId, sessionId] as const,
  },
  simulator: {
    all: ['somnisense', 'simulator'] as const,
    playbacks: (sessionId: string) =>
      ['somnisense', 'simulator', 'playbacks', sessionId] as const,
    playbackState: (sessionId: string, playbackId: string) =>
      ['somnisense', 'simulator', 'playbacks', sessionId, 'state', playbackId] as const,
    playbackWindow: (sessionId: string, playbackId: string) =>
      ['somnisense', 'simulator', 'playbacks', sessionId, 'window', playbackId] as const,
  },
  quality: {
    all: ['somnisense', 'quality'] as const,
    bySession: (sessionId: string) => ['somnisense', 'quality', sessionId] as const,
    list: (sessionId: string) => ['somnisense', 'quality', sessionId, 'list'] as const,
  },
  runs: {
    all: ['somnisense', 'runs'] as const,
    bySession: (sessionId: string) => ['somnisense', 'runs', sessionId] as const,
    list: (sessionId: string) => ['somnisense', 'runs', sessionId, 'list'] as const,
    detail: (sessionId: string, runId: string) =>
      ['somnisense', 'runs', sessionId, 'detail', runId] as const,
    events: (sessionId: string, runId: string) =>
      ['somnisense', 'runs', sessionId, 'events', runId] as const,
    timeline: (sessionId: string, runId: string, params?: TimelineSliceParams) =>
      [
        'somnisense',
        'runs',
        sessionId,
        'timeline',
        runId,
        {
          startS: params?.startS ?? 0,
          endS: params?.endS ?? null,
          downsampleFactor: params?.downsampleFactor ?? 1,
        },
      ] as const,
  },
} as const;
