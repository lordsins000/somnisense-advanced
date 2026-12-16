import { useCallback, useEffect, useState } from 'react';
import { useMutation, useQueryClient } from '@tanstack/react-query';
import type { StreamAssetResponse, StreamKind } from '@/types/api';
import type { UploadProgressEvent } from '@/lib/api';
import { useAuth } from '@/lib/auth';
import { queryKeys } from '@/lib/query';

export interface UploadStreamVariables {
  sessionId: string;
  streamKind: StreamKind;
  file: File;
}

interface UploadFlightHandle {
  nextController: () => AbortController;
  clear: (target?: AbortController) => void;
  abortActive: () => void;
}

function createUploadFlightHandle(): UploadFlightHandle {
  let active: AbortController | null = null;
  return {
    nextController(): AbortController {
      active?.abort();
      active = new AbortController();
      return active;
    },
    clear(target?: AbortController): void {
      if (!target || active === target) {
        active = null;
      }
    },
    abortActive(): void {
      active?.abort();
      active = null;
    },
  };
}

export function useUploadStreamMutation() {
  const { apiClient, status } = useAuth();
  const queryClient = useQueryClient();
  const [flight] = useState(createUploadFlightHandle);
  const [progress, setProgress] = useState<UploadProgressEvent | null>(null);

  useEffect(() => {
    if (status !== 'authenticated') {
      flight.abortActive();
    }
  }, [flight, status]);

  useEffect(() => {
    return () => {
      flight.abortActive();
    };
  }, [flight]);

  const mutation = useMutation<StreamAssetResponse, Error, UploadStreamVariables>({
    retry: false,
    mutationFn: async ({ sessionId, streamKind, file }) => {
      const controller = flight.nextController();
      setProgress({ loaded: 0, total: file.size, percent: 0, lengthComputable: true });
      try {
        return await apiClient.uploadSessionStream(sessionId, streamKind, file, {
          signal: controller.signal,
          onProgress: (ev) => setProgress(ev),
        });
      } finally {
        flight.clear(controller);
      }
    },
    onSuccess: () => queryClient.invalidateQueries({ queryKey: queryKeys.sessions.all }),
  });

  const cancelUpload = useCallback(() => {
    flight.abortActive();
  }, [flight]);

  const resetUploadState = useCallback(() => {
    setProgress(null);
    mutation.reset();
  }, [mutation]);

  return {
    ...mutation,
    progress,
    cancelUpload,
    resetUploadState,
  };
}
