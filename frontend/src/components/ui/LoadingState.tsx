import { Loader2 } from 'lucide-react';
import { cn } from '@/lib/cn';

export interface LoadingStateProps {
  label?: string;
  description?: string;
  className?: string;
}

export function LoadingState({
  label = 'Loading workspace view',
  description,
  className,
}: LoadingStateProps) {
  return (
    <div
      role="status"
      aria-live="polite"
      className={cn(
        'flex flex-col items-center justify-center rounded-lg border border-border bg-panel px-6 py-10 text-center',
        className,
      )}
    >
      <Loader2
        className="mb-3 size-6 animate-spin text-accent motion-reduce:animate-none"
        aria-hidden="true"
      />
      <p className="text-sm font-medium text-ink">{label}</p>
      {description && <p className="mt-1 max-w-md text-xs text-ink-muted">{description}</p>}
    </div>
  );
}
