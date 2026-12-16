import { useCallback, useEffect, useRef, useState } from 'react';
import { useMutation, useQueryClient } from '@tanstack/react-query';
import type {
  ControlPlaybackRequest,
  PlaybackStateResponse,
  PlaybackWindowResponse,
  SimulatorControlAction,
} from '@/types/api';
import { ApiClientError } from '@/lib/api';
import { useAuth } from '@/lib/auth';
import { queryKeys } from '@/lib/query';
import {
  DEFAULT_PLAYBACK_SPEED,
  DEFAULT_WINDOW_SECONDS,
  isPlaybackSlotGoneError,
  MAX_WINDOW_AUDIO_FRAMES,
  MAX_WINDOW_CSV_ROWS,
  PLAYBACK_POLL_INTERVAL_MS,
} from '@/lib/simulator';

interface ActiveSlotRef {
  sessionId: string;
  playbackId: string;
}

interface ScopedApiError {
  sessionId: string;
  error: ApiClientError;
}

export interface ModalityVisibility {
  audio: boolean;
  spo2: boolean;
}

export interface UseSimulatorPlaybackResult {
  playbackState: PlaybackStateResponse | null;
  windowData: PlaybackWindowResponse | null;
  windowDurationS: number;
  modalitySelection: ModalityVisibility;
  autoPollHalted: boolean;
  slotGoneError: ApiClientError | null;
  initError: ApiClientError | null;
  controlError: ApiClientError | null;
  windowError: ApiClientError | null;
  lastAction: SimulatorControlAction | null;
  isInitializing: boolean;
  isControlling: boolean;
  isReadingWindow: boolean;
  isRefreshingState: boolean;
  isReleasing: boolean;
  initializeSlot: (speed?: number) => Promise<PlaybackStateResponse | null>;
  sendControl: (request: ControlPlaybackRequest) => Promise<PlaybackStateResponse | null>;
  refreshState: () => Promise<PlaybackStateResponse | null>;
  readWindow: (overrideStartS?: number | null) => Promise<PlaybackWindowResponse | null>;
  releaseSlot: () => Promise<void>;
  setWindowDurationS: (nextWindowS: number) => void;
  setModalitySelection: (next: ModalityVisibility) => void;
  resumeAutoPoll: () => void;
  clearControlError: () => void;
}

