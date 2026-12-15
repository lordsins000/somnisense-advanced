package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.somnisense.advanced.config.AppProperties;
import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.repository.ModelVersionRepository;
import com.somnisense.advanced.repository.PredictedEventIntervalRepository;
import com.somnisense.advanced.repository.PredictionRunRepository;
import com.somnisense.advanced.repository.RecordingSessionRepository;
import com.somnisense.advanced.repository.SessionTenantMapRepository;
import com.somnisense.advanced.repository.SignalQualityAssessmentRepository;
import com.somnisense.advanced.repository.StreamAssetRepository;
import com.somnisense.advanced.repository.TenantRepository;
import com.somnisense.advanced.service.AuditService;
import com.somnisense.advanced.service.DurableInferenceQueueService;
import com.somnisense.advanced.service.FastApiInferenceClient;
import com.somnisense.advanced.service.GpuResourceLeaseService;
import com.somnisense.advanced.service.InferenceOrchestrationService;
import com.somnisense.advanced.service.StreamValidator;
import com.somnisense.advanced.storage.BlobStoragePort;
import com.somnisense.advanced.web.ApiExceptions;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

/**
 * Windows- and Linux-compatible unit verification for P2-QD inference readiness gating,
 * bounded startup recovery retries, fail-closed ReadinessState publication, and idempotency.
 */
class P2QdReadinessAndRecoveryUnitTest {

    private static final String TOKEN = "p2-qd-unit-internal-token-0123456789";

    private static AppProperties propsForPort(int port, boolean inferenceEnabled) {
        return new AppProperties(
                new AppProperties.StorageProperties(System.getProperty("java.io.tmpdir"), 2147483648L, 536870912L),
                new AppProperties.SecurityProperties(false, "p2-qd-unit-jwt-secret-0123456789abcdef0123"),
                new AppProperties.AsyncProperties(1, 1, 4, 300),
                new AppProperties.InferenceProperties(inferenceEnabled, "http://127.0.0.1:" + port, TOKEN, 1, 5)
        );
    }

