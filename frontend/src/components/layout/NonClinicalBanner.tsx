import { AlertTriangle } from 'lucide-react';

export function NonClinicalBanner() {
  return (
    <div
      role="region"
      aria-label="Research prototype disclaimer"
      className="border-b border-status-warning-border bg-status-warning-bg px-4 py-2 text-status-warning-fg"
    >
      <div className="mx-auto flex max-w-7xl flex-wrap items-center justify-between gap-2 text-xs font-medium">
        <div className="flex items-center gap-2">
          <AlertTriangle className="size-4 shrink-0" aria-hidden="true" />
          <span className="tracking-wide uppercase">
            NON-CLINICAL RESEARCH PROTOTYPE ONLY — NOT FOR DIAGNOSTIC OR SCREENING USE
          </span>
        </div>
        <span className="font-mono text-[11px] tabular-nums">
          Endpoint metrics use Predicted Event Rate (/valid hr)
        </span>
      </div>
    </div>
  );
}
