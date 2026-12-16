import type { ComponentProps } from 'react';
import { cn } from '@/lib/cn';

export interface LabelProps extends ComponentProps<'label'> {
  required?: boolean;
}

export function Label({ className, required = false, children, ...props }: LabelProps) {
  return (
    <label
      className={cn(
        'inline-flex items-center gap-1 text-sm font-medium text-ink leading-none',
        'peer-disabled:cursor-not-allowed peer-disabled:opacity-70',
        className,
      )}
      {...props}
    >
      <span>{children}</span>
      {required && (
        <span className="text-status-danger-fg" aria-hidden="true">
          *
        </span>
      )}
    </label>
  );
}
