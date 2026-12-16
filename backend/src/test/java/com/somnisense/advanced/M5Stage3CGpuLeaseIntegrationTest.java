package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.somnisense.advanced.config.AppProperties;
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
import com.somnisense.advanced.service.StreamValidator;
import com.somnisense.advanced.storage.BlobStoragePort;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.task.TaskExecutor;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * M5 Stage 3C Singleton GPU Lease & Timeout Integration Tests against PostgreSQL 19 (V1-V13 FORCE RLS).
 */
@SpringBootTest
@ActiveProfiles("local")
class M5Stage3CGpuLeaseIntegrationTest {

    private static final UUID TENANT_A = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final UUID TENANT_B = UUID.fromString("00000000-0000-4000-8000-0000000000c2");
    private static final UUID ADMIN_USER_ID = UUID.randomUUID();

    @TempDir
    static Path tempStorageRoot;

    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("somnisense_advanced")
            .withUsername("somnisense_pg_admin")
            .withPassword("m5_3c_admin_pwd");

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres.start();
        try (Connection conn = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement st = conn.createStatement()) {
            st.execute("CREATE ROLE somnisense_migrator WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'm5_3c_mig_pwd'");
            st.execute("CREATE ROLE somnisense_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'm5_3c_app_pwd'");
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
        reg.add("spring.datasource.username", () -> "somnisense_app");
        reg.add("spring.datasource.password", () -> "m5_3c_app_pwd");
        reg.add("spring.flyway.user", () -> "somnisense_migrator");
        reg.add("spring.flyway.password", () -> "m5_3c_mig_pwd");
        reg.add("somnisense.storage.root", () -> tempStorageRoot.toAbsolutePath().toString());
        reg.add("somnisense.security.local-jwt-secret", () -> "m5-3c-gpu-lease-local-jwt-secret-0123456789abcd");
        reg.add("somnisense.inference.enabled", () -> "false");
        reg.add("somnisense.simulator.enabled", () -> "false");
    }

    @Autowired GpuResourceLeaseService gpuLeaseService;
    @Autowired DurableInferenceQueueService durableQueueService;
    @Autowired AppProperties appProperties;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired PlatformTransactionManager txManager;
    @Autowired ObjectMapper objectMapper;
    @Autowired RecordingSessionRepository sessionRepository;
    @Autowired StreamAssetRepository streamAssetRepository;
    @Autowired SignalQualityAssessmentRepository qcRepository;
    @Autowired ModelVersionRepository modelVersionRepository;
    @Autowired PredictionRunRepository runRepository;
    @Autowired PredictedEventIntervalRepository eventRepository;
    @Autowired BlobStoragePort blobStorage;
    @Autowired StreamValidator streamValidator;
    @Autowired AuditService auditService;
    @Autowired @Qualifier("inferenceExecutor") TaskExecutor inferenceExecutor;
    @Autowired ObjectProvider<TenantRepository> tenantRepositoryProvider;
    @Autowired ObjectProvider<SessionTenantMapRepository> sessionTenantMapRepositoryProvider;

    @Test
    void springBootConfiguredTimeoutsReconcileRequestBelowRunTimeout() {
        assertThat(appProperties.inference().requestTimeoutSeconds()).isEqualTo(240);
        assertThat(appProperties.async().runTimeoutSeconds()).isEqualTo(300);
        assertThat(appProperties.inference().requestTimeoutSeconds())
                .isLessThan(appProperties.async().runTimeoutSeconds());
    }

