import type { LucideIcon } from 'lucide-react';
import {
  Activity,
  Cpu,
  FileAudio,
  FlaskConical,
  HeartHandshake,
  LayoutDashboard,
  PlaySquare,
  Settings,
  ShieldAlert,
  ShieldCheck,
  Users,
} from 'lucide-react';
import { SOMNISENSE_ROLES, type SomnisenseRole } from '@/types/api';

export type NavGroupId = 'workspace' | 'ingest' | 'analysis' | 'governance';
export type RouteAvailability = 'active' | 'planned';

export interface NavItem {
  id: string;
  path: string;
  label: string;
  group: NavGroupId;
  icon: LucideIcon;
  summary: string;
  availability: RouteAvailability;
  targetMilestone: string;
  plannedApiPrefix: string;
  requiresAuth?: boolean;
  allowedRoles?: readonly SomnisenseRole[];
}

export const NAV_GROUP_LABELS: Record<NavGroupId, string> = {
  workspace: 'Workspace',
  ingest: 'Data & Simulation',
  analysis: 'Pipeline & Analysis',
  governance: 'Governance',
};

export const NAV_ITEMS: readonly NavItem[] = [
  {
    id: 'overview',
    path: '/',
    label: 'Overview',
    group: 'workspace',
    icon: LayoutDashboard,
    summary:
      'Non-clinical research workstation orientation, canonical ADR-001 service topology, and module readiness.',
    availability: 'active',
    targetMilestone: 'M1-D0',
    plannedApiPrefix: 'N/A (Static shell foundation)',
    requiresAuth: false,
  },
  {
    id: 'patient-portal',
    path: '/patient-portal',
    label: 'Patient Portal',
    group: 'workspace',
    icon: HeartHandshake,
    summary:
      'Sanitized participant session summaries and PORTAL_SUMMARY_READ consent withdrawal controls.',
    availability: 'active',
    targetMilestone: 'M5',
    plannedApiPrefix: '/api/v1/patient',
    requiresAuth: true,
    allowedRoles: ['patient'],
  },
  {
    id: 'recordings',
    path: '/recordings',
    label: 'Recordings',
    group: 'ingest',
    icon: FileAudio,
    summary:
      'Session intake, dual-stream upload (1 Hz SpO2 CSV and 4,000 Hz PCM16 WAV), and cohort provenance tracking.',
    availability: 'active',
    targetMilestone: 'M1-D2',
    plannedApiPrefix: '/api/v1/sessions',
    requiresAuth: true,
    allowedRoles: ['researcher_analyst', 'clinician_reviewer', 'system_admin'],
  },
  {
    id: 'simulator',
    path: '/simulator',
    label: 'Virtual Simulator',
    group: 'ingest',
    icon: PlaySquare,
    summary:
      'Deterministic retrospective signal playback, speed/seek controls, and PCM16 WAV / SpO2 CSV window inspection.',
    availability: 'active',
    targetMilestone: 'M1-D3',
    plannedApiPrefix: '/api/v1/sessions/{sessionId}/simulator/playbacks',
    requiresAuth: true,
    allowedRoles: ['researcher_analyst'],
  },
  {
    id: 'signal-quality',
    path: '/signal-quality',
    label: 'Signal Quality',
    group: 'analysis',
    icon: ShieldCheck,
    summary:
      'Retrospective causal quality audit, clipping/noise quantile breakdown, and R6/R7 modality gating inspection.',
    availability: 'active',
    targetMilestone: 'M1-D4',
    plannedApiPrefix: '/api/v1/sessions/{sessionId}/quality',
    requiresAuth: true,
    allowedRoles: ['researcher_analyst', 'clinician_reviewer', 'system_admin'],
  },
  {
    id: 'inference-runs',
    path: '/inference-runs',
    label: 'Inference Runs',
    group: 'analysis',
    icon: Cpu,
    summary:
      'Asynchronous model execution queue, operating regime selection, calibration lineage, and run status tracking.',
    availability: 'active',
    targetMilestone: 'M1-D4',
    plannedApiPrefix: '/api/v1/sessions/{sessionId}/runs',
    requiresAuth: true,
    allowedRoles: ['researcher_analyst', 'clinician_reviewer', 'system_admin'],
  },
  {
    id: 'event-analysis',
    path: '/event-analysis',
    label: 'Event Analysis',
    group: 'analysis',
    icon: Activity,
    summary:
      'Synchronized SpO2, calibrated event probability, abstention interval, and quality-gate timeline inspection.',
    availability: 'active',
    targetMilestone: 'M1-D5',
    plannedApiPrefix: '/api/v1/sessions/{sessionId}/runs/{runId}/timeline',
    requiresAuth: true,
    allowedRoles: ['researcher_analyst', 'clinician_reviewer', 'system_admin'],
  },
  {
    id: 'patients',
    path: '/patients',
    label: 'Patient Registry',
    group: 'governance',
    icon: Users,
    summary:
      'Tenant-scoped pseudonymous patient registry, 1:1 portal user links, and consent event history.',
    availability: 'active',
    targetMilestone: 'M5',
    plannedApiPrefix: '/api/v1/patients',
    requiresAuth: true,
    allowedRoles: ['researcher_analyst', 'clinician_reviewer', 'system_admin'],
  },
  {
    id: 'research',
    path: '/research',
    label: 'Research',
    group: 'governance',
    icon: FlaskConical,
    summary:
      'Verified SHA-256 runtime bundle registry, calibration parameters, and non-clinical evaluation artifacts.',
    availability: 'active',
    targetMilestone: 'M2-D',
    plannedApiPrefix: '/api/v1/models',
    requiresAuth: true,
    allowedRoles: ['researcher_analyst', 'clinician_reviewer', 'ml_operator', 'system_admin'],
  },
  {
    id: 'settings',
    path: '/settings',
    label: 'Settings',
    group: 'governance',
    icon: Settings,
    summary:
      'User account profile, active tenant workspace context, and session settings.',
    availability: 'active',
    targetMilestone: 'M4',
    plannedApiPrefix: '/api/v1/auth/me',
    requiresAuth: true,
    allowedRoles: SOMNISENSE_ROLES,
  },
  {
    id: 'admin',
    path: '/admin',
    label: 'Admin Governance',
    group: 'governance',
    icon: ShieldAlert,
    summary:
      'User account lifecycle, tenant memberships, reviewer delegation oversight, and filterable audit logs.',
    availability: 'active',
    targetMilestone: 'M4',
    plannedApiPrefix: '/api/v1/admin',
    requiresAuth: true,
    allowedRoles: ['system_admin'],
  },
] as const;

