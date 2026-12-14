package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyFloat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
import com.somnisense.advanced.security.DbContextHolder;
import com.somnisense.advanced.security.DbExecutionContext;
import com.somnisense.advanced.service.AuditService;
import com.somnisense.advanced.service.DurableInferenceQueueService;
import com.somnisense.advanced.service.FastApiInferenceClient;
import com.somnisense.advanced.service.GpuResourceLeaseService;
import com.somnisense.advanced.service.InferenceOrchestrationService;
import com.somnisense.advanced.service.InferenceRetryPolicy;
import com.somnisense.advanced.service.StreamValidator;
import com.somnisense.advanced.storage.LocalFilesystemBlobStorageAdapter;
import com.sun.net.httpserver.HttpServer;
import jakarta.persistence.EntityManager;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.LivenessState;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.task.TaskExecutor;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * P2-QD integration qualification against isolated PostgreSQL 19 (V1-V14 FORCE RLS):
 * heartbeat outage classification and bounded retry, ambiguous timeout/process crash GPU safety,
 * fail-closed readiness with bounded startup recovery retry, idempotent recovery, and tenant RLS.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class P2QdRecoveryAndFencingIntegrationTest {

    private static final UUID ADMIN_USER_ID = UUID.randomUUID();
    private static final AtomicInteger SEQ = new AtomicInteger(95000);
    private static final String APP_USER = "somnisense_app";
    private static final String APP_PASS = "p2qd_app_pwd";

    @TempDir
    static Path tempStorageRoot;

    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("somnisense_advanced")
            .withUsername("somnisense_pg_admin")
            .withPassword("p2qd_admin_pwd");

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres.start();
        try (Connection conn = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement st = conn.createStatement()) {
            st.execute("CREATE ROLE somnisense_migrator WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'p2qd_mig_pwd'");
            st.execute("CREATE ROLE somnisense_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD '" + APP_PASS + "'");
            st.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC");
            st.execute("REVOKE ALL ON DATABASE somnisense_advanced FROM PUBLIC");
            st.execute("ALTER DATABASE somnisense_advanced OWNER TO somnisense_migrator");
            st.execute("ALTER SCHEMA public OWNER TO somnisense_migrator");
            st.execute("GRANT CONNECT ON DATABASE somnisense_advanced TO somnisense_migrator, somnisense_app");
            st.execute("GRANT USAGE, CREATE ON SCHEMA public TO somnisense_migrator");
            st.execute("GRANT USAGE ON SCHEMA public TO somnisense_app");
        }
    }

    @AfterAll
    static void stopPostgres() {
        postgres.stop();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry reg) {
        reg.add("spring.datasource.url", postgres::getJdbcUrl);
        reg.add("spring.flyway.enabled", () -> true);
        reg.add("spring.datasource.username", () -> APP_USER);
        reg.add("spring.datasource.password", () -> APP_PASS);
        reg.add("spring.flyway.user", () -> "somnisense_migrator");
        reg.add("spring.flyway.password", () -> "p2qd_mig_pwd");
        reg.add("somnisense.storage.root", () -> tempStorageRoot.toAbsolutePath().toString());
        reg.add("somnisense.security.local-jwt-secret", () -> "p2-qd-test-only-hmac-key-0123456789abcdef012");
        reg.add("somnisense.inference.enabled", () -> "false");
    }

    @Autowired EntityManager entityManager;
    @Autowired PredictionRunRepository runRepository;
    @Autowired RecordingSessionRepository sessionRepository;
    @Autowired StreamAssetRepository streamAssetRepository;
    @Autowired SignalQualityAssessmentRepository qcRepository;
    @Autowired ModelVersionRepository modelVersionRepository;
    @Autowired PredictedEventIntervalRepository eventRepository;
    @Autowired LocalFilesystemBlobStorageAdapter blobStorage;
    @Autowired StreamValidator streamValidator;
    @Autowired AuditService auditService;
    @Autowired AppProperties appProperties;
    @Autowired ObjectMapper objectMapper;
    @Autowired @Qualifier("inferenceExecutor") TaskExecutor inferenceExecutor;
    @Autowired PlatformTransactionManager txManager;
    @Autowired ObjectProvider<TenantRepository> tenantRepositoryProvider;
    @Autowired ObjectProvider<SessionTenantMapRepository> sessionTenantMapRepositoryProvider;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired DurableInferenceQueueService queueService;
    @Autowired GpuResourceLeaseService gpuLeaseService;
    @Autowired ApplicationEventPublisher applicationEventPublisher;
    @Autowired ApplicationAvailability applicationAvailability;
    @Autowired MockMvc mockMvc;

    @AfterEach
    void restoreSharedState() throws Exception {
        AvailabilityChangeEvent.publish(applicationEventPublisher, this, ReadinessState.ACCEPTING_TRAFFIC);
        expireGpuLeaseDirectly();
        gpuLeaseService.recoverExpiredGpuLease();
    }

    private record Seeded(UUID tenantId, UUID sessionId, UUID runId, String[] modelInfo) {
    }

    private Seeded seedRunInTenant(UUID tenantId, boolean createTenant, int maxAttempts, long delayMillis) {
        UUID patientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        String pseudo = "ADV_PQDR_" + SEQ.incrementAndGet();
        TransactionTemplate tx = new TransactionTemplate(txManager);
        String[] modelInfo = DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(tenantId, ADMIN_USER_ID, "qd_admin",
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", "qd_admin"),
                () -> tx.execute(s -> {
                    if (createTenant) {
                        jdbcTemplate.update(
                                "INSERT INTO public.tenants (tenant_id, tenant_slug, display_name, tenant_status) VALUES (?, ?, ?, 'ACTIVE')",
                                tenantId, "qd-" + tenantId.toString().substring(0, 8), "P2QD Tenant"
                        );
                    }
                    jdbcTemplate.update(
                            "INSERT INTO public.patients (patient_id, patient_pseudonym, cohort_origin, tenant_id) VALUES (?, ?, 'MESA', ?)",
                            patientId, pseudo, tenantId
                    );
                    jdbcTemplate.update(
                            "INSERT INTO public.recording_sessions (session_id, patient_id, tenant_id, owner_subject, duration_seconds, lifecycle_status, sync_contract, sync_slope, sync_intercept_s) "
                                    + "VALUES (?, ?, ?, 'qd_res', 120.0, 'SYNC_AUDITED', 'CONTRACT_A_RETROSPECTIVE', 1.0, 0.0)",
                            sessionId, patientId, tenantId
                    );
                    jdbcTemplate.update(
                            "INSERT INTO public.stream_assets (asset_id, session_id, stream_kind, storage_uri, sha256_hex, sample_rate_hz, byte_size) "
                                    + "VALUES (?, ?, 'RAW_AUDIO_WAV', ?, ?, 4000, 128), (?, ?, 'SPO2_1HZ_CSV', ?, ?, 1, 64)",
                            UUID.randomUUID(), sessionId, "sessions/" + sessionId + "/streams/a.wav", "a".repeat(64),
                            UUID.randomUUID(), sessionId, "sessions/" + sessionId + "/streams/s.csv", "b".repeat(64)
                    );
                    Object[] mv = jdbcTemplate.queryForObject(
                            "SELECT model_version_id, model_tag, bundle_sha256, COALESCE(calibrator_sha256, '') FROM public.model_versions LIMIT 1",
                            (rs, idx) -> new Object[]{rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4)}
                    );
                    if (delayMillis > 0L) {
                        jdbcTemplate.update(
                                "INSERT INTO public.prediction_runs (run_id, session_id, model_version_id, job_status, calibration_status, sync_contract_used, operating_regime, qc_rule_profile, apply_quality_safety_rules, hysteresis_config, max_attempts, next_attempt_at) "
                                        + "VALUES (?, ?, ?, 'QUEUED', 'UNCALIBRATED_RAW', 'CONTRACT_A_RETROSPECTIVE', 'MAXF1', 'R6_Composite_Hardened6B', true, '{}'::jsonb, ?, clock_timestamp() + (? * interval '1 millisecond'))",
                                runId, sessionId, mv[0], maxAttempts, delayMillis
                        );
                    } else {
                        jdbcTemplate.update(
                                "INSERT INTO public.prediction_runs (run_id, session_id, model_version_id, job_status, calibration_status, sync_contract_used, operating_regime, qc_rule_profile, apply_quality_safety_rules, hysteresis_config, max_attempts) "
                                        + "VALUES (?, ?, ?, 'QUEUED', 'UNCALIBRATED_RAW', 'CONTRACT_A_RETROSPECTIVE', 'MAXF1', 'R6_Composite_Hardened6B', true, '{}'::jsonb, ?)",
                                runId, sessionId, mv[0], maxAttempts
                        );
                    }
                    return new String[]{String.valueOf(mv[1]), String.valueOf(mv[2]), String.valueOf(mv[3])};
                })
        );
        return new Seeded(tenantId, sessionId, runId, modelInfo);
    }

    private Seeded seedRun(int maxAttempts) {
        return seedRunInTenant(UUID.randomUUID(), true, maxAttempts, 0L);
    }

    private DurableInferenceQueueService isolatedQueueWithPolicy(InferenceRetryPolicy policy) {
        DurableInferenceQueueService svc = new DurableInferenceQueueService(
                entityManager, runRepository, sessionRepository, streamAssetRepository,
                modelVersionRepository, eventRepository, blobStorage, auditService, txManager
        );
        svc.setRetryPolicy(policy);
        return svc;
    }

    private InferenceOrchestrationService createOrchestrator(
            int port,
            int requestTimeoutSeconds,
            Duration readTimeout,
            DurableInferenceQueueService q,
            GpuResourceLeaseService gpuSvc,
            boolean inferenceEnabled
    ) {
        AppProperties props = new AppProperties(
                appProperties.storage(),
                appProperties.security(),
                new AppProperties.AsyncProperties(1, 1, 4, Math.max(300, requestTimeoutSeconds + 60)),
                new AppProperties.InferenceProperties(inferenceEnabled, "http://127.0.0.1:" + port, "p2qd-internal-token-0123456789", 1, requestTimeoutSeconds)
        );
        JdkClientHttpRequestFactory rf = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(1)).build());
        rf.setReadTimeout(readTimeout);
        FastApiInferenceClient client = new FastApiInferenceClient(
                RestClient.builder().baseUrl("http://127.0.0.1:" + port).requestFactory(rf).build(),
                props,
                objectMapper
        );
        InferenceOrchestrationService orchestrator = new InferenceOrchestrationService(
                sessionRepository, streamAssetRepository, qcRepository, modelVersionRepository,
                runRepository, eventRepository, blobStorage, streamValidator, client, auditService,
                props, objectMapper, inferenceExecutor, txManager, tenantRepositoryProvider, sessionTenantMapRepositoryProvider
        );
        orchestrator.setDurableQueueService(q);
        orchestrator.setGpuLeaseService(gpuSvc);
        orchestrator.setApplicationEventPublisher(applicationEventPublisher);
        orchestrator.setBusyRetryBackoffMillis(40L, 100L);
        return orchestrator;
    }

    private Map<String, Object> readRow(UUID tenantId, UUID runId) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        return DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(tenantId, ADMIN_USER_ID, "qd_admin",
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", "qd_admin"),
                () -> tx.execute(s -> jdbcTemplate.queryForMap(
                        "SELECT job_status, worker_id, worker_lease_token, lease_expires_at, heartbeat_at, "
                                + "next_attempt_at, attempt_count, fencing_generation, error_code, output_npz_uri "
                                + "FROM public.prediction_runs WHERE run_id = ?",
                        runId
                ))
        );
    }

    private int countAuditActions(UUID tenantId, String actionType) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        return DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(tenantId, ADMIN_USER_ID, "qd_admin",
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", "qd_admin"),
                () -> tx.execute(s -> {
                    Integer c = jdbcTemplate.queryForObject(
                            "SELECT count(*) FROM public.audit_logs WHERE action_type = ?",
                            Integer.class,
                            actionType
                    );
                    return c != null ? c : 0;
                })
        );
    }

    private void expireGpuLeaseDirectly() throws Exception {
        try (Connection conn = DriverManager.getConnection(postgres.getJdbcUrl(), APP_USER, APP_PASS)) {
            conn.setAutoCommit(false);
            String tokenStr = null;
            try (var ps = conn.prepareStatement("SELECT pg_catalog.set_config('somnisense.actor_roles', 'ROLE_system_worker', true)")) {
                ps.executeQuery();
            }
            try (var st = conn.createStatement();
                 var rs = st.executeQuery("SELECT lease_token::text FROM public.inference_resource_leases WHERE resource_key = 'primary_cuda_gpu'")) {
                if (rs.next()) {
                    tokenStr = rs.getString(1);
                }
            }
            if (tokenStr != null) {
                try (var ps = conn.prepareStatement("SELECT pg_catalog.set_config('somnisense.gpu_lease_token', ?, true)")) {
                    ps.setString(1, tokenStr);
                    ps.executeQuery();
                }
                try (var st = conn.createStatement()) {
                    st.executeUpdate(
                            "UPDATE public.inference_resource_leases "
                                    + "SET expires_at = acquired_at, heartbeat_at = acquired_at "
                                    + "WHERE resource_key = 'primary_cuda_gpu' AND lease_token IS NOT NULL"
                    );
                }
            }
            conn.commit();
            Thread.sleep(25L);
        }
    }

    private void expireRunLeaseDirectly(UUID tenantId, UUID runId) throws Exception {
        TransactionTemplate adminTx = new TransactionTemplate(txManager);
        DbContextHolder.runWithContextVoid(
                DbExecutionContext.authenticatedUser(tenantId, ADMIN_USER_ID, "qd_admin",
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", "qd_admin"),
                () -> adminTx.executeWithoutResult(status -> jdbcTemplate.update(
                        "UPDATE public.prediction_runs SET lease_expires_at = claimed_at WHERE run_id = ?",
                        runId
                ))
        );
        Thread.sleep(25L);
    }

    private String writeValidSuccessResponseJson(
            String reqRunId,
            String reqSessionId,
            String outputUri,
            String[] modelInfo
    ) throws Exception {
        byte[] npz = ("p2qd-npz-" + reqRunId).getBytes(StandardCharsets.UTF_8);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(npz));
        var staged = blobStorage.stageValidatedStream(new ByteArrayInputStream(npz), 4096, p -> 4000);
        blobStorage.commitStagedBlob(staged, outputUri);
        String calSha = modelInfo[2].isBlank() ? "c".repeat(64) : modelInfo[2];
        return """
                {
                  "run_id":"%s","session_id":"%s","patient_pseudonym":"ADV_PQDR_95001","cohort_origin":"MESA",
                  "model_tag":"%s","bundle_id":"%s","bundle_sha256":"%s","calibrator_sha256":"%s",
                  "aggregation_policy":"paired_4fold","folds_executed":[0],"operating_regime":"MAXF1",
                  "hysteresis_used":{"smooth_s":1,"t_enter":0.5,"t_exit":0.3,"merge_gap_s":5,"min_dur_s":10.0},
                  "calibration_mode":"UNCALIBRATED_RAW","qc_rule_profile":"R6_Composite_Hardened6B",
                  "apply_quality_safety_rules":true,"sync_contract_used":"CONTRACT_A_RETROSPECTIVE",
                  "output_npz_uri":"%s","output_npz_sha256":"%s","n_seconds_total":120,"n_seconds_abstained":0,
                  "abstained_full":false,"abstain_pct":0.0,"valid_phys_pct":100.0,"valid_audio_pct":100.0,
                  "effective_audio_pct":100.0,"rule_masked_pct":0.0,"mean_gate_phys":0.5,"mean_gate_audio":0.5,
                  "max_gate_audio_observed":0.6,"event_rate_per_valid_hour":0.0,"hard_quality_masked_reasons":[],
                  "predicted_events":[],"research_disclaimer":"NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY"
                }
                """.formatted(reqRunId, reqSessionId, modelInfo[0], modelInfo[0], modelInfo[1], calSha, outputUri, sha);
    }

    @Test
    void oneOffQueueHeartbeatDbOutageResumesAfterSameTokenVerificationAndCompletes() throws Exception {
        Seeded seeded = seedRun(1);
        DurableInferenceQueueService queueSpy = Mockito.spy(
                isolatedQueueWithPolicy(new InferenceRetryPolicy(Clock.systemUTC(), bound -> 0L))
        );
        AtomicInteger renewCalls = new AtomicInteger(0);
        doAnswer(inv -> {
            if (renewCalls.incrementAndGet() == 1) {
                throw new CannotCreateTransactionException("One-off transient DB outage", new SQLException("reset", "08006"));
            }
            return inv.callRealMethod();
        }).when(queueSpy).renewLease(any(), any());

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/infer", ex -> {
            try {
                JsonNode reqJson = objectMapper.readTree(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                Thread.sleep(280L);
                String ok = writeValidSuccessResponseJson(
                        reqJson.get("run_id").asString(),
                        reqJson.get("session_id").asString(),
                        reqJson.get("output_npz_uri").asString(),
                        seeded.modelInfo()
                );
                byte[] out = ok.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                try (var os = ex.getResponseBody()) {
                    os.write(out);
                }
            } catch (Exception e) {
                ex.sendResponseHeaders(500, 0);
                ex.getResponseBody().close();
            }
        });
        server.start();

        InferenceOrchestrationService orchestrator = null;
        try {
            orchestrator = createOrchestrator(server.getAddress().getPort(), 5, Duration.ofSeconds(5),
                    queueSpy, gpuLeaseService, true);
            orchestrator.setHeartbeatPolicyForTesting(
                    Duration.ofMillis(70), Duration.ofSeconds(4), Duration.ofMillis(400), 2, Duration.ofMillis(40));

            orchestrator.drainTenantQueue(seeded.tenantId());

            Map<String, Object> row = readRow(seeded.tenantId(), seeded.runId());
            assertThat(row.get("job_status")).isEqualTo("COMPLETED");
            assertThat(row.get("attempt_count")).isEqualTo(1);
            assertThat(row.get("fencing_generation")).isEqualTo(1L);
            assertThat(String.valueOf(row.get("output_npz_uri")))
                    .startsWith("sessions/" + seeded.sessionId() + "/runs/" + seeded.runId() + "/published/");
            assertThat(blobStorage.exists(String.valueOf(row.get("output_npz_uri")))).isTrue();
            assertThat(renewCalls.get()).isGreaterThanOrEqualTo(2);
            assertThat(gpuLeaseService.inspectCurrentLease(seeded.tenantId()).leaseToken()).isNull();
        } finally {
            if (orchestrator != null) orchestrator.shutdownHeartbeatScheduler();
            server.stop(0);
        }
    }

    @Test
    void sustainedQueueHeartbeatDbOutageCancelsDownstreamBlocksPublishAndRetainsGpuLease() throws Exception {
        Seeded seeded = seedRun(1);
        DurableInferenceQueueService queueSpy = Mockito.spy(
                isolatedQueueWithPolicy(new InferenceRetryPolicy(Clock.systemUTC(), bound -> 0L))
        );
        doThrow(new CannotCreateTransactionException("Sustained DB outage", new SQLException("down", "08006")))
                .when(queueSpy).renewLease(any(), any());

        CountDownLatch inferEntered = new CountDownLatch(1);
        AtomicBoolean downstreamSawInterrupt = new AtomicBoolean(false);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/infer", ex -> {
            try {
                ex.getRequestBody().readAllBytes();
                inferEntered.countDown();
                Thread.sleep(3_000L);
                byte[] out = "{}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
            } catch (Exception ignored) {
                downstreamSawInterrupt.set(true);
            } finally {
                ex.close();
            }
        });
        server.start();

        InferenceOrchestrationService orchestrator = null;
        try {
            orchestrator = createOrchestrator(server.getAddress().getPort(), 10, Duration.ofSeconds(10),
                    queueSpy, gpuLeaseService, true);
            orchestrator.setHeartbeatPolicyForTesting(
                    Duration.ofMillis(60), Duration.ofMillis(800), Duration.ofMillis(300), 1, Duration.ofMillis(25));

            long started = System.currentTimeMillis();
            orchestrator.drainTenantQueue(seeded.tenantId());
            long elapsed = System.currentTimeMillis() - started;

            assertThat(inferEntered.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(elapsed).isLessThan(2_200L);

            verify(queueSpy, never()).publishVerifiedResultAndComplete(
                    any(), anyString(), anyString(), anyString(), any(), any(), anyString(), anyString(),
                    anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyList());

            Map<String, Object> row = readRow(seeded.tenantId(), seeded.runId());
            assertThat(row.get("job_status")).isNotEqualTo("COMPLETED");
            assertThat(row.get("output_npz_uri")).isNull();

            // Retained DB GPU lease blocks overlapping acquisition until expired & recovered
            assertThat(gpuLeaseService.inspectCurrentLease(seeded.tenantId()).leaseToken()).isNotNull();
            assertThat(gpuLeaseService.tryAcquire(seeded.tenantId(), "overlap-worker", Duration.ofSeconds(5))).isEmpty();

            expireRunLeaseDirectly(seeded.tenantId(), seeded.runId());
            expireGpuLeaseDirectly();
            var rec = orchestrator.executeIdempotentRecoveryPass();
            assertThat(rec.expiredGpuLeaseRecovered()).isTrue();
            assertThat(readRow(seeded.tenantId(), seeded.runId()).get("job_status")).isEqualTo("FAILED");
        } finally {
            if (orchestrator != null) orchestrator.shutdownHeartbeatScheduler();
            server.stop(0);
        }
    }

    @Test
    void gpuHeartbeatTransientOutageRecoversWhileAuthoritativeGpuLossAbortsWithoutReleasingNewOwner() throws Exception {
        // 1. One-off transient GPU heartbeat outage -> resumes CONFIRMED after DB verification and completes
        Seeded okRun = seedRun(1);
        GpuResourceLeaseService gpuSpy = Mockito.spy(gpuLeaseService);
        AtomicInteger gpuRenewCalls = new AtomicInteger(0);
        doAnswer(inv -> {
            if (gpuRenewCalls.incrementAndGet() == 1) {
                throw new CannotCreateTransactionException("Transient GPU heartbeat DB blip", new SQLException("timeout", "08006"));
            }
            return inv.callRealMethod();
        }).when(gpuSpy).renewLease(any(), any());

        CountDownLatch slowLossStarted = new CountDownLatch(1);
        AtomicBoolean slowLossSleep = new AtomicBoolean(false);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/infer", ex -> {
            try {
                JsonNode reqJson = objectMapper.readTree(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                if (slowLossSleep.get()) {
                    slowLossStarted.countDown();
                    Thread.sleep(2_500L);
                } else {
                    Thread.sleep(250L);
                }
                String ok = writeValidSuccessResponseJson(
                        reqJson.get("run_id").asString(),
                        reqJson.get("session_id").asString(),
                        reqJson.get("output_npz_uri").asString(),
                        okRun.modelInfo()
                );
                byte[] out = ok.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                try (var os = ex.getResponseBody()) {
                    os.write(out);
                }
            } catch (Exception e) {
                ex.close();
            }
        });
        server.start();

        InferenceOrchestrationService orch1 = null;
        InferenceOrchestrationService orch2 = null;
        try {
            orch1 = createOrchestrator(server.getAddress().getPort(), 5, Duration.ofSeconds(5),
                    queueService, gpuSpy, true);
            orch1.setHeartbeatPolicyForTesting(
                    Duration.ofMillis(70), Duration.ofSeconds(4), Duration.ofMillis(400), 2, Duration.ofMillis(30));
            orch1.drainTenantQueue(okRun.tenantId());

            assertThat(gpuRenewCalls.get()).isGreaterThanOrEqualTo(2);
            assertThat(readRow(okRun.tenantId(), okRun.runId()).get("job_status")).isEqualTo("COMPLETED");
            assertThat(gpuLeaseService.inspectCurrentLease(okRun.tenantId()).leaseToken()).isNull();

            // 2. Authoritative GPU lease takeover mid-inference -> StaleGpuLeaseException aborts Worker 1 cleanly & NEVER releases Worker 2's lease
            Seeded lostRun = seedRun(1);
            slowLossSleep.set(true);
            GpuResourceLeaseService gpuLossSpy = Mockito.spy(gpuLeaseService);
            DurableInferenceQueueService queueSpy2 = Mockito.spy(queueService);
            orch2 = createOrchestrator(server.getAddress().getPort(), 10, Duration.ofSeconds(10),
                    queueSpy2, gpuLossSpy, true);
            orch2.setHeartbeatPolicyForTesting(
                    Duration.ofMillis(60), Duration.ofSeconds(4), Duration.ofMillis(300), 1, Duration.ofMillis(25));

            InferenceOrchestrationService activeOrch2 = orch2;
            Thread workerThread = new Thread(() -> activeOrch2.drainTenantQueue(lostRun.tenantId()));
            workerThread.start();
            assertThat(slowLossStarted.await(5, TimeUnit.SECONDS)).isTrue();

            expireGpuLeaseDirectly();
            var newerGpuLease = gpuLeaseService.tryAcquire(lostRun.tenantId(), "new-authoritative-owner", Duration.ofSeconds(30))
                    .orElseThrow();

            workerThread.join(4_000L);
            assertThat(workerThread.isAlive()).isFalse();

            // Worker 2's newer GPU lease remains completely intact and un-released!
            var currentGpu = gpuLeaseService.inspectCurrentLease(lostRun.tenantId());
            assertThat(currentGpu.leaseToken()).isEqualTo(newerGpuLease.leaseToken());
            assertThat(currentGpu.fencingGeneration()).isEqualTo(newerGpuLease.fencingGeneration());
            verify(gpuLossSpy, never()).releaseLeaseSafely(any());
            verify(queueSpy2, never()).publishVerifiedResultAndComplete(
                    any(), anyString(), anyString(), anyString(), any(), any(), anyString(), anyString(),
                    anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyList());
        } finally {
            if (orch1 != null) orch1.shutdownHeartbeatScheduler();
            if (orch2 != null) orch2.shutdownHeartbeatScheduler();
            server.stop(0);
        }
    }

    @Test
    void workerOwnershipLossDuringSlowInferenceCancelsWaitDeletesStagingAndBlocksStalePublish() throws Exception {
        Seeded seeded = seedRun(2);
        DurableInferenceQueueService queueSpy = Mockito.spy(queueService);
        CountDownLatch slowInferStarted = new CountDownLatch(1);
        AtomicReference<String> worker1StagingKey = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/infer", ex -> {
            try {
                JsonNode reqJson = objectMapper.readTree(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                String outputUri = reqJson.get("output_npz_uri").asString();
                if (worker1StagingKey.compareAndSet(null, outputUri)) {
                    byte[] partial = "stale-worker-attempt1-npz".getBytes(StandardCharsets.UTF_8);
                    var staged = blobStorage.stageValidatedStream(new ByteArrayInputStream(partial), 4096, p -> 4000);
                    blobStorage.commitStagedBlob(staged, outputUri);
                    slowInferStarted.countDown();
                    Thread.sleep(2_500L);
                }
                String ok = writeValidSuccessResponseJson(
                        reqJson.get("run_id").asString(),
                        reqJson.get("session_id").asString(),
                        outputUri,
                        seeded.modelInfo()
                );
                byte[] out = ok.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                try (var os = ex.getResponseBody()) {
                    os.write(out);
                }
            } catch (Exception e) {
                ex.close();
            }
        });
        server.start();

        InferenceOrchestrationService orch = null;
        try {
            orch = createOrchestrator(server.getAddress().getPort(), 10, Duration.ofSeconds(10),
                    queueSpy, gpuLeaseService, true);
            orch.setHeartbeatPolicyForTesting(
                    Duration.ofMillis(60), Duration.ofSeconds(4), Duration.ofMillis(300), 1, Duration.ofMillis(25));

            InferenceOrchestrationService activeOrch = orch;
            Thread worker1Thread = new Thread(() -> activeOrch.drainTenantQueue(seeded.tenantId()));
            worker1Thread.start();
            assertThat(slowInferStarted.await(5, TimeUnit.SECONDS)).isTrue();

            // Authoritatively expire Worker 1's lease in PostgreSQL while slow inference runs
            expireRunLeaseDirectly(seeded.tenantId(), seeded.runId());

            worker1Thread.join(4_000L);
            assertThat(worker1Thread.isAlive()).isFalse();
            verify(queueSpy, never()).publishVerifiedResultAndComplete(
                    any(), anyString(), anyString(), anyString(), any(), any(), anyString(), anyString(),
                    anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyList());
            assertThat(blobStorage.exists(worker1StagingKey.get())).isFalse();
            assertThat(readRow(seeded.tenantId(), seeded.runId()).get("job_status")).isNotEqualTo("COMPLETED");
            assertThat(readRow(seeded.tenantId(), seeded.runId()).get("output_npz_uri")).isNull();
        } finally {
            if (orch != null) orch.shutdownHeartbeatScheduler();
            server.stop(0);
        }
    }

    @Test
    void slowInferenceBeyondReadTimeoutRetainsGpuRequiresExpiryAndReadinessBeforeNextRun() throws Exception {
        UUID tenant = UUID.randomUUID();
        Seeded slowRun1 = seedRunInTenant(tenant, true, 3, 0L);
        Seeded nextRun2 = seedRunInTenant(tenant, false, 1, 0L);

        AtomicBoolean slowCudaBusy = new AtomicBoolean(false);
        AtomicBoolean serviceReady = new AtomicBoolean(true);
        AtomicInteger inferCalls = new AtomicInteger(0);
        CountDownLatch slowCudaFinished = new CountDownLatch(1);
        AtomicReference<String> run1StagingKey = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/readiness", ex -> {
            ex.getRequestBody().readAllBytes();
            boolean ready = serviceReady.get();
            byte[] body = (ready ? "{\"status\":\"UP\"}" : "{\"status\":\"DOWN\"}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(ready ? 200 : 503, body.length);
            try (var os = ex.getResponseBody()) {
                os.write(body);
            }
        });
        server.createContext("/internal/v1/cuda-status", ex -> {
            ex.getRequestBody().readAllBytes();
            boolean busy = slowCudaBusy.get();
            byte[] body = ("{\"busy\":" + busy + "}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            try (var os = ex.getResponseBody()) {
                os.write(body);
            }
        });
        server.createContext("/internal/v1/infer", ex -> {
            int call = inferCalls.incrementAndGet();
            try {
                JsonNode reqJson = objectMapper.readTree(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                String reqRunId = reqJson.get("run_id").asString();
                String outputUri = reqJson.get("output_npz_uri").asString();
                if (call == 1) {
                    run1StagingKey.set(outputUri);
                    slowCudaBusy.set(true);
                    serviceReady.set(false);
                    try {
                        Thread.sleep(900L);
                    } finally {
                        slowCudaBusy.set(false);
                        slowCudaFinished.countDown();
                    }
                    String lateOk = writeValidSuccessResponseJson(reqRunId, reqJson.get("session_id").asString(), outputUri, slowRun1.modelInfo());
                    byte[] out = lateOk.getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, out.length);
                    ex.getResponseBody().write(out);
                    ex.close();
                    return;
                }
                String ok = writeValidSuccessResponseJson(reqRunId, reqJson.get("session_id").asString(), outputUri, nextRun2.modelInfo());
                byte[] out = ok.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                try (var os = ex.getResponseBody()) {
                    os.write(out);
                }
            } catch (Exception ignored) {
                ex.close();
            }
        });
        server.start();

        InferenceOrchestrationService orchestrator = null;
        InferenceOrchestrationService orchestrator2 = null;
        try {
            orchestrator = createOrchestrator(server.getAddress().getPort(), 5, Duration.ofMillis(250),
                    queueService, gpuLeaseService, true);
            long genBefore = gpuLeaseService.inspectCurrentLease(tenant).fencingGeneration();

            // 1. Run 1 times out mid-inference -> non-retryable FAILED & GPU lease RETAINED (Run 2 deferred without running!)
            orchestrator.drainTenantQueue(tenant);

            assertThat(inferCalls.get()).isEqualTo(1);
            Map<String, Object> row1 = readRow(tenant, slowRun1.runId());
            assertThat(row1.get("job_status")).isEqualTo("FAILED");
            assertThat(row1.get("error_code")).isEqualTo("INFERENCE_SERVICE_UNREACHABLE_OR_TIMEOUT");
            assertThat(readRow(tenant, nextRun2.runId()).get("job_status")).isEqualTo("QUEUED");
            assertThat(readRow(tenant, nextRun2.runId()).get("attempt_count")).isEqualTo(0);
            assertThat(gpuLeaseService.inspectCurrentLease(tenant).leaseToken()).isNotNull();

            // Stop initial orchestrator's background busy-poll timer before authoritative expiry check to avoid timer race
            orchestrator.shutdownHeartbeatScheduler();

            // Wait for Run 1 CUDA thread to exit while service readiness stays 503 DOWN
            assertThat(slowCudaFinished.await(3, TimeUnit.SECONDS)).isTrue();
            expireGpuLeaseDirectly();
            assertThat(gpuLeaseService.recoverExpiredGpuLease()).isTrue();

            // 2. Even after DB GPU lease recovery, Run 2 MUST NOT execute while /internal/v1/readiness is 503 DOWN
            orchestrator2 = createOrchestrator(server.getAddress().getPort(), 5, Duration.ofMillis(250),
                    queueService, gpuLeaseService, true);
            orchestrator2.drainTenantQueue(tenant);
            assertThat(inferCalls.get()).isEqualTo(1);
            assertThat(readRow(tenant, nextRun2.runId()).get("attempt_count")).isEqualTo(0);
            assertThat(gpuLeaseService.inspectCurrentLease(tenant).leaseToken()).isNull();

            // 3. Once service readiness returns 200 UP, Run 2 acquires next generation and completes
            serviceReady.set(true);
            long deadline = System.currentTimeMillis() + 4_000L;
            Map<String, Object> row2 = Map.of();
            while (System.currentTimeMillis() < deadline) {
                row2 = readRow(tenant, nextRun2.runId());
                if ("COMPLETED".equals(row2.get("job_status"))) {
                    break;
                }
                Thread.sleep(30L);
            }
            assertThat(row2.get("job_status")).isEqualTo("COMPLETED");
            assertThat(row2.get("attempt_count")).isEqualTo(1);
            assertThat(inferCalls.get()).isEqualTo(2);
            assertThat(gpuLeaseService.inspectCurrentLease(tenant).fencingGeneration()).isGreaterThan(genBefore + 1L);
            assertThat(readRow(tenant, slowRun1.runId()).get("output_npz_uri")).isNull();
        } finally {
            if (orchestrator != null) orchestrator.shutdownHeartbeatScheduler();
            if (orchestrator2 != null) orchestrator2.shutdownHeartbeatScheduler();
            server.stop(0);
        }
    }

    @Test
    void childProcessTerminationMidInferenceBlocksOverlapUntilAuthoritativeGpuRecovery() throws Exception {
        UUID tenant = UUID.randomUUID();
        Seeded crashedRun1 = seedRunInTenant(tenant, true, 1, 0L);
        Seeded cleanRun2 = seedRunInTenant(tenant, false, 1, 0L);

        AtomicInteger inferCalls = new AtomicInteger(0);
        List<String> executedRunIds = new java.util.concurrent.CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/infer", ex -> {
            inferCalls.incrementAndGet();
            try {
                JsonNode reqJson = objectMapper.readTree(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                String reqRunId = reqJson.get("run_id").asString();
                executedRunIds.add(reqRunId);
                String ok = writeValidSuccessResponseJson(
                        reqRunId,
                        reqJson.get("session_id").asString(),
                        reqJson.get("output_npz_uri").asString(),
                        cleanRun2.modelInfo()
                );
                byte[] out = ok.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                try (var os = ex.getResponseBody()) {
                    os.write(out);
                }
            } catch (Exception e) {
                ex.close();
            }
        });
        server.start();

        InferenceOrchestrationService orchestrator = null;
        InferenceOrchestrationService orchestrator2 = null;
        Process child = null;
        try {
            child = new ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Xmx128m",
                    "-cp", resolveChildClasspath(),
                    P2QcChildWorkerCrashHelper.class.getName(),
                    postgres.getJdbcUrl(),
                    APP_USER,
                    APP_PASS,
                    tempStorageRoot.toAbsolutePath().toString(),
                    tenant.toString(),
                    "CRASH_MID_INFERENCE"
            ).redirectErrorStream(true).start();
            String readyLine = awaitChildReady(child);
            assertThat(readyLine).startsWith("CHILD_READY:" + crashedRun1.runId() + ":");

            child.destroyForcibly();
            assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue();

            orchestrator = createOrchestrator(server.getAddress().getPort(), 5, Duration.ofSeconds(5),
                    queueService, gpuLeaseService, true);

            // 1. Prior to DB lease expiry, recovery leaves dead child's active GPU/run leases intact -> Run 2 CANNOT execute!
            var earlyRec = orchestrator.executeIdempotentRecoveryPass();
            assertThat(earlyRec.expiredGpuLeaseRecovered()).isFalse();
            assertThat(gpuLeaseService.inspectCurrentLease(tenant).leaseToken()).isNotNull();
            assertThat(inferCalls.get()).isZero();
            assertThat(readRow(tenant, cleanRun2.runId()).get("job_status")).isEqualTo("QUEUED");
            assertThat(readRow(tenant, crashedRun1.runId()).get("job_status")).isEqualTo("INFERRING");
            orchestrator.shutdownHeartbeatScheduler();

            // 2. Authoritative DB lease expiry -> recovery cleans GPU lease & marks crashed Run 1 FAILED -> Run 2 executes safely!
            expireRunLeaseDirectly(tenant, crashedRun1.runId());
            expireGpuLeaseDirectly();
            orchestrator2 = createOrchestrator(server.getAddress().getPort(), 5, Duration.ofSeconds(5),
                    queueService, gpuLeaseService, true);
            var rec = orchestrator2.executeIdempotentRecoveryPass();
            assertThat(rec.expiredGpuLeaseRecovered()).isTrue();
            assertThat(readRow(tenant, crashedRun1.runId()).get("job_status")).isEqualTo("FAILED");
            assertThat(readRow(tenant, crashedRun1.runId()).get("error_code")).isEqualTo("WORKER_LEASE_EXPIRED");

            long deadline = System.currentTimeMillis() + 4_000L;
            Map<String, Object> row2 = Map.of();
            while (System.currentTimeMillis() < deadline) {
                row2 = readRow(tenant, cleanRun2.runId());
                if ("COMPLETED".equals(row2.get("job_status"))) {
                    break;
                }
                Thread.sleep(30L);
            }
            assertThat(row2.get("job_status")).isEqualTo("COMPLETED");
            assertThat(inferCalls.get()).isEqualTo(1);
            assertThat(executedRunIds).containsExactly(cleanRun2.runId().toString());
        } finally {
            if (child != null && child.isAlive()) child.destroyForcibly();
            if (orchestrator != null) orchestrator.shutdownHeartbeatScheduler();
            if (orchestrator2 != null) orchestrator2.shutdownHeartbeatScheduler();
            server.stop(0);
        }
    }

    @Test
    void startupRecoveryTransientFailureFailsReadinessClosedThenRecoversWithoutRestartIncludingDelayedV14Retry() throws Exception {
        UUID tenant = UUID.randomUUID();
        Seeded delayedRun = seedRunInTenant(tenant, true, 3, 350L);

        DurableInferenceQueueService queueSpy = Mockito.spy(queueService);
        AtomicInteger discoverCalls = new AtomicInteger(0);
        doAnswer(inv -> {
            if (discoverCalls.incrementAndGet() == 1) {
                throw new CannotCreateTransactionException("Transient startup DB outage", new SQLException("down", "08006"));
            }
            return inv.callRealMethod();
        }).when(queueSpy).discoverActiveTenants();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/infer", ex -> {
            try {
                JsonNode reqJson = objectMapper.readTree(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                String ok = writeValidSuccessResponseJson(
                        reqJson.get("run_id").asString(),
                        reqJson.get("session_id").asString(),
                        reqJson.get("output_npz_uri").asString(),
                        delayedRun.modelInfo()
                );
                byte[] out = ok.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                try (var os = ex.getResponseBody()) {
                    os.write(out);
                }
            } catch (Exception e) {
                ex.close();
            }
        });
        server.start();

        InferenceOrchestrationService orchestrator = null;
        try {
            orchestrator = createOrchestrator(server.getAddress().getPort(), 5, Duration.ofSeconds(5),
                    queueSpy, gpuLeaseService, true);
            orchestrator.setStartupRecoveryPolicyForTesting(Duration.ofMillis(120), Duration.ofMillis(240), 4);

            // 1. Initial startup recovery fails transiently -> readiness fails closed (503) while liveness stays 200 UP
            orchestrator.recoverOrphanedRunsOnStartup();

            assertThat(orchestrator.getStartupRecoveryState().status())
                    .isEqualTo(InferenceOrchestrationService.StartupRecoveryStatus.RETRY_SCHEDULED);
            assertThat(orchestrator.getStartupRecoveryState().lastErrorCode())
                    .isEqualTo("STARTUP_RECOVERY_DB_TRANSIENT");
            assertThat(applicationAvailability.getLivenessState()).isEqualTo(LivenessState.CORRECT);
            assertThat(applicationAvailability.getReadinessState()).isEqualTo(ReadinessState.REFUSING_TRAFFIC);

            mockMvc.perform(get("/actuator/health/liveness"))
                    .andExpect(status().isOk())
                    .andExpect(content().json("{\"status\":\"UP\"}", true));
            mockMvc.perform(get("/actuator/health/readiness"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(content().json("{\"status\":\"OUT_OF_SERVICE\"}", true));

            // Guard blocks premature ACCEPTING_TRAFFIC while unresolved
            orchestrator.guardReadinessOnAvailabilityChange(
                    new AvailabilityChangeEvent<>(this, ReadinessState.ACCEPTING_TRAFFIC));
            assertThat(applicationAvailability.getReadinessState()).isEqualTo(ReadinessState.REFUSING_TRAFFIC);

            // 2. Bounded retry recovers automatically without restart, flips readiness 200 UP, and completes V14 delayed retry cleanly
            long deadline = System.currentTimeMillis() + 5_000L;
            while (System.currentTimeMillis() < deadline
                    && orchestrator.getStartupRecoveryState().status()
                    != InferenceOrchestrationService.StartupRecoveryStatus.COMPLETED) {
                Thread.sleep(25L);
            }

            assertThat(orchestrator.getStartupRecoveryState().status())
                    .isEqualTo(InferenceOrchestrationService.StartupRecoveryStatus.COMPLETED);
            assertThat(orchestrator.getStartupRecoveryState().attempts()).isEqualTo(2);
            assertThat(applicationAvailability.getReadinessState()).isEqualTo(ReadinessState.ACCEPTING_TRAFFIC);
            mockMvc.perform(get("/actuator/health/readiness"))
                    .andExpect(status().isOk())
                    .andExpect(content().json("{\"status\":\"UP\"}", true));

            // V14 delayed run becomes eligible after ~350ms and finishes COMPLETED cleanly
            long runDeadline = System.currentTimeMillis() + 5_000L;
            Map<String, Object> row = Map.of();
            while (System.currentTimeMillis() < runDeadline) {
                row = readRow(tenant, delayedRun.runId());
                if ("COMPLETED".equals(row.get("job_status"))) {
                    break;
                }
                Thread.sleep(30L);
            }
            assertThat(row.get("job_status")).isEqualTo("COMPLETED");
            assertThat(row.get("next_attempt_at")).isNull();
        } finally {
            if (orchestrator != null) orchestrator.shutdownHeartbeatScheduler();
            server.stop(0);
        }
    }

    @Test
    void repeatedRecoveryIsIdempotentWithoutDuplicateAuditsAndPreservesTenantRlsIsolation() throws Exception {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        Seeded orphanA = seedRunInTenant(tenantA, true, 1, 0L);
        Seeded cleanB = seedRunInTenant(tenantB, true, 1, 0L);

        // Claim orphanA, expire it cleanly so recovery Pass 1 transitions it to FAILED & records 1 audit event
        var claimedA = queueService.claimNextQueuedRun(tenantA, "crash-worker-a", Duration.ofSeconds(30)).orElseThrow();
        queueService.transitionStage(claimedA, DomainEnums.JobStatus.INFERRING);
        expireRunLeaseDirectly(tenantA, orphanA.runId());

        InferenceOrchestrationService orchestrator = createOrchestrator(
                8090, 5, Duration.ofSeconds(5), queueService, gpuLeaseService, false);
        try {
            int runAuditsBefore = countAuditActions(tenantA, "STARTUP_ORPHAN_RUN_RECOVERY");

            // 1. Tenant-scoped recovery isolates Tenant B from Tenant A mutations
            var tenantBOnly = queueService.recoverTenantRuns(tenantB);
            assertThat(tenantBOnly.untouchedUnclaimedQueued()).isEqualTo(1);
            assertThat(tenantBOnly.failedExpiredOrOrphanedRuns()).isZero();
            assertThat(readRow(tenantA, orphanA.runId()).get("job_status")).isEqualTo("INFERRING");

            // 2. First global recovery pass marks orphanA failed & creates exactly 1 audit event
            var pass1 = orchestrator.executeIdempotentRecoveryPass();
            assertThat(pass1.failedExpiredOrOrphanedRuns()).isGreaterThanOrEqualTo(1);
            assertThat(readRow(tenantA, orphanA.runId()).get("job_status")).isEqualTo("FAILED");
            assertThat(readRow(tenantA, orphanA.runId()).get("error_code")).isEqualTo("WORKER_LEASE_EXPIRED");
            assertThat(readRow(tenantB, cleanB.runId()).get("job_status")).isEqualTo("QUEUED");

            int runAuditsAfterPass1 = countAuditActions(tenantA, "STARTUP_ORPHAN_RUN_RECOVERY");
            int gpuAuditsAfterPass1 = countAuditActions(tenantA, "STARTUP_EXPIRED_GPU_LEASE_RECOVERY");
            assertThat(runAuditsAfterPass1).isEqualTo(runAuditsBefore + 1);

            // 3. Repeated recovery passes (2nd and 3rd) emit zero duplicate audit/result effects
            var pass2 = orchestrator.executeIdempotentRecoveryPass();
            var pass3 = orchestrator.executeIdempotentRecoveryPass();
            assertThat(pass2.requeuedExpiredQueued()).isZero();
            assertThat(pass2.failedExpiredOrOrphanedRuns()).isZero();
            assertThat(pass3.requeuedExpiredQueued()).isZero();
            assertThat(pass3.failedExpiredOrOrphanedRuns()).isZero();
            assertThat(countAuditActions(tenantA, "STARTUP_ORPHAN_RUN_RECOVERY")).isEqualTo(runAuditsAfterPass1);
            assertThat(countAuditActions(tenantA, "STARTUP_EXPIRED_GPU_LEASE_RECOVERY")).isEqualTo(gpuAuditsAfterPass1);

            // 4. Single-shot post-completion M3-C guard on recoverOrphanedRunsOnStartup remains preserved
            assertThatThrownBy(orchestrator::recoverOrphanedRunsOnStartup)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("already executed");

            // Clean up Tenant B's queued run so later recovery-all-tenants tests start with clean queues
            var cleanupB = queueService.claimNextQueuedRun(tenantB, "cleanup-worker-b", Duration.ofSeconds(10)).orElseThrow();
            queueService.handleRunExecutionFailure(cleanupB, new IllegalStateException("test-cleanup"),
                    InferenceRetryPolicy.ExecutionPhase.BEFORE_DISPATCH);
        } finally {
            orchestrator.shutdownHeartbeatScheduler();
        }
    }

    @Test
    void noPublicationWhenInferReturns200WhileOwnershipRemainsUncertain() throws Exception {
        Seeded seeded = seedRun(2);
        DurableInferenceQueueService queueSpy = Mockito.spy(
                isolatedQueueWithPolicy(new InferenceRetryPolicy(Clock.systemUTC(), bound -> 0L))
        );
        doThrow(new CannotCreateTransactionException("Transient DB outage through end of /infer",
                new SQLException("reset", "08006")))
                .when(queueSpy).renewLease(any(), any());

        AtomicReference<String> stagedUriRef = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/infer", ex -> {
            try {
                JsonNode reqJson = objectMapper.readTree(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                String outputUri = reqJson.get("output_npz_uri").asString();
                stagedUriRef.set(outputUri);
                Thread.sleep(160L);
                String ok = writeValidSuccessResponseJson(
                        reqJson.get("run_id").asString(),
                        reqJson.get("session_id").asString(),
                        outputUri,
                        seeded.modelInfo()
                );
                byte[] out = ok.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                try (var os = ex.getResponseBody()) {
                    os.write(out);
                }
            } catch (Exception e) {
                ex.close();
            }
        });
        server.start();

        InferenceOrchestrationService orchestrator = null;
        try {
            // Long 5s lease retains plenty of margin while heartbeat hits UNCERTAIN, then pre-publish DB verify still fails
            orchestrator = createOrchestrator(server.getAddress().getPort(), 5, Duration.ofSeconds(5),
                    queueSpy, gpuLeaseService, true);
            orchestrator.setHeartbeatPolicyForTesting(
                    Duration.ofMillis(50), Duration.ofSeconds(5), Duration.ofMillis(200), 0, Duration.ofMillis(20));

            orchestrator.drainTenantQueue(seeded.tenantId());

            verify(queueSpy, never()).publishVerifiedResultAndComplete(
                    any(), anyString(), anyString(), anyString(), any(), any(), anyString(), anyString(),
                    anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyList());

            Map<String, Object> row = readRow(seeded.tenantId(), seeded.runId());
            assertThat(row.get("job_status")).isEqualTo("INFERRING");
            assertThat(row.get("output_npz_uri")).isNull();
            assertThat(blobStorage.exists(stagedUriRef.get())).isFalse();
        } finally {
            if (orchestrator != null) orchestrator.shutdownHeartbeatScheduler();
            server.stop(0);
        }
    }

    private static String resolveChildClasspath() throws Exception {
        String explicit = System.getProperty("surefire.real.class.path");
        if (explicit != null && !explicit.isBlank()) {
            return explicit;
        }
        String cp = System.getProperty("java.class.path");
        if (!cp.contains(java.io.File.pathSeparator) && cp.endsWith(".jar")) {
            try (var jar = new java.util.jar.JarFile(cp)) {
                var manifest = jar.getManifest();
                if (manifest != null) {
                    String mfCp = manifest.getMainAttributes().getValue("Class-Path");
                    if (mfCp != null && !mfCp.isBlank()) {
                        List<String> entries = new ArrayList<>();
                        for (String token : mfCp.trim().split("\\s+")) {
                            entries.add(Path.of(java.net.URI.create(token)).toString());
                        }
                        return String.join(java.io.File.pathSeparator, entries);
                    }
                }
            }
        }
        return cp;
    }

    private static String awaitChildReady(Process child) throws Exception {
        BufferedReader reader = new BufferedReader(new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8));
        long deadline = System.currentTimeMillis() + 15_000L;
        StringBuilder output = new StringBuilder();
        while (System.currentTimeMillis() < deadline) {
            if (reader.ready()) {
                String line = reader.readLine();
                if (line != null) {
                    output.append(line).append('\n');
                    if (line.startsWith("CHILD_READY:")) {
                        return line;
                    }
                }
            }
            if (!child.isAlive()) {
                throw new IllegalStateException("Child process exited prematurely (" + child.exitValue() + "): " + output);
            }
            Thread.sleep(25L);
        }
        child.destroyForcibly();
        throw new IllegalStateException("Timed out waiting for CHILD_READY. Output: " + output);
    }
}
