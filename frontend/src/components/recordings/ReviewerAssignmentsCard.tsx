import { useState, type FormEvent } from 'react';
import { CheckCircle2, Lock, Trash2, UserPlus } from 'lucide-react';
import type { ReviewerAssignmentResponse } from '@/types/api';
import { useAssignReviewerMutation, useRevokeReviewerMutation } from '@/hooks';
import {
  Badge,
  Button,
  Card,
  CardContent,
  CardDescription,
  CardHeader,
  CardTitle,
  ErrorState,
  Input,
  Label,
} from '@/components/ui';

const SUBJECT_PATTERN = /^[A-Za-z0-9._:@+-]+$/;

export interface ReviewerAssignmentsCardProps {
  sessionId: string;
  canManageAssignments: boolean;
}

export function ReviewerAssignmentsCard({
  sessionId,
  canManageAssignments,
}: ReviewerAssignmentsCardProps) {
  const [reviewerInput, setReviewerInput] = useState('');
  const [validationError, setValidationError] = useState<string | null>(null);
  const [confirmedAssignments, setConfirmedAssignments] = useState<ReviewerAssignmentResponse[]>(
    [],
  );
  const [statusMessage, setStatusMessage] = useState<string | null>(null);

  const assignMutation = useAssignReviewerMutation();
  const revokeMutation = useRevokeReviewerMutation();

  if (!canManageAssignments) {
    return (
      <Card>
        <CardHeader>
          <div className="flex items-center gap-2">
            <Lock className="size-4 text-ink-muted" aria-hidden="true" />
            <CardTitle>Reviewer Assignments</CardTitle>
          </div>
          <CardDescription>
            Reviewer assignment management is restricted to the owning researcher or{' '}
            <code>system_admin</code>.
          </CardDescription>
        </CardHeader>
      </Card>
    );
  }

  const validateSubject = (raw: string): string | null => {
    const trimmed = raw.trim();
    if (!trimmed) {
      return 'Reviewer subject is required.';
    }
    if (trimmed.length > 255) {
      return 'Reviewer subject must be 255 characters or fewer.';
    }
    if (trimmed === '.' || trimmed === '..' || trimmed.includes('..')) {
      return 'Reviewer subject must not contain dot segments (. or ..).';
    }
    if (!SUBJECT_PATTERN.test(trimmed)) {
      return 'Use only letters, numbers, dots, underscores, colons, +, @, or hyphens.';
    }
    return null;
  };

  const handleAssignSubmit = (e: FormEvent) => {
    e.preventDefault();
    if (assignMutation.isPending || revokeMutation.isPending) {
      return;
    }
    setStatusMessage(null);
    assignMutation.reset();
    revokeMutation.reset();
    const err = validateSubject(reviewerInput);
    if (err) {
      setValidationError(err);
      return;
    }
    setValidationError(null);
    const subject = reviewerInput.trim();
    void assignMutation
      .mutateAsync({ sessionId, reviewerSubject: subject })
      .then((res) => {
        setConfirmedAssignments((prev) => {
          const withoutSame = prev.filter((item) => item.reviewerSubject !== res.reviewerSubject);
          return [res, ...withoutSame];
        });
        setReviewerInput('');
        setStatusMessage(`Assigned reviewer "${res.reviewerSubject}" to session.`);
      })
      .catch(() => {
        // Error displayed by assignMutation.error
      });
  };

  const handleRevoke = (subjectRaw: string) => {
    if (assignMutation.isPending || revokeMutation.isPending) {
      return;
    }
    setStatusMessage(null);
    assignMutation.reset();
    revokeMutation.reset();
    const err = validateSubject(subjectRaw);
    if (err) {
      setValidationError(err);
      return;
    }
    setValidationError(null);
    const subject = subjectRaw.trim();
    void revokeMutation
      .mutateAsync({ sessionId, reviewerSubject: subject })
      .then(() => {
        setConfirmedAssignments((prev) =>
          prev.filter((item) => item.reviewerSubject !== subject),
        );
        if (reviewerInput.trim() === subject) {
          setReviewerInput('');
        }
        setStatusMessage(`Revoked reviewer "${subject}" from session.`);
      })
      .catch(() => {
        // Error displayed by revokeMutation.error
      });
  };

  const visibleAssignments = confirmedAssignments.filter((item) => item.sessionId === sessionId);
  const activeError = assignMutation.error ?? revokeMutation.error;

  return (
    <Card>
      <CardHeader>
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div>
            <CardTitle>Reviewer Assignments</CardTitle>
            <CardDescription>
              Assign or revoke clinician reviewer subjects via{' '}
              <code>PUT /api/v1/sessions/&#123;id&#125;/assignments</code> and{' '}
              <code>DELETE</code>.
            </CardDescription>
          </div>
          <Badge variant="neutral" mono>
            Owner / system_admin
          </Badge>
        </div>
      </CardHeader>
      <CardContent className="space-y-4">
        <form onSubmit={handleAssignSubmit} className="flex flex-wrap items-end gap-3" noValidate>
          <div className="min-w-[240px] flex-1 space-y-1.5">
            <Label htmlFor="reviewer-subject-input">Reviewer Subject</Label>
            <Input
              id="reviewer-subject-input"
              type="text"
              value={reviewerInput}
              onChange={(e) => {
                setReviewerInput(e.target.value);
                if (validationError) setValidationError(null);
              }}
              placeholder="e.g. clinician.reviewer.1"
              aria-invalid={validationError !== null}
              aria-describedby={validationError ? 'reviewer-subject-error' : undefined}
            />
          </div>
          <Button
            type="submit"
            size="sm"
            loading={assignMutation.isPending}
            disabled={revokeMutation.isPending}
            leftIcon={<UserPlus className="size-3.5" />}
          >
            Assign Reviewer
          </Button>
          <Button
            type="button"
            variant="outline"
            size="sm"
            loading={revokeMutation.isPending}
            disabled={assignMutation.isPending}
            onClick={() => handleRevoke(reviewerInput)}
            leftIcon={<Trash2 className="size-3.5" />}
          >
            Revoke Subject
          </Button>
        </form>

        {validationError && (
          <p id="reviewer-subject-error" role="alert" className="text-xs text-status-danger-fg">
            {validationError}
          </p>
        )}

        {statusMessage && (
          <div
            role="status"
            className="flex items-center gap-2 rounded-md border border-status-success-border bg-status-success-bg px-3 py-2 text-xs text-status-success-fg"
          >
            <CheckCircle2 className="size-4 shrink-0" aria-hidden="true" />
            <span>{statusMessage}</span>
          </div>
        )}

        {activeError && (
          <ErrorState
            title={
              activeError.status === 403
                ? 'Unauthorized Reviewer Assignment'
                : activeError.title
            }
            description={activeError.message}
            code={activeError.code}
          />
        )}

        {visibleAssignments.length > 0 && (
          <div className="space-y-2">
            <h3 className="text-xs font-semibold uppercase tracking-wide text-ink-muted">
              Confirmed Assignments (Current View)
            </h3>
            <ul
              aria-label="Confirmed reviewer assignments"
              className="divide-y divide-border rounded-md border border-border"
            >
              {visibleAssignments.map((item) => (
                <li
                  key={item.assignmentId}
                  className="flex flex-wrap items-center justify-between gap-2 px-3 py-2 text-xs"
                >
                  <div className="space-y-0.5">
                    <div className="font-mono font-medium text-ink">{item.reviewerSubject}</div>
                    <div className="font-mono text-ink-muted">
                      Assigned {new Date(item.assignedAt).toISOString()}
                    </div>
                  </div>
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    loading={revokeMutation.isPending}
                    disabled={assignMutation.isPending}
                    onClick={() => handleRevoke(item.reviewerSubject)}
                    leftIcon={<Trash2 className="size-3.5" />}
                  >
                    Revoke
                  </Button>
                </li>
              ))}
            </ul>
          </div>
        )}
      </CardContent>
    </Card>
  );
}
