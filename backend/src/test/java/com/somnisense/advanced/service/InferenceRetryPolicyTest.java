package com.somnisense.advanced.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.somnisense.advanced.service.InferenceRetryPolicy.ExecutionPhase;
import com.somnisense.advanced.service.InferenceRetryPolicy.FailureClass;
import com.somnisense.advanced.web.ApiExceptions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.ResourceAccessException;

class InferenceRetryPolicyTest {

    private static final Instant NOW = Instant.parse("2026-12-13T12:00:00Z");
    private final InferenceRetryPolicy policy = new InferenceRetryPolicy(
            Clock.fixed(NOW, ZoneOffset.UTC),
            bound -> 0L
    );

    @ParameterizedTest(name = "{0} is {2}")
    @MethodSource("failureCases")
    void classifiesFailuresByVerifiedFailureAndExecutionPhase(
            String label,
            Throwable failure,
            FailureClass expected,
            ExecutionPhase phase
    ) {
        assertThat(policy.classify(failure, phase)).as(label).isEqualTo(expected);
    }

    static Stream<Arguments> failureCases() {
        return Stream.of(
                Arguments.of("pure connection failure", new FastApiInferenceClient.InferenceConnectException("connect"), FailureClass.TRANSIENT, ExecutionPhase.REQUEST_SENT),
                Arguments.of("GPU lease busy before dispatch", upstream(HttpStatus.SERVICE_UNAVAILABLE, "GPU_LEASE_BUSY"), FailureClass.TRANSIENT, ExecutionPhase.BEFORE_DISPATCH),
                Arguments.of("CUDA slot busy response", upstream(HttpStatus.SERVICE_UNAVAILABLE, "CUDA_INFERENCE_BUSY"), FailureClass.TRANSIENT, ExecutionPhase.REQUEST_SENT),
                Arguments.of("audio admission exhausted response", upstream(HttpStatus.SERVICE_UNAVAILABLE, "AUDIO_CONCURRENCY_BUDGET_EXHAUSTED"), FailureClass.TRANSIENT, ExecutionPhase.RESPONSE_RECEIVED),
                Arguments.of("invalid stream", new ApiExceptions.InvalidStreamException("invalid"), FailureClass.PERMANENT, ExecutionPhase.RESPONSE_RECEIVED),
                Arguments.of("invalid request", new ApiExceptions.InvalidRequestException("BAD_INPUT", "invalid"), FailureClass.PERMANENT, ExecutionPhase.RESPONSE_RECEIVED),
                Arguments.of("invalid argument", new IllegalArgumentException("invalid"), FailureClass.PERMANENT, ExecutionPhase.BEFORE_DISPATCH),
                Arguments.of("missing input resource", new ApiExceptions.ResourceNotFoundException("INPUT_NOT_FOUND", "missing"), FailureClass.PERMANENT, ExecutionPhase.RESPONSE_RECEIVED),
                Arguments.of("checksum violation", new ApiExceptions.ChecksumMismatchException("mismatch"), FailureClass.PERMANENT, ExecutionPhase.RESPONSE_RECEIVED),
                Arguments.of("authorization failure", upstream(HttpStatus.BAD_GATEWAY, "INFERENCE_AUTH_FAILED"), FailureClass.PERMANENT, ExecutionPhase.RESPONSE_RECEIVED),
                Arguments.of("unconfigured inference token", upstream(HttpStatus.SERVICE_UNAVAILABLE, "INFERENCE_TOKEN_UNCONFIGURED"), FailureClass.PERMANENT, ExecutionPhase.BEFORE_DISPATCH),
                Arguments.of("incompatible upstream response", upstream(HttpStatus.BAD_GATEWAY, "UPSTREAM_RESPONSE_MISMATCH"), FailureClass.PERMANENT, ExecutionPhase.RESPONSE_RECEIVED),
                Arguments.of("stale worker fence", new DurableInferenceQueueService.StaleWorkerLeaseException("stale"), FailureClass.PERMANENT, ExecutionPhase.OWNERSHIP_UNCERTAIN),
                Arguments.of("stale GPU lease", new GpuResourceLeaseService.StaleGpuLeaseException("stale"), FailureClass.PERMANENT, ExecutionPhase.RESPONSE_RECEIVED),
                Arguments.of("stale GPU fence", upstream(HttpStatus.CONFLICT, "STALE_GPU_LEASE_GENERATION"), FailureClass.PERMANENT, ExecutionPhase.RESPONSE_RECEIVED),
                Arguments.of("invalid GPU fence header", upstream(HttpStatus.BAD_REQUEST, "INVALID_GPU_LEASE_HEADER"), FailureClass.PERMANENT, ExecutionPhase.RESPONSE_RECEIVED),
                Arguments.of("inactive runtime bundle", upstream(HttpStatus.NOT_IMPLEMENTED, "RUNTIME_BUNDLE_INACTIVE"), FailureClass.PERMANENT, ExecutionPhase.RESPONSE_RECEIVED),
                Arguments.of("inference integration disabled", new ApiExceptions.InferenceNotReadyException("disabled"), FailureClass.PERMANENT, ExecutionPhase.BEFORE_DISPATCH),
                Arguments.of("bundle digest mismatch", upstream(HttpStatus.CONFLICT, "BUNDLE_SHA256_MISMATCH"), FailureClass.PERMANENT, ExecutionPhase.RESPONSE_RECEIVED),
                Arguments.of("unknown model tag", upstream(HttpStatus.BAD_REQUEST, "UNKNOWN_MODEL_TAG"), FailureClass.PERMANENT, ExecutionPhase.RESPONSE_RECEIVED),
                Arguments.of("read timeout after dispatch", new FastApiInferenceClient.InferenceReadTimeoutException("timeout"), FailureClass.AMBIGUOUS, ExecutionPhase.REQUEST_SENT),
                Arguments.of("unknown upstream 503", upstream(HttpStatus.SERVICE_UNAVAILABLE, "INFERENCE_UNAVAILABLE"), FailureClass.AMBIGUOUS, ExecutionPhase.RESPONSE_RECEIVED),
                Arguments.of("unknown upstream 500", upstream(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_SERVICE_ERROR"), FailureClass.AMBIGUOUS, ExecutionPhase.RESPONSE_RECEIVED),
                Arguments.of("unknown upstream 502", upstream(HttpStatus.BAD_GATEWAY, "UNKNOWN_UPSTREAM_ERROR"), FailureClass.AMBIGUOUS, ExecutionPhase.RESPONSE_RECEIVED),
                Arguments.of("transport access failure after send", new ResourceAccessException("transport"), FailureClass.AMBIGUOUS, ExecutionPhase.REQUEST_SENT),
                Arguments.of("database outage", new TransientDataAccessResourceException("database unavailable"), FailureClass.AMBIGUOUS, ExecutionPhase.RESPONSE_RECEIVED),
                Arguments.of("unknown failure", new IllegalStateException("unknown"), FailureClass.AMBIGUOUS, ExecutionPhase.BEFORE_DISPATCH),
                Arguments.of("ownership uncertain overrides safe connect retry", new FastApiInferenceClient.InferenceConnectException("connect"), FailureClass.AMBIGUOUS, ExecutionPhase.OWNERSHIP_UNCERTAIN),
                Arguments.of("nested safe connection cause", new IllegalStateException("wrapper", new FastApiInferenceClient.InferenceConnectException("connect")), FailureClass.TRANSIENT, ExecutionPhase.REQUEST_SENT),
                Arguments.of("nested ambiguous read timeout", new IllegalStateException("wrapper", new FastApiInferenceClient.InferenceReadTimeoutException("timeout")), FailureClass.AMBIGUOUS, ExecutionPhase.REQUEST_SENT)
        );
    }

    @Test
    void upstreamBusyCodesAreTransientOnlyInTheirVerifiedPhase() {
        assertThat(policy.classify(upstream(HttpStatus.SERVICE_UNAVAILABLE, "GPU_LEASE_BUSY"), ExecutionPhase.REQUEST_SENT))
                .isEqualTo(FailureClass.AMBIGUOUS);
        assertThat(policy.classify(upstream(HttpStatus.SERVICE_UNAVAILABLE, "CUDA_INFERENCE_BUSY"), ExecutionPhase.BEFORE_DISPATCH))
                .isEqualTo(FailureClass.AMBIGUOUS);
    }

    @Test
    void attemptEligibilityCountsTheCurrentExecutionAndCapsAtThree() {
        assertThat(InferenceRetryPolicy.validateMaxTotalAttempts(1)).isEqualTo(1);
        assertThat(InferenceRetryPolicy.validateMaxTotalAttempts(3)).isEqualTo(3);
        assertThat(policy.isRetryEligible(FailureClass.TRANSIENT, 1, 3)).isTrue();
        assertThat(policy.isRetryEligible(FailureClass.TRANSIENT, 2, 3)).isTrue();
        assertThat(policy.isRetryEligible(FailureClass.TRANSIENT, 3, 3)).isFalse();
        assertThat(policy.isRetryEligible(FailureClass.TRANSIENT, 1, 1)).isFalse();
        assertThat(policy.isRetryEligible(FailureClass.PERMANENT, 1, 3)).isFalse();
        assertThat(policy.isRetryEligible(FailureClass.AMBIGUOUS, 1, 3)).isFalse();
        assertThat(policy.isRetryEligible(FailureClass.TRANSIENT, 0, 3)).isFalse();
        assertThat(policy.isRetryEligible(FailureClass.TRANSIENT, 4, 3)).isFalse();
        assertThat(policy.isRetryEligible(FailureClass.TRANSIENT, 1, 0)).isFalse();
        assertThat(policy.isRetryEligible(FailureClass.TRANSIENT, 1, 4)).isFalse();
        assertThat(policy.isRetryEligible(null, 1, 3)).isFalse();
        assertThat(policy.classify(null, ExecutionPhase.REQUEST_SENT)).isEqualTo(FailureClass.AMBIGUOUS);
        assertThat(policy.classify(new IllegalStateException("unknown"), null)).isEqualTo(FailureClass.AMBIGUOUS);

        assertThatThrownBy(() -> InferenceRetryPolicy.validateMaxTotalAttempts(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> InferenceRetryPolicy.validateMaxTotalAttempts(4))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void fullJitterUsesExponentialUpperBoundsAndNeverExceedsTheCap() {
        long[] observedBounds = new long[4];
        int[] calls = {0};
        InferenceRetryPolicy upperJitter = new InferenceRetryPolicy(
                Clock.fixed(NOW, ZoneOffset.UTC),
                bound -> {
                    observedBounds[calls[0]++] = bound;
                    return bound - 1;
                }
        );

        assertThat(upperJitter.fullJitterDelay(1)).isEqualTo(Duration.ofNanos(2_000_000_000L - 1));
        assertThat(upperJitter.fullJitterDelay(2)).isEqualTo(Duration.ofNanos(4_000_000_000L - 1));
        assertThat(upperJitter.fullJitterDelay(5)).isEqualTo(Duration.ofNanos(30_000_000_000L - 1));
        assertThat(upperJitter.fullJitterDelay(Integer.MAX_VALUE)).isLessThan(InferenceRetryPolicy.MAX_BACKOFF);
        assertThat(observedBounds[0]).isEqualTo(Duration.ofSeconds(2).toNanos());
        assertThat(observedBounds[1]).isEqualTo(Duration.ofSeconds(4).toNanos());
        assertThat(observedBounds[2]).isEqualTo(InferenceRetryPolicy.MAX_BACKOFF.toNanos());
        assertThat(observedBounds[3]).isEqualTo(InferenceRetryPolicy.MAX_BACKOFF.toNanos());

        assertThatThrownBy(() -> policy.fullJitterDelay(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new InferenceRetryPolicy(Clock.systemUTC(), bound -> bound).fullJitterDelay(1))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new InferenceRetryPolicy(Clock.systemUTC(), bound -> -1L).fullJitterDelay(1))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void decisionUsesInjectedClockAndDoesNotSchedulePermanentOrAmbiguousFailures() {
        InferenceRetryPolicy midpointJitter = new InferenceRetryPolicy(
                Clock.fixed(NOW, ZoneOffset.UTC),
                bound -> bound / 2
        );
        var retry = midpointJitter.evaluate(
                new FastApiInferenceClient.InferenceConnectException("connect"),
                ExecutionPhase.REQUEST_SENT,
                1,
                3
        );
        assertThat(retry.failureClass()).isEqualTo(FailureClass.TRANSIENT);
        assertThat(retry.retryEligible()).isTrue();
        assertThat(retry.delay()).isEqualTo(Duration.ofSeconds(1));
        assertThat(retry.notBefore()).isEqualTo(NOW.plusSeconds(1));

        var permanent = midpointJitter.evaluate(
                new ApiExceptions.ChecksumMismatchException("bad hash"),
                ExecutionPhase.RESPONSE_RECEIVED,
                1,
                3
        );
        assertThat(permanent.retryEligible()).isFalse();
        assertThat(permanent.delay()).isEqualTo(Duration.ZERO);
        assertThat(permanent.notBefore()).isNull();

        var exhausted = midpointJitter.evaluate(
                new FastApiInferenceClient.InferenceConnectException("connect"),
                ExecutionPhase.REQUEST_SENT,
                3,
                3
        );
        assertThat(exhausted.retryEligible()).isFalse();
        assertThat(exhausted.notBefore()).isNull();
    }

    private static ApiExceptions.UpstreamInferenceException upstream(HttpStatus status, String code) {
        return new ApiExceptions.UpstreamInferenceException(status, code, "synthetic failure");
    }
}
