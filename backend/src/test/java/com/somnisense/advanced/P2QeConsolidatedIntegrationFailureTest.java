package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.somnisense.advanced.config.AppProperties;
import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.PredictionRunEntity;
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
import com.somnisense.advanced.storage.BlobStoragePort;
import com.somnisense.advanced.web.ApiDtos;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.task.TaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

/**
 * P2-QE Consolidated Integration & Failure Verification Suite.
 * Exercises cross-component interactions across P2-QB retry policy, V14 durable retry scheduling,
 * P2-QD ownership/heartbeat/readiness recovery, and P0 NEW-9 tenant queue coalescing on
 * isolated PostgreSQL 19.0 (V1-V14 FORCE RLS) without modifying production behavior.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class P2QeConsolidatedIntegrationFailureTest {

    private static final String APP_USER = "somnisense_app";
    private static final String APP_PASS = "p2qe_app_pwd";
    private static final String MIG_USER = "somnisense_migrator";
    private static final String MIG_PASS = "p2qe_mig_pwd";
    private static final String TEST_INTERNAL_TOKEN = "p2qe-internal-service-token-123456";
    private static final String TEST_MODEL_TAG = "P6B_Hardened6B_DualPath_PlattCal_v1";
    private static final UUID ADMIN_USER_ID = UUID.randomUUID();
    private static final AtomicInteger PSEUDONYM_SEQ = new AtomicInteger(20000);

    @TempDir
    static Path tempStorageRoot;

    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("somnisense_advanced")
            .withUsername("somnisense_pg_admin")
            .withPassword("p2qe_admin_pwd");

    private static HttpServer fastApiServer;
    private static int fastApiPort;
    private static final AtomicLong INFER_SLEEP_MS = new AtomicLong(40L);
    private static final AtomicInteger READINESS_503_REMAINING = new AtomicInteger(0);
    private static final AtomicBoolean READINESS_FORCED_DOWN = new AtomicBoolean(false);
    private static final AtomicInteger ACTIVE_INFER = new AtomicInteger(0);
    private static final AtomicInteger MAX_OBSERVED_CONCURRENT_INFER = new AtomicInteger(0);
    private static final AtomicReference<CountDownLatch> NEXT_INFER_ENTERED_LATCH = new AtomicReference<>();
    private static final AtomicReference<CountDownLatch> NEXT_INFER_RELEASE_LATCH = new AtomicReference<>();
    private static final List<Long> OBSERVED_GPU_FENCING_GENS = Collections.synchronizedList(new ArrayList<>());

    @BeforeAll
    static void startInfra() throws Exception {
        postgres.start();
        try (Connection conn = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement st = conn.createStatement()) {
            st.execute("CREATE ROLE " + MIG_USER + " WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD '" + MIG_PASS + "'");
            st.execute("CREATE ROLE " + APP_USER + " WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD '" + APP_PASS + "'");
            st.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC");
            st.execute("REVOKE ALL ON DATABASE somnisense_advanced FROM PUBLIC");
            st.execute("ALTER DATABASE somnisense_advanced OWNER TO " + MIG_USER);
            st.execute("ALTER SCHEMA public OWNER TO " + MIG_USER);
            st.execute("GRANT CONNECT ON DATABASE somnisense_advanced TO " + MIG_USER + ", " + APP_USER);
            st.execute("GRANT USAGE, CREATE ON SCHEMA public TO " + MIG_USER);
            st.execute("GRANT USAGE ON SCHEMA public TO " + APP_USER);
        }

        fastApiServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
        fastApiServer.setExecutor(Executors.newCachedThreadPool());
        fastApiPort = fastApiServer.getAddress().getPort();

        fastApiServer.createContext("/internal/v1/readiness", ex -> {
            ex.getRequestBody().readAllBytes();
            boolean forceDown = READINESS_FORCED_DOWN.get();
            int remaining = READINESS_503_REMAINING.get();
            if (forceDown || (remaining > 0 && READINESS_503_REMAINING.decrementAndGet() >= 0)) {
                sendJson(ex, 503, "{\"status\":\"DOWN\"}");
                return;
            }
            sendJson(ex, 200, "{\"status\":\"UP\"}");
        });

        fastApiServer.createContext("/internal/v1/cuda-status", ex -> {
            ex.getRequestBody().readAllBytes();
            boolean busy = ACTIVE_INFER.get() > 0;
            sendJson(ex, 200, "{\"busy\":" + busy + "}");
        });

        fastApiServer.createContext("/internal/v1/quality-audit", ex -> {
            String reqStr = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String sid = extractJsonString(reqStr, "session_id");
            String body = """
                    {
                      "session_id": "%s",
                      "qc_schema_version": "phase6b_qc_24_v1",
                      "qc_rule_profile": "R6_Composite_Hardened6B",
                      "audio_present": true,
                      "spo2_present": true,
                      "sample_rate_hz_input": 4000,
                      "sample_rate_hz_canonical": 4000,
                      "n_seconds_audio": 60,
                      "n_seconds_spo2": 60,
                      "n_seconds_evaluated": 60,
                      "valid_audio_pct": 100.0,
                      "effective_audio_pct": 98.5,
                      "valid_spo2_pct": 100.0,
                      "clipped_masked_pct": 0.0,
                      "rule_masked_pct": 1.5,
                      "zero_pct": 0.0,
                      "silence_pct": 0.0,
                      "spectral_flatness_mean": 0.12,
                      "stream_quality_flag": "OK",
                      "sync_slope_used": 1.0,
                      "sync_intercept_s_used": 0.0,
                      "feature_quantiles": {"qc6b_clip_frac_30s_rail": {"support_s": 30.0, "p0": 0.0, "p50": 0.0, "p95": 0.0, "p99": 0.0, "p100": 0.0}},
                      "research_disclaimer": "NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY"
                    }
                    """.formatted(sid);
            sendJson(ex, 200, body);
        });

        fastApiServer.createContext("/internal/v1/infer", ex -> {
            int current = ACTIVE_INFER.incrementAndGet();
            MAX_OBSERVED_CONCURRENT_INFER.accumulateAndGet(current, Math::max);
            try {
                String genHdr = ex.getRequestHeaders().getFirst("X-GPU-Fencing-Generation");
                if (genHdr != null && !genHdr.isBlank()) {
                    OBSERVED_GPU_FENCING_GENS.add(Long.parseLong(genHdr.trim()));
                }
                String reqStr = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);

                CountDownLatch entered = NEXT_INFER_ENTERED_LATCH.getAndSet(null);
                if (entered != null) {
                    entered.countDown();
                }
                CountDownLatch release = NEXT_INFER_RELEASE_LATCH.getAndSet(null);
                if (release != null) {
                    release.await(15, TimeUnit.SECONDS);
                }

                long sleepMs = INFER_SLEEP_MS.get();
                if (sleepMs > 0) {
                    Thread.sleep(sleepMs);
                }
                String runId = extractJsonString(reqStr, "run_id");
                String sid = extractJsonString(reqStr, "session_id");
                String pseudo = extractJsonString(reqStr, "patient_pseudonym");
                String cohort = extractJsonString(reqStr, "cohort_origin");
                String outUri = extractJsonString(reqStr, "output_npz_uri");
                String reqBundleSha = extractJsonString(reqStr, "bundle_sha256");
                String reqCalSha = extractJsonString(reqStr, "calibrator_sha256");
                Path npzFile = tempStorageRoot.resolve(outUri).normalize();
                Files.createDirectories(npzFile.getParent());
                byte[] content = ("PK_FAKE_NPZ_P2QE_" + runId).getBytes(StandardCharsets.UTF_8);
                Files.write(npzFile, content);
                String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
                String body = """
                        {
                          "run_id": "%s",
                          "session_id": "%s",
                          "patient_pseudonym": "%s",
                          "cohort_origin": "%s",
                          "model_tag": "%s",
                          "bundle_id": "%s",
                          "bundle_sha256": "%s",
                          "calibrator_sha256": "%s",
                          "aggregation_policy": "paired_4fold_calibrated_prob_mean",
                          "folds_executed": [0, 1, 2, 3],
                          "operating_regime": "MAXF1",
                          "hysteresis_used": {"smooth_s": 1, "t_enter": 0.45, "t_exit": 0.30, "merge_gap_s": 5, "min_dur_s": 10.0},
                          "calibration_mode": "CALIBRATED_TRAIN_ONLY",
                          "qc_rule_profile": "R6_Composite_Hardened6B",
                          "apply_quality_safety_rules": true,
                          "sync_contract_used": "CONTRACT_A_RETROSPECTIVE",
                          "output_npz_uri": "%s",
                          "output_npz_sha256": "%s",
                          "n_seconds_total": 60,
                          "n_seconds_abstained": 0,
                          "abstained_full": false,
                          "abstain_pct": 0.0,
                          "valid_phys_pct": 100.0,
                          "valid_audio_pct": 100.0,
                          "effective_audio_pct": 98.5,
                          "rule_masked_pct": 1.5,
                          "mean_gate_phys": 1.12,
                          "mean_gate_audio": 0.87,
                          "max_gate_audio_observed": 1.45,
                          "event_rate_per_valid_hour": 60.0,
                          "hard_quality_masked_reasons": [],
                          "predicted_events": [{"onset_rel_s":10.0,"offset_rel_s":26.0,"duration_s":16.0,"peak_prob":0.91,"mean_prob":0.84,"modality_mode":"MULTIMODAL"}],
                          "research_disclaimer": "NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY"
                        }
                        """.formatted(
                        runId,
                        sid,
                        pseudo.isEmpty() ? "ADV_PQE_20000" : pseudo,
                        cohort.isEmpty() ? "APSAA_V2" : cohort,
                        TEST_MODEL_TAG,
                        TEST_MODEL_TAG,
                        reqBundleSha,
                        reqCalSha.isEmpty() ? "c".repeat(64) : reqCalSha,
                        outUri,
                        sha
                );
                sendJson(ex, 200, body);
            } catch (Exception e) {
                try {
                    sendJson(ex, 500, "{\"error_code\":\"ERR\"}");
                } catch (IOException ignored) {
                }
            } finally {
                ACTIVE_INFER.decrementAndGet();
            }
        });
        fastApiServer.start();
    }

    @AfterAll
    static void stopInfra() {
        DbContextHolder.clear();
        if (fastApiServer != null) fastApiServer.stop(0);
        postgres.stop();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry reg) {
        reg.add("spring.datasource.url", postgres::getJdbcUrl);
        reg.add("spring.flyway.enabled", () -> true);
        reg.add("spring.datasource.username", () -> APP_USER);
        reg.add("spring.datasource.password", () -> APP_PASS);
        reg.add("spring.datasource.hikari.maximum-pool-size", () -> "10");
        reg.add("spring.datasource.hikari.minimum-idle", () -> "2");
        reg.add("spring.flyway.user", () -> MIG_USER);
        reg.add("spring.flyway.password", () -> MIG_PASS);
        reg.add("somnisense.storage.root", () -> tempStorageRoot.toAbsolutePath().toString());
        reg.add("somnisense.security.local-jwt-secret", () -> "p2qe-local-jwt-hmac-secret-0123456789abcdef");
        reg.add("somnisense.inference.enabled", () -> "true");
        reg.add("somnisense.inference.base-url", () -> "http://127.0.0.1:" + fastApiPort);
        reg.add("somnisense.inference.internal-service-token", () -> TEST_INTERNAL_TOKEN);
        reg.add("somnisense.async.core-pool-size", () -> "1");
        reg.add("somnisense.async.max-pool-size", () -> "1");
        reg.add("somnisense.async.queue-capacity", () -> "2");
    }

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired PlatformTransactionManager txManager;
    @Autowired AuditService auditService;
    @Autowired RecordingSessionRepository sessionRepository;
    @Autowired SignalQualityAssessmentRepository qcRepository;
    @Autowired ModelVersionRepository modelVersionRepository;
    @Autowired PredictionRunRepository runRepository;
    @Autowired PredictedEventIntervalRepository eventRepository;
    @Autowired StreamAssetRepository streamAssetRepository;
    @Autowired BlobStoragePort blobStorage;
    @Autowired StreamValidator streamValidator;
    @Autowired FastApiInferenceClient fastApiClient;
    @Autowired AppProperties appProperties;
    @Autowired TenantRepository tenantRepository;
    @Autowired ObjectProvider<TenantRepository> tenantRepositoryProvider;
    @Autowired ObjectProvider<SessionTenantMapRepository> sessionTenantMapRepositoryProvider;
    @Autowired DurableInferenceQueueService queueService;
    @Autowired GpuResourceLeaseService gpuLeaseService;
    @Autowired InferenceOrchestrationService liveOrchestrationService;

    @BeforeEach
    void resetTestControls() throws Exception {
        READINESS_FORCED_DOWN.set(false);
        READINESS_503_REMAINING.set(0);
        INFER_SLEEP_MS.set(40L);
        MAX_OBSERVED_CONCURRENT_INFER.set(0);
        NEXT_INFER_ENTERED_LATCH.set(null);
        NEXT_INFER_RELEASE_LATCH.set(null);
        queueService.setRetryPolicy(new InferenceRetryPolicy());
        liveOrchestrationService.setBusyRetryBackoffMillis(2_000L, 15_000L);
        expireGpuLeaseDirectly();
        gpuLeaseService.recoverExpiredGpuLease();
    }

    @AfterEach
    void restoreSharedState() throws Exception {
        READINESS_FORCED_DOWN.set(false);
        READINESS_503_REMAINING.set(0);
        NEXT_INFER_ENTERED_LATCH.set(null);
        NEXT_INFER_RELEASE_LATCH.set(null);
        queueService.setRetryPolicy(new InferenceRetryPolicy());
        liveOrchestrationService.setBusyRetryBackoffMillis(2_000L, 15_000L);
        expireGpuLeaseDirectly();
        gpuLeaseService.recoverExpiredGpuLease();
    }

    @Test
    void combinedScenario1_4_5_gpuBusyAndReadinessUnavailableDeferThenDelayedV14RetryDrainsThroughNew9Coalescing()
            throws Exception {
        String adminJwt = mintLocalToken("pqe_s145_admin", "system_admin");
        UUID tenantA = createTenant(adminJwt, "pqe_s145_a_" + shortId());
        UUID tenantB = createTenant(adminJwt, "pqe_s145_b_" + shortId());

        String resASub = "pqe_s145_ra";
        String resBSub = "pqe_s145_rb";
        String resAJwt = mintLocalToken(resASub, "researcher_analyst");
        String resBJwt = mintLocalToken(resBSub, "researcher_analyst");
        grantResearcherMembership(adminJwt, tenantA, resASub);
        grantResearcherMembership(adminJwt, tenantB, resBSub);

        UUID sidA = createReadySessionViaMvc(resAJwt, tenantA, "ADV_PQE_" + PSEUDONYM_SEQ.incrementAndGet());
        UUID sidB1 = createReadySessionViaMvc(resBJwt, tenantB, "ADV_PQE_" + PSEUDONYM_SEQ.incrementAndGet());
        UUID sidB2 = createReadySessionViaMvc(resBJwt, tenantB, "ADV_PQE_" + PSEUDONYM_SEQ.incrementAndGet());

        ThreadPoolTaskExecutor orchAExec = newBoundedExecutor("pqe-s145a-");
        ThreadPoolTaskExecutor bounded = newBoundedExecutor("pqe-s145b-");
        AtomicBoolean failB1FirstAttempt = new AtomicBoolean(false);
        AtomicReference<UUID> b1RunIdRef = new AtomicReference<>();
        AtomicInteger b1ConnectFailCount = new AtomicInteger();

        // Fail Run B1 attempt 1 cleanly BEFORE dispatch after GPU busy + readiness checks have already passed
        RestClient plainRest = RestClient.builder().baseUrl("http://127.0.0.1:" + fastApiPort).build();
        AppProperties localInfProps = new AppProperties(
                appProperties.storage(),
                appProperties.security(),
                new AppProperties.AsyncProperties(1, 1, 2, 300),
                new AppProperties.InferenceProperties(true, "http://127.0.0.1:" + fastApiPort, TEST_INTERNAL_TOKEN, 2, 10)
        );
        FastApiInferenceClient testClient = new FastApiInferenceClient(plainRest, localInfProps, objectMapper) {
            @Override
            public FastApiInferResponse inferWithGpuLease(
                    FastApiInferRequest req,
                    UUID gpuLeaseToken,
                    Long gpuFencingGeneration
            ) {
                if (b1RunIdRef.get() != null
                        && b1RunIdRef.get().equals(req.run_id())
                        && failB1FirstAttempt.compareAndSet(true, false)) {
                    b1ConnectFailCount.incrementAndGet();
                    throw new InferenceConnectException("Simulated pre-dispatch connect failure");
                }
                return super.inferWithGpuLease(req, gpuLeaseToken, gpuFencingGeneration);
            }
        };

        // Use deterministic 900ms (in nanoseconds) V14 retry delay so Run B2 completes cleanly before B1 next_attempt_at elapses
        queueService.setRetryPolicy(new InferenceRetryPolicy(Clock.systemUTC(), bound -> Math.min(bound - 1, Duration.ofMillis(900).toNanos())));

        InferenceOrchestrationService orchA = null;
        InferenceOrchestrationService orch = null;
        try {
            // Separate worker instance holds primary_cuda_gpu for Tenant A while orch runs Tenant B (real cross-worker GPU_LEASE_BUSY!)
            orchA = createOrchestrator(orchAExec, queueService, gpuLeaseService, fastApiClient);
            orch = createOrchestrator(bounded, queueService, gpuLeaseService, testClient);
            orch.setBusyRetryBackoffMillis(40L, 80L);

            // 1. Hold Tenant A inside /infer so Tenant B hits real PostgreSQL GPU_LEASE_BUSY (Scenario 4)
            CountDownLatch aInInfer = new CountDownLatch(1);
            CountDownLatch releaseA = new CountDownLatch(1);
            NEXT_INFER_ENTERED_LATCH.set(aInInfer);
            NEXT_INFER_RELEASE_LATCH.set(releaseA);

            int genStart = OBSERVED_GPU_FENCING_GENS.size();
            UUID runAId = enqueueDirect(orchA, tenantA, sidA, resASub);
            assertThat(aInInfer.await(10, TimeUnit.SECONDS)).isTrue();

            // Enqueue B1 while Tenant A holds primary_cuda_gpu -> Tenant B enters drain and hits real GPU_LEASE_BUSY!
            failB1FirstAttempt.set(true);
            UUID runB1Id = enqueueDirect(orch, tenantB, sidB1, resBSub);
            b1RunIdRef.set(runB1Id);
            setRunMaxAttempts(tenantB, runB1Id, 3);

            // Allow Run B1 enough time while GPU is busy to confirm zero failure & zero attempt consumption
            Thread.sleep(140L);
            RunSnapshot midBusy = readRunSnapshot(tenantB, runB1Id);
            assertThat(midBusy.status()).isEqualTo("QUEUED");
            assertThat(midBusy.attemptCount()).isZero();
            assertThat(midBusy.errorCode()).isNull();

            // Arm READINESS 503 x 2 right as Tenant A finishes -> Run B1 next acquires GPU, hits READINESS 503 (releases GPU), then connects & fails!
            READINESS_503_REMAINING.set(2);
            releaseA.countDown();
            waitForRunCompleted(tenantA, runAId, 10_000L);

            // Wait until Run B1 has failed attempt 1 transiently -> V14 atomic requeue with next_attempt_at set & worker_lease_token=NULL
            AtomicReference<RunSnapshot> lastB1 = new AtomicReference<>();
            waitUntil(() -> {
                RunSnapshot s = readRunSnapshot(tenantB, runB1Id);
                lastB1.set(s);
                return s.attemptCount() == 1 && "QUEUED".equals(s.status()) && s.nextAttemptAtNotNull();
            }, 10_000L, () -> "runB1Id=" + runB1Id + " last=" + lastB1.get() + " connectFails=" + b1ConnectFailCount.get());

            RunSnapshot afterTransient = readRunSnapshot(tenantB, runB1Id);
            assertThat(b1ConnectFailCount.get()).isEqualTo(1);
            assertThat(afterTransient.workerLeaseToken()).isNull();
            assertThat(afterTransient.errorCode()).isEqualTo("INFERENCE_SERVICE_UNREACHABLE_OR_TIMEOUT");

            // Verify no GPU lease leaked during readiness unavailability or transient requeue
            var idleGpu = gpuLeaseService.inspectCurrentLease(tenantB);
            assertThat(idleGpu.leaseToken()).isNull();

            // Scenario 1: Enqueue Run B2 in the SAME Tenant B BEFORE B1's V14 next_attempt_at elapses!
            // Run B2 MUST complete while B1 stays QUEUED at attemptCount=1 (zero premature retry)!
            UUID runB2Id = enqueueDirect(orch, tenantB, sidB2, resBSub);
            RunSnapshot b2Done = waitForRunCompleted(tenantB, runB2Id, 10_000L);
            assertThat(b2Done.attemptCount()).isEqualTo(1);
            RunSnapshot b1BeforeElapse = readRunSnapshot(tenantB, runB1Id);
            assertThat(b1BeforeElapse.status()).isEqualTo("QUEUED");
            assertThat(b1BeforeElapse.attemptCount()).isEqualTo(1);

            // Verify B1's V14 delayed retry later fires via NEW-9 coalescing and completes (attemptCount=2)
            RunSnapshot b1Done = waitForRunCompleted(tenantB, runB1Id, 10_000L);
            assertThat(b1Done.attemptCount()).isEqualTo(2);
            assertThat(b1Done.errorCode()).isNull();

            assertThat(MAX_OBSERVED_CONCURRENT_INFER.get()).isEqualTo(1);
            assertStrictlyIncreasing(OBSERVED_GPU_FENCING_GENS.subList(genStart, OBSERVED_GPU_FENCING_GENS.size()));

            // Cross-tenant RLS verification
            Optional<PredictionRunEntity> crossRead = DbContextHolder.runWithContext(
                    DbExecutionContext.authenticatedUser(tenantA, UUID.randomUUID(), resASub,
                            Set.of("ROLE_researcher_analyst"), "somnisense-local-dev", resASub),
                    () -> new TransactionTemplate(txManager).execute(s -> runRepository.findById(runB1Id))
            );
            assertThat(crossRead).isEmpty();
        } finally {
            if (orchA != null) orchA.shutdownHeartbeatScheduler();
            if (orch != null) orch.shutdownHeartbeatScheduler();
            orchAExec.shutdown();
            bounded.shutdown();
        }
    }

    @Test
    void combinedScenario2_3_concurrentMultiTenantSaturationAndDrainExitRaceWithMixedDelayedRetry() throws Exception {
        INFER_SLEEP_MS.set(70L);
        String adminJwt = mintLocalToken("pqe_s23_admin", "system_admin");
        List<UUID> tenants = new ArrayList<>();
        List<UUID> sessions = new ArrayList<>();
        List<String> subjects = new ArrayList<>();

        for (int i = 0; i < 8; i++) {
            UUID tid = createTenant(adminJwt, "pqe_s23_t" + i + "_" + shortId());
            String sub = "pqe_s23_res_" + i;
            String jwt = mintLocalToken(sub, "researcher_analyst");
            grantResearcherMembership(adminJwt, tid, sub);
            tenants.add(tid);
            sessions.add(createReadySessionViaMvc(jwt, tid, "ADV_PQE_" + PSEUDONYM_SEQ.incrementAndGet()));
            subjects.add(sub);
        }
        // Additional sessions in T0 for drain-exit race (Run T0_Race2) and delayed V14 retry (Run T0_Delayed)
        String t0Jwt = mintLocalToken(subjects.get(0), "researcher_analyst");
        UUID t0Race2Sid = createReadySessionViaMvc(t0Jwt, tenants.get(0), "ADV_PQE_" + PSEUDONYM_SEQ.incrementAndGet());
        UUID t0DelayedSid = createReadySessionViaMvc(t0Jwt, tenants.get(0), "ADV_PQE_" + PSEUDONYM_SEQ.incrementAndGet());

        UUID t0DelayedRunId = seedDelayedRetryRun(tenants.get(0), t0DelayedSid, subjects.get(0), 250L, 3);

        ThreadPoolTaskExecutor bounded = newBoundedExecutor("pqe-s23-");
        AtomicInteger rejections = new AtomicInteger();
        TaskExecutor observingExec = runnable -> {
            try {
                bounded.execute(runnable);
            } catch (TaskRejectedException ex) {
                rejections.incrementAndGet();
                throw ex;
            }
        };

        DurableInferenceQueueService queueSpy = spy(queueService);
        CountDownLatch t0InExitWindow = new CountDownLatch(1);
        CountDownLatch releaseT0Exit = new CountDownLatch(1);
        AtomicInteger t0ExitCount = new AtomicInteger();
        doAnswer(inv -> {
            Optional<Duration> wait = (Optional<Duration>) inv.callRealMethod();
            if (t0ExitCount.incrementAndGet() == 1) {
                t0InExitWindow.countDown();
                if (!releaseT0Exit.await(15, TimeUnit.SECONDS)) {
                    throw new AssertionError("Timed out holding T0 exit window");
                }
            }
            return wait;
        }).when(queueSpy).findNextDelayedRetryWait(tenants.get(0));

        final InferenceOrchestrationService orch = createOrchestrator(observingExec, queueSpy, gpuLeaseService, fastApiClient);
        try {
            orch.setBusyRetryBackoffMillis(120L, 250L);

            int genStart = OBSERVED_GPU_FENCING_GENS.size();
            // 1. Start T0 Drain 1 -> finishes sessions.get(0), finds t0DelayedRunId waiting (>250ms), parks in findNextDelayedRetryWait exit window
            UUID t0Run1Id = enqueueDirect(orch, tenants.get(0), sessions.get(0), subjects.get(0));
            assertThat(t0InExitWindow.await(15, TimeUnit.SECONDS)).isTrue();
            assertThat(readRunSnapshot(tenants.get(0), t0Run1Id).status()).isEqualTo("COMPLETED");
            assertThat(readRunSnapshot(tenants.get(0), t0DelayedRunId).status()).isEqualTo("QUEUED");

            // 2. Simultaneously: inject T0_Race2 during T0's drain-exit race AND burst T1..T7 concurrently into core=1,max=1,queue=2!
            CountDownLatch gate = new CountDownLatch(1);
            List<UUID> otherRunIds = Collections.synchronizedList(new ArrayList<>(Collections.nCopies(7, null)));
            AtomicReference<UUID> t0Race2RunId = new AtomicReference<>();

            try (ExecutorService callers = Executors.newFixedThreadPool(8)) {
                List<Future<Void>> futures = new ArrayList<>();
                futures.add(callers.submit((Callable<Void>) () -> {
                    gate.await(5, TimeUnit.SECONDS);
                    t0Race2RunId.set(enqueueDirect(orch, tenants.get(0), t0Race2Sid, subjects.get(0)));
                    return null;
                }));
                for (int i = 1; i < 8; i++) {
                    final int idx = i;
                    futures.add(callers.submit((Callable<Void>) () -> {
                        gate.await(5, TimeUnit.SECONDS);
                        otherRunIds.set(idx - 1, enqueueDirect(orch, tenants.get(idx), sessions.get(idx), subjects.get(idx)));
                        return null;
                    }));
                }
                gate.countDown();
                for (Future<Void> f : futures) {
                    f.get(15, TimeUnit.SECONDS);
                }
            }

            // Unblock T0 exit check -> coalesced T0_Race2 drains cleanly while T1..T7 saturation retries & delayed T0 retry converge!
            releaseT0Exit.countDown();
            assertThat(rejections.get()).isGreaterThan(0);

            assertThat(waitForRunCompleted(tenants.get(0), t0Race2RunId.get(), 20_000L).errorCode()).isNull();
            assertThat(waitForRunCompleted(tenants.get(0), t0DelayedRunId, 20_000L).attemptCount()).isEqualTo(2);
            for (int i = 1; i < 8; i++) {
                assertThat(waitForRunCompleted(tenants.get(i), otherRunIds.get(i - 1), 20_000L).errorCode()).isNull();
            }

            assertThat(MAX_OBSERVED_CONCURRENT_INFER.get()).isEqualTo(1);
            assertStrictlyIncreasing(OBSERVED_GPU_FENCING_GENS.subList(genStart, OBSERVED_GPU_FENCING_GENS.size()));
        } finally {
            orch.shutdownHeartbeatScheduler();
            bounded.shutdown();
        }
    }

    @Test
    void combinedScenario6_postDispatchReadTimeoutBlocksAutoRetryRetainsGpuAndUserRetryGetsNewRunId() throws Exception {
        String adminJwt = mintLocalToken("pqe_s6_admin", "system_admin");
        UUID tenantC = createTenant(adminJwt, "pqe_s6_" + shortId());
        String resSub = "pqe_s6_res";
        String resJwt = mintLocalToken(resSub, "researcher_analyst");
        grantResearcherMembership(adminJwt, tenantC, resSub);

        UUID sid = createReadySessionViaMvc(resJwt, tenantC, "ADV_PQE_" + PSEUDONYM_SEQ.incrementAndGet());
        UUID sidRetry = createReadySessionViaMvc(resJwt, tenantC, "ADV_PQE_" + PSEUDONYM_SEQ.incrementAndGet());
        UUID sidPrevOk = createReadySessionViaMvc(resJwt, tenantC, "ADV_PQE_" + PSEUDONYM_SEQ.incrementAndGet());

        // Fast-timeout client (250ms read timeout) against slow /infer (950ms)
        JdkClientHttpRequestFactory rf = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(1)).build());
        rf.setReadTimeout(Duration.ofMillis(250));
        AppProperties timeoutProps = new AppProperties(
                appProperties.storage(),
                appProperties.security(),
                new AppProperties.AsyncProperties(1, 1, 2, 300),
                new AppProperties.InferenceProperties(true, "http://127.0.0.1:" + fastApiPort, TEST_INTERNAL_TOKEN, 1, 1)
        );
        FastApiInferenceClient timeoutClient = new FastApiInferenceClient(
                RestClient.builder().baseUrl("http://127.0.0.1:" + fastApiPort).requestFactory(rf).build(),
                timeoutProps,
                objectMapper
        );
        ThreadPoolTaskExecutor bounded = newBoundedExecutor("pqe-s6-");
        CountDownLatch releaseInfer = new CountDownLatch(1);

        InferenceOrchestrationService timeoutOrch = null;
        try {
            // Prepare sidPrevOk with an initial COMPLETED run so same-session eligibility stays preserved when a later run fails
            MvcResult okFirstRes = mockMvc.perform(post("/api/v1/sessions/" + sidPrevOk + "/runs")
                            .header("Authorization", "Bearer " + resJwt)
                            .header("X-Tenant-ID", tenantC.toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"operatingRegime\":\"MAXF1\",\"calibrationStatus\":\"CALIBRATED_TRAIN_ONLY\",\"applyQualitySafetyRules\":true}"))
                    .andExpect(status().isAccepted())
                    .andReturn();
            UUID prevOkRunId = UUID.fromString(
                    objectMapper.readTree(okFirstRes.getResponse().getContentAsString()).get("runId").asString());
            waitForRunCompleted(tenantC, prevOkRunId, 10_000L);

            timeoutOrch = createOrchestrator(bounded, queueService, gpuLeaseService, timeoutClient);
            timeoutOrch.setHeartbeatPolicyForTesting(
                    Duration.ofMillis(50), Duration.ofSeconds(15), Duration.ofMillis(100), 1, Duration.ofMillis(20));

            CountDownLatch inferStarted = new CountDownLatch(1);
            NEXT_INFER_ENTERED_LATCH.set(inferStarted);
            NEXT_INFER_RELEASE_LATCH.set(releaseInfer);
            INFER_SLEEP_MS.set(50L);

            READINESS_FORCED_DOWN.set(true);
            UUID run1Id = enqueueDirect(timeoutOrch, tenantC, sid, resSub);
            setRunMaxAttempts(tenantC, run1Id, 3);
            READINESS_FORCED_DOWN.set(false);

            assertThat(inferStarted.await(10, TimeUnit.SECONDS)).isTrue();
            // Wait long enough for 250ms read timeout to fire while server CUDA work is STILL active
            long genBefore = gpuLeaseService.inspectCurrentLease(tenantC).fencingGeneration();
            waitUntil(() -> "FAILED".equals(readRunSnapshot(tenantC, run1Id).status()), 10_000L);

            RunSnapshot timedOutRun = readRunSnapshot(tenantC, run1Id);
            assertThat(timedOutRun.errorCode()).isEqualTo("INFERENCE_SERVICE_UNREACHABLE_OR_TIMEOUT");
            assertThat(timedOutRun.attemptCount()).isEqualTo(1); // Ambiguous read timeout NEVER auto-retries!
            assertThat(timedOutRun.outputUri()).isNull();

            // Retained DB GPU lease blocks overlapping workers while CUDA may still be executing
            var retainedGpu = gpuLeaseService.inspectCurrentLease(tenantC);
            assertThat(retainedGpu.leaseToken()).isNotNull();
            assertThat(gpuLeaseService.tryAcquire(tenantC, "overlap-worker", Duration.ofSeconds(30))).isEmpty();

            // DurableInferenceQueueService.markSessionFailedIfNoRemainingWork transitions sole-failed-run session sid -> FAILED (409 SESSION_NOT_ELIGIBLE)
            mockMvc.perform(post("/api/v1/sessions/" + sid + "/runs")
                            .header("Authorization", "Bearer " + resJwt)
                            .header("X-Tenant-ID", tenantC.toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"operatingRegime\":\"MAXF1\",\"calibrationStatus\":\"CALIBRATED_TRAIN_ONLY\",\"applyQualitySafetyRules\":true}"))
                    .andExpect(status().isConflict());

            // User-initiated retry on a fresh eligible session creates a brand-new runId while deferring cleanly behind retained GPU lease
            liveOrchestrationService.setBusyRetryBackoffMillis(60L, 120L);
            MvcResult userRetryRes = mockMvc.perform(post("/api/v1/sessions/" + sidRetry + "/runs")
                            .header("Authorization", "Bearer " + resJwt)
                            .header("X-Tenant-ID", tenantC.toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"operatingRegime\":\"MAXF1\",\"calibrationStatus\":\"CALIBRATED_TRAIN_ONLY\",\"applyQualitySafetyRules\":true}"))
                    .andExpect(status().isAccepted())
                    .andReturn();
            UUID run2Id = UUID.fromString(
                    objectMapper.readTree(userRetryRes.getResponse().getContentAsString()).get("runId").asString());
            assertThat(run2Id).isNotEqualTo(run1Id);

            assertThat(readRunSnapshot(tenantC, run2Id).status()).isEqualTo("QUEUED");
            assertThat(gpuLeaseService.recoverExpiredGpuLease()).isFalse();

            // Release slow Run 1 server work and expire retained GPU lease; either explicit recovery OR run2 busy-retry reclaims the expired lease
            releaseInfer.countDown();
            waitUntil(() -> ACTIVE_INFER.get() == 0, 5_000L);
            expireGpuLeaseDirectly();
            gpuLeaseService.recoverExpiredGpuLease();

            RunSnapshot run2Done = waitForRunCompleted(tenantC, run2Id, 15_000L);
            assertThat(run2Done.errorCode()).isNull();
            assertThat(gpuLeaseService.inspectCurrentLease(tenantC).fencingGeneration()).isGreaterThan(genBefore);
            assertThat(readRunSnapshot(tenantC, run1Id).status()).isEqualTo("FAILED");

            // Also verify same-session user-initiated retry on sidPrevOk (where a prior run already succeeded) creates another distinct runId and completes!
            MvcResult prevOkSecondRes = mockMvc.perform(post("/api/v1/sessions/" + sidPrevOk + "/runs")
                            .header("Authorization", "Bearer " + resJwt)
                            .header("X-Tenant-ID", tenantC.toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"operatingRegime\":\"MAXF1\",\"calibrationStatus\":\"CALIBRATED_TRAIN_ONLY\",\"applyQualitySafetyRules\":true}"))
                    .andExpect(status().isAccepted())
                    .andReturn();
            UUID prevOkRun2Id = UUID.fromString(
                    objectMapper.readTree(prevOkSecondRes.getResponse().getContentAsString()).get("runId").asString());
            assertThat(prevOkRun2Id).isNotEqualTo(prevOkRunId);
            assertThat(waitForRunCompleted(tenantC, prevOkRun2Id, 15_000L).errorCode()).isNull();
            assertThat(MAX_OBSERVED_CONCURRENT_INFER.get()).isEqualTo(1);
        } finally {
            releaseInfer.countDown();
            if (timeoutOrch != null) timeoutOrch.shutdownHeartbeatScheduler();
            bounded.shutdown();
        }
    }

    @Test
    void combinedScenario7_heartbeatDbOutageRecoveryVsAuthoritativeOwnershipLossAndStalePublishBlock() throws Exception {
        String adminJwt = mintLocalToken("pqe_s7_admin", "system_admin");
        UUID tenantD = createTenant(adminJwt, "pqe_s7_" + shortId());
        String resSub = "pqe_s7_res";
        String resJwt = mintLocalToken(resSub, "researcher_analyst");
        grantResearcherMembership(adminJwt, tenantD, resSub);

        UUID sidA = createReadySessionViaMvc(resJwt, tenantD, "ADV_PQE_" + PSEUDONYM_SEQ.incrementAndGet());
        UUID sidB = createReadySessionViaMvc(resJwt, tenantD, "ADV_PQE_" + PSEUDONYM_SEQ.incrementAndGet());

        ThreadPoolTaskExecutor bounded = newBoundedExecutor("pqe-s7-");
        DurableInferenceQueueService queueSpy = spy(queueService);
        GpuResourceLeaseService gpuSpy = spy(gpuLeaseService);

        AtomicInteger qRenewCalls = new AtomicInteger();
        AtomicInteger gRenewCalls = new AtomicInteger();
        AtomicBoolean injectTransientDrops = new AtomicBoolean(true);
        CountDownLatch staleHeartbeatDetected = new CountDownLatch(1);

        doAnswer(inv -> {
            int c = qRenewCalls.incrementAndGet();
            if (injectTransientDrops.get() && c == 1) {
                throw new DataAccessResourceFailureException("Simulated transient PG drop on queue renew");
            }
            try {
                return inv.callRealMethod();
            } catch (DurableInferenceQueueService.StaleWorkerLeaseException stale) {
                if (!injectTransientDrops.get()) {
                    staleHeartbeatDetected.countDown();
                }
                throw stale;
            }
        }).when(queueSpy).renewLease(any(), any());

        doAnswer(inv -> {
            int c = gRenewCalls.incrementAndGet();
            if (injectTransientDrops.get() && c == 1) {
                throw new DataAccessResourceFailureException("Simulated transient PG drop on GPU renew");
            }
            return inv.callRealMethod();
        }).when(gpuSpy).renewLease(any(), any());

        InferenceOrchestrationService orch = null;
        try {
            orch = createOrchestrator(bounded, queueSpy, gpuSpy, fastApiClient);
            orch.setHeartbeatPolicyForTesting(
                    Duration.ofMillis(45), Duration.ofSeconds(12), Duration.ofMillis(500), 3, Duration.ofMillis(20));

            // Phase A: Transient DB failures during heartbeat renew recover on same token & complete Run A
            INFER_SLEEP_MS.set(220L);
            UUID runAId = enqueueDirect(orch, tenantD, sidA, resSub);
            RunSnapshot runADone = waitForRunCompleted(tenantD, runAId, 15_000L);
            assertThat(runADone.errorCode()).isNull();
            assertThat(qRenewCalls.get()).isGreaterThanOrEqualTo(2);
            assertThat(gRenewCalls.get()).isGreaterThanOrEqualTo(2);

            // Phase B: Authoritative ownership loss mid-inference cancels wait and blocks stale publish even if /infer returns 200
            injectTransientDrops.set(false);
            CountDownLatch bEntered = new CountDownLatch(1);
            CountDownLatch bRelease = new CountDownLatch(1);
            NEXT_INFER_ENTERED_LATCH.set(bEntered);
            NEXT_INFER_RELEASE_LATCH.set(bRelease);
            INFER_SLEEP_MS.set(20L);

            UUID runBId = enqueueDirect(orch, tenantD, sidB, resSub);
            assertThat(bEntered.await(10, TimeUnit.SECONDS)).isTrue();

            // Simulate authoritative lease expiry + recovery while Run B is mid-inference
            expireRunLeaseInDb(tenantD, runBId);
            expireGpuLeaseDirectly();
            assertThat(queueService.recoverTenantRuns(tenantD).failedExpiredOrOrphanedRuns()).isEqualTo(1);
            assertThat(gpuLeaseService.recoverExpiredGpuLease()).isTrue();

            // Wait deterministically for Run B heartbeat tick to detect StaleWorkerLeaseException, then let /infer finish 200
            assertThat(staleHeartbeatDetected.await(10, TimeUnit.SECONDS)).isTrue();
            bRelease.countDown();
            waitUntil(() -> ACTIVE_INFER.get() == 0, 5_000L);
            bounded.shutdown();
            assertThat(bounded.getThreadPoolExecutor().awaitTermination(10, TimeUnit.SECONDS)).isTrue();

            RunSnapshot runBSnap = readRunSnapshot(tenantD, runBId);
            assertThat(runBSnap.status()).isEqualTo("FAILED");
            assertThat(runBSnap.errorCode()).isEqualTo("WORKER_LEASE_EXPIRED");
            assertThat(runBSnap.outputUri()).isNull();
            assertThat(gpuLeaseService.inspectCurrentLease(tenantD).leaseToken()).isNull();
            verify(queueSpy, never()).publishVerifiedResultAndComplete(
                    argThat(l -> l != null && runBId.equals(l.runId())),
                    any(), any(), any(), any(), any(), any(), any(),
                    any(), any(), any(), any(), any(), any(), any(), any());
        } finally {
            orch.shutdownHeartbeatScheduler();
            bounded.shutdown();
        }
    }

    @Test
    void combinedScenario8_9_10_realJvmKillWithQueuedDelayedRetryExecutorShutdownAndUnresolvedStartupRecovery()
            throws Exception {
        String adminJwt = mintLocalToken("pqe_s8910_admin", "system_admin");
        UUID tenantE = createTenant(adminJwt, "pqe_s8910_" + shortId());
        String resSub = "pqe_s8910_res";
        String resJwt = mintLocalToken(resSub, "researcher_analyst");
        grantResearcherMembership(adminJwt, tenantE, resSub);

        UUID sidCrash = createReadySessionViaMvc(resJwt, tenantE, "ADV_PQE_" + PSEUDONYM_SEQ.incrementAndGet());
        UUID sidDelayed = createReadySessionViaMvc(resJwt, tenantE, "ADV_PQE_" + PSEUDONYM_SEQ.incrementAndGet());
        UUID sidShut = createReadySessionViaMvc(resJwt, tenantE, "ADV_PQE_" + PSEUDONYM_SEQ.incrementAndGet());
        UUID sidUnclaimed = createReadySessionViaMvc(resJwt, tenantE, "ADV_PQE_" + PSEUDONYM_SEQ.incrementAndGet());

        // 1. Seed Run_Crash and kill a real OS child JVM after claiming QUEUED lease (Scenario 8)
        UUID runCrashId = seedQueuedRunDirectly(tenantE, sidCrash, resSub, 2);
        Process child = launchCrashChild(tenantE, "CRASH_AFTER_CLAIM_QUEUED");
        int exitCode;
        try {
            String readyLine = awaitChildReady(child);
            assertThat(readyLine).startsWith("CHILD_READY:" + runCrashId + ":");
            child.destroyForcibly();
            exitCode = child.waitFor();
            assertThat(exitCode).isNotZero();
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
        expireRunLeaseInDb(tenantE, runCrashId);

        // 2. Seed V14 delayed-retry run (1800ms horizon so startup recovery + all immediate runs settle BEFORE next_attempt_at elapses)
        UUID runDelayedId = seedDelayedRetryRun(tenantE, sidDelayed, resSub, 1800L, 3);

        // 3. Seed Run_Unclaimed & enqueue Run_Shutdown into a shutting-down ThreadPoolTaskExecutor (exercises EXECUTOR_SHUTDOWN_DEFERRED!)
        UUID runUnclaimedId = seedQueuedRunDirectly(tenantE, sidUnclaimed, resSub, 1);
        ThreadPoolTaskExecutor downPool = newBoundedExecutor("pqe-s10-down-");
        downPool.shutdown();
        InferenceOrchestrationService downOrch =
                createOrchestrator(downPool, queueService, gpuLeaseService, fastApiClient);
        downOrch.setBusyRetryBackoffMillis(25L, 40L);
        UUID runShutId;
        try {
            runShutId = enqueueDirect(downOrch, tenantE, sidShut, resSub);
            assertThat(downPool.getThreadPoolExecutor().isShutdown()).isTrue();
        } finally {
            downOrch.shutdownHeartbeatScheduler();
            downPool.shutdown();
        }

        // Confirm P2-QE acceptance baseline: newly enqueued run persists maxAttempts=1 (runtime retries disabled)
        RunSnapshot shutSnap = readRunSnapshot(tenantE, runShutId);
        assertThat(shutSnap.status()).isEqualTo("QUEUED");
        assertThat(shutSnap.maxAttempts()).isEqualTo(1);
        assertThat(shutSnap.errorCode()).isNull();

        // 4. Restart recovery with transient failure on pass 1 (Scenario 9: Readiness REFUSING_TRAFFIC until resolved)
        ThreadPoolTaskExecutor healthyBounded = newBoundedExecutor("pqe-s8910-");
        DurableInferenceQueueService recoveryQueueSpy = spy(queueService);
        AtomicInteger recoverCalls = new AtomicInteger();
        doAnswer(inv -> {
            if (recoverCalls.incrementAndGet() == 1) {
                throw new DataAccessResourceFailureException("Simulated unresolved DB/ownership during startup recovery");
            }
            return inv.callRealMethod();
        }).when(recoveryQueueSpy).recoverTenantRuns(tenantE);

        List<ReadinessState> publishedStates = Collections.synchronizedList(new ArrayList<>());
        ApplicationEventPublisher readinessPublisher = ev -> {
            if (ev instanceof AvailabilityChangeEvent<?> ace && ace.getState() instanceof ReadinessState rs) {
                publishedStates.add(rs);
            }
        };

        final InferenceOrchestrationService restartedOrch =
                createOrchestrator(healthyBounded, recoveryQueueSpy, gpuLeaseService, fastApiClient);
        try {
            restartedOrch.setApplicationEventPublisher(readinessPublisher);
            restartedOrch.setStartupRecoveryPolicyForTesting(Duration.ofMillis(120), Duration.ofMillis(240), 4);
            restartedOrch.setBusyRetryBackoffMillis(60L, 120L);

            INFER_SLEEP_MS.set(25L);
            restartedOrch.recoverOrphanedRunsOnStartup();

            // Pass 1 failed -> readiness MUST initially refuse traffic
            assertThat(restartedOrch.getStartupRecoveryState().status())
                    .isNotEqualTo(InferenceOrchestrationService.StartupRecoveryStatus.COMPLETED);
            assertThat(publishedStates).contains(ReadinessState.REFUSING_TRAFFIC);

            // Delayed retry MUST remain QUEUED before next_attempt_at while recovery fails Pass 1
            assertThat(readRunSnapshot(tenantE, runDelayedId).status()).isEqualTo("QUEUED");
            assertThat(readRunSnapshot(tenantE, runDelayedId).attemptCount()).isEqualTo(1);

            waitUntil(() -> restartedOrch.getStartupRecoveryState().status()
                    == InferenceOrchestrationService.StartupRecoveryStatus.COMPLETED, 10_000L);
            assertThat(publishedStates).contains(ReadinessState.ACCEPTING_TRAFFIC);
            assertThat(publishedStates.indexOf(ReadinessState.REFUSING_TRAFFIC))
                    .isLessThan(publishedStates.lastIndexOf(ReadinessState.ACCEPTING_TRAFFIC));

            // Idempotence: second startup recovery invocation MUST fail closed
            assertThatThrownBy(restartedOrch::recoverOrphanedRunsOnStartup)
                    .isInstanceOf(IllegalStateException.class);

            // Immediate persisted runs drain cleanly first while runDelayedId stays QUEUED before next_attempt_at!
            assertThat(waitForRunCompleted(tenantE, runCrashId, 15_000L).attemptCount()).isEqualTo(2);
            assertThat(waitForRunCompleted(tenantE, runUnclaimedId, 15_000L).attemptCount()).isEqualTo(1);
            assertThat(waitForRunCompleted(tenantE, runShutId, 15_000L).attemptCount()).isEqualTo(1);
            RunSnapshot delayedAfterImmediateDrain = readRunSnapshot(tenantE, runDelayedId);
            assertThat(delayedAfterImmediateDrain.status()).isEqualTo("QUEUED");
            assertThat(delayedAfterImmediateDrain.attemptCount()).isEqualTo(1);

            assertThat(waitForRunCompleted(tenantE, runDelayedId, 15_000L).attemptCount()).isEqualTo(2);
            assertThat(MAX_OBSERVED_CONCURRENT_INFER.get()).isEqualTo(1);
        } finally {
            restartedOrch.shutdownHeartbeatScheduler();
            healthyBounded.shutdown();
        }
    }

    private InferenceOrchestrationService createOrchestrator(
            TaskExecutor executor,
            DurableInferenceQueueService qService,
            GpuResourceLeaseService gService,
            FastApiInferenceClient client
    ) {
        InferenceOrchestrationService svc = new InferenceOrchestrationService(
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
                appProperties,
                objectMapper,
                executor,
                txManager,
                tenantRepositoryProvider,
                sessionTenantMapRepositoryProvider
        );
        svc.setDurableQueueService(qService);
        svc.setGpuLeaseService(gService);
        return svc;
    }

    private UUID enqueueDirect(InferenceOrchestrationService orch, UUID tenantId, UUID sessionId, String subject) {
        Authentication auth = new UsernamePasswordAuthenticationToken(
                subject, "n/a", List.of(new SimpleGrantedAuthority("ROLE_researcher_analyst")));
        ApiDtos.PredictionRunResponse resp = DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(tenantId, UUID.randomUUID(), subject,
                        Set.of("ROLE_researcher_analyst"), "somnisense-local-dev", subject),
                () -> orch.enqueueRun(sessionId, null, auth)
        );
        assertThat(resp.jobStatus()).isEqualTo(DomainEnums.JobStatus.QUEUED);
        return resp.runId();
    }

    private UUID seedQueuedRunDirectly(UUID tenantId, UUID sessionId, String actor, int maxAttempts) {
        UUID runId = UUID.randomUUID();
        DbContextHolder.runWithContextVoid(
                DbExecutionContext.authenticatedUser(tenantId, ADMIN_USER_ID, actor,
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", actor),
                () -> new TransactionTemplate(txManager).executeWithoutResult(s -> {
                    UUID mvId = jdbcTemplate.queryForObject(
                            "SELECT model_version_id FROM public.model_versions WHERE model_tag = ?",
                            UUID.class, TEST_MODEL_TAG);
                    jdbcTemplate.update("""
                            INSERT INTO public.prediction_runs (
                              run_id, session_id, model_version_id, job_status, calibration_status,
                              sync_contract_used, operating_regime, qc_rule_profile, apply_quality_safety_rules,
                              calibrator_sha256, hysteresis_config, hard_quality_masked_reasons, attempt_count, max_attempts, fencing_generation
                            ) VALUES (
                              ?, ?, ?, 'QUEUED', 'CALIBRATED_TRAIN_ONLY',
                              'CONTRACT_A_RETROSPECTIVE', 'MAXF1', 'R6_Composite_Hardened6B', TRUE,
                              ?, '{}'::jsonb, '[]'::jsonb, 0, ?, 0
                            )
                            """, runId, sessionId, mvId, "c".repeat(64), maxAttempts);
                })
        );
        return runId;
    }

    private UUID seedDelayedRetryRun(UUID tenantId, UUID sessionId, String actor, long delayMillis, int maxAttempts) {
        UUID runId = UUID.randomUUID();
        DbContextHolder.runWithContextVoid(
                DbExecutionContext.authenticatedUser(tenantId, ADMIN_USER_ID, actor,
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", actor),
                () -> new TransactionTemplate(txManager).executeWithoutResult(s -> {
                    UUID mvId = jdbcTemplate.queryForObject(
                            "SELECT model_version_id FROM public.model_versions WHERE model_tag = ?",
                            UUID.class, TEST_MODEL_TAG);
                    jdbcTemplate.update("""
                            INSERT INTO public.prediction_runs (
                              run_id, session_id, model_version_id, job_status, calibration_status,
                              sync_contract_used, operating_regime, qc_rule_profile, apply_quality_safety_rules,
                              calibrator_sha256, hysteresis_config, hard_quality_masked_reasons, attempt_count, max_attempts, fencing_generation,
                              next_attempt_at, error_code
                            ) VALUES (
                              ?, ?, ?, 'QUEUED', 'CALIBRATED_TRAIN_ONLY',
                              'CONTRACT_A_RETROSPECTIVE', 'MAXF1', 'R6_Composite_Hardened6B', TRUE,
                              ?, '{}'::jsonb, '[]'::jsonb, 1, ?, 1,
                              NOW() + (? * INTERVAL '1 millisecond'), 'INFERENCE_SERVICE_UNREACHABLE_OR_TIMEOUT'
                            )
                            """, runId, sessionId, mvId, "c".repeat(64), maxAttempts, delayMillis);
                })
        );
        return runId;
    }

    private void setRunMaxAttempts(UUID tenantId, UUID runId, int maxAttempts) {
        DbContextHolder.runWithContextVoid(
                DbExecutionContext.authenticatedUser(tenantId, ADMIN_USER_ID, "pqe_admin",
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", "pqe_admin"),
                () -> new TransactionTemplate(txManager).executeWithoutResult(s ->
                        jdbcTemplate.update("UPDATE public.prediction_runs SET max_attempts = ? WHERE run_id = ?", maxAttempts, runId))
        );
    }

    private void expireRunLeaseInDb(UUID tenantId, UUID runId) throws InterruptedException {
        DbContextHolder.runWithContextVoid(
                DbExecutionContext.authenticatedUser(tenantId, ADMIN_USER_ID, "pqe_admin",
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", "pqe_admin"),
                () -> new TransactionTemplate(txManager).executeWithoutResult(s ->
                        jdbcTemplate.update("UPDATE public.prediction_runs SET lease_expires_at = claimed_at WHERE run_id = ?", runId))
        );
        Thread.sleep(25L);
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

    private record RunSnapshot(
            String status,
            int attemptCount,
            int maxAttempts,
            long fencingGen,
            String errorCode,
            String outputUri,
            String workerLeaseToken,
            boolean nextAttemptAtNotNull
    ) {
    }

    private RunSnapshot readRunSnapshot(UUID tenantId, UUID runId) {
        return DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(tenantId, ADMIN_USER_ID, "pqe_admin",
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", "pqe_admin"),
                () -> new TransactionTemplate(txManager).execute(s -> jdbcTemplate.queryForObject(
                        "SELECT job_status, attempt_count, max_attempts, fencing_generation, error_code, output_npz_uri, "
                                + "worker_lease_token::text, (next_attempt_at IS NOT NULL) FROM public.prediction_runs WHERE run_id = ?",
                        (rs, i) -> new RunSnapshot(
                                rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getLong(4),
                                rs.getString(5), rs.getString(6), rs.getString(7), rs.getBoolean(8)),
                        runId))
        );
    }

    private RunSnapshot waitForRunCompleted(UUID tenantId, UUID runId, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        RunSnapshot last = null;
        while (System.currentTimeMillis() < deadline) {
            last = readRunSnapshot(tenantId, runId);
            if ("COMPLETED".equals(last.status())) {
                return last;
            }
            assertThat(last.errorCode()).isNotEqualTo("EXECUTOR_QUEUE_FULL");
            assertThat(last.status()).isNotEqualTo("FAILED");
            Thread.sleep(35L);
        }
        throw new AssertionError("Timed out waiting for COMPLETED on run " + runId + ", last=" + last);
    }

    private UUID createTenant(String adminJwt, String slug) throws Exception {
        MvcResult tRes = mockMvc.perform(post("/api/v1/admin/tenants")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tenantSlug\":\"" + slug + "\",\"displayName\":\"" + slug + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(objectMapper.readTree(tRes.getResponse().getContentAsString()).get("tenantId").asString());
    }

    private void grantResearcherMembership(String adminJwt, UUID tenantId, String subject) throws Exception {
        UUID userId = DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(null, UUID.randomUUID(), "admin",
                        Set.of("ROLE_system_admin"), null, null),
                () -> new TransactionTemplate(txManager).execute(s -> jdbcTemplate.queryForObject(
                        "SELECT user_id FROM users WHERE oidc_issuer = 'somnisense-local-dev' AND oidc_subject = ?",
                        UUID.class, subject))
        );
        assertThat(userId).isNotNull();
        mockMvc.perform(put("/api/v1/admin/tenants/" + tenantId + "/memberships")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":\"" + userId + "\",\"tenantRole\":\"researcher_analyst\"}"))
                .andExpect(status().isOk());
    }

    private UUID createReadySessionViaMvc(String jwt, UUID tenantId, String pseudonym) throws Exception {
        var req = post("/api/v1/sessions")
                .header("Authorization", "Bearer " + jwt)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"patientPseudonym":"%s","cohortOrigin":"APSAA_V2","syncContract":"CONTRACT_A_RETROSPECTIVE","syncSlope":1.0,"syncInterceptS":0.0,"durationSeconds":60.0}
                        """.formatted(pseudonym));
        if (tenantId != null) req.header("X-Tenant-ID", tenantId.toString());
        String sid = objectMapper.readTree(mockMvc.perform(req).andExpect(status().isCreated()).andReturn()
                .getResponse().getContentAsString()).get("sessionId").asString();

        uploadStream(jwt, tenantId, sid, "RAW_AUDIO_WAV", "a.wav", buildValidPcm16Wav(4000, 1));
        uploadStream(jwt, tenantId, sid, "SPO2_1HZ_CSV", "s.csv", "t_rel_s,spo2_pct\n0,97.0\n1,96.5\n2,91.0\n".getBytes(StandardCharsets.UTF_8));

        var finReq = post("/api/v1/sessions/" + sid + "/finalize").header("Authorization", "Bearer " + jwt);
        if (tenantId != null) finReq.header("X-Tenant-ID", tenantId.toString());
        mockMvc.perform(finReq).andExpect(status().isOk());

        var qcReq = post("/api/v1/sessions/" + sid + "/quality-check").header("Authorization", "Bearer " + jwt);
        if (tenantId != null) qcReq.header("X-Tenant-ID", tenantId.toString());
        mockMvc.perform(qcReq).andExpect(status().isCreated());
        return UUID.fromString(sid);
    }

    private void uploadStream(String jwt, UUID tenantId, String sid, String kind, String filename, byte[] bytes) throws Exception {
        MockMultipartHttpServletRequestBuilder req = (MockMultipartHttpServletRequestBuilder)
                MockMvcRequestBuilders.multipart("/api/v1/sessions/" + sid + "/streams/" + kind)
                        .file(new MockMultipartFile("file", filename, "application/octet-stream", bytes))
                        .with(r -> {
                            r.setMethod("PUT");
                            return r;
                        });
        req.header("Authorization", "Bearer " + jwt);
        if (tenantId != null) req.header("X-Tenant-ID", tenantId.toString());
        mockMvc.perform(req).andExpect(status().isCreated());
    }

    private String mintLocalToken(String subject, String role) throws Exception {
        MvcResult res = mockMvc.perform(post("/dev-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\":\"" + subject + "\",\"roles\":[\"" + role + "\"]}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("accessToken").asString();
    }

    private Process launchCrashChild(UUID tenantId, String mode) throws Exception {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = resolveChildClasspath();
        ProcessBuilder pb = new ProcessBuilder(
                javaBin,
                "-Xmx128m",
                "-cp", classpath,
                P2QcChildWorkerCrashHelper.class.getName(),
                postgres.getJdbcUrl(),
                APP_USER,
                APP_PASS,
                tempStorageRoot.toAbsolutePath().toString(),
                tenantId.toString(),
                mode
        );
        pb.redirectErrorStream(true);
        return pb.start();
    }

    private static String resolveChildClasspath() throws Exception {
        String explicit = System.getProperty("surefire.real.class.path");
        if (explicit != null && !explicit.isBlank()) {
            return explicit;
        }
        String cp = System.getProperty("java.class.path");
        if (!cp.contains(File.pathSeparator) && cp.endsWith(".jar")) {
            try (var jar = new java.util.jar.JarFile(cp)) {
                var manifest = jar.getManifest();
                if (manifest != null) {
                    String mfCp = manifest.getMainAttributes().getValue("Class-Path");
                    if (mfCp != null && !mfCp.isBlank()) {
                        List<String> entries = new ArrayList<>();
                        for (String token : mfCp.trim().split("\\s+")) {
                            entries.add(Path.of(URI.create(token)).toString());
                        }
                        return String.join(File.pathSeparator, entries);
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

    private static ThreadPoolTaskExecutor newBoundedExecutor(String prefix) {
        ThreadPoolTaskExecutor exec = new ThreadPoolTaskExecutor();
        exec.setCorePoolSize(1);
        exec.setMaxPoolSize(1);
        exec.setQueueCapacity(2);
        exec.setThreadNamePrefix(prefix);
        exec.initialize();
        return exec;
    }

    private static void waitUntil(java.util.function.BooleanSupplier cond, long timeoutMs) throws InterruptedException {
        waitUntil(cond, timeoutMs, () -> "Condition remained false after " + timeoutMs + "ms");
    }

    private static void waitUntil(
            java.util.function.BooleanSupplier cond,
            long timeoutMs,
            java.util.function.Supplier<String> diag
    ) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) return;
            Thread.sleep(25L);
        }
        assertThat(cond.getAsBoolean()).withFailMessage(diag).isTrue();
    }

    private static void assertStrictlyIncreasing(List<Long> values) {
        assertThat(values).isNotEmpty();
        for (int i = 1; i < values.size(); i++) {
            assertThat(values.get(i)).isGreaterThan(values.get(i - 1));
        }
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 6);
    }

    private static byte[] buildValidPcm16Wav(int sampleRate, int seconds) {
        int nSamples = sampleRate * seconds;
        int dataSize = nSamples * 2;
        ByteBuffer buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(36 + dataSize);
        buf.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        buf.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(16);
        buf.putShort((short) 1);
        buf.putShort((short) 1);
        buf.putInt(sampleRate);
        buf.putInt(sampleRate * 2);
        buf.putShort((short) 2);
        buf.putShort((short) 16);
        buf.put("data".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(dataSize);
        for (int i = 0; i < nSamples; i++) {
            buf.putShort((short) (Math.sin(2.0 * Math.PI * 220.0 * i / sampleRate) * 4000));
        }
        return buf.array();
    }

    private static String extractJsonString(String json, String field) {
        int idx = json.indexOf("\"" + field + "\"");
        if (idx < 0) return "";
        int colon = json.indexOf(':', idx);
        int q1 = json.indexOf('"', colon + 1);
        if (q1 < 0) return "";
        int q2 = json.indexOf('"', q1 + 1);
        return q2 > q1 ? json.substring(q1 + 1, q2) : "";
    }

    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (var os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
