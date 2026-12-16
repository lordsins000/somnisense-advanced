import type { ReactNode } from 'react';
import { AlertCircle, AlertTriangle, CheckCircle2, Clock, Info, Layers } from 'lucide-react';
import { Badge, type BadgeVariant } from './Badge';

export type SystemStatus =
  | 'shell-only'
  | 'unconnected'
  | 'planned'
  | 'active'
  | 'warning'
  | 'error';

interface StatusMeta {
  label: string;
  variant: BadgeVariant;
  icon: ReactNode;
}

const STATUS_MAP: Record<SystemStatus, StatusMeta> = {
  'shell-only': {
    label: 'UI Shell Only (M1-D0)',
    variant: 'info',
    icon: <Layers className="size-3.5" />,
  },
  unconnected: {
    label: 'Backend Unconnected',
    variant: 'neutral',
    icon: <Info className="size-3.5" />,
  },
  planned: {
    label: 'Planned',
    variant: 'neutral',
    icon: <Clock className="size-3.5" />,
  },
  active: {
    label: 'Active',
    variant: 'success',
    icon: <CheckCircle2 className="size-3.5" />,
  },
  warning: {
    label: 'Non-Clinical Prototype',
    variant: 'warning',
    icon: <AlertTriangle className="size-3.5" />,
  },
  error: {
    label: 'Unavailable',
    variant: 'danger',
    icon: <AlertCircle className="size-3.5" />,
  },
};

export interface StatusBadgeProps {
  status: SystemStatus;
  label?: string;
  className?: string;
}

export function StatusBadge({ status, label, className }: StatusBadgeProps) {
  const meta = STATUS_MAP[status];
  return (
    <Badge variant={meta.variant} icon={meta.icon} className={className}>
      {label ?? meta.label}
    </Badge>
  );
}
