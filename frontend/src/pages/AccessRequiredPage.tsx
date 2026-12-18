import { Link } from 'react-router';
import { ShieldAlert } from 'lucide-react';
import { Button, Card, CardContent } from '@/components/ui';

export function AccessRequiredPage() {
  return <main className="flex min-h-screen items-center justify-center bg-canvas px-4 py-10 text-ink"><Card className="w-full max-w-lg"><CardContent className="p-7"><div className="flex size-11 items-center justify-center rounded-xl bg-status-warning-bg text-status-warning-fg"><ShieldAlert className="size-5" /></div><h1 className="mt-4 text-2xl font-semibold">Workspace access not assigned</h1><p className="mt-2 text-sm leading-6 text-ink-secondary">This account does not currently have a participant or staff role. Contact your study or system administrator for help.</p><Button asChild variant="outline" className="mt-6"><Link to="/">Return to portal choices</Link></Button></CardContent></Card></main>;
}
