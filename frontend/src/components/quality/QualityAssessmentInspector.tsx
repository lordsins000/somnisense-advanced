import { useMemo } from 'react';
import { Link } from 'react-router';
import { ArrowRight, Cpu, Info, ShieldCheck } from 'lucide-react';
import type { QualityAssessmentResponse } from '@/types/api';
import { parseFeatureQuantiles } from '@/lib/quality';
import {
  Badge,
  Button,
  Card,
  CardContent,
  CardDescription,
  CardHeader,
  CardTitle,
  EmptyState,
} from '@/components/ui';

export interface QualityAssessmentInspectorProps {
  sessionId: string;
  assessments: readonly QualityAssessmentResponse[];
  selectedQcId: string | null;
  onSelectQcId: (qcId: string) => void;
}

export function QualityAssessmentInspector({
  sessionId,
  assessments,
  selectedQcId,
  onSelectQcId,
}: QualityAssessmentInspectorProps) {
  const selected = useMemo(
    () => assessments.find((q) => q.qcId === selectedQcId) ?? assessments[0] ?? null,
    [assessments, selectedQcId],
  );

  const quantileRows = useMemo(
    () => (selected ? parseFeatureQuantiles(selected.featureQuantiles) : []),
    [selected],
  );

  if (assessments.length === 0 || selected === null) {
    return (
      <EmptyState
        icon={<ShieldCheck className="size-5" />}
        title="No Signal Quality Assessments Recorded"
        description="Spring Boot returned an empty persisted assessment history for this session. Trigger an explicit quality check above (if authorized) before dispatching AI inference."
      />
    );
  }

  return (
    <div className="space-y-6">
      {/* Persisted Assessment Selector / History */}
      <Card as="section" aria-labelledby="qc-history-heading">
        <CardHeader>
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <CardTitle id="qc-history-heading">
                Persisted Quality Assessment History
              </CardTitle>
              <CardDescription>
                Immutable causal quality audits recorded in PostgreSQL (
                <code className="font-mono">GET /api/v1/sessions/{'{sessionId}'}/quality</code>).
              </CardDescription>
            </div>
            <Badge variant="neutral" mono>
              {assessments.length} record(s)
            </Badge>
          </div>
        </CardHeader>
        <CardContent>
          <ul className="space-y-2" aria-label="Recorded quality assessments">
            {assessments.map((item, idx) => {
              const isSelected = item.qcId === selected.qcId;
              return (
                <li key={item.qcId}>
                  <button
                    type="button"
                    onClick={() => onSelectQcId(item.qcId)}
                    aria-pressed={isSelected}
                    className={`flex w-full flex-wrap items-center justify-between gap-2 rounded-md border px-3.5 py-2.5 text-left text-xs transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus ${
                      isSelected
                        ? 'border-accent-border bg-accent-soft text-ink'
                        : 'border-border bg-panel text-ink-secondary hover:bg-subtle'
                    }`}
                  >
                    <div className="flex flex-wrap items-center gap-2">
                      <Badge variant={idx === 0 ? 'info' : 'neutral'} mono>
                        {idx === 0 ? 'Latest Authorizing QC' : 'Historical'}
                      </Badge>
                      <span className="font-mono font-semibold text-ink">{item.qcId}</span>
                      <Badge variant="neutral" mono>
                        {item.qcSchemaVersion}
                      </Badge>
                    </div>
                    <span className="font-mono text-ink-muted tabular-nums">
                      {new Date(item.assessedAt).toLocaleString()}
                    </span>
                  </button>
                </li>
              );
            })}
          </ul>
        </CardContent>
      </Card>

      {/* Selected Assessment Detail */}
      <Card as="section" aria-labelledby="qc-detail-heading">
        <CardHeader>
          <div className="flex flex-wrap items-start justify-between gap-3">
            <div className="space-y-1">
              <div className="flex flex-wrap items-center gap-2">
                <Badge variant="info" mono>
                  {selected.provenanceLabel}
                </Badge>
                <Badge variant="neutral" mono>
                  {selected.qcSchemaVersion}
                </Badge>
                <Badge variant="warning" mono>
                  {selected.researchDisclaimer}
                </Badge>
              </div>
              <CardTitle id="qc-detail-heading" className="pt-1 font-mono text-base">
                Assessment {selected.qcId}
              </CardTitle>
              <CardDescription className="tabular-nums">
                Recorded {new Date(selected.assessedAt).toLocaleString()} · Sync Contract{' '}
                <code className="font-mono text-ink">{selected.syncContract}</code>
              </CardDescription>
            </div>

            <Button asChild variant="primary" size="sm">
              <Link to={`/inference-runs?sessionId=${encodeURIComponent(sessionId)}`}>
                <Cpu className="size-3.5" aria-hidden="true" />
                <span>Proceed to Inference Runs</span>
                <ArrowRight className="size-3.5" aria-hidden="true" />
              </Link>
            </Button>
          </div>
        </CardHeader>

        <CardContent className="space-y-5">
          {/* Authoritative Coverage & Rail-Clipping Readouts */}
          <div className="grid gap-4 sm:grid-cols-3">
            <div className="rounded-md border border-border bg-subtle p-3.5">
              <p className="text-xs font-medium text-ink-secondary">
                Aligned &amp; Finite Audio Coverage
              </p>
              <p className="mt-1 font-mono text-2xl font-semibold text-ink tabular-nums">
                {selected.validAudioPct.toFixed(2)}%
              </p>
              <p className="mt-1 text-[11px] text-ink-muted">
                Temporal alignment &amp; finiteness coverage over evaluated 1 Hz timeline — not clean
                signal usability.
              </p>
            </div>

            <div className="rounded-md border border-border bg-subtle p-3.5">
              <p className="text-xs font-medium text-ink-secondary">Valid SpO2 Coverage</p>
              <p className="mt-1 font-mono text-2xl font-semibold text-ink tabular-nums">
                {selected.validSpo2Pct.toFixed(2)}%
              </p>
              <p className="mt-1 text-[11px] text-ink-muted">
                1 Hz causal timeline seconds containing finite SpO2 samples within [50.0, 100.0]%.
              </p>
            </div>

            <div className="rounded-md border border-border bg-subtle p-3.5">
              <p className="text-xs font-medium text-ink-secondary">Rail-Clipped Masked Timeline</p>
              <p className="mt-1 font-mono text-2xl font-semibold text-ink tabular-nums">
                {selected.clippedMaskedPct.toFixed(2)}%
              </p>
              <p className="mt-1 text-[11px] text-ink-muted">
                Percent of total evaluated 1 Hz seconds masked by 30 s rail-clipping (&gt;= 0.01).
              </p>
            </div>
          </div>

          {/* Honest Scope Disclosure */}
          <div className="flex items-start gap-2 rounded-md border border-status-info-border bg-status-info-bg px-3.5 py-2.5 text-xs text-status-info-fg">
            <Info className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <p>
              Spring Boot persists exact alignment coverage, rail clipping, and schema quantiles
              only; it does <strong>not</strong> emit a PASS/FAIL quality grade, composite score,{' '}
              <code className="font-mono">stream_quality_flag</code>, or{' '}
              <code className="font-mono">rule_masked_pct</code> on{' '}
              <code className="font-mono">QualityAssessmentResponse</code>. Per-rule masking
              outcomes are recorded only inside executed AI prediction runs.
            </p>
          </div>

          {/* Feature Quantiles Table */}
          <div className="space-y-2">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <h3 className="text-sm font-semibold text-ink">
                Causal Phase 6B Audio Feature Quantiles (<code className="font-mono">qc6b_*</code>)
              </h3>
              <Badge variant="neutral" mono>
                {quantileRows.length} feature(s)
              </Badge>
            </div>
            <p className="text-xs text-ink-muted">
              Marginal percentiles span all evaluated 1 Hz timeline seconds (including zero-padded
              unaligned seconds) and cannot reconstruct composite rule thresholds client-side.
            </p>

            {quantileRows.length === 0 ? (
              <p className="rounded-md border border-border bg-subtle px-3.5 py-4 text-xs text-ink-muted">
                No acoustic <code className="font-mono">featureQuantiles</code> recorded (SpO2-only
                session or empty quantile map).
              </p>
            ) : (
              <div className="overflow-x-auto rounded-md border border-border">
                <table className="w-full border-collapse text-left text-xs">
                  <thead className="border-b border-border bg-subtle text-ink-secondary">
                    <tr>
                      <th scope="col" className="px-3 py-2 font-mono font-semibold">
                        Feature
                      </th>
                      <th scope="col" className="px-3 py-2 font-mono font-semibold">
                        Support
                      </th>
                      <th scope="col" className="px-3 py-2 font-semibold">
                        Unit
                      </th>
                      <th scope="col" className="px-3 py-2 font-mono font-semibold">
                        p0
                      </th>
                      <th scope="col" className="px-3 py-2 font-mono font-semibold">
                        p50
                      </th>
                      <th scope="col" className="px-3 py-2 font-mono font-semibold">
                        p95
                      </th>
                      <th scope="col" className="px-3 py-2 font-mono font-semibold">
                        p99
                      </th>
                      <th scope="col" className="px-3 py-2 font-mono font-semibold">
                        p100
                      </th>
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-border bg-panel font-mono tabular-nums">
                    {quantileRows.map((row) => (
                      <tr key={row.key}>
                        <td className="px-3 py-1.5 text-ink">
                          <div>{row.key}</div>
                          <div className="font-sans text-[11px] font-normal text-ink-muted">
                            {row.description}
                          </div>
                        </td>
                        <td className="px-3 py-1.5 text-ink-secondary">{row.supportS}s</td>
                        <td className="px-3 py-1.5 font-sans text-ink-muted">{row.unit}</td>
                        <td className="px-3 py-1.5 text-ink-secondary">{row.p0.toFixed(4)}</td>
                        <td className="px-3 py-1.5 text-ink-secondary">{row.p50.toFixed(4)}</td>
                        <td className="px-3 py-1.5 text-ink-secondary">{row.p95.toFixed(4)}</td>
                        <td className="px-3 py-1.5 text-ink-secondary">{row.p99.toFixed(4)}</td>
                        <td className="px-3 py-1.5 text-ink-secondary">{row.p100.toFixed(4)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </div>
        </CardContent>
      </Card>
    </div>
  );
}