    @Test
    void singletonGpuLeaseHandlesCompetingClaimsHeartbeatExpiryPreemptionStaleRejectionAndRecovery() throws Exception {
        // Ensure clean starting row (relative generation because singleton row persists across test methods)
        expireGpuLeaseDirectly();
        gpuLeaseService.recoverExpiredGpuLease();
        long baseGen = gpuLeaseService.inspectCurrentLease(TENANT_A).fencingGeneration();

        // 1. Two competing workers race to acquire primary_cuda_gpu -> strictly one wins
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        Callable<Optional<GpuResourceLeaseService.GpuLeaseHandle>> acquireTask = () -> {
            ready.countDown();
            start.await();
            return gpuLeaseService.tryAcquire(TENANT_A, "worker-" + Thread.currentThread().threadId(), Duration.ofSeconds(60));
        };
        Future<Optional<GpuResourceLeaseService.GpuLeaseHandle>> f1 = pool.submit(acquireTask);
        Future<Optional<GpuResourceLeaseService.GpuLeaseHandle>> f2 = pool.submit(acquireTask);
        ready.await();
        start.countDown();
        List<GpuResourceLeaseService.GpuLeaseHandle> acquired = new ArrayList<>();
        f1.get().ifPresent(acquired::add);
        f2.get().ifPresent(acquired::add);
        pool.shutdownNow();

        assertThat(acquired).hasSize(1);
        GpuResourceLeaseService.GpuLeaseHandle lease1 = acquired.get(0);
        assertThat(lease1.fencingGeneration()).isEqualTo(baseGen + 1L);

        // 2. While unexpired lease1 is active, Tenant B worker cannot preempt, and recovery leaves active lease alone
        assertThat(gpuLeaseService.tryAcquire(TENANT_B, "worker-b", Duration.ofSeconds(60))).isEmpty();
        assertThat(gpuLeaseService.recoverExpiredGpuLease()).isFalse();

        // 3. Valid heartbeat renewal extends expiry
        GpuResourceLeaseService.GpuLeaseHandle renewed = gpuLeaseService.renewLease(lease1, Duration.ofSeconds(120));
        assertThat(renewed.expiresAt()).isAfter(lease1.expiresAt());

        // 4. Stale token cannot renew or release
        GpuResourceLeaseService.GpuLeaseHandle forgedToken = new GpuResourceLeaseService.GpuLeaseHandle(
                TENANT_A, lease1.ownerId(), UUID.randomUUID(), lease1.fencingGeneration(), lease1.acquiredAt(), lease1.expiresAt()
        );
        assertThatThrownBy(() -> gpuLeaseService.renewLease(forgedToken, Duration.ofSeconds(60)))
                .isInstanceOf(GpuResourceLeaseService.StaleGpuLeaseException.class);
        assertThatThrownBy(() -> gpuLeaseService.releaseLease(forgedToken))
                .isInstanceOf(GpuResourceLeaseService.StaleGpuLeaseException.class);

        // 5. Simulate expiry -> Worker 2 acquires gen=2; stale Worker 1 (gen=1) cannot renew or clear Worker 2's lease
        expireGpuLeaseDirectly();
        assertThatThrownBy(() -> gpuLeaseService.renewLease(lease1, Duration.ofSeconds(60)))
                .isInstanceOf(GpuResourceLeaseService.StaleGpuLeaseException.class);

        GpuResourceLeaseService.GpuLeaseHandle lease2 =
                gpuLeaseService.tryAcquire(TENANT_B, "worker-2", Duration.ofSeconds(60)).orElseThrow();
        assertThat(lease2.fencingGeneration()).isEqualTo(baseGen + 2L);
        assertThat(lease2.leaseToken()).isNotEqualTo(lease1.leaseToken());

        assertThat(gpuLeaseService.releaseLeaseSafely(lease1)).isFalse();
        assertThat(gpuLeaseService.inspectCurrentLease(TENANT_B).leaseToken()).isEqualTo(lease2.leaseToken());

        // 6. Clean release by valid holder clears owner/token while preserving fencing_generation
        gpuLeaseService.releaseLease(lease2);
        var cleared = gpuLeaseService.inspectCurrentLease(TENANT_B);
        assertThat(cleared.leaseToken()).isNull();
        assertThat(cleared.ownerId()).isNull();
        assertThat(cleared.fencingGeneration()).isEqualTo(baseGen + 2L);

        // 7. Re-acquire, expire, verify normal worker release fails (must go via recovery or re-acquire),
        //    then verify startup recovery clears expired lease preserving gen and next acquire gets gen+1
        GpuResourceLeaseService.GpuLeaseHandle lease3 =
                gpuLeaseService.tryAcquire(TENANT_A, "worker-crash", Duration.ofSeconds(60)).orElseThrow();
        assertThat(lease3.fencingGeneration()).isEqualTo(baseGen + 3L);
        expireGpuLeaseDirectly();

        assertThatThrownBy(() -> gpuLeaseService.releaseLease(lease3))
                .isInstanceOf(GpuResourceLeaseService.StaleGpuLeaseException.class);
        assertThat(gpuLeaseService.recoverExpiredGpuLease()).isTrue();

        var postRecovery = gpuLeaseService.inspectCurrentLease(TENANT_A);
        assertThat(postRecovery.leaseToken()).isNull();
        assertThat(postRecovery.fencingGeneration()).isEqualTo(baseGen + 3L);

        GpuResourceLeaseService.GpuLeaseHandle lease4 =
                gpuLeaseService.tryAcquire(TENANT_A, "worker-post-recovery", Duration.ofSeconds(60)).orElseThrow();
        assertThat(lease4.fencingGeneration()).isEqualTo(baseGen + 4L);
        gpuLeaseService.releaseLease(lease4);
    }

