import type { ReactNode } from 'react';
import { AlertOctagon, RotateCcw } from 'lucide-react';
import { cn } from '@/lib/cn';
import { Button } from './Button';

export interface ErrorStateProps {
  id?: string;
  title: string;
  description: string;
  code?: string;
  onRetry?: () => void;
  retryLabel?: string;
  action?: ReactNode;
  className?: string;
}

export function ErrorState({
  id,
  title,
  description,
  code,
  onRetry,
  retryLabel = 'Try again',
  action,
  className,
}: ErrorStateProps) {
  return (
    <div
      id={id}
      role="alert"
      className={cn(
        'flex flex-col items-start gap-3 rounded-lg border border-status-danger-border bg-status-danger-bg p-5 text-status-danger-fg',
        className,
      )}
    >
      <div className="flex items-start gap-3">
        <AlertOctagon className="mt-0.5 size-5 shrink-0" aria-hidden="true" />
        <div className="space-y-1">
          <div className="flex flex-wrap items-center gap-2">
            <h2 className="text-sm font-semibold">{title}</h2>
            {code && (
              <span className="rounded border border-status-danger-border px-1.5 py-0.5 font-mono text-xs tabular-nums">
                {code}
              </span>
            )}
          </div>
          <p className="text-sm">{description}</p>
        </div>
      </div>

      {(onRetry || action) && (
        <div className="flex flex-wrap items-center gap-2 pl-8">
          {onRetry && (
            <Button
              variant="outline"
              size="sm"
              onClick={onRetry}
              leftIcon={<RotateCcw className="size-3.5" />}
            >
              {retryLabel}
            </Button>
          )}
          {action}
        </div>
      )}
    </div>
  );
}
