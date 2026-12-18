import { useState } from 'react';
import { FileCheck2, RefreshCw, ShieldOff } from 'lucide-react';
import type { PatientConsentStatusResponse } from '@/types/api';
import type { ApiClientError } from '@/lib/api';
import { useWithdrawOwnPatientConsentMutation } from '@/hooks';
import { useAuth } from '@/lib/auth';
import { formatUtcTimestamp } from '@/lib/patients/validation';
import { AccountLifecycleErrorState } from '@/components/patients';
import {
  Button,
  Card,
  CardContent,
  CardDescription,
  CardHeader,
  CardTitle,
  EmptyState,
  LoadingState,
  StatusBadge,
} from '@/components/ui';

export interface PatientConsentCardProps {
  consent: PatientConsentStatusResponse | undefined;
  isLoading: boolean;
  isFetching: boolean;
  error: ApiClientError | null;
  onRetry: () => void;
}

export function PatientConsentCard({
  consent,
  isLoading,
  isFetching,
  error,
  onRetry,
}: PatientConsentCardProps) {
  const { signOut } = useAuth();
  const withdrawMutation = useWithdrawOwnPatientConsentMutation();
  const [confirmWithdrawOpen, setConfirmWithdrawOpen] = useState(false);
  const [withdrawFeedback, setWithdrawFeedback] = useState<string | null>(null);

  const badgeStatus: 'active' | 'warning' | 'unconnected' =
    consent?.effectiveStatus === 'GRANTED'
      ? 'active'
      : consent?.effectiveStatus === 'WITHDRAWN'
        ? 'warning'
        : 'unconnected';

  const handleConfirmWithdraw = () => {
    setWithdrawFeedback(null);
    withdrawMutation.reset();
    withdrawMutation.mutate(
      consent?.latestPolicyVersion ? { policyVersion: consent.latestPolicyVersion } : undefined,
      {
        onSuccess: () => {
          setConfirmWithdrawOpen(false);
          setWithdrawFeedback(
            'Sharing consent withdrawn. Research summaries are no longer shown in this portal.',
          );
        },
      },
    );
  };

  return (
    <Card>
      <CardHeader>
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex items-center gap-2">
            <FileCheck2 className="size-4 text-ink" aria-hidden="true" />
            <CardTitle>Sharing consent</CardTitle>
          </div>
          <div className="flex flex-wrap items-center gap-2">
            {consent && (
              <StatusBadge
                status={badgeStatus}
                label={consent.effectiveStatus === 'GRANTED' ? 'Active' : consent.effectiveStatus === 'WITHDRAWN' ? 'Withdrawn' : 'Not active'}
              />
            )}
            <Button
              type="button"
              variant="outline"
              size="sm"
              loading={isFetching}
              onClick={() => {
                setWithdrawFeedback(null);
                onRetry();
              }}
              leftIcon={<RefreshCw className="size-3.5" />}
            >
              Refresh
            </Button>
          </div>
        </div>
        <CardDescription>
          Your consent controls whether your study team may share research summaries in this portal.
        </CardDescription>
      </CardHeader>

      <CardContent className="space-y-4">
        {withdrawFeedback && (
          <div
            role="status"
            className="rounded-md border border-status-warning-border bg-status-warning-bg px-3 py-2 text-xs font-medium text-status-warning-fg"
          >
            {withdrawFeedback}
          </div>
        )}

        {withdrawMutation.isError && (
          <AccountLifecycleErrorState error={withdrawMutation.error} onSignOut={signOut} />
        )}

        {isLoading && <LoadingState label="Checking portal consent status" />}

        {error && (
          <AccountLifecycleErrorState error={error} onRetry={onRetry} onSignOut={signOut} />
        )}

        {consent && (
          <>
            <div className="grid gap-3 rounded-md border border-border bg-subtle p-3.5 text-xs sm:grid-cols-3">
              <div>
              <div className="text-ink-muted">Account link</div>
                <div className="font-semibold text-ink">
                  {consent.linked ? 'Connected' : 'Not connected'}
                </div>
              </div>
              <div>
                <div className="text-ink-muted">Consent status</div>
                <div className="text-ink">
                  {consent.effectiveStatus === 'GRANTED' ? 'Active' : consent.effectiveStatus === 'WITHDRAWN' ? 'Withdrawn' : 'Not active'}
                </div>
              </div>
              <div>
                <div className="text-ink-muted">Last Updated</div>
                <div className="text-ink">{formatUtcTimestamp(consent.lastUpdatedAt)}</div>
              </div>
            </div>

            {consent.linked && consent.effectiveStatus === 'GRANTED' && (
              <div className="rounded-md border border-border bg-subtle p-3.5">
                {!confirmWithdrawOpen ? (
                  <div className="flex flex-wrap items-center justify-between gap-3">
                    <p className="text-xs text-ink-secondary">
                      You may withdraw sharing consent at any time. Withdrawing hides summaries from this portal.
                    </p>
                    <Button
                      type="button"
                      variant="outline"
                      size="sm"
                      onClick={() => {
                        setConfirmWithdrawOpen(true);
                        withdrawMutation.reset();
                      }}
                      leftIcon={<ShieldOff className="size-3.5" />}
                    >
                      Withdraw sharing consent
                    </Button>
                  </div>
                ) : (
                  <div className="space-y-3" role="region" aria-label="Confirm consent withdrawal">
                    <p className="text-xs font-medium text-ink">
                      Confirm withdrawal? Your research summaries will no longer appear in this portal.
                    </p>
                    <div className="flex flex-wrap items-center gap-2">
                      <Button
                        type="button"
                        variant="danger"
                        size="sm"
                        loading={withdrawMutation.isPending}
                        onClick={handleConfirmWithdraw}
                      >
                        Confirm withdrawal
                      </Button>
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        disabled={withdrawMutation.isPending}
                        onClick={() => setConfirmWithdrawOpen(false)}
                      >
                        Keep consent active
                      </Button>
                    </div>
                  </div>
                )}
              </div>
            )}

            <div className="space-y-2">
              <h2 className="text-xs font-semibold tracking-wide text-ink-muted uppercase">
                Your Consent History ({consent.history.length})
              </h2>
              {consent.history.length === 0 ? (
                <EmptyState
                  icon={<FileCheck2 className="size-7" aria-hidden="true" />}
                title="No consent history recorded"
                description="Sharing consent events will appear here."
                />
              ) : (
                <ul
                  className="divide-y divide-border rounded-md border border-border text-xs"
                  aria-label="Personal consent history"
                >
                  {consent.history.map((ev) => (
                    <li
                      key={ev.consentEventId}
                      className="flex flex-wrap items-center justify-between gap-2 px-3 py-2"
                    >
                      <div className="flex flex-wrap items-center gap-2">
                        <StatusBadge status={ev.eventType === 'GRANTED' ? 'active' : 'warning'} label={ev.eventType === 'GRANTED' ? 'Sharing enabled' : 'Sharing withdrawn'} />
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
  );
}
