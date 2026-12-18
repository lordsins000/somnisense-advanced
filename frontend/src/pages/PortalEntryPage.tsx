import { Link, Navigate } from 'react-router';
import { ArrowRight, BriefcaseBusiness, HeartHandshake, Microscope } from 'lucide-react';
import { useOptionalAuth } from '@/lib/auth';
import { Button, Card, CardContent } from '@/components/ui';
import { homeForRoles } from './portalUtils';

export function PortalEntryPage() {
  const auth = useOptionalAuth();
  if (auth?.status === 'authenticated' && auth.session) {
    return <Navigate to={homeForRoles(auth.session.roles)} replace />;
  }

  return (
    <main className="min-h-screen bg-canvas px-4 py-10 text-ink sm:px-6 lg:py-16">
      <div className="mx-auto w-full min-w-0 max-w-5xl">
        <header className="mb-12 text-center">
          <div className="mx-auto mb-4 flex size-14 items-center justify-center rounded-2xl bg-accent-soft text-accent"><Microscope className="size-7" /></div>
          <p className="text-sm font-semibold tracking-[0.18em] text-accent">SOMNISENSE ADVANCED</p>
          <h1 className="mt-3 break-words text-3xl font-semibold tracking-tight sm:text-4xl">Welcome. Choose your portal.</h1>
          <p className="mx-auto mt-3 max-w-xl break-words text-base text-ink-secondary">Sign in to continue to the workspace assigned to your account.</p>
        </header>
        <div className="grid min-w-0 gap-5 md:grid-cols-2">
          <Card className="min-w-0 overflow-hidden">
            <CardContent className="p-6 sm:p-8">
              <div className="mb-6 flex size-12 items-center justify-center rounded-xl bg-accent-soft text-accent"><BriefcaseBusiness className="size-6" /></div>
              <h2 className="text-xl font-semibold">Research and care team</h2>
              <p className="mt-2 min-h-12 break-words text-sm leading-6 text-ink-secondary">Review recordings, monitor processing, and access tools available to your assigned role.</p>
              <Button asChild variant="primary" className="mt-6 min-h-11 w-full" rightIcon={<ArrowRight className="size-4" />}><Link to="/admin/login">Continue to staff sign in</Link></Button>
            </CardContent>
          </Card>
          <Card className="min-w-0 overflow-hidden">
            <CardContent className="p-6 sm:p-8">
              <div className="mb-6 flex size-12 items-center justify-center rounded-xl bg-success-soft text-success"><HeartHandshake className="size-6" /></div>
              <h2 className="text-xl font-semibold">Participant portal</h2>
              <p className="mt-2 min-h-12 break-words text-sm leading-6 text-ink-secondary">View available recording summaries and manage your summary sharing consent.</p>
              <Button asChild variant="secondary" className="mt-6 min-h-11 w-full" rightIcon={<ArrowRight className="size-4" />}><Link to="/user/login">Continue to participant sign in</Link></Button>
            </CardContent>
          </Card>
        </div>
        <p className="mx-auto mt-8 max-w-3xl rounded-lg border border-border bg-panel p-4 text-center text-xs leading-5 text-ink-muted">SOMNISENSE ADVANCED is a non-clinical research system. It does not provide diagnosis, treatment recommendations, or emergency services.</p>
      </div>
    </main>
  );
}