    @Test
    void endToEndWorkerAcquiresGpuLeasePropagatesFencingHeadersRetriesOnCudaBusyAndReleasesLease() throws Exception {
        expireGpuLeaseDirectly();
        gpuLeaseService.recoverExpiredGpuLease();

        UUID isolatedTenant = UUID.randomUUID();
        UUID patientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();

        TransactionTemplate tx = new TransactionTemplate(txManager);
        String[] modelInfo = DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(isolatedTenant, ADMIN_USER_ID, "m5_3c_admin",
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", "m5_3c_admin"),
                () -> tx.execute(s -> {
                    jdbcTemplate.update(
                            "INSERT INTO public.tenants (tenant_id, tenant_slug, display_name, tenant_status) VALUES (?, ?, ?, 'ACTIVE')",
                            isolatedTenant, "slug-" + isolatedTenant.toString().substring(0, 8), "Stage 3C E2E Tenant"
                    );
                    jdbcTemplate.update(
                            "INSERT INTO public.patients (patient_id, patient_pseudonym, cohort_origin, tenant_id) VALUES (?, 'ADV_CE_30001', 'APSAA_V2', ?)",
                            patientId, isolatedTenant
                    );
                    jdbcTemplate.update(
                            "INSERT INTO public.recording_sessions (session_id, patient_id, tenant_id, owner_subject, duration_seconds, lifecycle_status, sync_contract, sync_slope, sync_intercept_s) "
                                    + "VALUES (?, ?, ?, 'm5_3c_res', 120.0, 'SYNC_AUDITED', 'CONTRACT_A_RETROSPECTIVE', 1.0, 0.0)",
                            sessionId, patientId, isolatedTenant
                    );
                    jdbcTemplate.update(
                            "INSERT INTO public.stream_assets (asset_id, session_id, stream_kind, storage_uri, sha256_hex, sample_rate_hz, byte_size) "
                                    + "VALUES (?, ?, 'RAW_AUDIO_WAV', ?, ?, 4000, 128), (?, ?, 'SPO2_1HZ_CSV', ?, ?, 1, 64)",
                            UUID.randomUUID(), sessionId, "sessions/" + sessionId + "/streams/audio.wav", "a".repeat(64),
                            UUID.randomUUID(), sessionId, "sessions/" + sessionId + "/streams/spo2.csv", "b".repeat(64)
                    );
                    Object[] mv = jdbcTemplate.queryForObject(
                            "SELECT model_version_id, model_tag, bundle_sha256, COALESCE(calibrator_sha256, '') FROM public.model_versions LIMIT 1",
                            (rs, idx) -> new Object[]{rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4)}
                    );
                    jdbcTemplate.update(
                            "INSERT INTO public.prediction_runs (run_id, session_id, model_version_id, job_status, calibration_status, sync_contract_used, operating_regime, qc_rule_profile, apply_quality_safety_rules, hysteresis_config, max_attempts) "
                                    + "VALUES (?, ?, ?, 'QUEUED', 'UNCALIBRATED_RAW', 'CONTRACT_A_RETROSPECTIVE', 'MAXF1', 'R6_Composite_Hardened6B', true, '{}'::jsonb, 2)",
                            runId, sessionId, mv[0]
                    );
                    return new String[]{String.valueOf(mv[1]), String.valueOf(mv[2]), String.valueOf(mv[3])};
                })
        );

