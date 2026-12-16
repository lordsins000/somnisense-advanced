import { useState } from 'react';
import { Link, useParams } from 'react-router';
import {
  Activity,
  AlertTriangle,
  ArrowLeft,
  CheckCircle2,
  Cpu,
  Info,
  Lock,
  PlaySquare,
  RefreshCw,
  ShieldCheck,
} from 'lucide-react';
import type { SessionFinalizeResponse, StreamAssetResponse, StreamKind } from '@/types/api';
import { useFinalizeSessionMutation, useSessionDetailQuery } from '@/hooks';
import { useAuth } from '@/lib/auth';
import { formatDurationSeconds, isValidUuid, STREAM_KINDS } from '@/lib/recordings';
import {
  FinalizeSessionDialog,
  ProvenanceBadge,
  ReviewerAssignmentsCard,
  StreamAssetCard,
} from '@/components/recordings';
import {
  Badge,
  Button,
  Card,
  CardContent,
  CardDescription,
  CardHeader,
  CardTitle,
  ErrorState,
  LoadingState,
  Separator,
  StatusBadge,
} from '@/components/ui';

export function RecordingDetailPage() {
  const { sessionId } = useParams<{ sessionId: string }>();
  const { session: authSession, hasRole } = useAuth();
  const [finalizeDialogOpen, setFinalizeDialogOpen] = useState(false);
  const [finalizeResult, setFinalizeResult] = useState<SessionFinalizeResponse | null>(null);
  const [finalizeLock] = useState(() => {
    let locked = false;
    return {
      tryAcquire(): boolean {
        if (locked) return false;
        locked = true;
        return true;
      },
      release(): void {
        locked = false;
      },
    };
  });

  const validUuid = isValidUuid(sessionId);
  const detailQuery = useSessionDetailQuery(sessionId, validUuid);
  const finalizeMutation = useFinalizeSessionMutation();

  if (!validUuid) {
    return (
      <div className="space-y-4">
        <h1 className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl">
          Invalid Recording Identifier
        </h1>
        <ErrorState
          title="Malformed Session UUID"
          description="The requested session identifier is not a valid UUID."
          code="INVALID_SESSION_ID"
          action={
            <Button asChild variant="outline" size="sm">
              <Link to="/recordings">
                <ArrowLeft className="size-3.5" aria-hidden="true" />
                <span>Back to Recordings</span>
              </Link>
            </Button>
          }
        />
      </div>
    );
  }

  if (detailQuery.isLoading) {
    return (
      <div className="space-y-4">
        <h1 className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl">
          Recording Session
        </h1>
        <LoadingState
          label="Loading session details and verifying stream checksums"
          description="Spring Boot verifies stored asset SHA-256 checksums during detail inspection."
        />
      </div>
    );
  }

  if (detailQuery.isError) {
    return (
      <div className="space-y-4">
        <h1 className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl">
          Recording Session Unavailable
        </h1>
        <ErrorState
          title={detailQuery.error.title}
          description={detailQuery.error.message}
          code={detailQuery.error.code}
          onRetry={() => void detailQuery.refetch()}
          action={
            <Button asChild variant="outline" size="sm">
              <Link to="/recordings">
                <ArrowLeft className="size-3.5" aria-hidden="true" />
                <span>Back to Recordings</span>
              </Link>
            </Button>
          }
        />
      </div>
    );
  }

  const record = detailQuery.data;
  if (!record) {
    return null;
  }

  const streamByKind = new Map<StreamKind, StreamAssetResponse>();
  for (const stream of record.streams) {
    streamByKind.set(stream.streamKind, stream);
  }

  const isOwnerResearcher =
    hasRole('researcher_analyst') &&
    authSession !== null &&
    record.ownerSubject === authSession.subject;
  const isFinalized = record.finalizedAt !== null;
  const isArchivedOrFailed =
    record.lifecycleStatus === 'FAILED' || record.lifecycleStatus === 'ARCHIVED';
  const canIngestOrFinalize = isOwnerResearcher && !isFinalized && !isArchivedOrFailed;
  const activeFinalizeResult =
    finalizeResult !== null && finalizeResult.sessionId === record.sessionId
      ? finalizeResult
      : null;
  const hasPlayableChecksumMismatch = record.streams.some(
    (s) =>
      (s.streamKind === 'RAW_AUDIO_WAV' || s.streamKind === 'SPO2_1HZ_CSV') &&
      !s.checksumVerified,
  );
  const hasChecksumMismatch = record.streams.some((s) => !s.checksumVerified);
  const hasPrimarySensor =
    streamByKind.has('RAW_AUDIO_WAV') || streamByKind.has('SPO2_1HZ_CSV');
  const meetsFinalizePrerequisites =
    record.syncContract === 'CONTRACT_A_RETROSPECTIVE' &&
    record.durationSeconds > 0 &&
    hasPrimarySensor;

  const handleConfirmFinalize = () => {
    if (finalizeMutation.isPending || !canIngestOrFinalize || !finalizeLock.tryAcquire()) {
      return;
    }
    void finalizeMutation
      .mutateAsync(record.sessionId)
      .then((res) => {
        setFinalizeResult(res);
        setFinalizeDialogOpen(false);
      })
      .catch(() => {
        // Error stays visible inside FinalizeSessionDialog
      })
      .finally(() => {
        finalizeLock.release();
      });
  };

  return (
    <div className="space-y-6">
      <section aria-labelledby="detail-heading" className="space-y-3">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <Button asChild variant="ghost" size="sm">
            <Link to="/recordings">
              <ArrowLeft className="size-3.5" aria-hidden="true" />
              <span>Back to Recordings</span>
            </Link>
          </Button>

          <Button
            variant="outline"
            size="sm"
            loading={detailQuery.isFetching}
            onClick={() => void detailQuery.refetch()}
            leftIcon={<RefreshCw className="size-3.5" />}
          >
            Refresh Detail
          </Button>
        </div>

        <div className="space-y-2">
          <div className="flex flex-wrap items-center gap-2">
            <ProvenanceBadge cohortOrigin={record.cohortOrigin} />
            <StatusBadge
              status={isFinalized ? 'active' : 'planned'}
              label={isFinalized ? 'Finalized (Streams Locked)' : 'Unfinalized (Ingestible)'}
            />
            <Badge variant="neutral" mono>
              {record.lifecycleStatus}
            </Badge>
            <Badge variant="warning" mono>
              {record.researchDisclaimer}
            </Badge>
          </div>
          <h1
            id="detail-heading"
            className="font-mono text-2xl font-semibold tracking-tight text-ink sm:text-3xl"
          >
            {record.patientPseudonym}
          </h1>
          <p className="font-mono text-xs text-ink-muted tabular-nums">
            Session UUID: {record.sessionId}
          </p>
        </div>
      </section>

      {isOwnerResearcher && isArchivedOrFailed && !isFinalized && (
        <div className="flex items-start gap-2 rounded-md border border-status-warning-border bg-status-warning-bg px-3.5 py-2.5 text-xs text-status-warning-fg">
          <AlertTriangle className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
          <span>
            Session lifecycle status is <code className="font-mono">{record.lifecycleStatus}</code>;
            backend rejects further stream uploads and finalization.
          </span>
        </div>
      )}

      {!isOwnerResearcher && (
        <div className="flex items-start gap-2 rounded-md border border-status-info-border bg-status-info-bg px-3.5 py-2.5 text-xs text-status-info-fg">
          <Info className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
          <span>
            Read-only view: stream uploads and finalization require both{' '}
            <code className="font-mono">researcher_analyst</code> role and matching session ownership (
            <code className="font-mono">{record.ownerSubject}</code>).
          </span>
        </div>
      )}

      {hasChecksumMismatch && (
        <ErrorState
          title="One or More Stored Streams Failed Integrity Verification"
          description="Spring Boot returned checksumVerified = false on one or more stream assets. Inspect the stream cards below before relying on or finalizing this recording."
          code="CHECKSUM_MISMATCH"
        />
      )}

      <Card as="section" aria-labelledby="metadata-heading">
        <CardHeader>
          <CardTitle id="metadata-heading">Session Metadata &amp; Alignment</CardTitle>
          <CardDescription>
            Authoritative recording parameters persisted in PostgreSQL via Spring Boot.
          </CardDescription>
        </CardHeader>
        <CardContent>
          <dl className="grid gap-4 text-xs sm:grid-cols-2 lg:grid-cols-4">
            <div>
              <dt className="text-ink-muted">Patient Internal UUID</dt>
              <dd className="mt-1 break-all font-mono text-ink tabular-nums">{record.patientId}</dd>
            </div>
            <div>
              <dt className="text-ink-muted">Owner Subject</dt>
              <dd className="mt-1 font-mono text-ink">{record.ownerSubject}</dd>
            </div>
            <div>
              <dt className="text-ink-muted">Synchronization Contract</dt>
              <dd className="mt-1 font-mono text-ink">{record.syncContract}</dd>
            </div>
            <div>
              <dt className="text-ink-muted">Duration</dt>
              <dd className="mt-1 font-mono text-ink tabular-nums">
                {formatDurationSeconds(record.durationSeconds)}
              </dd>
            </div>
            <div>
              <dt className="text-ink-muted">Sync Slope</dt>
              <dd className="mt-1 font-mono text-ink tabular-nums">
                {record.syncSlope !== null ? record.syncSlope : '1.0 (default)'}
              </dd>
            </div>
            <div>
              <dt className="text-ink-muted">Sync Intercept (s)</dt>
              <dd className="mt-1 font-mono text-ink tabular-nums">
                {record.syncInterceptS !== null ? record.syncInterceptS : '0.0 (default)'}
              </dd>
            </div>
            <div>
              <dt className="text-ink-muted">Ingested At</dt>
              <dd className="mt-1 font-mono text-ink tabular-nums">
                {new Date(record.ingestedAt).toLocaleString()}
              </dd>
            </div>
            <div>
              <dt className="text-ink-muted">Finalized At</dt>
              <dd className="mt-1 font-mono text-ink tabular-nums">
                {record.finalizedAt !== null
                  ? new Date(record.finalizedAt).toLocaleString()
                  : 'Not finalized'}
              </dd>
            </div>
          </dl>
        </CardContent>
      </Card>

      <Card as="section" aria-labelledby="finalize-heading">
        <CardHeader>
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <CardTitle id="finalize-heading">Recording Finalization Status</CardTitle>
              <CardDescription>
                Finalization verifies stream checksums and timeline bounds before downstream
                signal-quality inspection.
              </CardDescription>
            </div>
            <Badge variant={isFinalized ? 'success' : 'neutral'} mono>
              {isFinalized ? 'FINALIZED' : 'UNFINALIZED'}
            </Badge>
          </div>
        </CardHeader>
        <CardContent className="space-y-4">
          {activeFinalizeResult && (
            <div
              role="status"
              aria-live="polite"
              className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-status-success-border bg-status-success-bg px-3.5 py-2.5 text-xs text-status-success-fg"
            >
              <div className="flex items-center gap-2">
                <CheckCircle2 className="size-4 shrink-0" aria-hidden="true" />
                <span className="font-medium">
                  {activeFinalizeResult.idempotentReplay
                    ? 'Finalization already recorded (idempotent replay verified).'
                    : 'Recording session finalized and streams locked.'}
                </span>
              </div>
              <Badge variant="success" mono>
                {activeFinalizeResult.provenance}
              </Badge>
            </div>
          )}

          {isFinalized ? (
            <div className="flex flex-wrap items-center justify-between gap-3 rounded-md border border-border bg-subtle px-3.5 py-2.5 text-xs text-ink-secondary">
              <div className="flex items-center gap-2">
                <Lock className="size-4 shrink-0 text-status-success-fg" aria-hidden="true" />
                <span>
                  Finalized at{' '}
                  <strong className="font-mono text-ink">
                    {new Date(record.finalizedAt!).toLocaleString()}
                  </strong>
                  . Stream uploads and edits are permanently locked by the backend. Signal Quality
                  assessments and Inference runs remain separate explicit workflows.
                </span>
              </div>
              <div className="flex flex-wrap items-center gap-2">
                {isOwnerResearcher &&
                  !isArchivedOrFailed &&
                  !hasPlayableChecksumMismatch &&
                  record.syncContract === 'CONTRACT_A_RETROSPECTIVE' &&
                  record.durationSeconds > 0 &&
                  hasPrimarySensor && (
                    <Button asChild variant="outline" size="sm">
                      <Link to={`/simulator?sessionId=${encodeURIComponent(record.sessionId)}`}>
                        <PlaySquare className="size-3.5" aria-hidden="true" />
                        <span>Open in Simulator</span>
                      </Link>
                    </Button>
                  )}
                <Button asChild variant="outline" size="sm">
                  <Link to={`/signal-quality?sessionId=${encodeURIComponent(record.sessionId)}`}>
                    <ShieldCheck className="size-3.5" aria-hidden="true" />
                    <span>Signal Quality</span>
                  </Link>
                </Button>
                <Button asChild variant="outline" size="sm">
                  <Link to={`/inference-runs?sessionId=${encodeURIComponent(record.sessionId)}`}>
                    <Cpu className="size-3.5" aria-hidden="true" />
                    <span>Inference Runs</span>
                  </Link>
                </Button>
                <Button asChild variant="outline" size="sm">
                  <Link to={`/event-analysis?sessionId=${encodeURIComponent(record.sessionId)}`}>
                    <Activity className="size-3.5" aria-hidden="true" />
                    <span>Event Analysis</span>
                  </Link>
                </Button>
              </div>
            </div>
          ) : (
            <div className="space-y-3">
              <ul className="space-y-1 text-xs text-ink-secondary">
                <li className="flex items-center gap-2">
                  <Badge variant={record.syncContract === 'CONTRACT_A_RETROSPECTIVE' ? 'success' : 'warning'}>
                    {record.syncContract === 'CONTRACT_A_RETROSPECTIVE' ? 'Met' : 'Blocked'}
                  </Badge>
                  <span>Synchronization contract is CONTRACT_A_RETROSPECTIVE</span>
                </li>
                <li className="flex items-center gap-2">
                  <Badge variant={record.durationSeconds > 0 ? 'success' : 'warning'}>
                    {record.durationSeconds > 0 ? 'Met' : 'Blocked'}
                  </Badge>
                  <span>Duration is strictly positive (&gt; 0 s)</span>
                </li>
                <li className="flex items-center gap-2">
                  <Badge variant={hasPrimarySensor ? 'success' : 'warning'}>
                    {hasPrimarySensor ? 'Met' : 'Blocked'}
                  </Badge>
                  <span>At least one primary sensor stream (RAW_AUDIO_WAV or SPO2_1HZ_CSV) uploaded</span>
                </li>
              </ul>

              {canIngestOrFinalize && (
                <div className="flex flex-wrap items-center gap-3 pt-1">
                  <Button
                    variant="primary"
                    size="sm"
                    disabled={!meetsFinalizePrerequisites || finalizeMutation.isPending}
                    loading={finalizeMutation.isPending}
                    onClick={() => {
                      finalizeMutation.reset();
                      setFinalizeDialogOpen(true);
                    }}
                    leftIcon={<Lock className="size-3.5" />}
                  >
                    Finalize Recording
                  </Button>
                  {!meetsFinalizePrerequisites && (
                    <span className="text-xs text-ink-muted">
                      Satisfy all finalization prerequisites above to enable finalization.
                    </span>
                  )}
                </div>
              )}
            </div>
          )}
        </CardContent>
      </Card>

      <section aria-labelledby="streams-heading" className="space-y-3">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div>
            <h2 id="streams-heading" className="text-base font-semibold text-ink">
              Registered &amp; Uploadable Stream Assets
            </h2>
            <p className="text-xs text-ink-muted">
              Each stream kind holds at most one immutable SHA-256 asset per session.
            </p>
          </div>
          <Badge variant="neutral" mono>
            {record.streams.length} registered
          </Badge>
        </div>

        <div className="space-y-4">
          {STREAM_KINDS.map((kind) => (
            <StreamAssetCard
              key={`${record.sessionId}:${kind}`}
              sessionId={record.sessionId}
              streamKind={kind}
              asset={streamByKind.get(kind)}
              canModify={isOwnerResearcher && !isArchivedOrFailed}
              isFinalized={isFinalized}
            />
          ))}
        </div>
      </section>

      <Separator />

      <ReviewerAssignmentsCard
        key={record.sessionId}
        sessionId={record.sessionId}
        canManageAssignments={hasRole('system_admin') || isOwnerResearcher}
      />

      <div className="flex items-start gap-2 rounded-md border border-border bg-subtle px-4 py-3 text-xs text-ink-muted">
        <AlertTriangle className="mt-0.5 size-4 shrink-0 text-status-warning-fg" aria-hidden="true" />
        <p>
          Supported backend capabilities exclude session/asset deletion and listing assigned
          clinician reviewers (no GET assignments endpoint exists on Spring Boot). Finalization
          does not trigger retrospective quality checks or AI inference.
        </p>
      </div>

      {canIngestOrFinalize && (
        <FinalizeSessionDialog
          open={finalizeDialogOpen}
          onOpenChange={setFinalizeDialogOpen}
          patientPseudonym={record.patientPseudonym}
          sessionId={record.sessionId}
          isPending={finalizeMutation.isPending}
          error={finalizeMutation.error}
          onConfirm={handleConfirmFinalize}
        />
      )}
    </div>
  );
}
