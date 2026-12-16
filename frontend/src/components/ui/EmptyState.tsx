import type { ReactNode } from 'react';
import { FolderOpen } from 'lucide-react';
import { cn } from '@/lib/cn';

export interface EmptyStateProps {
  title: string;
  description: string;
  icon?: ReactNode;
  badge?: ReactNode;
  action?: ReactNode;
  className?: string;
}

export function EmptyState({
  title,
  description,
  icon,
  badge,
  action,
  className,
}: EmptyStateProps) {
  return (
    <section
      aria-label={title}
      className={cn(
        'flex flex-col items-center justify-center rounded-lg border border-dashed border-border-strong bg-panel px-6 py-10 text-center',
        className,
      )}
    >
      <div
        className="mb-3 flex size-11 items-center justify-center rounded-full border border-border bg-subtle text-ink-secondary"
        aria-hidden="true"
      >
        {icon ?? <FolderOpen className="size-5" />}
      </div>
      {badge && <div className="mb-2">{badge}</div>}
      <h2 className="text-base font-semibold text-ink">{title}</h2>
      <p className="mt-1.5 max-w-lg text-sm text-ink-muted">{description}</p>
      {action && <div className="mt-5 flex flex-wrap items-center justify-center gap-2">{action}</div>}
    </section>
  );
}
