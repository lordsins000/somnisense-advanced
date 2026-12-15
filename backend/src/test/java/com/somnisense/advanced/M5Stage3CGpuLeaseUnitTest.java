package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.somnisense.advanced.config.AppProperties;
import com.somnisense.advanced.service.DurableInferenceQueueService;
import com.somnisense.advanced.service.FastApiInferenceClient;
import com.somnisense.advanced.service.InferenceRetryPolicy;
import com.somnisense.advanced.service.GpuResourceLeaseService;
import com.somnisense.advanced.web.ApiExceptions;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

class M5Stage3CGpuLeaseUnitTest {

    @Test
    void timeoutAndLeaseTimingInvariantsAreConsistent() {
        assertThat(GpuResourceLeaseService.DEFAULT_LEASE_DURATION.toSeconds()).isEqualTo(60L);
        assertThat(GpuResourceLeaseService.DEFAULT_HEARTBEAT_INTERVAL.toSeconds()).isEqualTo(20L);
        assertThat(GpuResourceLeaseService.DEFAULT_HEARTBEAT_INTERVAL)
                .isLessThan(GpuResourceLeaseService.DEFAULT_LEASE_DURATION);
    }

    @Test
    void transientAndFencingClassificationDistinguishesGpuBusyFromStaleOwner() {
        InferenceRetryPolicy policy = new InferenceRetryPolicy(java.time.Clock.systemUTC(), bound -> 0L);
        assertThat(policy.classify(
                new ApiExceptions.UpstreamInferenceException(HttpStatus.SERVICE_UNAVAILABLE, "GPU_LEASE_BUSY", "busy"),
                InferenceRetryPolicy.ExecutionPhase.BEFORE_DISPATCH))
                .isEqualTo(InferenceRetryPolicy.FailureClass.TRANSIENT);
        assertThat(policy.classify(
                new ApiExceptions.UpstreamInferenceException(HttpStatus.SERVICE_UNAVAILABLE, "CUDA_INFERENCE_BUSY", "busy"),
                InferenceRetryPolicy.ExecutionPhase.REQUEST_SENT))
                .isEqualTo(InferenceRetryPolicy.FailureClass.TRANSIENT);

        assertThat(policy.classify(new GpuResourceLeaseService.StaleGpuLeaseException("stale"),
                InferenceRetryPolicy.ExecutionPhase.RESPONSE_RECEIVED))
                .isEqualTo(InferenceRetryPolicy.FailureClass.PERMANENT);
        assertThat(DurableInferenceQueueService.classifyErrorCode(
                new GpuResourceLeaseService.StaleGpuLeaseException("stale")))
                .isEqualTo("GPU_LEASE_FENCED");
        assertThat(policy.classify(
                new ApiExceptions.UpstreamInferenceException(HttpStatus.CONFLICT, "STALE_GPU_LEASE_GENERATION", "stale"),
                InferenceRetryPolicy.ExecutionPhase.RESPONSE_RECEIVED))
                .isEqualTo(InferenceRetryPolicy.FailureClass.PERMANENT);
    }