export const NAV_GROUP_ORDER: readonly NavGroupId[] = [
  'workspace',
  'ingest',
  'analysis',
  'governance',
];

export function findNavItemByPath(pathname: string): NavItem | undefined {
  if (pathname === '/') {
    return NAV_ITEMS[0];
  }
  const normalized = pathname.endsWith('/') && pathname.length > 1 ? pathname.slice(0, -1) : pathname;
  return NAV_ITEMS.find((item) => item.path === normalized);
}

export function getRouteBreadcrumbMeta(pathname: string): {
  pageTitle: string;
  sectionLabel: string;
} {
  const navItem = findNavItemByPath(pathname);
  if (navItem) {
    return {
      pageTitle: navItem.label,
      sectionLabel: NAV_GROUP_LABELS[navItem.group],
    };
  }
  const normalized = pathname.endsWith('/') && pathname.length > 1 ? pathname.slice(0, -1) : pathname;
  if (normalized.startsWith('/recordings/')) {
    return {
      pageTitle: 'Session Detail',
      sectionLabel: NAV_GROUP_LABELS.ingest,
    };
  }
  if (normalized.startsWith('/patients/')) {
    return {
      pageTitle: 'Patient Detail',
      sectionLabel: NAV_GROUP_LABELS.governance,
    };
  }
  if (normalized === '/gateway-access') {
    return {
      pageTitle: 'Gateway Session',
      sectionLabel: 'Security & API',
    };
  }
  return {
    pageTitle: 'Page Not Found',
    sectionLabel: 'Navigation',
  };
}
