import type { ComponentProps } from 'react';
import { cn } from '@/lib/cn';

export interface InputProps extends ComponentProps<'input'> {
  invalid?: boolean;
  mono?: boolean;
}

export function Input({
  className,
  type = 'text',
  invalid = false,
  mono = false,
  ...props
}: InputProps) {
  return (
    <input
      type={type}
      aria-invalid={invalid || undefined}
      className={cn(
        'flex h-9 w-full rounded-md border bg-panel px-3 py-1.5 text-sm text-ink shadow-xs transition-colors',
        'placeholder:text-ink-muted',
        'border-border-control hover:border-ink-secondary',
        'focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus',
        'disabled:cursor-not-allowed disabled:bg-subtle disabled:opacity-60',
        invalid && 'border-status-danger-border focus-visible:outline-status-danger-border',
        mono && 'font-mono tabular-nums',
        className,
      )}
      {...props}
    />
  );
}
