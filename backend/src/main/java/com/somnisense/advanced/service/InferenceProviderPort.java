package com.somnisense.advanced.service;

import com.somnisense.advanced.web.ApiExceptions;
import java.util.UUID;
import org.springframework.stereotype.Component;

public interface InferenceProviderPort {

    void dispatchRunForSession(UUID sessionId);

    class DeferredM1BInferenceProvider implements InferenceProviderPort {
        @Override
        public void dispatchRunForSession(UUID sessionId) {
            throw new ApiExceptions.InferenceNotReadyException(
                    "FastAPI runtime inference execution is deferred to M1-B (runtime bundle parity pending ADR-001 Decision E)."
            );
        }
    }
}
