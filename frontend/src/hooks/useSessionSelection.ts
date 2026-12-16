import { useMemo, useState } from 'react';
import { useSearchParams } from 'react-router';
import type { SessionResponse } from '@/types/api';
import { isValidUuid } from '@/lib/recordings';
import { useSessionsQuery } from './useSessionsQuery';

export function useSessionSelection(subject: string | null | undefined) {
  const [searchParams, setSearchParams] = useSearchParams();
  const urlSessionParam = searchParams.get('sessionId');
  const urlRunParam = searchParams.get('runId');

  const validUrlSessionId = isValidUuid(urlSessionParam ?? undefined)
    ? urlSessionParam!.trim()
    : null;
  const validUrlRunId = isValidUuid(urlRunParam ?? undefined) ? urlRunParam!.trim() : null;

  const [pinnedSessionId, setPinnedSessionId] = useState<string | null>(null);
  const sessionsQuery = useSessionsQuery(true);

  const sortedSessions = useMemo<readonly SessionResponse[]>(() => {
    const items = sessionsQuery.data ?? [];
    const owner = subject ?? '';
    return [...items].sort((a, b) => {
      const score = (s: SessionResponse) =>
        (s.ownerSubject === owner ? 2 : 0) + (s.finalizedAt !== null ? 1 : 0);
      const diff = score(b) - score(a);
      if (diff !== 0) return diff;
      return b.ingestedAt.localeCompare(a.ingestedAt);
    });
  }, [sessionsQuery.data, subject]);

  const validSelectedId = useMemo(() => {
    if (validUrlSessionId !== null) {
      return validUrlSessionId;
    }
    if (
      pinnedSessionId !== null &&
      sortedSessions.some((item) => item.sessionId === pinnedSessionId)
    ) {
      return pinnedSessionId;
    }
    return sortedSessions[0]?.sessionId ?? null;
  }, [pinnedSessionId, sortedSessions, validUrlSessionId]);

  const handleSelectSession = (nextId: string) => {
    const normalized = isValidUuid(nextId) ? nextId.trim() : null;
    setPinnedSessionId(normalized);
    if (normalized) {
      setSearchParams({ sessionId: normalized }, { replace: true });
    } else {
      setSearchParams({}, { replace: true });
    }
  };

  const handleSyncRunId = (runId: string) => {
    const normalizedRun = isValidUuid(runId) ? runId.trim() : null;
    if (validSelectedId && normalizedRun) {
      setSearchParams({ sessionId: validSelectedId, runId: normalizedRun }, { replace: true });
    }
  };

  return {
    sessionsQuery,
    sortedSessions,
    validUrlSessionId,
    validUrlRunId,
    validSelectedId,
    handleSelectSession,
    handleSyncRunId,
  };
}
