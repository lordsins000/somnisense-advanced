import { useState, type FormEvent } from 'react';
import * as Dialog from '@radix-ui/react-dialog';
import { KeyRound, ShieldAlert, X } from 'lucide-react';
import { SOMNISENSE_ROLES, type SomnisenseRole } from '@/types/api';
import { useAuth } from '@/lib/auth';
import {
  Badge,
  Button,
  ErrorState,
  IconButton,
  Input,
  Label,
  Separator,
} from '@/components/ui';

export interface LocalDevAuthDialogProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  defaultRole?: SomnisenseRole;
  defaultSubject?: string;
}

export function LocalDevAuthDialog({ open, onOpenChange, defaultRole = 'researcher_analyst', defaultSubject = 'researcher.local' }: LocalDevAuthDialogProps) {
  const { authMode, authModeLabel, status, error, signInWithLocalDev, signInWithOidc, clearError } =
    useAuth();
  const [subject, setSubject] = useState(defaultSubject);
  const [selectedRoles, setSelectedRoles] = useState<readonly SomnisenseRole[]>([defaultRole]);
  const [validationError, setValidationError] = useState<string | null>(null);

  const isLocalDev = authMode === 'local-dev';
  const isBffOidc = authMode === 'bff-oidc';
  const isSubmitting = status === 'loading';

  const toggleRole = (role: SomnisenseRole) => {
    setValidationError(null);
    setSelectedRoles((prev) =>
      prev.includes(role) ? prev.filter((item) => item !== role) : [...prev, role],
    );
  };

  const handleSubmit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const trimmedSubject = subject.trim();
    if (trimmedSubject.length === 0) {
      setValidationError('Subject identifier is required.');
      return;
    }
    if (selectedRoles.length === 0) {
      setValidationError('Select at least one backend role.');
      return;
    }
    setValidationError(null);

    void signInWithLocalDev({
      subject: trimmedSubject,
      roles: selectedRoles,
    }).then((ok) => {
      if (ok) {
        onOpenChange(false);
      }
    });
  };

  return (
    <Dialog.Root
      open={open}
      onOpenChange={(nextOpen) => {
        if (!nextOpen) {
          setValidationError(null);
        }
        onOpenChange(nextOpen);
      }}
    >
      <Dialog.Portal>
        <Dialog.Overlay className="fixed inset-0 z-40 bg-ink/40 backdrop-blur-[1px]" />
        <Dialog.Content className="fixed top-1/2 left-1/2 z-50 w-[min(92vw,30rem)] -translate-x-1/2 -translate-y-1/2 rounded-lg border border-border bg-panel p-5 text-ink shadow-md focus:outline-none">
          <div className="flex items-start justify-between gap-3">
            <div className="space-y-1">
              <div className="flex flex-wrap items-center gap-2">
                <Badge variant="warning" icon={<ShieldAlert className="size-3.5" />}>
                  {authModeLabel}
                </Badge>
              </div>
              <Dialog.Title className="text-base font-semibold text-ink">
                Acquire In-Memory Bearer Session
              </Dialog.Title>
              <Dialog.Description className="text-xs text-ink-muted">
                Token stays strictly in browser runtime memory and clears on page reload, expiry, or
                HTTP 401 responses.
              </Dialog.Description>
            </div>
            <Dialog.Close asChild>
              <IconButton
                aria-label="Close sign-in dialog"
                icon={<X className="size-4" />}
                disabled={isSubmitting}
              />
            </Dialog.Close>
          </div>

          <Separator className="my-4" />

          {isBffOidc ? (
            <div className="space-y-4">
              <p className="text-xs text-ink-secondary">
                Authentication uses the Spring Boot OIDC Backend-for-Frontend session cookie (Authorization Code + PKCE). No tokens are stored in browser memory or storage.
              </p>
              <div className="flex justify-end gap-2">
                <Dialog.Close asChild>
                  <Button variant="outline">Cancel</Button>
                </Dialog.Close>
                <Button
                  variant="primary"
                  leftIcon={<KeyRound className="size-4" />}
                  onClick={() => signInWithOidc()}
                >
                  Continue with Keycloak SSO
                </Button>
              </div>
            </div>
          ) : !isLocalDev ? (
            <ErrorState
              title="OIDC Interactive Login Pending"
              description="Local development token minting is disabled in production mode. Production OIDC PKCE / BFF browser session integration will be enabled when an external IdP is configured."
              code="OIDC_NOT_CONFIGURED"
            />
          ) : (
            <form onSubmit={handleSubmit} className="space-y-4">
              {error && (
                <ErrorState
                  title={error.title}
                  description={error.message}
                  code={error.code}
                  onRetry={clearError}
                  retryLabel="Clear error"
                />
              )}

              {validationError && (
                <ErrorState
                  id="dev-auth-validation-error"
                  title="Check Sign-In Input"
                  description={validationError}
                  code="VALIDATION_ERROR"
                />
              )}

              <div className="space-y-1.5">
                <Label htmlFor="dev-auth-subject" required>
                  Actor Subject
                </Label>
                <Input
                  id="dev-auth-subject"
                  mono
                  invalid={Boolean(validationError && subject.trim().length === 0)}
                  aria-describedby={
                    validationError && subject.trim().length === 0
                      ? 'dev-auth-validation-error'
                      : undefined
                  }
                  value={subject}
                  onChange={(e) => {
                    setValidationError(null);
                    setSubject(e.target.value);
                  }}
                  placeholder="researcher.local"
                  disabled={isSubmitting}
                />
              </div>

              <fieldset className="space-y-2">
                <legend className="text-sm font-medium text-ink">Assigned Backend Roles</legend>
                <div className="grid gap-2 sm:grid-cols-2">
                  {SOMNISENSE_ROLES.map((role) => {
                    const checked = selectedRoles.includes(role);
                    return (
                      <label
                        key={role}
                        className="flex cursor-pointer items-center gap-2 rounded-md border border-border-control bg-subtle px-3 py-2 text-xs font-medium text-ink"
                      >
                        <input
                          type="checkbox"
                          checked={checked}
                          disabled={isSubmitting}
                          onChange={() => toggleRole(role)}
                          className="size-4 accent-accent"
                        />
                        <span className="font-mono">{role}</span>
                      </label>
                    );
                  })}
                </div>
              </fieldset>

              <div className="flex items-center justify-end gap-2 pt-2">
                <Dialog.Close asChild>
                  <Button variant="outline" disabled={isSubmitting}>
                    Cancel
                  </Button>
                </Dialog.Close>
                <Button
                  type="submit"
                  variant="primary"
                  loading={isSubmitting}
                  leftIcon={<KeyRound className="size-4" />}
                >
                  Mint Local Token
                </Button>
              </div>
            </form>
          )}
        </Dialog.Content>
      </Dialog.Portal>
    </Dialog.Root>
  );
}
