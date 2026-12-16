export interface CombinedRequestSignal {
  signal: AbortSignal;
  isTimedOut: () => boolean;
  cleanup: () => void;
}

export function createCombinedRequestSignal(
  callerSignal: AbortSignal | undefined,
  timeoutMs: number | null | undefined,
): CombinedRequestSignal {
  const timeoutController = new AbortController();
  let timedOut = false;
  let timerId: ReturnType<typeof setTimeout> | null = null;

  if (typeof timeoutMs === 'number' && timeoutMs > 0) {
    timerId = setTimeout(() => {
      timedOut = true;
      timeoutController.abort();
    }, timeoutMs);
  }

  const canUseAny = typeof AbortSignal !== 'undefined' && typeof AbortSignal.any === 'function';
  if (canUseAny) {
    const signals = callerSignal
      ? [callerSignal, timeoutController.signal]
      : [timeoutController.signal];
    return {
      signal: AbortSignal.any(signals),
      isTimedOut: () => timedOut,
      cleanup: () => {
        if (timerId !== null) {
          clearTimeout(timerId);
          timerId = null;
        }
      },
    };
  }

  const mergedController = new AbortController();
  const forwardTimeoutAbort = () => mergedController.abort(timeoutController.signal.reason);
  const forwardCallerAbort = () => mergedController.abort(callerSignal?.reason);

  if (callerSignal?.aborted) {
    mergedController.abort(callerSignal.reason);
  } else if (callerSignal) {
    callerSignal.addEventListener('abort', forwardCallerAbort, { once: true });
  }
  timeoutController.signal.addEventListener('abort', forwardTimeoutAbort, { once: true });

  return {
    signal: mergedController.signal,
    isTimedOut: () => timedOut,
    cleanup: () => {
      if (timerId !== null) {
        clearTimeout(timerId);
        timerId = null;
      }
      callerSignal?.removeEventListener('abort', forwardCallerAbort);
      timeoutController.signal.removeEventListener('abort', forwardTimeoutAbort);
    },
  };
}
