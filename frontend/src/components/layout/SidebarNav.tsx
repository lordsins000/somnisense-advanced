import { NavLink } from 'react-router';
import { Lock, Microscope } from 'lucide-react';
import { cn } from '@/lib/cn';
import { useOptionalAuth } from '@/lib/auth';
import { NAV_GROUP_LABELS, NAV_GROUP_ORDER, NAV_ITEMS } from '@/config/navigation';
import { Badge, Separator } from '@/components/ui';

export interface SidebarNavProps {
  onNavigate?: () => void;
  showBrandHeader?: boolean;
}

export function SidebarNav({ onNavigate, showBrandHeader = true }: SidebarNavProps) {
  const auth = useOptionalAuth();

  return (
    <div className="flex h-full flex-col bg-panel text-ink">
      {showBrandHeader && (
        <>
          <div className="flex items-center gap-3 px-4 py-4">
            <div
              className="flex size-9 shrink-0 items-center justify-center rounded-md border border-accent-border bg-accent-soft text-accent"
              aria-hidden="true"
            >
              <Microscope className="size-5" />
            </div>
            <div className="min-w-0">
              <p className="truncate text-sm font-semibold tracking-tight text-ink">
                SOMNISENSE ADVANCED
              </p>
              <p className="truncate text-xs text-ink-muted">Research Workstation</p>
            </div>
          </div>
          <Separator />
        </>
      )}

      <nav aria-label="Primary workspace navigation" className="flex-1 overflow-y-auto px-3 py-4">
        <div className="space-y-5">
          {NAV_GROUP_ORDER.map((groupId) => {
            const visibleItems = NAV_ITEMS.filter((item) => {
              if (item.group !== groupId) {
                return false;
              }
              if (auth === null || auth.status !== 'authenticated') {
                return true;
              }
              const isRestricted =
                item.allowedRoles !== undefined && !auth.hasAnyRole(item.allowedRoles);
              if (
                (item.id === 'admin' ||
                  item.id === 'patient-portal' ||
                  item.id === 'patients') &&
                isRestricted
              ) {
                return false;
              }
              const isPatientOnlyUser =
                auth.hasRole('patient') &&
                !auth.hasAnyRole([
                  'researcher_analyst',
                  'clinician_reviewer',
                  'ml_operator',
                  'system_admin',
                ]);
              return !(isPatientOnlyUser && isRestricted);
            });
            if (visibleItems.length === 0) {
              return null;
            }
            return (
              <div key={groupId}>
                <p className="mb-1.5 px-2.5 text-[11px] font-semibold tracking-wider text-ink-muted uppercase">
                  {NAV_GROUP_LABELS[groupId]}
                </p>
                <ul role="list" className="space-y-1">
                  {visibleItems.map((item) => {
                    const Icon = item.icon;
                    const isPlanned = item.availability === 'planned';
                    const isRoleRestricted =
                      auth !== null &&
                      auth.status === 'authenticated' &&
                      item.allowedRoles !== undefined &&
                      !auth.hasAnyRole(item.allowedRoles);
                    return (
                      <li key={item.id}>
                        <NavLink
                          to={item.path}
                          end={item.path === '/'}
                          onClick={onNavigate}
                          className={({ isActive }) =>
                            cn(
                              'group flex items-center justify-between gap-2 rounded-md px-2.5 py-2 text-sm font-medium transition-colors',
                              'focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus',
                              isActive
                                ? 'border border-accent-border bg-accent-soft text-accent'
                                : 'border border-transparent text-ink-secondary hover:bg-subtle hover:text-ink',
                            )
                          }
                        >
                          {({ isActive }) => (
                            <>
                              <span className="flex min-w-0 items-center gap-2.5">
                                <Icon
                                  className={cn(
                                    'size-4 shrink-0',
                                    isActive ? 'text-accent' : 'text-ink-muted group-hover:text-ink',
                                  )}
                                  aria-hidden="true"
                                />
                                <span className="truncate">{item.label}</span>
                              </span>
                              <span className="flex shrink-0 items-center gap-1">
                                {isRoleRestricted && (
                                  <Badge
                                    variant="warning"
                                    icon={<Lock className="size-3" />}
                                    className="px-1.5 py-0 text-[10px]"
                                  >
                                    Role
                                  </Badge>
                                )}
                                {isPlanned && (
                                  <Badge variant="neutral" mono className="px-1.5 py-0 text-[10px]">
                                    {item.targetMilestone.split(' ')[0]}
                                  </Badge>
                                )}
                              </span>
                            </>
                          )}
                        </NavLink>
                      </li>
                    );
                  })}
                </ul>
              </div>
            );
          })}
        </div>
      </nav>

      <Separator />
      <div className="bg-subtle px-4 py-3 text-xs text-ink-muted">
        <p className="font-medium text-ink-secondary">Gateway Boundary</p>
        <p className="mt-0.5 font-mono text-[11px] tabular-nums">SPA → /api/v1 (Spring Boot)</p>
      </div>
    </div>
  );
}
