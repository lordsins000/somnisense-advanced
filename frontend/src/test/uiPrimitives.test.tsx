import { describe, expect, it, vi } from 'vitest';
import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { Settings } from 'lucide-react';
import {
  Badge,
  Button,
  EmptyState,
  ErrorBoundary,
  ErrorState,
  IconButton,
  Input,
  Label,
  LoadingState,
  Separator,
  StatusBadge,
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
} from '@/components/ui';

function ThrowOnRender(): null {
  throw new Error('Synthetic subtree failure');
}

function ThrowNonError(): null {
  // eslint-disable-next-line @typescript-eslint/only-throw-error
  throw 'non-error failure';
}

describe('UI design system primitives', () => {
  it('handles Button clicks, loading state, IconButton loading, and disabled asChild guards', async () => {
    const user = userEvent.setup();
    const onClick = vi.fn();

    render(
      <div>
        <Button onClick={onClick}>Run check</Button>
        <Button loading onClick={onClick}>
          Saving
        </Button>
        <IconButton
          aria-label="Refreshing metrics"
          icon={<Settings className="size-4" />}
          loading
          onClick={onClick}
        />
        <Button asChild variant="outline">
          <a href="#details">Open link</a>
        </Button>
        <Button asChild disabled onClick={onClick}>
          <a href="#blocked">Disabled link</a>
        </Button>
      </div>,
    );

    const enabledBtn = screen.getByRole('button', { name: 'Run check' });
    await user.click(enabledBtn);
    expect(onClick).toHaveBeenCalledTimes(1);

    const loadingBtn = screen.getByRole('button', { name: 'Saving' });
    expect(loadingBtn).toBeDisabled();
    expect(loadingBtn).toHaveAttribute('aria-busy', 'true');

    const loadingIconBtn = screen.getByRole('button', { name: 'Refreshing metrics' });
    expect(loadingIconBtn).toBeDisabled();
    expect(loadingIconBtn).toHaveAttribute('aria-busy', 'true');
    expect(loadingIconBtn.querySelectorAll('svg')).toHaveLength(1);

    const linkAsBtn = screen.getByRole('link', { name: 'Open link' });
    expect(linkAsBtn).toHaveAttribute('href', '#details');

    const disabledLink = screen.getByRole('link', { name: 'Disabled link' });
    expect(disabledLink).toHaveAttribute('aria-disabled', 'true');
    expect(disabledLink).toHaveAttribute('tabindex', '-1');
    await user.click(disabledLink);
    expect(onClick).toHaveBeenCalledTimes(1);
  });

  it('requires accessible name on IconButton and binds Label to Input', async () => {
    const user = userEvent.setup();
    const onIconClick = vi.fn();

    render(
      <div>
        <IconButton
          aria-label="Open workspace settings"
          icon={<Settings className="size-4" />}
          onClick={onIconClick}
        />
        <Label htmlFor="session-filter" required>
          Session Filter
        </Label>
        <Input id="session-filter" invalid placeholder="Enter session UUID" />
      </div>,
    );

    await user.click(screen.getByRole('button', { name: 'Open workspace settings' }));
    expect(onIconClick).toHaveBeenCalledTimes(1);

    const input = screen.getByLabelText(/Session Filter/);
    expect(input).toHaveAttribute('aria-invalid', 'true');
    await user.type(input, 'sim-001');
    expect(input).toHaveValue('sim-001');
  });

  it('renders Badge, StatusBadge, Separator, and Tooltip cleanly', async () => {
    const user = userEvent.setup();

    render(
      <TooltipProvider delayDuration={0}>
        <Badge variant="info" mono>
          4000 Hz
        </Badge>
        <StatusBadge status="unconnected" />
        <Separator decorative={false} />
        <Tooltip>
          <TooltipTrigger asChild>
            <Button variant="ghost">Info</Button>
          </TooltipTrigger>
          <TooltipContent>Gateway port 8081</TooltipContent>
        </Tooltip>
      </TooltipProvider>,
    );

    expect(screen.getByText('4000 Hz')).toBeInTheDocument();
    expect(screen.getByText('Backend Unconnected')).toBeInTheDocument();
    expect(screen.getByRole('separator')).toBeInTheDocument();

    await user.hover(screen.getByRole('button', { name: 'Info' }));
    const tooltipNodes = await screen.findAllByText('Gateway port 8081');
    expect(tooltipNodes.length).toBeGreaterThan(0);
  });

  it('renders EmptyState, LoadingState, ErrorState, and catches errors in ErrorBoundary', async () => {
    const user = userEvent.setup();
    const onRetry = vi.fn();
    const consoleErrSpy = vi.spyOn(console, 'error').mockImplementation(() => {});

    try {
      render(
        <div>
          <EmptyState title="No items" description="Nothing recorded yet." />
          <LoadingState label="Checking readiness" />
          <ErrorState
            title="Request rejected"
            description="Gateway timed out."
            code="HTTP_504"
            onRetry={onRetry}
          />
          <ErrorBoundary fallbackTitle="Boundary caught render error">
            <ThrowOnRender />
          </ErrorBoundary>
          <ErrorBoundary fallbackTitle="Boundary caught non-error throw">
            <ThrowNonError />
          </ErrorBoundary>
        </div>,
      );

      expect(screen.getByRole('heading', { name: 'No items' })).toBeInTheDocument();
      expect(screen.getByRole('status')).toHaveTextContent('Checking readiness');
      expect(screen.getByText('HTTP_504')).toBeInTheDocument();
      expect(screen.getByText('Boundary caught render error')).toBeInTheDocument();
      expect(screen.getByText('Boundary caught non-error throw')).toBeInTheDocument();

      await user.click(screen.getByRole('button', { name: 'Try again' }));
      expect(onRetry).toHaveBeenCalledTimes(1);
    } finally {
      consoleErrSpy.mockRestore();
    }
  });
});