    private static FastApiInferenceClient clientForPort(int port, Duration readTimeout, boolean inferenceEnabled) {
        JdkClientHttpRequestFactory rf = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(1)).build());
        rf.setReadTimeout(readTimeout);
        return new FastApiInferenceClient(
                RestClient.builder().baseUrl("http://127.0.0.1:" + port).requestFactory(rf).build(),
                propsForPort(port, inferenceEnabled),
                new ObjectMapper()
        );
    }

    @Test
    void fastApiReadinessEnforcesUpDownAuthTimeoutAndLightweight404FallbackContracts() throws Exception {
        AtomicInteger statusCode = new AtomicInteger(200);
        String[] payloadHolder = new String[]{"{\"status\":\"UP\"}"};
        long[] sleepMillis = new long[]{0L};

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/readiness", ex -> {
            ex.getRequestBody().readAllBytes();
            if (sleepMillis[0] > 0L) {
                try {
                    Thread.sleep(sleepMillis[0]);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            int code = statusCode.get();
            byte[] body = payloadHolder[0].getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(code, body.length);
            try (var os = ex.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            FastApiInferenceClient client = clientForPort(port, Duration.ofMillis(250), true);

            assertThat(client.isInferenceServiceReady()).isTrue();

            statusCode.set(503);
            payloadHolder[0] = "{\"status\":\"DOWN\"}";
            assertThat(client.isInferenceServiceReady()).isFalse();

            statusCode.set(200);
            payloadHolder[0] = "{\"status\":\"DEGRADED\"}";
            assertThat(client.isInferenceServiceReady()).isFalse();

            statusCode.set(404);
            payloadHolder[0] = "{}";
            assertThat(client.isInferenceServiceReady()).isTrue();

            statusCode.set(401);
            payloadHolder[0] = "{\"error_code\":\"UNAUTHORIZED\"}";
            assertThatThrownBy(client::isInferenceServiceReady)
                    .isInstanceOf(ApiExceptions.UpstreamInferenceException.class)
                    .extracting("errorCode")
                    .isEqualTo("INFERENCE_AUTH_FAILED");

            statusCode.set(200);
            payloadHolder[0] = "{\"status\":\"UP\"}";
            sleepMillis[0] = 600L;
            assertThat(client.isInferenceServiceReady()).isFalse();
        } finally {
            server.stop(0);
        }

        // Closed port -> pure connect refusal lets /infer fail with InferenceConnectException instead of polling forever
        int closedPort;
        try (var ss = new java.net.ServerSocket(0)) {
            closedPort = ss.getLocalPort();
        }
        assertThat(clientForPort(closedPort, Duration.ofMillis(250), true).isInferenceServiceReady()).isTrue();
        assertThat(clientForPort(closedPort, Duration.ofMillis(250), false).isInferenceServiceReady()).isFalse();
    }

    @Test
    void transientStartupRecoveryFailurePublishesRefusingTrafficThenRecoversWithBoundedRetry() throws Exception {
        @SuppressWarnings("unchecked")
        ObjectProvider<TenantRepository> tenantProvider = mock(ObjectProvider.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<SessionTenantMapRepository> mapProvider = mock(ObjectProvider.class);
        DurableInferenceQueueService queue = mock(DurableInferenceQueueService.class);
        GpuResourceLeaseService gpuLease = mock(GpuResourceLeaseService.class);
        AuditService auditService = mock(AuditService.class);
        BlobStoragePort blobStorage = mock(BlobStoragePort.class);

        List<ReadinessState> publishedStates = new ArrayList<>();
        ApplicationEventPublisher publisher = ev -> {
            if (ev instanceof AvailabilityChangeEvent<?> ace && ace.getState() instanceof ReadinessState rs) {
                publishedStates.add(rs);
            }
        };

        InferenceOrchestrationService orchestrator = new InferenceOrchestrationService(
                mock(RecordingSessionRepository.class),
                mock(StreamAssetRepository.class),
                mock(SignalQualityAssessmentRepository.class),
                mock(ModelVersionRepository.class),
                mock(PredictionRunRepository.class),
                mock(PredictedEventIntervalRepository.class),
                blobStorage,
                mock(StreamValidator.class),
                mock(FastApiInferenceClient.class),
                auditService,
                propsForPort(8090, false),
                new ObjectMapper(),
                new SyncTaskExecutor(),
                mock(PlatformTransactionManager.class),
                tenantProvider,
                mapProvider
        );
        orchestrator.setDurableQueueService(queue);
        orchestrator.setGpuLeaseService(gpuLease);
        orchestrator.setApplicationEventPublisher(publisher);
        orchestrator.setStartupRecoveryPolicyForTesting(Duration.ofMillis(40), Duration.ofMillis(80), 4);

        try {
            UUID tenantId = UUID.randomUUID();
            when(gpuLease.recoverExpiredGpuLease()).thenReturn(false);
            when(queue.discoverActiveTenants())
                    .thenThrow(new CannotCreateTransactionException("Transient DB outage #1", new SQLException("down", "08006")))
                    .thenThrow(new DataAccessResourceFailureException("Transient DB outage #2"))
                    .thenReturn(List.of(tenantId));
            when(queue.recoverTenantRuns(tenantId))
                    .thenReturn(new DurableInferenceQueueService.RecoverySummary(0, 1, 0));
            when(queue.findNextDelayedRetryWait(tenantId)).thenReturn(java.util.Optional.empty());

            // 1. Startup fails transiently -> stays alive, schedules bounded retry, fails readiness closed (REFUSING_TRAFFIC)
            orchestrator.recoverOrphanedRunsOnStartup();
            assertThat(orchestrator.getStartupRecoveryState().status())
                    .isEqualTo(InferenceOrchestrationService.StartupRecoveryStatus.RETRY_SCHEDULED);
            assertThat(orchestrator.getStartupRecoveryState().lastErrorCode())
                    .isEqualTo("STARTUP_RECOVERY_DB_TRANSIENT");
            assertThat(publishedStates).contains(ReadinessState.REFUSING_TRAFFIC);

            // Simulate Spring Boot publishing ACCEPTING_TRAFFIC while unresolved -> fail-closed guard forces REFUSING_TRAFFIC
            orchestrator.guardReadinessOnAvailabilityChange(
                    new AvailabilityChangeEvent<>(this, ReadinessState.ACCEPTING_TRAFFIC));
            assertThat(publishedStates.getLast()).isEqualTo(ReadinessState.REFUSING_TRAFFIC);

            // 2. Bounded backoff retries automatically complete without restarting the app
            long deadline = System.currentTimeMillis() + 3_000L;
            while (System.currentTimeMillis() < deadline
                    && orchestrator.getStartupRecoveryState().status()
                    != InferenceOrchestrationService.StartupRecoveryStatus.COMPLETED) {
                Thread.sleep(20L);
            }

            assertThat(orchestrator.getStartupRecoveryState().status())
                    .isEqualTo(InferenceOrchestrationService.StartupRecoveryStatus.COMPLETED);
            assertThat(orchestrator.getStartupRecoveryState().attempts()).isEqualTo(3);
            assertThat(orchestrator.getStartupRecoveryState().lastErrorCode()).isEqualTo("NONE");
            assertThat(publishedStates.getLast()).isEqualTo(ReadinessState.ACCEPTING_TRAFFIC);
            verify(queue, times(3)).discoverActiveTenants();
            verify(queue, times(1)).recoverTenantRuns(tenantId);

            // 3. After completion, duplicate recoverOrphanedRunsOnStartup preserves single-shot M3-C guard
            assertThatThrownBy(orchestrator::recoverOrphanedRunsOnStartup)
                    .isInstanceOf(IllegalStateException.class);

            // 4. Post-completion transient DB failure on executeIdempotentRecoveryPass must NOT flip readiness back to REFUSING_TRAFFIC
            int publishedBefore = publishedStates.size();
            when(queue.discoverActiveTenants())
                    .thenThrow(new CannotCreateTransactionException("Post-completion transient outage", new SQLException("down", "08006")));
            var postFail = orchestrator.executeIdempotentRecoveryPass();
            assertThat(postFail.status()).isEqualTo(InferenceOrchestrationService.StartupRecoveryStatus.FAILED_EXHAUSTED);
            assertThat(postFail.errorCode()).isEqualTo("STARTUP_RECOVERY_DB_TRANSIENT");
            assertThat(orchestrator.getStartupRecoveryState().status())
                    .isEqualTo(InferenceOrchestrationService.StartupRecoveryStatus.COMPLETED);
            assertThat(publishedStates).hasSize(publishedBefore);
        } finally {
            orchestrator.shutdownHeartbeatScheduler();
        }
    }

    @Test
    void sustainedStartupRecoveryFailureExhaustsBoundedAttemptsAndRemainsRefusingTraffic() {
        @SuppressWarnings("unchecked")
        ObjectProvider<TenantRepository> tenantProvider = mock(ObjectProvider.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<SessionTenantMapRepository> mapProvider = mock(ObjectProvider.class);
        DurableInferenceQueueService queue = mock(DurableInferenceQueueService.class);
        GpuResourceLeaseService gpuLease = mock(GpuResourceLeaseService.class);

        List<ReadinessState> publishedStates = new ArrayList<>();
        ApplicationEventPublisher publisher = ev -> {
            if (ev instanceof AvailabilityChangeEvent<?> ace && ace.getState() instanceof ReadinessState rs) {
                publishedStates.add(rs);
            }
        };

        InferenceOrchestrationService orchestrator = new InferenceOrchestrationService(
                mock(RecordingSessionRepository.class),
                mock(StreamAssetRepository.class),
                mock(SignalQualityAssessmentRepository.class),
                mock(ModelVersionRepository.class),
                mock(PredictionRunRepository.class),
                mock(PredictedEventIntervalRepository.class),
                mock(BlobStoragePort.class),
                mock(StreamValidator.class),
                mock(FastApiInferenceClient.class),
                mock(AuditService.class),
                propsForPort(8090, false),
                new ObjectMapper(),
                new SyncTaskExecutor(),
                mock(PlatformTransactionManager.class),
                tenantProvider,
                mapProvider
        );
        orchestrator.setDurableQueueService(queue);
        orchestrator.setGpuLeaseService(gpuLease);
        orchestrator.setApplicationEventPublisher(publisher);
        orchestrator.setStartupRecoveryPolicyForTesting(Duration.ofMillis(25), Duration.ofMillis(50), 1);

        try {
            when(gpuLease.recoverExpiredGpuLease())
                    .thenThrow(new CannotCreateTransactionException("DB unreachable"));

            orchestrator.recoverOrphanedRunsOnStartup();

            assertThat(orchestrator.getStartupRecoveryState().status())
                    .isEqualTo(InferenceOrchestrationService.StartupRecoveryStatus.FAILED_EXHAUSTED);
            assertThat(orchestrator.getStartupRecoveryState().lastErrorCode())
                    .isEqualTo("STARTUP_RECOVERY_EXHAUSTED");
            assertThat(publishedStates).containsExactly(ReadinessState.REFUSING_TRAFFIC);
        } finally {
            orchestrator.shutdownHeartbeatScheduler();
        }
    }
}
