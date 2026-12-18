import { useState } from 'react';
import { Link, Navigate, useNavigate } from 'react-router';
import { ArrowLeft, BriefcaseBusiness, HeartHandshake, KeyRound } from 'lucide-react';
import { LocalDevAuthDialog } from '@/components/auth';
import { Badge, Button, Card, CardContent } from '@/components/ui';
import { useAuth } from '@/lib/auth';
import { homeForRoles } from './portalUtils';

export function PortalLoginPage({ portal }: { portal: 'staff' | 'participant' }) {
  const auth = useAuth();
  const navigate = useNavigate();
  const [open, setOpen] = useState(false);
  if (auth.status === 'authenticated' && auth.session) return <Navigate to={homeForRoles(auth.session.roles)} replace />;
  const participant = portal === 'participant';
  const Icon = participant ? HeartHandshake : BriefcaseBusiness;
  const signIn = () => {
    if (auth.authMode === 'bff-oidc') void auth.signInWithOidc();
    else setOpen(true);
  };
  return (
    <main className="flex min-h-screen items-center justify-center bg-canvas px-4 py-10 text-ink">
      <Card className="w-full min-w-0 max-w-md">
        <CardContent className="min-w-0 p-6 sm:p-8">
          <Button asChild variant="ghost" size="sm" className="mb-6"><Link to="/"><ArrowLeft className="mr-2 size-4" /> All portals</Link></Button>
          <div className="mb-5 flex size-12 items-center justify-center rounded-xl bg-accent-soft text-accent"><Icon className="size-6" /></div>
          <Badge variant="info">{participant ? 'Participant portal' : 'Staff portal'}</Badge>
          <h1 className="mt-3 text-2xl font-semibold">{participant ? 'Welcome back' : 'Staff sign in'}</h1>
          <p className="mt-2 break-words text-sm leading-6 text-ink-secondary">{participant ? 'Sign in to view summaries shared with your account.' : 'Sign in with your organization account. Available tools depend on your assigned access.'}</p>
          <Button variant="primary" className="mt-7 min-h-11 w-full" leftIcon={<KeyRound className="size-4" />} onClick={signIn} disabled={auth.status === 'loading'}>
            {auth.authMode === 'bff-oidc' ? 'Continue with organization SSO' : 'Continue to sign in'}
          </Button>
          {auth.authMode !== 'bff-oidc' && <p className="mt-3 break-words text-center text-xs text-ink-muted">{auth.authModeLabel}. Development sign-in only.</p>}
          <p className="mt-6 break-words text-xs leading-5 text-ink-muted">Portal selection does not grant access. Your account roles determine which workspace opens after sign-in.</p>
          <LocalDevAuthDialog open={open} onOpenChange={(next) => { setOpen(next); if (!next && auth.status === 'authenticated' && auth.session) void navigate(homeForRoles(auth.session.roles), { replace: true }); }} defaultRole={participant ? 'patient' : 'researcher_analyst'} defaultSubject={participant ? 'participant.local' : 'researcher.local'} />
        </CardContent>
      </Card>
    </main>
  );
}