export function useSimulatorPlayback(
  selectedSessionId: string | null,
): UseSimulatorPlaybackResult {
  const { apiClient, status: authStatus } = useAuth();
  const queryClient = useQueryClient();

  const [rawPlaybackState, setRawPlaybackState] = useState<PlaybackStateResponse | null>(null);
  const [rawWindowData, setRawWindowData] = useState<PlaybackWindowResponse | null>(null);
  const [windowDurationS, setWindowDurationSState] = useState<number>(DEFAULT_WINDOW_SECONDS);
  const [modalitySelection, setModalitySelectionState] = useState<ModalityVisibility>({
    audio: true,
    spo2: true,
  });
  const [autoPollHalted, setAutoPollHalted] = useState(false);
  const [rawSlotGoneError, setRawSlotGoneError] = useState<ScopedApiError | null>(null);
  const [rawInitError, setRawInitError] = useState<ScopedApiError | null>(null);
  const [rawControlError, setRawControlError] = useState<ScopedApiError | null>(null);
  const [rawWindowError, setRawWindowError] = useState<ScopedApiError | null>(null);
  const [lastAction, setLastAction] = useState<SimulatorControlAction | null>(null);
  const [isReadingWindow, setIsReadingWindow] = useState(false);
  const [isRefreshingState, setIsRefreshingState] = useState(false);
  const [pollRestartNonce, setPollRestartNonce] = useState(0);

  const commandEpochRef = useRef(0);
  const windowSeqRef = useRef(0);
  const pollTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const windowAbortRef = useRef<AbortController | null>(null);
  const stateAbortRef = useRef<AbortController | null>(null);
  const initAbortRef = useRef<AbortController | null>(null);
  const isWindowBusyRef = useRef(false);

  const activeSlotRef = useRef<ActiveSlotRef | null>(null);
  const latestStateRef = useRef<PlaybackStateResponse | null>(null);
  const releasedIdsRef = useRef<Set<string>>(new Set());
  const authValidRef = useRef(authStatus === 'authenticated');
  const autoPollHaltedRef = useRef(autoPollHalted);
  const windowDurationRef = useRef(windowDurationS);
  const modalityRef = useRef(modalitySelection);

  useEffect(() => {
    authValidRef.current = authStatus === 'authenticated';
  }, [authStatus]);

  useEffect(() => {
    autoPollHaltedRef.current = autoPollHalted;
  }, [autoPollHalted]);

  useEffect(() => {
    windowDurationRef.current = windowDurationS;
  }, [windowDurationS]);

  useEffect(() => {
    modalityRef.current = modalitySelection;
  }, [modalitySelection]);

  const isAuthActive = authStatus === 'authenticated';
  const playbackState =
    isAuthActive && rawPlaybackState !== null && rawPlaybackState.sessionId === selectedSessionId
      ? rawPlaybackState
      : null;
  const windowData =
    isAuthActive && rawWindowData !== null && rawWindowData.sessionId === selectedSessionId
      ? rawWindowData
      : null;

  const pickScopedError = (entry: ScopedApiError | null): ApiClientError | null =>
    isAuthActive && entry !== null && entry.sessionId === selectedSessionId ? entry.error : null;

  const slotGoneError = pickScopedError(rawSlotGoneError);
  const initError = pickScopedError(rawInitError);
  const controlError = pickScopedError(rawControlError);
  const windowError = pickScopedError(rawWindowError);

  const clearPollTimer = useCallback(() => {
    if (pollTimerRef.current !== null) {
      clearTimeout(pollTimerRef.current);
      pollTimerRef.current = null;
    }
  }, []);

  const abortInFlightSideEffects = useCallback(() => {
    clearPollTimer();
    windowAbortRef.current?.abort();
    windowAbortRef.current = null;
    stateAbortRef.current?.abort();
    stateAbortRef.current = null;
    isWindowBusyRef.current = false;
  }, [clearPollTimer]);

  const clearLocalSlotState = useCallback(
    (preserveSlotGoneError: ScopedApiError | null = null) => {
      activeSlotRef.current = null;
      latestStateRef.current = null;
      setRawPlaybackState(null);
      setRawWindowData(null);
      setAutoPollHalted(false);
      setRawSlotGoneError(preserveSlotGoneError);
      setRawControlError(null);
      setRawWindowError(null);
      setLastAction(null);
      setIsReadingWindow(false);
      setIsRefreshingState(false);
      void queryClient.cancelQueries({ queryKey: queryKeys.simulator.all });
      queryClient.removeQueries({ queryKey: queryKeys.simulator.all });
    },
    [queryClient],
  );

  const handleSlotGone = useCallback(
    (sessionId: string, error: ApiClientError) => {
      commandEpochRef.current += 1;
      const slot = activeSlotRef.current;
      if (slot) {
        releasedIdsRef.current.add(slot.playbackId);
      }
      abortInFlightSideEffects();
      clearLocalSlotState({ sessionId, error });
    },
    [abortInFlightSideEffects, clearLocalSlotState],
  );

  const commitPlaybackState = useCallback(
    (next: PlaybackStateResponse) => {
      latestStateRef.current = next;
      activeSlotRef.current = { sessionId: next.sessionId, playbackId: next.playbackId };
      setRawPlaybackState(next);
      queryClient.setQueryData(
        queryKeys.simulator.playbackState(next.sessionId, next.playbackId),
        next,
      );
    },
    [queryClient],
  );

  const computeEffectiveModalities = useCallback((state: PlaybackStateResponse) => {
    const pref = modalityRef.current;
    let includeAudio = state.hasAudio && pref.audio;
    let includeSpo2 = state.hasSpo2 && pref.spo2;
    if (!includeAudio && !includeSpo2) {
      includeAudio = state.hasAudio;
      includeSpo2 = state.hasSpo2;
    }
    return { includeAudio, includeSpo2 };
  }, []);

  const executeWindowRead = useCallback(
    async (
      targetState: PlaybackStateResponse,
      expectedEpoch: number,
      overrideStartS?: number | null,
      windowSOverride?: number,
    ): Promise<PlaybackWindowResponse | null> => {
      if (!authValidRef.current || expectedEpoch !== commandEpochRef.current) {
        return null;
      }

      windowAbortRef.current?.abort();
      const controller = new AbortController();
      windowAbortRef.current = controller;
      const mySeq = ++windowSeqRef.current;
      isWindowBusyRef.current = true;
      setIsReadingWindow(true);
      setRawWindowError(null);

      const { includeAudio, includeSpo2 } = computeEffectiveModalities(targetState);
      if (!includeAudio && !includeSpo2) {
        isWindowBusyRef.current = false;
        setIsReadingWindow(false);
        return null;
      }

      try {
        const response = await apiClient.readSimulatorPlaybackWindow(
          targetState.sessionId,
          targetState.playbackId,
          {
            windowS: windowSOverride ?? windowDurationRef.current,
            startS: overrideStartS ?? null,
            includeAudio,
            includeSpo2,
            maxFrames: MAX_WINDOW_AUDIO_FRAMES,
            maxRows: MAX_WINDOW_CSV_ROWS,
          },
          controller.signal,
        );

        if (
          expectedEpoch !== commandEpochRef.current ||
          mySeq !== windowSeqRef.current ||
          !authValidRef.current
        ) {
          return null;
        }

        setRawWindowData(response);
        setRawWindowError(null);

        const prev = latestStateRef.current;
        if (prev && prev.playbackId === response.playbackId) {
          commitPlaybackState({
            ...prev,
            positionS: response.positionS,
            state: response.state,
          });
        }

        return response;
      } catch (err) {
        if (err instanceof ApiClientError && err.kind === 'aborted') {
          return null;
        }
        if (
          expectedEpoch !== commandEpochRef.current ||
          mySeq !== windowSeqRef.current ||
          !authValidRef.current
        ) {
          return null;
        }
        if (isPlaybackSlotGoneError(err) && err instanceof ApiClientError) {
          handleSlotGone(targetState.sessionId, err);
          return null;
        }
        const normalized =
          err instanceof ApiClientError
            ? err
            : new ApiClientError({
                kind: 'network',
                status: null,
                code: 'WINDOW_READ_FAILED',
                title: 'Signal Window Read Failed',
                message: 'Unable to read simulator window slices from the gateway.',
                retryable: false,
              });
        setRawWindowError({ sessionId: targetState.sessionId, error: normalized });
        if (latestStateRef.current?.state === 'PLAYING') {
          autoPollHaltedRef.current = true;
          setAutoPollHalted(true);
        }
        return null;
      } finally {
        if (windowAbortRef.current === controller) {
          windowAbortRef.current = null;
        }
        if (mySeq === windowSeqRef.current) {
          isWindowBusyRef.current = false;
          setIsReadingWindow(false);
        }
      }
    },
    [apiClient, commitPlaybackState, computeEffectiveModalities, handleSlotGone],
  );

  // Sequential non-overlapping polling scheduler while PLAYING.
  useEffect(() => {
    clearPollTimer();
    if (
      authStatus !== 'authenticated' ||
      playbackState === null ||
      playbackState.state !== 'PLAYING' ||
      autoPollHalted
    ) {
      return undefined;
    }

    let cancelled = false;
    const pollEpoch = commandEpochRef.current;

    const scheduleNext = () => {
      if (cancelled || pollEpoch !== commandEpochRef.current || autoPollHaltedRef.current) {
        return;
      }
      pollTimerRef.current = setTimeout(() => {
        pollTimerRef.current = null;
        if (cancelled || pollEpoch !== commandEpochRef.current || autoPollHaltedRef.current) {
          return;
        }
        const current = latestStateRef.current;
        if (!current || current.state !== 'PLAYING') {
          return;
        }
        if (isWindowBusyRef.current) {
          scheduleNext();
          return;
        }
        void executeWindowRead(current, pollEpoch).then((win) => {
          if (cancelled || pollEpoch !== commandEpochRef.current) {
            return;
          }
          if (win && win.state === 'PLAYING' && !autoPollHaltedRef.current) {
            scheduleNext();
          }
        });
      }, PLAYBACK_POLL_INTERVAL_MS);
    };

    scheduleNext();

    return () => {
      cancelled = true;
      clearPollTimer();
    };
  }, [authStatus, autoPollHalted, clearPollTimer, executeWindowRead, playbackState, pollRestartNonce]);

  const releaseSlotSilently = useCallback(
    (slot: ActiveSlotRef | null) => {
      if (!slot || !authValidRef.current || !apiClient.hasActiveSessionToken()) {
        return;
      }
      if (releasedIdsRef.current.has(slot.playbackId)) {
        return;
      }
      releasedIdsRef.current.add(slot.playbackId);
      void apiClient.deleteSimulatorPlayback(slot.sessionId, slot.playbackId).catch(() => {});
    },
    [apiClient],
  );

  // Side-effect cleanup on auth exit without calling setState in the effect body.
  useEffect(() => {
    if (authStatus !== 'authenticated') {
      commandEpochRef.current += 1;
      initAbortRef.current?.abort();
      initAbortRef.current = null;
      abortInFlightSideEffects();
      activeSlotRef.current = null;
      latestStateRef.current = null;
      void queryClient.cancelQueries({ queryKey: queryKeys.simulator.all });
      queryClient.removeQueries({ queryKey: queryKeys.simulator.all });
    }
  }, [abortInFlightSideEffects, authStatus, queryClient]);

  // Cleanup active backend slot and aborts when selectedSessionId changes or component unmounts.
  useEffect(() => {
    return () => {
      commandEpochRef.current += 1;
      initAbortRef.current?.abort();
      initAbortRef.current = null;
      abortInFlightSideEffects();
      const prevSlot = activeSlotRef.current;
      activeSlotRef.current = null;
      latestStateRef.current = null;
      releaseSlotSilently(prevSlot);
      void queryClient.cancelQueries({ queryKey: queryKeys.simulator.all });
      queryClient.removeQueries({ queryKey: queryKeys.simulator.all });
    };
  }, [abortInFlightSideEffects, queryClient, releaseSlotSilently, selectedSessionId]);

  const initMutation = useMutation({
    retry: false,
    scope: { id: 'simulator-init' },
    mutationFn: async (vars: {
      sessionId: string;
      speed?: number;
      signal: AbortSignal;
    }): Promise<PlaybackStateResponse> => {
      return apiClient.initSimulatorPlayback(
        vars.sessionId,
        { speed: vars.speed ?? DEFAULT_PLAYBACK_SPEED },
        vars.signal,
      );
    },
  });

  const controlMutation = useMutation({
    retry: false,
    scope: { id: 'simulator-control' },
    mutationFn: async (vars: {
      sessionId: string;
      playbackId: string;
      payload: ControlPlaybackRequest;
    }): Promise<PlaybackStateResponse> => {
      return apiClient.controlSimulatorPlayback(vars.sessionId, vars.playbackId, vars.payload);
    },
  });

  const deleteMutation = useMutation({
    retry: false,
    scope: { id: 'simulator-delete' },
    mutationFn: async (vars: ActiveSlotRef): Promise<void> => {
      return apiClient.deleteSimulatorPlayback(vars.sessionId, vars.playbackId);
    },
  });

  const initializeSlot = useCallback(
    async (speed?: number): Promise<PlaybackStateResponse | null> => {
      if (!selectedSessionId || !authValidRef.current) {
        return null;
      }

      const prevSlot = activeSlotRef.current;
      commandEpochRef.current += 1;
      const myEpoch = commandEpochRef.current;
      abortInFlightSideEffects();
      if (prevSlot) {
        activeSlotRef.current = null;
        releaseSlotSilently(prevSlot);
      }
      clearLocalSlotState(null);
      setRawInitError(null);

      initAbortRef.current?.abort();
      const controller = new AbortController();
      initAbortRef.current = controller;

      try {
        const created = await initMutation.mutateAsync({
          sessionId: selectedSessionId,
          speed,
          signal: controller.signal,
        });

        if (myEpoch !== commandEpochRef.current || !authValidRef.current) {
          releaseSlotSilently({ sessionId: created.sessionId, playbackId: created.playbackId });
          return null;
        }

        const initialModalities = {
          audio: created.hasAudio,
          spo2: created.hasSpo2,
        };
        modalityRef.current = initialModalities;
        setModalitySelectionState(initialModalities);
        commitPlaybackState(created);
        void executeWindowRead(created, myEpoch, 0);
        return created;
      } catch (err) {
        if (err instanceof ApiClientError && err.kind === 'aborted') {
          return null;
        }
        if (myEpoch !== commandEpochRef.current) {
          return null;
        }
        if (err instanceof ApiClientError) {
          setRawInitError({ sessionId: selectedSessionId, error: err });
        }
        return null;
      } finally {
        if (initAbortRef.current === controller) {
          initAbortRef.current = null;
        }
      }
    },
    [
      abortInFlightSideEffects,
      clearLocalSlotState,
      commitPlaybackState,
      executeWindowRead,
      initMutation,
      releaseSlotSilently,
      selectedSessionId,
    ],
  );

  const sendControl = useCallback(
    async (payload: ControlPlaybackRequest): Promise<PlaybackStateResponse | null> => {
      const slot = activeSlotRef.current;
      if (!slot || !authValidRef.current) {
        return null;
      }

      commandEpochRef.current += 1;
      const myEpoch = commandEpochRef.current;
      abortInFlightSideEffects();
      isWindowBusyRef.current = false;
      autoPollHaltedRef.current = false;
      setIsReadingWindow(false);
      setIsRefreshingState(false);
      setAutoPollHalted(false);
      setRawControlError(null);
      setLastAction(payload.action);

      try {
        const updated = await controlMutation.mutateAsync({
          sessionId: slot.sessionId,
          playbackId: slot.playbackId,
          payload,
        });

        if (myEpoch !== commandEpochRef.current || !authValidRef.current) {
          return null;
        }

        commitPlaybackState(updated);
        if (
          payload.action === 'play' ||
          payload.action === 'resume' ||
          payload.action === 'seek' ||
          payload.action === 'stop' ||
          payload.action === 'pause'
        ) {
          void executeWindowRead(updated, myEpoch);
        }
        return updated;
      } catch (err) {
        if (myEpoch !== commandEpochRef.current || !authValidRef.current) {
          return null;
        }
        if (isPlaybackSlotGoneError(err) && err instanceof ApiClientError) {
          handleSlotGone(slot.sessionId, err);
          return null;
        }
        if (err instanceof ApiClientError) {
          setRawControlError({ sessionId: slot.sessionId, error: err });
        }
        if (latestStateRef.current?.state === 'PLAYING' && !autoPollHaltedRef.current) {
          setPollRestartNonce((n) => n + 1);
        }
        return null;
      }
    },
    [
      abortInFlightSideEffects,
      commitPlaybackState,
      controlMutation,
      executeWindowRead,
      handleSlotGone,
    ],
  );

  const refreshState = useCallback(async (): Promise<PlaybackStateResponse | null> => {
    const slot = activeSlotRef.current;
    if (!slot || !authValidRef.current) {
      return null;
    }

    const myEpoch = commandEpochRef.current;
    stateAbortRef.current?.abort();
    const controller = new AbortController();
    stateAbortRef.current = controller;
    setIsRefreshingState(true);
    setRawControlError(null);

    try {
      const fresh = await apiClient.getSimulatorPlaybackState(
        slot.sessionId,
        slot.playbackId,
        controller.signal,
      );
      if (myEpoch !== commandEpochRef.current || !authValidRef.current) {
        return null;
      }
      commitPlaybackState(fresh);
      return fresh;
    } catch (err) {
      if (err instanceof ApiClientError && err.kind === 'aborted') {
        return null;
      }
      if (myEpoch !== commandEpochRef.current || !authValidRef.current) {
        return null;
      }
      if (isPlaybackSlotGoneError(err) && err instanceof ApiClientError) {
        handleSlotGone(slot.sessionId, err);
        return null;
      }
      if (err instanceof ApiClientError) {
        setRawControlError({ sessionId: slot.sessionId, error: err });
      }
      return null;
    } finally {
      if (stateAbortRef.current === controller) {
        stateAbortRef.current = null;
      }
      setIsRefreshingState(false);
    }
  }, [apiClient, commitPlaybackState, handleSlotGone]);

  const readWindow = useCallback(
    async (overrideStartS?: number | null): Promise<PlaybackWindowResponse | null> => {
      const current = latestStateRef.current;
      if (!current) {
        return null;
      }
      return executeWindowRead(current, commandEpochRef.current, overrideStartS);
    },
    [executeWindowRead],
  );

  const releaseSlot = useCallback(async (): Promise<void> => {
    const slot = activeSlotRef.current;
    commandEpochRef.current += 1;
    abortInFlightSideEffects();
    setRawControlError(null);
    if (!slot || !authValidRef.current || releasedIdsRef.current.has(slot.playbackId)) {
      clearLocalSlotState(null);
      return;
    }
    try {
      await deleteMutation.mutateAsync(slot);
      releasedIdsRef.current.add(slot.playbackId);
      clearLocalSlotState(null);
    } catch (err) {
      if (isPlaybackSlotGoneError(err)) {
        releasedIdsRef.current.add(slot.playbackId);
        clearLocalSlotState(null);
        return;
      }
      if (err instanceof ApiClientError) {
        setRawControlError({ sessionId: slot.sessionId, error: err });
      }
      if (latestStateRef.current?.state === 'PLAYING' && !autoPollHaltedRef.current) {
        setPollRestartNonce((n) => n + 1);
      }
    }
  }, [abortInFlightSideEffects, clearLocalSlotState, deleteMutation]);

  const setWindowDurationS = useCallback(
    (nextWindowS: number) => {
      windowDurationRef.current = nextWindowS;
      setWindowDurationSState(nextWindowS);
      const current = latestStateRef.current;
      if (current) {
        void executeWindowRead(current, commandEpochRef.current, undefined, nextWindowS);
      }
    },
    [executeWindowRead],
  );

  const setModalitySelection = useCallback(
    (next: ModalityVisibility) => {
      const current = latestStateRef.current;
      const sanitized = current
        ? {
            audio: current.hasAudio && next.audio,
            spo2: current.hasSpo2 && next.spo2,
          }
        : next;
      if (current && !sanitized.audio && !sanitized.spo2) {
        return;
      }
      modalityRef.current = sanitized;
      setModalitySelectionState(sanitized);
      if (current) {
        void executeWindowRead(current, commandEpochRef.current);
      }
    },
    [executeWindowRead],
  );

  const resumeAutoPoll = useCallback(() => {
    autoPollHaltedRef.current = false;
    setAutoPollHalted(false);
    setRawWindowError(null);
    const current = latestStateRef.current;
    if (current) {
      void executeWindowRead(current, commandEpochRef.current);
    }
  }, [executeWindowRead]);

  const clearControlError = useCallback(() => {
    setRawControlError(null);
  }, []);

  return {
    playbackState,
    windowData,
    windowDurationS,
    modalitySelection,
    autoPollHalted,
    slotGoneError,
    initError,
    controlError,
    windowError,
    lastAction,
    isInitializing: initMutation.isPending,
    isControlling: controlMutation.isPending,
    isReadingWindow,
    isRefreshingState,
    isReleasing: deleteMutation.isPending,
    initializeSlot,
    sendControl,
    refreshState,
    readWindow,
    releaseSlot,
    setWindowDurationS,
    setModalitySelection,
    resumeAutoPoll,
    clearControlError,
  };
}