        AtomicInteger calls = new AtomicInteger(0);
        List<String> seenTokens = new CopyOnWriteArrayList<>();
        List<Long> seenGens = new CopyOnWriteArrayList<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/infer", ex -> {
            String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            seenTokens.add(ex.getRequestHeaders().getFirst("X-GPU-Lease-Token"));
            seenGens.add(Long.parseLong(ex.getRequestHeaders().getFirst("X-GPU-Fencing-Generation")));

            int n = calls.incrementAndGet();
            if (n == 1) {
                byte[] busy = """
                        {"error_code":"CUDA_INFERENCE_BUSY","detail":"Primary CUDA inference slot is busy","request_id":"r1"}
                        """.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(503, busy.length);
                try (var os = ex.getResponseBody()) {
                    os.write(busy);
                }
                return;
            }

            try {
                JsonNode reqJson = objectMapper.readTree(reqBody);
                String outputUri = reqJson.get("output_npz_uri").asString();
                byte[] npzBytes = "stage3c-synthetic-npz-output".getBytes(StandardCharsets.UTF_8);
                String npzSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(npzBytes));
                var staged = blobStorage.stageValidatedStream(new ByteArrayInputStream(npzBytes), 4096, p -> 4000);
                blobStorage.commitStagedBlob(staged, outputUri);

                String calSha = modelInfo[2].isBlank() ? "c".repeat(64) : modelInfo[2];
                String ok = """
                        {
                          "run_id":"%s",
                          "session_id":"%s",
                          "patient_pseudonym":"ADV_CE_30001",
                          "cohort_origin":"APSAA_V2",
                          "model_tag":"%s",
                          "bundle_id":"%s",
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
                          "output_npz_uri":"%s",
                          "output_npz_sha256":"%s",
                          "n_seconds_total":120,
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
                        """.formatted(runId, sessionId, modelInfo[0], modelInfo[0], modelInfo[1], calSha, outputUri, npzSha);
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

