import { useState, type FormEvent } from 'react';
import { Link } from 'react-router';
import {
  FileCheck2,
  Link2,
  Link2Off,
  Lock,
  ShieldAlert,
  ShieldCheck,
  UserCheck,
} from 'lucide-react';
import type {
  ConsentEventType,
  PatientRecordResponse,
  UserAccountResponse,
} from '@/types/api';
import {
  useAdminPatientUserLinksQuery,
  useAdminUsersQuery,
  useLinkPatientUserMutation,
  usePatientConsentGovernanceQuery,
  useRecordPatientConsentMutation,
  useRevokePatientUserMutation,
} from '@/hooks';
import { useAuth } from '@/lib/auth';
import { formatUtcTimestamp, isPortalEligibleRecord } from '@/lib/patients/validation';
import {
  Badge,
  Button,
  Card,
  CardContent,
  CardDescription,
  CardHeader,
  CardTitle,
  EmptyState,
  Input,
  Label,
  LoadingState,
  StatusBadge,
} from '@/components/ui';
import { AccountLifecycleErrorState } from './AccountLifecycleErrorState';

export interface PatientProfileAndConsentPanelProps {
  patient: PatientRecordResponse | null;
  isSystemAdmin: boolean;
  canManageConsent: boolean;
}

export function PatientProfileAndConsentPanel({
  patient,
  isSystemAdmin,
  canManageConsent,
}: PatientProfileAndConsentPanelProps) {
  const { signOut } = useAuth();
  const patientId = patient?.patientId ?? null;
  const portalEligible = isPortalEligibleRecord(patient);

  const linksQuery = useAdminPatientUserLinksQuery(
    patientId,
    isSystemAdmin && Boolean(patientId) && portalEligible,
  );
  const usersQuery = useAdminUsersQuery(isSystemAdmin && Boolean(patientId) && portalEligible);
  const consentQuery = usePatientConsentGovernanceQuery(
    patientId,
    canManageConsent && Boolean(patientId) && portalEligible,
  );

  const linkMutation = useLinkPatientUserMutation();
  const revokeLinkMutation = useRevokePatientUserMutation();
  const consentMutation = useRecordPatientConsentMutation();

  const [selectedUserIdInput, setSelectedUserIdInput] = useState('');
  const [pendingRevokeUserId, setPendingRevokeUserId] = useState<string | null>(null);
  const [linkFeedback, setLinkFeedback] = useState<string | null>(null);

  const [policyVersionInput, setPolicyVersionInput] = useState('m5-portal-consent-v1');
  const [consentValidationError, setConsentValidationError] = useState<string | null>(null);
  const [consentFeedback, setConsentFeedback] = useState<string | null>(null);

  if (!patient) {
    return (
      <Card>
        <CardHeader>
          <CardTitle>Patient Profile &amp; Governance</CardTitle>
          <CardDescription>
            Select a patient record from the directory to inspect portal eligibility, links, and
            consent history.
          </CardDescription>
        </CardHeader>
        <CardContent>
          <EmptyState
            icon={<UserCheck className="size-8" aria-hidden="true" />}
            title="No patient selected"
            description="Choose a registered patient from the tenant directory on the left."
          />
        </CardContent>
      </Card>
    );
  }

  const links = linksQuery.data ?? [];
  const activeLink = links.find((l) => l.linkStatus === 'ACTIVE') ?? null;
  const users: readonly UserAccountResponse[] = usersQuery.data ?? [];
  const eligibleUsers = users.filter(
    (u) => u.accountStatus === 'ACTIVE' && u.userId !== activeLink?.userId,
  );
  const effectiveLinkUserId = eligibleUsers.some((u) => u.userId === selectedUserIdInput)
    ? selectedUserIdInput
    : (eligibleUsers[0]?.userId ?? '');

  const consent = consentQuery.data;
  const consentBadgeStatus: 'active' | 'warning' | 'unconnected' =
    consent?.effectiveStatus === 'GRANTED'
      ? 'active'
      : consent?.effectiveStatus === 'WITHDRAWN'
        ? 'warning'
        : 'unconnected';

  const handleLinkSubmit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!effectiveLinkUserId || !portalEligible) return;
    setLinkFeedback(null);
    linkMutation.reset();
    revokeLinkMutation.reset();

    linkMutation.mutate(
      { patientId: patient.patientId, userId: effectiveLinkUserId },
      {
        onSuccess: (created) => {
          setLinkFeedback(
            `Linked portal account ${created.userId} to ${patient.patientPseudonym} (ACTIVE).`,
          );
        },
      },
    );
  };

  const handleConfirmRevoke = (userId: string) => {
    setLinkFeedback(null);
    linkMutation.reset();
    revokeLinkMutation.reset();
    revokeLinkMutation.mutate(
      { patientId: patient.patientId, userId },
      {
        onSuccess: () => {
          setPendingRevokeUserId(null);
          setLinkFeedback(`Revoked portal user link ${userId} from ${patient.patientPseudonym}.`);
        },
      },
    );
  };

  const handleRecordConsent = (eventType: ConsentEventType) => {
    setConsentValidationError(null);
    setConsentFeedback(null);
    consentMutation.reset();

    const policyVersion = policyVersionInput.trim();
    if (!policyVersion || policyVersion.length > 64) {
      setConsentValidationError('Policy version is required (1–64 characters).');
      return;
    }

    consentMutation.mutate(
      {
        patientId: patient.patientId,
        payload: {
          eventType,
          policyVersion,
          userId: consent?.userId ?? activeLink?.userId ?? null,
        },
      },
      {
        onSuccess: (updated) => {
          setConsentFeedback(
            `Recorded ${eventType} event (${updated.latestPolicyVersion ?? policyVersion}).`,
          );
        },
      },
    );
  };

  return (
    <div className="space-y-4">
      <Card>
        <CardHeader>
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <div className="flex flex-wrap items-center gap-2">
                <CardTitle className="font-mono">{patient.patientPseudonym}</CardTitle>
                <Badge variant="neutral" mono>
                  {patient.cohortOrigin}
                </Badge>
                <StatusBadge
                  status={patient.portalEligible ? 'active' : 'warning'}
                  label={patient.portalEligible ? 'Portal Eligible' : 'Synthetic Fixture Excluded'}
                />
              </div>
              <CardDescription className="mt-1 font-mono text-xs tabular-nums">
                Patient UUID: {patient.patientId}
              </CardDescription>
            </div>
            <Badge variant="info" mono>
              {patient.provenance}
            </Badge>
          </div>
        </CardHeader>
        <CardContent className="space-y-3 text-xs">
          <div className="grid gap-3 rounded-md border border-border bg-subtle p-3.5 sm:grid-cols-2">
            <div>
              <div className="text-ink-muted">Tenant ID</div>
              <div className="font-mono text-ink tabular-nums">{patient.tenantId ?? '—'}</div>
            </div>
            <div>
              <div className="text-ink-muted">Registered At</div>
              <div className="text-ink">{formatUtcTimestamp(patient.createdAt)}</div>
            </div>
          </div>

          <div
            role="note"
            className="flex items-start gap-2 rounded-md border border-status-warning-border bg-status-warning-bg px-3 py-2 text-status-warning-fg"
          >
            <ShieldAlert className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <p>
              <strong>Non-Clinical Prototype Boundary:</strong> {patient.researchDisclaimer}.
              Personal identifiers, raw streams, diagnostic labels, and AHI metrics are never
              stored or displayed in this registry.
            </p>
          </div>
        </CardContent>
      </Card>

      {isSystemAdmin && (
        <Card>
          <CardHeader>
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="flex items-center gap-2">
                <Link2 className="size-4 text-ink" aria-hidden="true" />
                <CardTitle>Portal-User Link Management</CardTitle>
              </div>
              <Badge variant="warning" mono>
                system_admin Only · 1:1 Active Link
              </Badge>
            </div>
            <CardDescription>
              Bind an <code>ACTIVE</code> user holding a <code>patient</code> tenant role in this
              tenant, or revoke an existing portal link.
            </CardDescription>
          </CardHeader>
          <CardContent className="space-y-4">
            {!portalEligible ? (
              <div
                role="note"
                className="flex items-start gap-2 rounded-md border border-status-warning-border bg-status-warning-bg px-3 py-2.5 text-xs text-status-warning-fg"
              >
                <Lock className="mt-0.5 size-4 shrink-0" aria-hidden="true" />
                <p>
                  Synthetic simulator records (<code>SYNTHETIC_SIM</code> /{' '}
                  <code>ADV_SIM_*</code>) cannot be linked to patient portal accounts.
                </p>
              </div>
            ) : (
              <>
                {linkFeedback && (
                  <div
                    role="status"
                    className="rounded-md border border-status-success-border bg-status-success-bg px-3 py-2 text-xs font-medium text-status-success-fg"
                  >
                    {linkFeedback}
                  </div>
                )}

                {linkMutation.isError && (
                  <AccountLifecycleErrorState
                    error={linkMutation.error}
                    onSignOut={signOut}
                  />
                )}
                {revokeLinkMutation.isError && (
                  <AccountLifecycleErrorState
                    error={revokeLinkMutation.error}
                    onSignOut={signOut}
                  />
                )}

                {linksQuery.isLoading && <LoadingState label="Loading patient portal links" />}
                {linksQuery.isError && (
                  <AccountLifecycleErrorState
                    error={linksQuery.error}
                    onRetry={() => void linksQuery.refetch()}
                    onSignOut={signOut}
                  />
                )}

                {!linksQuery.isLoading && !linksQuery.isError && (
                  <div className="space-y-3">
                    {links.length === 0 ? (
                      <EmptyState
                        icon={<Link2Off className="size-7" aria-hidden="true" />}
                        title="No portal account linked"
                        description="Link an ACTIVE user who holds the patient role in this tenant below."
                      />
                    ) : (
                      <ul
                        className="divide-y divide-border rounded-md border border-border"
                        aria-label="Patient portal links"
                      >
                        {links.map((link) => {
                          const isActive = link.linkStatus === 'ACTIVE';
                          const confirmingRevoke = pendingRevokeUserId === link.userId;
                          return (
                            <li
                              key={link.linkId}
                              className="flex flex-wrap items-center justify-between gap-3 px-3.5 py-2.5 text-xs"
                            >
                              <div className="min-w-0 space-y-1">
                                <div className="flex flex-wrap items-center gap-2">
                                  <span className="font-mono font-semibold text-ink">
                                    {link.oidcSubject}
                                  </span>
                                  {link.displayName && (
                                    <span className="text-ink-secondary">({link.displayName})</span>
                                  )}
                                  <StatusBadge
                                    status={isActive ? 'active' : 'unconnected'}
                                    label={link.linkStatus}
                                  />
                                </div>
                                <p className="font-mono text-[11px] text-ink-muted break-all">
                                  User UUID: {link.userId} · Updated {formatUtcTimestamp(link.updatedAt)}
                                </p>
                              </div>

                              {isActive && (
                                <div className="flex flex-wrap items-center gap-2">
                                  {confirmingRevoke ? (
                                    <>
                                      <Button
                                        type="button"
                                        variant="danger"
                                        size="sm"
                                        loading={revokeLinkMutation.isPending}
                                        onClick={() => handleConfirmRevoke(link.userId)}
                                      >
                                        Confirm Revoke
                                      </Button>
                                      <Button
                                        type="button"
                                        variant="outline"
                                        size="sm"
                                        disabled={revokeLinkMutation.isPending}
                                        onClick={() => {
                                          setPendingRevokeUserId(null);
                                          revokeLinkMutation.reset();
                                        }}
                                      >
                                        Cancel
                                      </Button>
                                    </>
                                  ) : (
                                    <Button
                                      type="button"
                                      variant="outline"
                                      size="sm"
                                      onClick={() => setPendingRevokeUserId(link.userId)}
                                    >
                                      Revoke Link
                                    </Button>
                                  )}
                                </div>
                              )}
                            </li>
                          );
                        })}
                      </ul>
                    )}

                    <form
                      onSubmit={handleLinkSubmit}
                      className="space-y-3 rounded-md border border-border bg-subtle p-3.5"
                    >
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <Label htmlFor="patient-link-user-select">
                          {activeLink ? 'Replace or Re-Link Portal User' : 'Link Portal User Account'}
                        </Label>
                        <Button asChild variant="ghost" size="sm">
                          <Link to="/admin">Manage Users &amp; Memberships</Link>
                        </Button>
                      </div>

                      {usersQuery.isLoading ? (
                        <LoadingState label="Loading directory accounts" />
                      ) : usersQuery.isError ? (
                        <AccountLifecycleErrorState
                          error={usersQuery.error}
                          onRetry={() => void usersQuery.refetch()}
                          onSignOut={signOut}
                        />
                      ) : eligibleUsers.length === 0 ? (
                        <p className="text-xs text-ink-muted">
                          No additional ACTIVE user accounts available to link. Activate an account
                          and grant a tenant <code>patient</code> membership under Admin Governance.
                        </p>
                      ) : (
                        <div className="flex flex-wrap items-end gap-2">
                          <div className="min-w-[14rem] flex-1">
                            <select
                              id="patient-link-user-select"
                              value={effectiveLinkUserId}
                              onChange={(e) => setSelectedUserIdInput(e.target.value)}
                              className="h-9 w-full rounded-md border border-border-control bg-panel px-3 text-sm text-ink focus:outline-none focus:ring-2 focus:ring-focus"
                            >
                              {eligibleUsers.map((u) => (
                                <option key={u.userId} value={u.userId}>
                                  {u.oidcSubject}
                                  {u.displayName ? ` (${u.displayName})` : ''} — {u.userId.slice(0, 8)}
                                </option>
                              ))}
                            </select>
                          </div>
                          <Button
                            type="submit"
                            variant="primary"
                            size="sm"
                            loading={linkMutation.isPending}
                            disabled={!effectiveLinkUserId || Boolean(activeLink)}
                            leftIcon={<Link2 className="size-3.5" />}
                          >
                            Link Portal Account
                          </Button>
                        </div>
                      )}

                      {activeLink && (
                        <p className="text-[11px] text-ink-muted">
                          An ACTIVE link already exists for this patient. Revoke the active link
                          first to preserve the 1:1 active patient-user constraint.
                        </p>
                      )}
                    </form>
                  </div>
                )}
              </>
            )}
          </CardContent>
        </Card>
      )}

      {canManageConsent ? (
        <Card>
          <CardHeader>
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="flex items-center gap-2">
                <FileCheck2 className="size-4 text-ink" aria-hidden="true" />
                <CardTitle>Portal Consent Status &amp; History</CardTitle>
              </div>
              {consent && (
                <StatusBadge
                  status={consentBadgeStatus}
                  label={`${consent.consentScope}: ${consent.effectiveStatus}`}
                />
              )}
            </div>
            <CardDescription>
              Append-only consent ledger via <code>/api/v1/patients/&#123;patientId&#125;/consent</code>.
              Portal summary access stays closed unless latest status is <code>GRANTED</code>.
            </CardDescription>
          </CardHeader>
          <CardContent className="space-y-4">
            {consentFeedback && (
              <div
                role="status"
                className="rounded-md border border-status-success-border bg-status-success-bg px-3 py-2 text-xs font-medium text-status-success-fg"
              >
                {consentFeedback}
              </div>
            )}

            {consentValidationError && (
              <div
                role="alert"
                className="rounded-md border border-status-danger-border bg-status-danger-bg px-3 py-2 text-xs text-status-danger-fg"
              >
                {consentValidationError}
              </div>
            )}

            {consentMutation.isError && (
              <AccountLifecycleErrorState
                error={consentMutation.error}
                onSignOut={signOut}
              />
            )}

            {consentQuery.isLoading && <LoadingState label="Loading patient consent status" />}
            {consentQuery.isError && (
              <AccountLifecycleErrorState
                error={consentQuery.error}
                onRetry={() => void consentQuery.refetch()}
                onSignOut={signOut}
              />
            )}

            {consent && (
              <>
                <div className="grid gap-3 rounded-md border border-border bg-subtle p-3.5 text-xs sm:grid-cols-3">
                  <div>
                    <div className="text-ink-muted">Portal Link State</div>
                    <div className="font-semibold text-ink">
                      {consent.linked ? 'ACTIVE LINK' : 'NOT LINKED'}
                    </div>
                  </div>
                  <div>
                    <div className="text-ink-muted">Latest Policy Version</div>
                    <div className="font-mono text-ink">
                      {consent.latestPolicyVersion ?? 'None recorded'}
                    </div>
                  </div>
                  <div>
                    <div className="text-ink-muted">Last Event Time</div>
                    <div className="text-ink">{formatUtcTimestamp(consent.lastUpdatedAt)}</div>
                  </div>
                </div>

                {!portalEligible ? (
                  <p className="text-xs text-ink-muted">
                    Consent recording is disabled for synthetic simulator patients.
                  </p>
                ) : !consent.linked ? (
                  <p className="text-xs text-status-warning-fg">
                    An ACTIVE patient-user portal link must exist before recording{' '}
                    <code>PORTAL_SUMMARY_READ</code> consent.
                  </p>
                ) : (
                  <div className="flex flex-wrap items-end gap-3 rounded-md border border-border bg-subtle p-3.5">
                    <div className="min-w-[14rem] flex-1 space-y-1.5">
                      <Label htmlFor="consent-policy-version">Consent Policy Version</Label>
                      <Input
                        id="consent-policy-version"
                        mono
                        maxLength={64}
                        value={policyVersionInput}
                        onChange={(e) => {
                          setConsentValidationError(null);
                          setPolicyVersionInput(e.target.value);
                        }}
                      />
                    </div>
                    <div className="flex flex-wrap items-center gap-2">
                      <Button
                        type="button"
                        variant="primary"
                        size="sm"
                        loading={consentMutation.isPending}
                        onClick={() => handleRecordConsent('GRANTED')}
                        leftIcon={<ShieldCheck className="size-3.5" />}
                      >
                        Grant Consent
                      </Button>
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        loading={consentMutation.isPending}
                        onClick={() => handleRecordConsent('WITHDRAWN')}
                      >
                        Record Withdrawal
                      </Button>
                    </div>
                  </div>
                )}

                <div className="space-y-2">
                  <h3 className="text-xs font-semibold tracking-wide text-ink-muted uppercase">
                    Consent Event History ({consent.history.length})
                  </h3>
                  {consent.history.length === 0 ? (
                    <EmptyState
                      icon={<FileCheck2 className="size-7" aria-hidden="true" />}
                      title="No consent events recorded"
                      description="Consent history is append-only and begins when GRANTED is recorded."
                    />
                  ) : (
                    <ul
                      className="divide-y divide-border rounded-md border border-border text-xs"
                      aria-label="Patient consent event history"
                    >
                      {consent.history.map((ev) => (
                        <li
                          key={ev.consentEventId}
                          className="flex flex-wrap items-center justify-between gap-2 px-3 py-2"
                        >
                          <div className="flex flex-wrap items-center gap-2">
                            <StatusBadge
                              status={ev.eventType === 'GRANTED' ? 'active' : 'warning'}
                              label={ev.eventType}
                            />
                            <Badge variant="neutral" mono>
                              {ev.policyVersion}
                            </Badge>
                            <span className="font-mono text-ink-muted">by {ev.actorSubject}</span>
                          </div>
                          <span className="text-ink-muted tabular-nums">
                            {formatUtcTimestamp(ev.occurredAt)}
                          </span>
                        </li>
                      ))}
                    </ul>
                  )}
                </div>
              </>
            )}
          </CardContent>
        </Card>
      ) : (
        <Card>
          <CardHeader>
            <CardTitle>Portal Governance Boundary</CardTitle>
            <CardDescription>
              Consent management requires <code>researcher_analyst</code> or{' '}
              <code>system_admin</code>; portal linking requires <code>system_admin</code>.
            </CardDescription>
          </CardHeader>
        </Card>
      )}
    </div>
  );
}
