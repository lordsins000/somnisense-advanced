import type { ComponentProps, ReactNode } from 'react';
import { cn } from '@/lib/cn';
import { Button, type ButtonSize, type ButtonVariant } from './Button';

export interface IconButtonProps
  extends Omit<ComponentProps<'button'>, 'children' | 'aria-label'> {
  'aria-label': string;
  icon: ReactNode;
  variant?: ButtonVariant;
  size?: ButtonSize;
  loading?: boolean;
}

const ICON_SIZE_CLASSES: Record<ButtonSize, string> = {
  sm: 'h-9 w-9 p-0',
  md: 'h-9 w-9 p-0',
  lg: 'h-10 w-10 p-0',
};

export function IconButton({
  icon,
  className,
  variant = 'ghost',
  size = 'md',
  loading = false,
  ...props
}: IconButtonProps) {
  return (
    <Button
      variant={variant}
      size={size}
      loading={loading}
      className={cn(ICON_SIZE_CLASSES[size], 'shrink-0', className)}
      {...props}
    >
      {!loading ? (
        <span className="inline-flex items-center justify-center" aria-hidden="true">
          {icon}
        </span>
      ) : null}
    </Button>
  );
}