        try {
            int port = server.getAddress().getPort();
            AppProperties localProps = new AppProperties(
                    appProperties.storage(),
                    appProperties.security(),
                    new AppProperties.AsyncProperties(1, 1, 4, 300),
                    new AppProperties.InferenceProperties(true, "http://127.0.0.1:" + port, "stage3c-internal-token-0123456789", 5, 240)
            );
            FastApiInferenceClient localClient = new FastApiInferenceClient(
                    RestClient.builder().baseUrl("http://127.0.0.1:" + port).build(),
                    localProps,
                    objectMapper
            );
            InferenceOrchestrationService localOrchestrator = new InferenceOrchestrationService(
                    sessionRepository,
                    streamAssetRepository,
                    qcRepository,
                    modelVersionRepository,
                    runRepository,
                    eventRepository,
                    blobStorage,
                    streamValidator,
                    localClient,
                    auditService,
                    localProps,
                    objectMapper,
                    inferenceExecutor,
                    txManager,
                    tenantRepositoryProvider,
                    sessionTenantMapRepositoryProvider
            );
            localOrchestrator.setDurableQueueService(durableQueueService);
            localOrchestrator.setGpuLeaseService(gpuLeaseService);
            localOrchestrator.setBusyRetryBackoffMillis(50L, 150L);

            localOrchestrator.drainTenantQueue(isolatedTenant);

            long deadline = System.currentTimeMillis() + 5_000L;
            String finalStatus = "QUEUED";
            while (System.currentTimeMillis() < deadline) {
                finalStatus = DbContextHolder.runWithContext(
                        DbExecutionContext.authenticatedUser(isolatedTenant, ADMIN_USER_ID, "m5_3c_admin",
                                Set.of("ROLE_system_admin"), "somnisense-local-dev", "m5_3c_admin"),
                        () -> tx.execute(s -> jdbcTemplate.queryForObject(
                                "SELECT job_status FROM public.prediction_runs WHERE run_id = ?", String.class, runId))
                );
                if ("COMPLETED".equals(finalStatus) || "FAILED".equals(finalStatus)) {
                    break;
                }
                Thread.sleep(50L);
            }

            assertThat(calls.get()).isEqualTo(2);
            assertThat(seenTokens).hasSize(2);
            assertThat(seenTokens.get(0)).isNotEqualTo(seenTokens.get(1));
            assertThat(seenGens.get(1)).isEqualTo(seenGens.get(0) + 1L);

            // GPU lease released cleanly after retry completion
            var afterLease = gpuLeaseService.inspectCurrentLease(isolatedTenant);
            assertThat(afterLease.leaseToken()).isNull();
            assertThat(afterLease.fencingGeneration()).isEqualTo(seenGens.get(1));

            assertThat(finalStatus).isEqualTo("COMPLETED");
            String committedOutputUri = DbContextHolder.runWithContext(
                    DbExecutionContext.authenticatedUser(isolatedTenant, ADMIN_USER_ID, "m5_3c_admin",
                            Set.of("ROLE_system_admin"), "somnisense-local-dev", "m5_3c_admin"),
                    () -> tx.execute(s -> jdbcTemplate.queryForObject(
                            "SELECT output_npz_uri FROM public.prediction_runs WHERE run_id = ?", String.class, runId))
            );
            assertThat(committedOutputUri)
                    .isNotNull()
                    .startsWith("sessions/" + sessionId + "/runs/" + runId + "/published/")
                    .endsWith(".npz");
            assertThat(blobStorage.exists(committedOutputUri)).isTrue();
            assertThat(blobStorage.exists("sessions/" + sessionId + "/runs/" + runId + ".npz")).isFalse();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void readTimeoutRetainsDbGpuLeaseBlocksImmediateOverlapAndRecoversAfterExpiry() throws Exception {
        expireGpuLeaseDirectly();
        gpuLeaseService.recoverExpiredGpuLease();

        UUID tenant = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        seedQueuedRun(tenant, sessionId, runId, "ADV_CE_30002", 3);

        CountDownLatch slowCudaFinished = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean insideSlowInfer = new java.util.concurrent.atomic.AtomicBoolean(false);
        HttpServer slowServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slowServer.createContext("/internal/v1/infer", ex -> {
            insideSlowInfer.set(true);
            ex.getRequestBody().readAllBytes();
            try {
                Thread.sleep(750L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                insideSlowInfer.set(false);
                slowCudaFinished.countDown();
            }
            try {
                byte[] ok = "{}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, ok.length);
                ex.getResponseBody().write(ok);
            } catch (Exception ignored) {
            } finally {
                ex.close();
            }
        });
        slowServer.createContext("/internal/v1/cuda-status", ex -> {
            ex.getRequestBody().readAllBytes();
            boolean busy = insideSlowInfer.get();
            byte[] body = ("{\"busy\":" + busy + "}").getBytes(StandardCharsets.UTF_8);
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
            AppProperties timeoutProps = new AppProperties(
                    appProperties.storage(),
                    appProperties.security(),
                    new AppProperties.AsyncProperties(1, 1, 4, 300),
                    new AppProperties.InferenceProperties(true, "http://127.0.0.1:" + port, "stage3c-internal-token-0123456789", 1, 5)
            );
            FastApiInferenceClient timeoutClient = new FastApiInferenceClient(
                    RestClient.builder().baseUrl("http://127.0.0.1:" + port).requestFactory(rf).build(),
                    timeoutProps,
                    objectMapper
            );
            InferenceOrchestrationService orchestrator = createTestOrchestrator(timeoutProps, timeoutClient);
            long genBefore = gpuLeaseService.inspectCurrentLease(tenant).fencingGeneration();

            orchestrator.drainTenantQueue(tenant);

            // 1. Read timeout is ambiguous mid-inference -> FAILED non-retryably (even with max_attempts=3)
            TransactionTemplate tx = new TransactionTemplate(txManager);
            String status = DbContextHolder.runWithContext(
                    DbExecutionContext.authenticatedUser(tenant, ADMIN_USER_ID, "m5_3c_admin",
                            Set.of("ROLE_system_admin"), "somnisense-local-dev", "m5_3c_admin"),
                    () -> tx.execute(s -> jdbcTemplate.queryForObject(
                            "SELECT job_status || ':' || COALESCE(error_code, '') || ':' || attempt_count FROM public.prediction_runs WHERE run_id = ?",
                            String.class, runId))
            );
            assertThat(status).isEqualTo("FAILED:INFERENCE_SERVICE_UNREACHABLE_OR_TIMEOUT:1");

            // 2. DB GPU lease MUST still be retained (not released while Python CUDA continues!)
            var retainedLease = gpuLeaseService.inspectCurrentLease(tenant);
            assertThat(retainedLease.leaseToken()).isNotNull();
            assertThat(retainedLease.fencingGeneration()).isEqualTo(genBefore + 1L);
            assertThat(gpuLeaseService.tryAcquire(tenant, "competing-worker", Duration.ofSeconds(60))).isEmpty();

            // 3. Wait for Python CUDA thread to finish, expire lease, recover safely preserving fencing_generation
            slowCudaFinished.await();
            expireGpuLeaseDirectly();
            assertThat(gpuLeaseService.recoverExpiredGpuLease()).isTrue();
            var recovered = gpuLeaseService.inspectCurrentLease(tenant);
            assertThat(recovered.leaseToken()).isNull();
            assertThat(recovered.fencingGeneration()).isEqualTo(genBefore + 1L);
        } finally {
            slowServer.stop(0);
        }
    }

    @Test
    void gpuLeaseBusyAndCudaBusyDoNotConsumeAttemptCountAndResumeQueueCleanly() throws Exception {
        expireGpuLeaseDirectly();
        gpuLeaseService.recoverExpiredGpuLease();

        UUID tenant = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        // max_attempts = 1 proves zero attempt_count consumption under both GPU_LEASE_BUSY and CUDA_INFERENCE_BUSY!
        String[] modelInfo = seedQueuedRun(tenant, sessionId, runId, "ADV_CE_30003", 1);

        AtomicInteger cudaBusyPolls = new AtomicInteger(0);
        AtomicInteger inferCalls = new AtomicInteger(0);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/cuda-status", ex -> {
            ex.getRequestBody().readAllBytes();
            boolean busy = cudaBusyPolls.incrementAndGet() <= 2;
            byte[] body = ("{\"busy\":" + busy + "}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            try (var os = ex.getResponseBody()) {
                os.write(body);
            }
        });
        server.createContext("/internal/v1/infer", ex -> {
            inferCalls.incrementAndGet();
            String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            try {
                JsonNode reqJson = objectMapper.readTree(reqBody);
                String outputUri = reqJson.get("output_npz_uri").asString();
                byte[] npzBytes = "stage3c-busy-resume-npz".getBytes(StandardCharsets.UTF_8);
                String npzSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(npzBytes));
                var staged = blobStorage.stageValidatedStream(new ByteArrayInputStream(npzBytes), 4096, p -> 4000);
                blobStorage.commitStagedBlob(staged, outputUri);

                String calSha = modelInfo[2].isBlank() ? "c".repeat(64) : modelInfo[2];
                String ok = """
                        {
                          "run_id":"%s","session_id":"%s","patient_pseudonym":"ADV_CE_30003","cohort_origin":"APSAA_V2",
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
                        """.formatted(runId, sessionId, modelInfo[0], modelInfo[0], modelInfo[1], calSha, outputUri, npzSha);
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

        try {
            int port = server.getAddress().getPort();
            AppProperties localProps = new AppProperties(
                    appProperties.storage(),
                    appProperties.security(),
                    new AppProperties.AsyncProperties(1, 1, 4, 300),
                    new AppProperties.InferenceProperties(true, "http://127.0.0.1:" + port, "stage3c-internal-token-0123456789", 5, 240)
            );
            FastApiInferenceClient localClient = new FastApiInferenceClient(
                    RestClient.builder().baseUrl("http://127.0.0.1:" + port).build(),
                    localProps,
                    objectMapper
            );
            InferenceOrchestrationService orchestrator = createTestOrchestrator(localProps, localClient);
            orchestrator.setBusyRetryBackoffMillis(80L, 160L);

            // Hold GPU lease from external worker first -> GPU_LEASE_BUSY must leave run QUEUED with attempt_count=0!
            GpuResourceLeaseService.GpuLeaseHandle externalHolder =
                    gpuLeaseService.tryAcquire(tenant, "external-holder", Duration.ofSeconds(60)).orElseThrow();
            orchestrator.drainTenantQueue(tenant);

            TransactionTemplate tx = new TransactionTemplate(txManager);
            String duringBusy = DbContextHolder.runWithContext(
                    DbExecutionContext.authenticatedUser(tenant, ADMIN_USER_ID, "m5_3c_admin",
                            Set.of("ROLE_system_admin"), "somnisense-local-dev", "m5_3c_admin"),
                    () -> tx.execute(s -> jdbcTemplate.queryForObject(
                            "SELECT job_status || ':' || attempt_count || ':' || (worker_lease_token IS NULL) FROM public.prediction_runs WHERE run_id = ?",
                            String.class, runId))
            );
            assertThat(duringBusy).isEqualTo("QUEUED:0:true");
            assertThat(inferCalls.get()).isZero();

            // Release external GPU lease -> bounded backoff wakes up, hits CUDA_INFERENCE_BUSY twice without consuming attempt_count, then completes!
            gpuLeaseService.releaseLease(externalHolder);

            long deadline = System.currentTimeMillis() + 8_000L;
            String finalState = "";
            while (System.currentTimeMillis() < deadline) {
                finalState = DbContextHolder.runWithContext(
                        DbExecutionContext.authenticatedUser(tenant, ADMIN_USER_ID, "m5_3c_admin",
                                Set.of("ROLE_system_admin"), "somnisense-local-dev", "m5_3c_admin"),
                        () -> tx.execute(s -> jdbcTemplate.queryForObject(
                                "SELECT job_status || ':' || attempt_count FROM public.prediction_runs WHERE run_id = ?",
                                String.class, runId))
                );
                if (finalState.startsWith("COMPLETED:") || finalState.startsWith("FAILED:")) {
                    break;
                }
                Thread.sleep(50L);
            }
            assertThat(cudaBusyPolls.get()).isGreaterThanOrEqualTo(3);
            assertThat(inferCalls.get()).isEqualTo(1);
            assertThat(finalState).isEqualTo("COMPLETED:1");
            assertThat(gpuLeaseService.inspectCurrentLease(tenant).leaseToken()).isNull();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void preInferFailureInLoadInputsReleasesPreAcquiredGpuLeaseImmediately() throws Exception {
        expireGpuLeaseDirectly();
        gpuLeaseService.recoverExpiredGpuLease();

        UUID tenant = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        seedQueuedRun(tenant, sessionId, runId, "ADV_CE_30004", 1);

        DurableInferenceQueueService spyQueue = org.mockito.Mockito.spy(durableQueueService);
        org.mockito.Mockito.doThrow(new RuntimeException("Simulated pre-infer input load failure"))
                .when(spyQueue).loadClaimedRunInputs(org.mockito.ArgumentMatchers.any());

        InferenceOrchestrationService orchestrator = createTestOrchestrator(appProperties, null);
        orchestrator.setDurableQueueService(spyQueue);

        orchestrator.drainTenantQueue(tenant);

        // Assert pre-acquired GPU lease WAS released cleanly despite pre-infer exception (no 60s leak!)
        var leaseAfter = gpuLeaseService.inspectCurrentLease(tenant);
        assertThat(leaseAfter.leaseToken()).isNull();
        assertThat(leaseAfter.ownerId()).isNull();

        TransactionTemplate tx = new TransactionTemplate(txManager);
        String status = DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(tenant, ADMIN_USER_ID, "m5_3c_admin",
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", "m5_3c_admin"),
                () -> tx.execute(s -> jdbcTemplate.queryForObject(
                        "SELECT job_status FROM public.prediction_runs WHERE run_id = ?", String.class, runId))
        );
        assertThat(status).isEqualTo("FAILED");
    }

    private InferenceOrchestrationService createTestOrchestrator(AppProperties props, FastApiInferenceClient client) {
        InferenceOrchestrationService orchestrator = new InferenceOrchestrationService(
                sessionRepository,
                streamAssetRepository,
                qcRepository,
                modelVersionRepository,
                runRepository,
                eventRepository,
                blobStorage,
                streamValidator,
                client,
                auditService,
                props,
                objectMapper,
                inferenceExecutor,
                txManager,
                tenantRepositoryProvider,
                sessionTenantMapRepositoryProvider
        );
        orchestrator.setDurableQueueService(durableQueueService);
        orchestrator.setGpuLeaseService(gpuLeaseService);
        return orchestrator;
    }

    private String[] seedQueuedRun(UUID tenantId, UUID sessionId, UUID runId, String pseudonym, int maxAttempts) {
        UUID patientId = UUID.randomUUID();
        TransactionTemplate tx = new TransactionTemplate(txManager);
        return DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(tenantId, ADMIN_USER_ID, "m5_3c_admin",
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", "m5_3c_admin"),
                () -> tx.execute(s -> {
                    jdbcTemplate.update(
                            "INSERT INTO public.tenants (tenant_id, tenant_slug, display_name, tenant_status) VALUES (?, ?, ?, 'ACTIVE') ON CONFLICT DO NOTHING",
                            tenantId, "slug-" + tenantId.toString().substring(0, 8), "Stage 3C Test Tenant"
                    );
                    jdbcTemplate.update(
                            "INSERT INTO public.patients (patient_id, patient_pseudonym, cohort_origin, tenant_id) VALUES (?, ?, 'APSAA_V2', ?)",
                            patientId, pseudonym, tenantId
                    );
                    jdbcTemplate.update(
                            "INSERT INTO public.recording_sessions (session_id, patient_id, tenant_id, owner_subject, duration_seconds, lifecycle_status, sync_contract, sync_slope, sync_intercept_s) "
                                    + "VALUES (?, ?, ?, 'm5_3c_res', 120.0, 'SYNC_AUDITED', 'CONTRACT_A_RETROSPECTIVE', 1.0, 0.0)",
                            sessionId, patientId, tenantId
                    );
                    jdbcTemplate.update(
                            "INSERT INTO public.stream_assets (asset_id, session_id, stream_kind, storage_uri, sha256_hex, sample_rate_hz, byte_size) "
                                    + "VALUES (?, ?, 'RAW_AUDIO_WAV', ?, ?, 4000, 128), (?, ?, 'SPO2_1HZ_CSV', ?, ?, 1, 64)",
                            UUID.randomUUID(), sessionId, "sessions/" + sessionId + "/streams/audio.wav", "a".repeat(64),
                            UUID.randomUUID(), sessionId, "sessions/" + sessionId + "/streams/spo2.csv", "b".repeat(64)
                    );
                    Object[] mv = jdbcTemplate.queryForObject(
                            "SELECT model_version_id, model_tag, bundle_sha256, COALESCE(calibrator_sha256, '') FROM public.model_versions LIMIT 1",
                            (rs, idx) -> new Object[]{rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4)}
                    );
                    jdbcTemplate.update(
                            "INSERT INTO public.prediction_runs (run_id, session_id, model_version_id, job_status, calibration_status, sync_contract_used, operating_regime, qc_rule_profile, apply_quality_safety_rules, hysteresis_config, max_attempts) "
                                    + "VALUES (?, ?, ?, 'QUEUED', 'UNCALIBRATED_RAW', 'CONTRACT_A_RETROSPECTIVE', 'MAXF1', 'R6_Composite_Hardened6B', true, '{}'::jsonb, ?)",
                            runId, sessionId, mv[0], maxAttempts
                    );
                    return new String[]{String.valueOf(mv[1]), String.valueOf(mv[2]), String.valueOf(mv[3])};
                })
        );
    }

    private void expireGpuLeaseDirectly() throws Exception {
        try (Connection conn = DriverManager.getConnection(postgres.getJdbcUrl(), "somnisense_app", "m5_3c_app_pwd")) {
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
            Thread.sleep(20);
        }
    }
}
