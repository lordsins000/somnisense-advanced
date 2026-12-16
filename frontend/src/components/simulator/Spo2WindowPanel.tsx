import { useMemo } from 'react';
import { Activity } from 'lucide-react';
import type { CsvMetaPublicDto, Spo2WindowPublicDto } from '@/types/api';
import { analyzeSpo2Window, resolveCsvHeaders } from '@/lib/simulator';
import {
  Badge,
  Card,
  CardContent,
  CardDescription,
  CardHeader,
  CardTitle,
  EmptyState,
} from '@/components/ui';

export interface Spo2WindowPanelProps {
  hasSpo2: boolean;
  csvMeta: CsvMetaPublicDto | null;
  spo2Window: Spo2WindowPublicDto | null;
}

const SVG_WIDTH = 720;
const SVG_HEIGHT = 180;
const PAD_X = 36;
const PAD_Y = 18;

export function Spo2WindowPanel({ hasSpo2, csvMeta, spo2Window }: Spo2WindowPanelProps) {
  const analysis = useMemo(
    () => (spo2Window ? analyzeSpo2Window(spo2Window.rows) : null),
    [spo2Window],
  );
  const headers = useMemo(
    () => resolveCsvHeaders(csvMeta, spo2Window?.rows ?? []),
    [csvMeta, spo2Window?.rows],
  );

  const yBounds = useMemo(() => {
    if (!analysis || analysis.minSpo2 === null || analysis.maxSpo2 === null) {
      return { minY: 70, maxY: 100 };
    }
    const minY = Math.max(0, Math.floor(Math.min(70, analysis.minSpo2 - 2)));
    const maxY = Math.min(100, Math.ceil(Math.max(100, analysis.maxSpo2 + 1)));
    return maxY > minY ? { minY, maxY } : { minY: 0, maxY: 100 };
  }, [analysis]);

  const mapPoint = (timestampS: number, spo2: number, startS: number, endS: number) => {
    const plotW = SVG_WIDTH - PAD_X * 2;
    const plotH = SVG_HEIGHT - PAD_Y * 2;
    const spanS = Math.max(0.001, endS - startS);
    const xRatio = Math.min(1, Math.max(0, (timestampS - startS) / spanS));
    const yRatio = (spo2 - yBounds.minY) / (yBounds.maxY - yBounds.minY);
    const x = PAD_X + xRatio * plotW;
    const y = PAD_Y + (1 - Math.min(1, Math.max(0, yRatio))) * plotH;
    return { x, y };
  };

  const mapX = (timestampS: number, startS: number, endS: number) => {
    const plotW = SVG_WIDTH - PAD_X * 2;
    const spanS = Math.max(0.001, endS - startS);
    const xRatio = Math.min(1, Math.max(0, (timestampS - startS) / spanS));
    return PAD_X + xRatio * plotW;
  };

  return (
    <Card as="section" aria-labelledby="spo2-window-heading">
      <CardHeader>
        <div className="flex flex-wrap items-start justify-between gap-2">
          <div>
            <CardTitle id="spo2-window-heading">
              Physiological SpO2 &amp; Synchronized CSV Window
            </CardTitle>
            <CardDescription>
              Gaps (<code className="font-mono">spo2 === null</code>) are explicitly preserved and
              never interpolated.
            </CardDescription>
          </div>
          {csvMeta && (
            <Badge variant="neutral" mono>
              {csvMeta.validSpo2Count.toLocaleString()} valid ·{' '}
              {csvMeta.missingSpo2Count.toLocaleString()} missing total
            </Badge>
          )}
        </div>
      </CardHeader>

      <CardContent className="space-y-4">
        {!hasSpo2 && (
          <EmptyState
            icon={<Activity className="size-5" />}
            title="SPO2_1HZ_CSV Not Present"
            description="This session has no SPO2_1HZ_CSV asset attached; audio playback continues independently."
          />
        )}

        {hasSpo2 && spo2Window === null && (
          <p className="rounded-md border border-border bg-subtle px-3.5 py-3 text-xs text-ink-muted">
            SpO2 track hidden by window filter or awaiting initial window read.
          </p>
        )}

        {hasSpo2 && spo2Window !== null && analysis !== null && (
          <>
            <dl className="grid gap-3 rounded-md border border-border bg-subtle px-3.5 py-2.5 text-xs sm:grid-cols-4">
              <div>
                <dt className="text-ink-muted">Window Interval</dt>
                <dd className="font-mono text-ink tabular-nums">
                  [{spo2Window.startS.toFixed(2)}, {spo2Window.endS.toFixed(2)}) s
                </dd>
              </div>
              <div>
                <dt className="text-ink-muted">Rows in Window</dt>
                <dd className="font-mono text-ink tabular-nums">{spo2Window.rows.length}</dd>
              </div>
              <div>
                <dt className="text-ink-muted">Valid / Missing in Window</dt>
                <dd className="font-mono text-ink tabular-nums">
                  {analysis.validCount} / {analysis.missingCount}
                </dd>
              </div>
              <div>
                <dt className="text-ink-muted">Source SHA-256</dt>
                <dd className="truncate font-mono text-ink" title={spo2Window.sourceSha256}>
                  {spo2Window.sourceSha256.slice(0, 16)}…
                </dd>
              </div>
            </dl>

            {spo2Window.rows.length === 0 ? (
              <p className="rounded-md border border-border bg-subtle px-3.5 py-6 text-center text-xs text-ink-muted">
                No SpO2 CSV samples fall inside [{spo2Window.startS.toFixed(2)},{' '}
                {spo2Window.endS.toFixed(2)}) s.
              </p>
            ) : (
              <>
                <div className="space-y-1.5 rounded-md border border-border bg-canvas p-3">
                  <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
                    <span className="font-semibold text-ink">
                      {headers.spo2Label} Timeline ({yBounds.minY}%–{yBounds.maxY}%)
                    </span>
                    <div className="flex items-center gap-3 text-[11px] text-ink-muted">
                      <span>Solid trace: contiguous non-null samples</span>
                      <span>Dashed amber bar: explicit missing sample</span>
                    </div>
                  </div>

                  <svg
                    role="img"
                    aria-label={`SpO2 timeline between ${spo2Window.startS.toFixed(2)}s and ${spo2Window.endS.toFixed(2)}s`}
                    viewBox={`0 0 ${SVG_WIDTH} ${SVG_HEIGHT}`}
                    className="h-44 w-full rounded border border-border bg-panel"
                  >
                    {/* Baseline Y axis guides */}
                    <text
                      x={6}
                      y={PAD_Y + 4}
                      fontSize="10"
                      fill="var(--text-muted)"
                      fontFamily="var(--font-mono-stack)"
                    >
                      {yBounds.maxY}%
                    </text>
                    <text
                      x={6}
                      y={SVG_HEIGHT - PAD_Y}
                      fontSize="10"
                      fill="var(--text-muted)"
                      fontFamily="var(--font-mono-stack)"
                    >
                      {yBounds.minY}%
                    </text>
                    <line
                      x1={PAD_X}
                      y1={PAD_Y}
                      x2={SVG_WIDTH - PAD_X}
                      y2={PAD_Y}
                      stroke="var(--border-subtle)"
                      strokeWidth={1}
                    />
                    <line
                      x1={PAD_X}
                      y1={SVG_HEIGHT - PAD_Y}
                      x2={SVG_WIDTH - PAD_X}
                      y2={SVG_HEIGHT - PAD_Y}
                      stroke="var(--border-subtle)"
                      strokeWidth={1}
                    />

                    {/* Explicit missing sample gap indicators */}
                    {analysis.missingTimestampsS.map((ts, idx) => {
                      const x = mapX(ts, spo2Window.startS, spo2Window.endS);
                      return (
                        <line
                          key={`gap-${ts}-${idx}`}
                          x1={x}
                          y1={PAD_Y}
                          x2={x}
                          y2={SVG_HEIGHT - PAD_Y}
                          stroke="var(--status-warning-border)"
                          strokeWidth={1.5}
                          strokeDasharray="4 3"
                          data-testid="spo2-missing-marker"
                        />
                      );
                    })}

                    {/* Contiguous non-null path segments (never bridged across null) */}
                    {analysis.segments.map((segment, segIdx) => {
                      const coords = segment.map((pt) =>
                        mapPoint(pt.timestampS, pt.spo2, spo2Window.startS, spo2Window.endS),
                      );
                      const d = coords
                        .map((pt, i) => `${i === 0 ? 'M' : 'L'} ${pt.x.toFixed(2)} ${pt.y.toFixed(2)}`)
                        .join(' ');
                      return (
                        <g key={`seg-${segIdx}`}>
                          {coords.length >= 2 && (
                            <path
                              d={d}
                              fill="none"
                              stroke="var(--accent-primary)"
                              strokeWidth={2}
                              data-testid="spo2-segment-path"
                            />
                          )}
                          {coords.map((pt, idx) => (
                            <circle
                              key={`pt-${segIdx}-${idx}`}
                              cx={pt.x}
                              cy={pt.y}
                              r={3}
                              fill="var(--accent-primary)"
                            />
                          ))}
                        </g>
                      );
                    })}
                  </svg>
                </div>

                {/* Tabular Sample Readout */}
                <div className="overflow-x-auto rounded-md border border-border">
                  <table className="w-full border-collapse text-left text-xs">
                    <thead className="border-b border-border bg-subtle text-ink-secondary">
                      <tr>
                        <th scope="col" className="px-3 py-2 font-mono font-semibold">
                          {headers.timestampLabel} (s)
                        </th>
                        <th scope="col" className="px-3 py-2 font-mono font-semibold">
                          {headers.spo2Label}
                        </th>
                        {headers.extraLabels.map((colLabel, idx) => (
                          <th
                            key={`${colLabel}-${idx}`}
                            scope="col"
                            className="px-3 py-2 font-mono font-semibold"
                          >
                            {colLabel}
                          </th>
                        ))}
                      </tr>
                    </thead>
                    <tbody className="divide-y divide-border bg-panel font-mono tabular-nums">
                      {spo2Window.rows.slice(0, 60).map((row) => (
                        <tr key={row.timestampS}>
                          <td className="px-3 py-1.5 text-ink">{row.timestampS.toFixed(2)}</td>
                          <td className="px-3 py-1.5">
                            {row.spo2 !== null ? (
                              <span className="text-ink">{row.spo2.toFixed(1)}%</span>
                            ) : (
                              <Badge variant="warning" mono>
                                Missing (null)
                              </Badge>
                            )}
                          </td>
                          {headers.extraLabels.map((_, idx) => {
                            const extra = row.extraValues[idx] ?? null;
                            return (
                              <td key={idx} className="px-3 py-1.5 text-ink-secondary">
                                {extra !== null ? extra : '—'}
                              </td>
                            );
                          })}
                        </tr>
                      ))}
                    </tbody>
                  </table>
                  {spo2Window.rows.length > 60 && (
                    <p className="border-t border-border bg-subtle px-3 py-2 text-xs text-ink-muted">
                      Showing first 60 of {spo2Window.rows.length} rows in this window.
                    </p>
                  )}
                </div>
              </>
            )}
          </>
        )}
      </CardContent>
    </Card>
  );
}
