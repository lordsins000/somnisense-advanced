import { useMemo, useState } from 'react';
import { Link } from 'react-router';
import { Info, ShieldCheck } from 'lucide-react';
import type { AuthSession, QcRuleProfile } from '@/types/api';
import {
  useQualityAssessmentsQuery,
  useRunQualityCheckMutation,
  useSessionDetailQuery,
  useSessionSelection,
} from '@/hooks';
import { useAuth } from '@/lib/auth';
import { DEFAULT_QC_RULE_PROFILE, evaluateQualityEligibility } from '@/lib/quality';
import { QualityAssessmentInspector, QualityEligibilityCard } from '@/components/quality';
import { SessionSelectorCard } from '@/components/recordings';
import { Badge, Button, ErrorState, LoadingState, StatusBadge } from '@/components/ui';

interface QualitySessionWorkspaceProps {
  sessionId: string;
  authSession: AuthSession | null;
}

function QualitySessionWorkspace({ sessionId, authSession }: QualitySessionWorkspaceProps) {
  const [selectedProfile, setSelectedProfile] = useState<QcRuleProfile>(DEFAULT_QC_RULE_PROFILE);
  const [selectedQcId, setSelectedQcId] = useState<string | null>(null);
  const [qcLock] = useState(() => {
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

  const detailQuery = useSessionDetailQuery(sessionId, true);
  const qualityQuery = useQualityAssessmentsQuery(sessionId, true);
  const runQcMutation = useRunQualityCheckMutation();

  const eligibility = useMemo(
    () => evaluateQualityEligibility(detailQuery.data, authSession),
    [detailQuery.data, authSession],
  );

  const handleRunQc = () => {
    if (!eligibility.canRunQualityCheck || runQcMutation.isPending || !qcLock.tryAcquire()) {
      return;
    }
    void runQcMutation
      .mutateAsync({ sessionId, qcRuleProfile: selectedProfile })
      .then((created) => {
        setSelectedQcId(created.qcId);
      })
      .catch(() => {
        // Error stays surfaced in QualityEligibilityCard
      })
      .finally(() => {
        qcLock.release();
      });
  };

  return (
    <>
      {detailQuery.isLoading && (
        <LoadingState
          label="Inspecting session detail and stream integrity"
          description="Fetching GET /api/v1/sessions/{sessionId} to verify finalization and checksums."
        />
      )}

      {detailQuery.isError && (
        <ErrorState
          title={detailQuery.error.title}
          description={detailQuery.error.message}
          code={detailQuery.error.code}
          onRetry={() => void detailQuery.refetch()}
        />
      )}

      {detailQuery.isSuccess && (
        <QualityEligibilityCard
          session={detailQuery.data}
          eligibility={eligibility}
          selectedProfile={selectedProfile}
          onProfileChange={setSelectedProfile}
          isRunning={runQcMutation.isPending}
          runError={runQcMutation.error}
          onRunQualityCheck={handleRunQc}
          onCancelQualityCheck={runQcMutation.cancelQualityCheck}
        />
      )}

      {qualityQuery.isLoading && (
        <LoadingState label="Loading persisted signal quality assessments" />
      )}

      {qualityQuery.isError && (
        <ErrorState
          title={qualityQuery.error.title}
          description={qualityQuery.error.message}
          code={qualityQuery.error.code}
          onRetry={() => void qualityQuery.refetch()}
        />
      )}

      {qualityQuery.isSuccess && (
        <QualityAssessmentInspector
          sessionId={sessionId}
          assessments={qualityQuery.data}
          selectedQcId={selectedQcId}
          onSelectQcId={setSelectedQcId}
        />
      )}
    </>
  );
}

export function SignalQualityPage() {
  const { session: authSession } = useAuth();
  const { sessionsQuery, sortedSessions, validSelectedId, handleSelectSession } =
    useSessionSelection(authSession?.subject);

  return (
    <div className="space-y-6">
      <section aria-labelledby="quality-page-heading" className="space-y-2">
        <div className="flex flex-wrap items-center gap-2">
          <StatusBadge status="active" label="Protected Route · M1-D4" />
          <Badge variant="info" mono icon={<ShieldCheck className="size-3.5" />}>
            SQE v1.0.1 / phase6b_qc_24_v1
          </Badge>
          <Badge variant="neutral" mono>
            /api/v1/sessions/{'{sessionId}'}/quality
          </Badge>
        </div>

        <h1
          id="quality-page-heading"
          className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl"
        >
          Signal Quality Assessment
        </h1>
        <p className="max-w-3xl text-sm text-ink-secondary">
          Retrospective causal signal-quality inspection and persistent audit history. Executing a
          new audit requires explicit trigger by the owning <code className="font-mono">researcher_analyst</code>{' '}
          with backend inference enabled; running quality assessment never triggers AI inference.
        </p>
      </section>

      <SessionSelectorCard
        headingId="qc-session-picker-heading"
        selectId="quality-session-select"
        subject={authSession?.subject}
        sortedSessions={sortedSessions}
        validSelectedId={validSelectedId}
        onSelectSession={handleSelectSession}
        isLoading={sessionsQuery.isLoading}
        isFetching={sessionsQuery.isFetching}
        isSuccess={sessionsQuery.isSuccess}
        error={sessionsQuery.error}
        onRefresh={() => void sessionsQuery.refetch()}
        emptyIcon={<ShieldCheck className="size-5" />}
        emptyDescription="Register, upload, and finalize a recording in Recordings before auditing signal quality."
        actions={
          validSelectedId && (
            <Button asChild variant="outline" size="sm">
              <Link to={`/recordings/${encodeURIComponent(validSelectedId)}`}>Open Session Detail</Link>
            </Button>
          )
        }
      />

      {validSelectedId !== null && (
        <QualitySessionWorkspace
          key={validSelectedId}
          sessionId={validSelectedId}
          authSession={authSession}
        />
      )}

      <div className="flex items-start gap-2 rounded-md border border-border bg-subtle px-4 py-3 text-xs text-ink-muted">
        <Info className="mt-0.5 size-4 shrink-0 text-accent" aria-hidden="true" />
        <p>
          Quality audits execute exclusively through relative Spring Boot{' '}
          <code className="font-mono">/api/v1/sessions/{'{sessionId}'}/quality*</code> routes.
          Browser code never invokes internal inference workers or reimplements causal SQE metrics client-side.
        </p>
      </div>
    </div>
  );
}