    @Test
    void fastApiInferenceClientPropagatesGpuLeaseHeadersWhenProvided() throws Exception {
        AtomicReference<String> seenToken = new AtomicReference<>();
        AtomicReference<String> seenGen = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/infer", ex -> {
            seenToken.set(ex.getRequestHeaders().getFirst("X-GPU-Lease-Token"));
            seenGen.set(ex.getRequestHeaders().getFirst("X-GPU-Fencing-Generation"));
            ex.getRequestBody().readAllBytes();
            byte[] ok = """
                    {
                      "run_id":"00000000-0000-4000-8000-000000000101",
                      "session_id":"00000000-0000-4000-8000-000000000102",
                      "patient_pseudonym":"ADV_3C_0001",
                      "cohort_origin":"MESA",
                      "model_tag":"m1",
                      "bundle_id":"m1",
                      "bundle_sha256":"%s",
                      "calibrator_sha256":"%s",
                      "aggregation_policy":"paired_4fold",
                      "folds_executed":[0],
                      "operating_regime":"MAXF1",
                      "hysteresis_used":{"smooth_s":1,"t_enter":0.5,"t_exit":0.3,"merge_gap_s":5,"min_dur_s":10.0},
                      "calibration_mode":"UNCALIBRATED_RAW",
                      "qc_rule_profile":"R6_Composite_Hardened6B",
                      "apply_quality_safety_rules":true,
                      "sync_contract_used":"CONTRACT_A_RETROSPECTIVE",
                      "output_npz_uri":"sessions/s/runs/r.npz",
                      "output_npz_sha256":"%s",
                      "n_seconds_total":60,
                      "n_seconds_abstained":0,
                      "abstained_full":false,
                      "abstain_pct":0.0,
                      "valid_phys_pct":100.0,
                      "valid_audio_pct":100.0,
                      "effective_audio_pct":100.0,
                      "rule_masked_pct":0.0,
                      "mean_gate_phys":0.5,
                      "mean_gate_audio":0.5,
                      "max_gate_audio_observed":0.6,
                      "event_rate_per_valid_hour":0.0,
                      "hard_quality_masked_reasons":[],
                      "predicted_events":[],
                      "research_disclaimer":"NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY"
                    }
                    """.formatted("a".repeat(64), "b".repeat(64), "c".repeat(64)).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, ok.length);
            try (var os = ex.getResponseBody()) {
                os.write(ok);
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            AppProperties props = new AppProperties(
                    new AppProperties.StorageProperties("./data/app_storage", 2048L, 1024L),
                    new AppProperties.SecurityProperties(true, "unit-jwt-secret-0123456789abcdef"),
                    new AppProperties.AsyncProperties(1, 1, 4, 300),
                    new AppProperties.InferenceProperties(true, "http://127.0.0.1:" + port, "internal-token-0123456789abcdef", 5, 240)
            );
            FastApiInferenceClient client = new FastApiInferenceClient(
                    RestClient.builder().baseUrl("http://127.0.0.1:" + port).build(),
                    props,
                    new ObjectMapper()
            );
            UUID leaseToken = UUID.randomUUID();
            var req = new FastApiInferenceClient.FastApiInferRequest(
                    UUID.fromString("00000000-0000-4000-8000-000000000101"),
                    UUID.fromString("00000000-0000-4000-8000-000000000102"),
                    "ADV_3C_0001",
                    "MESA",
                    new FastApiInferenceClient.FastApiInferAssets("a.wav", "a".repeat(64), null, null),
                    "CONTRACT_A_RETROSPECTIVE",
                    1.0,
                    0.0,
                    "m1",
                    "a".repeat(64),
                    "b".repeat(64),
                    "R6_Composite_Hardened6B",
                    true,
                    "MAXF1",
                    "UNCALIBRATED_RAW",
                    "sessions/s/runs/r.npz"
            );
            var resp = client.inferWithGpuLease(req, leaseToken, 7L);
            assertThat(resp.model_tag()).isEqualTo("m1");
            assertThat(seenToken.get()).isEqualTo(leaseToken.toString());
            assertThat(seenGen.get()).isEqualTo("7");
            assertThatThrownBy(() -> client.inferWithGpuLease(req, null, 7L))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.inferWithGpuLease(req, leaseToken, 0L))
                    .isInstanceOf(IllegalArgumentException.class);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void connectFailureVsReadTimeoutAreDistinguishedAndCudaStatusIsProbedAccurately() throws Exception {
        // 1. Connect refusal against closed ephemeral port -> InferenceConnectException (retryable)
        int closedPort;
        try (ServerSocket s = new ServerSocket(0)) {
            closedPort = s.getLocalPort();
        }
        AppProperties closedProps = new AppProperties(
                new AppProperties.StorageProperties("./data/app_storage", 2048L, 1024L),
                new AppProperties.SecurityProperties(true, "unit-jwt-secret-0123456789abcdef"),
                new AppProperties.AsyncProperties(1, 1, 4, 300),
                new AppProperties.InferenceProperties(true, "http://127.0.0.1:" + closedPort, "internal-token-0123456789abcdef", 2, 10)
        );
        FastApiInferenceClient closedClient = new FastApiInferenceClient(
                RestClient.builder().baseUrl("http://127.0.0.1:" + closedPort).build(),
                closedProps,
                new ObjectMapper()
        );
        var dummyReq = new FastApiInferenceClient.FastApiInferRequest(
                UUID.randomUUID(), UUID.randomUUID(), "ADV_CE_30001", "MESA",
                new FastApiInferenceClient.FastApiInferAssets("a.wav", "a".repeat(64), null, null),
                "CONTRACT_A_RETROSPECTIVE", 1.0, 0.0, "m1", "a".repeat(64), "b".repeat(64),
                "R6_Composite_Hardened6B", true, "MAXF1", "UNCALIBRATED_RAW", "sessions/s/runs/r.npz"
        );
        assertThatThrownBy(() -> closedClient.inferWithGpuLease(dummyReq, UUID.randomUUID(), 1L))
                .isInstanceOf(FastApiInferenceClient.InferenceConnectException.class)
                .satisfies(ex -> assertThat(new InferenceRetryPolicy().classify(
                        ex, InferenceRetryPolicy.ExecutionPhase.REQUEST_SENT))
                        .isEqualTo(InferenceRetryPolicy.FailureClass.TRANSIENT));
        assertThat(closedClient.isCudaExecutionBusy()).isFalse();

        // 2. Real HTTP read timeout -> InferenceReadTimeoutException (NON-retryable) + /cuda-status parsing
        AtomicInteger statusMode = new AtomicInteger(0);
        HttpServer slowServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slowServer.createContext("/internal/v1/infer", ex -> {
            ex.getRequestBody().readAllBytes();
            try {
                Thread.sleep(700L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            byte[] ok = "{}".getBytes(StandardCharsets.UTF_8);
            try {
                ex.sendResponseHeaders(200, ok.length);
                ex.getResponseBody().write(ok);
            } catch (Exception ignored) {
            } finally {
                ex.close();
            }
        });
        slowServer.createContext("/internal/v1/cuda-status", ex -> {
            ex.getRequestBody().readAllBytes();
            int mode = statusMode.get();
            if (mode == 2) {
                ex.sendResponseHeaders(503, 0);
                ex.close();
                return;
            }
            byte[] body = ("{\"busy\":" + (mode == 1) + "}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            try (var os = ex.getResponseBody()) {
                os.write(body);
            }
        });
        slowServer.start();
        try {
            int port = slowServer.getAddress().getPort();
            JdkClientHttpRequestFactory rf = new JdkClientHttpRequestFactory(
                    HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(1)).build());
            rf.setReadTimeout(Duration.ofMillis(250));
            AppProperties slowProps = new AppProperties(
                    new AppProperties.StorageProperties("./data/app_storage", 2048L, 1024L),
                    new AppProperties.SecurityProperties(true, "unit-jwt-secret-0123456789abcdef"),
                    new AppProperties.AsyncProperties(1, 1, 4, 300),
                    new AppProperties.InferenceProperties(true, "http://127.0.0.1:" + port, "internal-token-0123456789abcdef", 1, 5)
            );
            FastApiInferenceClient slowClient = new FastApiInferenceClient(
                    RestClient.builder().baseUrl("http://127.0.0.1:" + port).requestFactory(rf).build(),
                    slowProps,
                    new ObjectMapper()
            );

            assertThat(slowClient.isCudaExecutionBusy()).isFalse();
            statusMode.set(1);
            assertThat(slowClient.isCudaExecutionBusy()).isTrue();
            statusMode.set(2);
            assertThat(slowClient.isCudaExecutionBusy()).isTrue();

            assertThatThrownBy(() -> slowClient.inferWithGpuLease(dummyReq, UUID.randomUUID(), 1L))
                    .isInstanceOf(FastApiInferenceClient.InferenceReadTimeoutException.class)
                    .satisfies(ex -> {
                        var u = (ApiExceptions.UpstreamInferenceException) ex;
                        assertThat(u.getStatus()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
                        assertThat(u.getErrorCode()).isEqualTo("INFERENCE_SERVICE_UNREACHABLE_OR_TIMEOUT");
                        assertThat(new InferenceRetryPolicy().classify(
                                ex, InferenceRetryPolicy.ExecutionPhase.REQUEST_SENT))
                                .isEqualTo(InferenceRetryPolicy.FailureClass.AMBIGUOUS);
                    });
        } finally {
            slowServer.stop(0);
        }
    }
}
