import { useMemo, useState } from 'react';
import { Link } from 'react-router';
import { Cpu, Info, RefreshCw } from 'lucide-react';
import type {
  AuthSession,
  CalibrationStatus,
  ModelVersionResponse,
  OperatingRegime,
  QcRuleProfile,
} from '@/types/api';
import {
  useEnqueueRunMutation,
  useModelsQuery,
  useQualityAssessmentsQuery,
  useRunsQuery,
  useSessionDetailQuery,
  useSessionSelection,
} from '@/hooks';
import { ApiClientError } from '@/lib/api';
import { useAuth } from '@/lib/auth';
import { evaluateInferenceEligibility } from '@/lib/inference';
import { DEFAULT_QC_RULE_PROFILE } from '@/lib/quality';
import {
  InferenceLaunchPanel,
  InitiateInferenceDialog,
  PredictionRunDetailPanel,
} from '@/components/inference';
import { SessionSelectorCard } from '@/components/recordings';
import {
  Badge,
  Button,
  Card,
  CardContent,
  CardDescription,
  CardHeader,
  CardTitle,
  EmptyState,
  ErrorState,
  LoadingState,
  StatusBadge,
} from '@/components/ui';

interface InferenceSessionWorkspaceProps {
  sessionId: string;
  urlRunId: string | null;
  authSession: AuthSession | null;
  models: readonly ModelVersionResponse[];
  modelsLoading: boolean;
  modelsSuccess: boolean;
  modelsError: Error | null;
  onRetryModels: () => void;
  onSyncRunId: (runId: string) => void;
}

