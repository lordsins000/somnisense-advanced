import { FlaskConical, RefreshCw, ShieldCheck } from 'lucide-react';
import { useModelsQuery } from '@/hooks';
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

export function ResearchPage() {
  const modelsQuery = useModelsQuery(true);
  const models = modelsQuery.data ?? [];
  const activeCount = models.filter((m) => m.activeForResearch).length;

  return (
    <div className="space-y-6">
      <section aria-labelledby="research-heading" className="space-y-2">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div className="flex items-center gap-2">
            <Badge variant="info" mono>
              M2-D
            </Badge>
            <StatusBadge status="active" label="Read-Only Registry" />
            <Badge variant="neutral" mono>
              GET /api/v1/models
            </Badge>
          </div>
          <Button
            type="button"
            variant="outline"
            size="sm"
            loading={modelsQuery.isFetching}
            onClick={() => void modelsQuery.refetch()}
            leftIcon={<RefreshCw className="size-3.5" />}
          >
            Refresh Registry
          </Button>
        </div>

        <h1
          id="research-heading"
          className="text-2xl font-semibold tracking-tight text-ink sm:text-3xl"
        >
          Research Model Registry
        </h1>
        <p className="max-w-3xl text-sm leading-relaxed text-ink-muted">
          Read-only inspection of registered SOMNISENSE ADVANCED model versions, calibration
          modes, and SHA-256 bundle integrity commitments. Model replacement, retraining,
          recalibration, and artifact manipulation are disabled.
        </p>
      </section>

      <div
        role="note"
        className="flex items-start gap-2 rounded-md border border-status-warning-border bg-status-warning-bg px-4 py-3 text-xs text-status-warning-fg"
      >
        <ShieldCheck className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
        <p>
          <strong>Non-clinical research prototype:</strong> Registered models are evaluated for
          retrospective acoustic and SpO2 research only and must not be used for clinical diagnosis
          or patient screening.
        </p>
      </div>

      {modelsQuery.isLoading && <LoadingState label="Loading registered model versions" />}

      {modelsQuery.isError && (
        <ErrorState
          title={modelsQuery.error.title}
          description={modelsQuery.error.message}
          code={modelsQuery.error.code}
          onRetry={() => void modelsQuery.refetch()}
        />
      )}

      {modelsQuery.isSuccess && models.length === 0 && (
        <EmptyState
          icon={<FlaskConical className="size-8" aria-hidden="true" />}
          title="No model versions registered"
          description="Spring Boot returned zero registered model entries from /api/v1/models."
        />
      )}

      {modelsQuery.isSuccess && models.length > 0 && (
        <>
          <div className="grid gap-4 sm:grid-cols-2">
            <Card>
              <CardHeader className="pb-2">
                <CardDescription>Registered Model Versions</CardDescription>
                <CardTitle className="text-2xl font-mono">{models.length}</CardTitle>
              </CardHeader>
            </Card>
            <Card>
              <CardHeader className="pb-2">
                <CardDescription>Active for Research</CardDescription>
                <CardTitle className="text-2xl font-mono">{activeCount}</CardTitle>
              </CardHeader>
            </Card>
          </div>

          <section aria-labelledby="models-list-heading" className="space-y-4">
            <h2 id="models-list-heading" className="text-base font-semibold text-ink">
              Registered Bundles &amp; Calibration Lineage
            </h2>
            <div className="grid gap-4">
              {models.map((model) => (
                <Card key={model.modelVersionId}>
                  <CardHeader>
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <div className="flex flex-wrap items-center gap-2">
                        <CardTitle className="font-mono text-base">{model.modelTag}</CardTitle>
                        <StatusBadge
                          status={model.activeForResearch ? 'active' : 'planned'}
                          label={model.activeForResearch ? 'Active for Research' : 'Inactive'}
                        />
                      </div>
                      <Badge variant="neutral" mono>
                        {model.calibrationKind}
                      </Badge>
                    </div>
                    <CardDescription>{model.architecture}</CardDescription>
                  </CardHeader>
                  <CardContent>
                    <dl className="grid gap-3 text-xs sm:grid-cols-2">
                      <div>
                        <dt className="font-medium text-ink-muted">Model Version ID</dt>
                        <dd className="mt-0.5 break-all font-mono text-ink">
                          {model.modelVersionId}
                        </dd>
                      </div>
                      <div>
                        <dt className="font-medium text-ink-muted">Registered At (UTC)</dt>
                        <dd className="mt-0.5 font-mono text-ink">
                          {new Date(model.createdAt).toISOString()}
                        </dd>
                      </div>
                      <div className="sm:col-span-2">
                        <dt className="font-medium text-ink-muted">Bundle SHA-256 Commitment</dt>
                        <dd className="mt-0.5 break-all font-mono text-ink">
                          {model.bundleSha256}
                        </dd>
                      </div>
                      <div className="sm:col-span-2">
                        <dt className="font-medium text-ink-muted">Calibrator SHA-256</dt>
                        <dd className="mt-0.5 break-all font-mono text-ink">
                          {model.calibratorSha256 ?? 'N/A'}
                        </dd>
                      </div>
                    </dl>
                  </CardContent>
                </Card>
              ))}
            </div>
          </section>
        </>
      )}
    </div>
  );
}

export default ResearchPage;
