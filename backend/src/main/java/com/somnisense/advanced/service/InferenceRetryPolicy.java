package com.somnisense.advanced.service;

import com.somnisense.advanced.web.ApiExceptions;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongUnaryOperator;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;

/** Pure policy for classifying run failures and calculating bounded retry eligibility. */
public final class InferenceRetryPolicy {

    public static final int MAX_TOTAL_ATTEMPTS = 3;
    public static final Duration BASE_BACKOFF = Duration.ofSeconds(2);
    public static final Duration MAX_BACKOFF = Duration.ofSeconds(30);

    public enum FailureClass {
        TRANSIENT,
        PERMANENT,
        AMBIGUOUS
    }

    /** Describes what the orchestration layer knows about dispatch when the failure occurred. */
    public enum ExecutionPhase {
        BEFORE_DISPATCH,
        REQUEST_SENT,
        RESPONSE_RECEIVED,
        OWNERSHIP_UNCERTAIN
    }

    public record Decision(
            FailureClass failureClass,
            boolean retryEligible,
            int attemptsCompleted,
            int maxTotalAttempts,
            Duration delay,
            Instant notBefore
    ) {
    }

    private static final Set<String> PERMANENT_UPSTREAM_CODES = Set.of(
            "INFERENCE_AUTH_FAILED",
            "INFERENCE_TOKEN_UNCONFIGURED",
            "UPSTREAM_RESPONSE_MISMATCH",
            "STALE_GPU_LEASE_GENERATION",
            "INVALID_GPU_LEASE_HEADER",
            "RUNTIME_BUNDLE_INACTIVE"
    );

    private final Clock clock;
    /** Returns an integer in [0, exclusiveUpperBound). */
    private final LongUnaryOperator randomLongBelow;

    public InferenceRetryPolicy() {
        this(Clock.systemUTC(), bound -> ThreadLocalRandom.current().nextLong(bound));
    }

    public InferenceRetryPolicy(Clock clock, LongUnaryOperator randomLongBelow) {
        if (clock == null || randomLongBelow == null) {
            throw new IllegalArgumentException("clock and random source are required");
        }
        this.clock = clock;
        this.randomLongBelow = randomLongBelow;
    }

    public static int validateMaxTotalAttempts(int maxTotalAttempts) {
        if (maxTotalAttempts < 1 || maxTotalAttempts > MAX_TOTAL_ATTEMPTS) {
            throw new IllegalArgumentException("maxTotalAttempts must be between 1 and " + MAX_TOTAL_ATTEMPTS);
        }
        return maxTotalAttempts;
    }

    /**
     * Classifies conservatively. Unknown failures and errors without a verified pre-execution
     * guarantee remain ambiguous; nested causes cannot turn an ambiguous outcome into a retry.
     */
    public FailureClass classify(Throwable failure, ExecutionPhase phase) {
        if (failure == null || phase == null) {
            return FailureClass.AMBIGUOUS;
        }

        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        boolean sawTransient = false;
        boolean sawAmbiguous = phase == ExecutionPhase.OWNERSHIP_UNCERTAIN;
        Throwable current = failure;
        while (current != null && seen.add(current)) {
            FailureClass one = classifyOne(current, phase);
            if (one == FailureClass.PERMANENT) {
                return FailureClass.PERMANENT;
            }
            if (one == FailureClass.AMBIGUOUS) {
                sawAmbiguous = true;
            } else if (one == FailureClass.TRANSIENT) {
                sawTransient = true;
            }
            current = current.getCause();
        }

        if (sawAmbiguous) {
            return FailureClass.AMBIGUOUS;
        }
        return sawTransient ? FailureClass.TRANSIENT : FailureClass.AMBIGUOUS;
    }