function InferenceSessionWorkspace({
  sessionId,
  urlRunId,
  authSession,
  models,
  modelsLoading,
  modelsSuccess,
  modelsError,
  onRetryModels,
  onSyncRunId,
}: InferenceSessionWorkspaceProps) {
  const [confirmOpen, setConfirmOpen] = useState(false);
  const [enqueueLock] = useState(() => {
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

  const activeModels = useMemo(() => models.filter((m) => m.activeForResearch), [models]);
  const [selectedModelTag, setSelectedModelTag] = useState<string>(
    () => activeModels[0]?.modelTag ?? '',
  );
  const [operatingRegime, setOperatingRegime] = useState<OperatingRegime>('MAXF1');
  const [calibrationMode, setCalibrationMode] =
    useState<CalibrationStatus>('CALIBRATED_TRAIN_ONLY');
  const [qcRuleProfile, setQcRuleProfile] = useState<QcRuleProfile>(DEFAULT_QC_RULE_PROFILE);
  const [applyQualitySafetyRules, setApplyQualitySafetyRules] = useState(true);

  const detailQuery = useSessionDetailQuery(sessionId, true);
  const qualityQuery = useQualityAssessmentsQuery(sessionId, true);
  const runsQuery = useRunsQuery(sessionId, { enabled: true, pollWhenActive: true });
  const enqueueMutation = useEnqueueRunMutation();

  const runs = useMemo(() => runsQuery.data ?? [], [runsQuery.data]);
  const qualityAssessments = useMemo(() => qualityQuery.data ?? [], [qualityQuery.data]);

  const eligibility = useMemo(
    () =>
      evaluateInferenceEligibility(
        detailQuery.data,
        authSession,
        qualityAssessments,
        models,
        runs,
      ),
    [authSession, detailQuery.data, models, qualityAssessments, runs],
  );

  const effectiveModelTag =
    activeModels.find((m) => m.modelTag === selectedModelTag)?.modelTag ??
    activeModels[0]?.modelTag ??
    '';

  const selectedModel =
    activeModels.find((m) => m.modelTag === effectiveModelTag) ?? activeModels[0] ?? null;

  const selectedRun = useMemo(() => {
    if (runs.length === 0) {
      return null;
    }
    return (urlRunId ? runs.find((r) => r.runId === urlRunId) : undefined) ?? runs[0];
  }, [runs, urlRunId]);

  const handleOpenConfirm = () => {
    enqueueMutation.reset();
    setConfirmOpen(true);
  };

  const handleConfirmEnqueue = () => {
    if (
      enqueueMutation.isPending ||
      !eligibility.canInitiateInference ||
      !selectedModel ||
      !enqueueLock.tryAcquire()
    ) {
      return;
    }
    void enqueueMutation
      .mutateAsync({
        sessionId,
        request: {
          modelTag: selectedModel.modelTag,
          operatingRegime,
          calibrationMode,
          qcRuleProfile,
          applyQualitySafetyRules,
        },
      })
      .then((created) => {
        onSyncRunId(created.runId);
        setConfirmOpen(false);
      })
      .catch(() => {
        // Error stays surfaced inside dialog + launch panel
      })
      .finally(() => {
        enqueueLock.release();
      });
  };

  const modelsApiError = modelsError instanceof ApiClientError ? modelsError : null;

  return (
    <>
      {(detailQuery.isLoading || qualityQuery.isLoading || modelsLoading) && (
        <LoadingState
          label="Inspecting session eligibility, model registry, and sensor integrity"
          description="Verifying recording finalization, quality history, and registered models via Spring Boot."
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

      {qualityQuery.isError && (
        <ErrorState
          title={qualityQuery.error.title}
          description={qualityQuery.error.message}
          code={qualityQuery.error.code}
          onRetry={() => void qualityQuery.refetch()}
        />
      )}

      {modelsError && (
        <ErrorState
          title={modelsApiError?.title ?? 'Failed to Load Model Registry'}
          description={
            modelsApiError?.message ??
            'Could not retrieve registered research model bundles from backend.'
          }
          code={modelsApiError?.code ?? 'MODELS_LOAD_ERROR'}
          onRetry={onRetryModels}
        />
      )}

      {detailQuery.isSuccess && qualityQuery.isSuccess && modelsSuccess && (
        <InferenceLaunchPanel
          session={detailQuery.data}
          eligibility={eligibility}
          allModels={models}
          selectedModelTag={effectiveModelTag}
          onModelTagChange={setSelectedModelTag}
          operatingRegime={operatingRegime}
          onOperatingRegimeChange={setOperatingRegime}
          calibrationMode={calibrationMode}
          onCalibrationModeChange={setCalibrationMode}
          qcRuleProfile={qcRuleProfile}
          onQcRuleProfileChange={setQcRuleProfile}
          applyQualitySafetyRules={applyQualitySafetyRules}
          onApplyQualitySafetyRulesChange={setApplyQualitySafetyRules}
          isEnqueueing={enqueueMutation.isPending}
          enqueueError={enqueueMutation.error}
          onRequestConfirm={handleOpenConfirm}
        />
      )}

      {/* Prediction Run History */}
      <Card as="section" aria-labelledby="runs-history-heading">
        <CardHeader>
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <CardTitle id="runs-history-heading">Session Prediction Runs</CardTitle>
              <CardDescription>
                Persisted execution history and active run status (
                <code className="font-mono">GET /api/v1/sessions/{'{sessionId}'}/runs</code>).
              </CardDescription>
            </div>
            <div className="flex items-center gap-2">
              <Badge variant="neutral" mono>
                {runs.length} run(s)
              </Badge>
              <Button
                variant="outline"
                size="sm"
                loading={runsQuery.isFetching}
                onClick={() => void runsQuery.refetch()}
                leftIcon={<RefreshCw className="size-3.5" />}
              >
                Refresh Runs
              </Button>
            </div>
          </div>
        </CardHeader>
        <CardContent>
          {runsQuery.isLoading && <LoadingState label="Loading prediction run history" />}

          {runsQuery.isError && (
            <ErrorState
              title={runsQuery.error.title}
              description={runsQuery.error.message}
              code={runsQuery.error.code}
              onRetry={() => void runsQuery.refetch()}
            />
          )}

          {runsQuery.isSuccess && runs.length === 0 && (
            <EmptyState
              icon={<Cpu className="size-5" />}
              title="No Prediction Runs Recorded"
              description="No AI inference runs have been dispatched for this recording session yet."
            />
          )}

          {runsQuery.isSuccess && runs.length > 0 && (
            <ul className="space-y-2" aria-label="Session prediction runs list">
              {runs.map((item) => {
                const isSelected = item.runId === selectedRun?.runId;
                return (
                  <li key={item.runId}>
                    <button
                      type="button"
                      onClick={() => onSyncRunId(item.runId)}
                      aria-pressed={isSelected}
                      className={`flex w-full flex-wrap items-center justify-between gap-2 rounded-md border px-3.5 py-2.5 text-left text-xs transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus ${
                        isSelected
                          ? 'border-accent-border bg-accent-soft text-ink'
                          : 'border-border bg-panel text-ink-secondary hover:bg-subtle'
                      }`}
                    >
                      <div className="flex flex-wrap items-center gap-2">
                        <Badge
                          variant={
                            item.jobStatus === 'COMPLETED'
                              ? 'success'
                              : item.jobStatus === 'ABSTAINED_FULL'
                                ? 'warning'
                                : item.jobStatus === 'FAILED'
                                  ? 'danger'
                                  : 'info'
                          }
                          mono
                        >
                          {item.jobStatus}
                        </Badge>
                        <span className="font-mono font-semibold text-ink">{item.runId}</span>
                        <Badge variant="neutral" mono>
                          {item.operatingRegime} · {item.calibrationStatus}
                        </Badge>
                      </div>
                      <span className="font-mono text-ink-muted tabular-nums">
                        {new Date(item.createdAt).toLocaleString()}
                      </span>
                    </button>
                  </li>
                );
              })}
            </ul>
          )}
        </CardContent>
      </Card>

      {selectedRun && (
        <PredictionRunDetailPanel
          run={selectedRun}
          onRefreshRuns={() => void runsQuery.refetch()}
          isRefreshingRuns={runsQuery.isFetching}
          isPollingPaused={runsQuery.isError}
        />
      )}

      {detailQuery.isSuccess && eligibility.latestQc && selectedModel && (
        <InitiateInferenceDialog
          open={confirmOpen}
          onOpenChange={setConfirmOpen}
          session={detailQuery.data}
          latestQc={eligibility.latestQc}
          selectedModel={selectedModel}
          operatingRegime={operatingRegime}
          calibrationMode={calibrationMode}
          qcRuleProfile={qcRuleProfile}
          applyQualitySafetyRules={applyQualitySafetyRules}
          canInitiateInference={eligibility.canInitiateInference}
          isPending={enqueueMutation.isPending}
          error={enqueueMutation.error}
          onConfirm={handleConfirmEnqueue}
        />
      )}
    </>
  );
}

export function InferenceRunsPage() {
  const { session: authSession } = useAuth();
  const {
    sessionsQuery,
    sortedSessions,
    validUrlSessionId,
    validUrlRunId,
    validSelectedId,
    handleSelectSession,
    handleSyncRunId,
  } = useSessionSelection(authSession?.subject);
  const modelsQuery = useModelsQuery(true);
  const orphanRunParamNotice = validUrlRunId !== null && validUrlSessionId === null;

  const models = useMemo<readonly ModelVersionResponse[]>(
    () => modelsQuery.data ?? [],
    [modelsQuery.data],
  );

  return (
    <div className="space-y-6">
      <section aria-labelledby="inference-page-heading" className="space-y-2">
        <div className="flex flex-wrap items-center gap-2">
          <StatusBadge status="active" label="Protected Route · M1-D4" />
          <Badge variant="info" mono icon={<Cpu className="size-3.5" />}>
            Explicit Async Execution
          </Badge>
          <Badge variant="neutral" mono>
            /api/v1/sessions/{'{sessionId}'}/runs
          </Badge>
        </div>

        <h1
          id="inference-page-heading"
          className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl"
        >
          AI Inference Runs &amp; Predictions
        </h1>
        <p className="max-w-3xl text-sm text-ink-secondary">
          Initiate verified retrospective inference on finalized, quality-audited recordings and
          inspect calibration lineage, modality gates, abstention, and predicted event intervals.
        </p>
      </section>

      {orphanRunParamNotice && (
        <div className="flex items-start gap-2 rounded-md border border-status-info-border bg-status-info-bg px-3.5 py-2.5 text-xs text-status-info-fg">
          <Info className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
          <span>
            Query parameter <code className="font-mono">runId</code> requires a matching{' '}
            <code className="font-mono">sessionId</code> (Spring Boot does not expose a global{' '}
            <code className="font-mono">/runs/{'{runId}'}</code> route). Select the owning recording
            session below.
          </span>
        </div>
      )}

      <SessionSelectorCard
        headingId="inf-session-picker-heading"
        selectId="inference-session-select"
        subject={authSession?.subject}
        sortedSessions={sortedSessions}
        validSelectedId={validSelectedId}
        onSelectSession={handleSelectSession}
        isLoading={sessionsQuery.isLoading}
        isFetching={sessionsQuery.isFetching || modelsQuery.isFetching}
        isSuccess={sessionsQuery.isSuccess}
        error={sessionsQuery.error}
        onRefresh={() => {
          void sessionsQuery.refetch();
          void modelsQuery.refetch();
        }}
        refreshLabel="Refresh Sessions & Models"
        emptyIcon={<Cpu className="size-5" />}
        emptyDescription="Register, upload, finalize, and quality-audit a session before dispatching inference."
        actions={
          validSelectedId && (
            <>
              <Button asChild variant="outline" size="sm">
                <Link to={`/signal-quality?sessionId=${encodeURIComponent(validSelectedId)}`}>
                  Signal Quality
                </Link>
              </Button>
              <Button asChild variant="outline" size="sm">
                <Link to={`/recordings/${encodeURIComponent(validSelectedId)}`}>Session Detail</Link>
              </Button>
            </>
          )
        }
      />

      {validSelectedId !== null && (
        <InferenceSessionWorkspace
          key={validSelectedId}
          sessionId={validSelectedId}
          urlRunId={validUrlSessionId === validSelectedId ? validUrlRunId : null}
          authSession={authSession}
          models={models}
          modelsLoading={modelsQuery.isLoading}
          modelsSuccess={modelsQuery.isSuccess}
          modelsError={modelsQuery.error}
          onRetryModels={() => void modelsQuery.refetch()}
          onSyncRunId={handleSyncRunId}
        />
      )}

      <div className="flex items-start gap-2 rounded-md border border-border bg-subtle px-4 py-3 text-xs text-ink-muted">
        <Info className="mt-0.5 size-4 shrink-0 text-accent" aria-hidden="true" />
        <p>
          All quality and inference requests route strictly through relative Spring Boot{' '}
          <code className="font-mono">/api/v1/sessions/{'{sessionId}'}/runs*</code> endpoints.
          Browser code never calls internal inference, simulator, or database services directly.
        </p>
      </div>
    </div>
  );
}