    private FailureClass classifyOne(Throwable failure, ExecutionPhase phase) {
        if (failure instanceof DurableInferenceQueueService.StaleWorkerLeaseException
                || failure instanceof GpuResourceLeaseService.StaleGpuLeaseException
                || failure instanceof ApiExceptions.ChecksumMismatchException
                || failure instanceof ApiExceptions.InvalidStreamException
                || failure instanceof ApiExceptions.InvalidRequestException
                || failure instanceof ApiExceptions.ResourceNotFoundException
                || failure instanceof IllegalArgumentException
                || failure instanceof SecurityException) {
            return FailureClass.PERMANENT;
        }

        if (failure instanceof FastApiInferenceClient.InferenceConnectException) {
            return FailureClass.TRANSIENT;
        }
        if (failure instanceof FastApiInferenceClient.InferenceReadTimeoutException) {
            return FailureClass.AMBIGUOUS;
        }

        if (failure instanceof ApiExceptions.ApiProblemException problem) {
            String code = problem.getErrorCode() == null ? "" : problem.getErrorCode().trim().toUpperCase();
            if (PERMANENT_UPSTREAM_CODES.contains(code)
                    || problem.getStatus() == HttpStatus.BAD_REQUEST
                    || problem.getStatus() == HttpStatus.UNAUTHORIZED
                    || problem.getStatus() == HttpStatus.FORBIDDEN
                    || problem.getStatus() == HttpStatus.NOT_FOUND
                    || problem.getStatus() == HttpStatus.CONFLICT
                    || problem.getStatus() == HttpStatus.CONTENT_TOO_LARGE
                    || problem.getStatus() == HttpStatus.UNPROCESSABLE_ENTITY
                    || problem.getStatus() == HttpStatus.NOT_IMPLEMENTED) {
                return FailureClass.PERMANENT;
            }
            if (problem.getStatus() == HttpStatus.SERVICE_UNAVAILABLE) {
                if (code.equals("GPU_LEASE_BUSY") && phase == ExecutionPhase.BEFORE_DISPATCH) {
                    return FailureClass.TRANSIENT;
                }
                if ((code.equals("CUDA_INFERENCE_BUSY") || code.equals("AUDIO_CONCURRENCY_BUDGET_EXHAUSTED"))
                        && (phase == ExecutionPhase.REQUEST_SENT || phase == ExecutionPhase.RESPONSE_RECEIVED)) {
                    return FailureClass.TRANSIENT;
                }
            }
            return FailureClass.AMBIGUOUS;
        }

        // Read timeouts and database/transport errors may occur after work has started or committed.
        if (failure instanceof DataAccessException
                || failure instanceof org.springframework.web.client.ResourceAccessException
                || failure instanceof java.net.SocketTimeoutException
                || failure instanceof java.util.concurrent.TimeoutException) {
            return FailureClass.AMBIGUOUS;
        }

        // Generic wrappers are neutral so a known, safely classifiable cause can be recognized.
        return null;
    }

    public boolean isRetryEligible(
            FailureClass failureClass,
            int attemptsCompleted,
            int maxTotalAttempts
    ) {
        if (failureClass != FailureClass.TRANSIENT
                || attemptsCompleted < 1
                || maxTotalAttempts < 1
                || maxTotalAttempts > MAX_TOTAL_ATTEMPTS
                || attemptsCompleted >= maxTotalAttempts) {
            return false;
        }
        return true;
    }

    /**
     * Full jitter for a 1-based retry ordinal: U[0, min(cap, base * 2^(ordinal-1))).
     * The cap check occurs before doubling, so even a very large ordinal cannot overflow.
     */
    public Duration fullJitterDelay(int retryOrdinal) {
        if (retryOrdinal < 1) {
            throw new IllegalArgumentException("retryOrdinal must be >= 1");
        }
        long capNanos = MAX_BACKOFF.toNanos();
        long upperNanos = BASE_BACKOFF.toNanos();
        for (int i = 1; i < retryOrdinal && upperNanos < capNanos; i++) {
            upperNanos = upperNanos > capNanos / 2 ? capNanos : Math.min(capNanos, upperNanos * 2);
        }
        long selectedNanos = randomLongBelow.applyAsLong(upperNanos);
        if (selectedNanos < 0 || selectedNanos >= upperNanos) {
            throw new IllegalStateException("random source returned a value outside its requested bound");
        }
        return Duration.ofNanos(selectedNanos);
    }

    public Decision evaluate(Throwable failure, ExecutionPhase phase, int attemptsCompleted, int maxTotalAttempts) {
        FailureClass failureClass = classify(failure, phase);
        boolean eligible = isRetryEligible(failureClass, attemptsCompleted, maxTotalAttempts);
        if (!eligible) {
            return new Decision(failureClass, false, attemptsCompleted, maxTotalAttempts, Duration.ZERO, null);
        }

        Duration delay = fullJitterDelay(attemptsCompleted);
        Instant notBefore;
        try {
            notBefore = clock.instant().plus(delay);
        } catch (DateTimeException | ArithmeticException ex) {
            notBefore = Instant.MAX;
        }
        return new Decision(failureClass, true, attemptsCompleted, maxTotalAttempts, delay, notBefore);
    }
}
