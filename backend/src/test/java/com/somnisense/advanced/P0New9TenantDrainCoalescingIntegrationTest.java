package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
import com.somnisense.advanced.service.StreamValidator;
import com.somnisense.advanced.storage.BlobStoragePort;
import com.somnisense.advanced.web.ApiDtos;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.task.TaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.http.MediaType;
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
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

/**
 * Isolated PostgreSQL 19 (V1-V14 FORCE RLS) integration suite for P0 NEW-9
 * tenant-level queue dispatch coalescing and saturation deferral.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class P0New9TenantDrainCoalescingIntegrationTest {

    private static final String TEST_INTERNAL_TOKEN = "p0-new9-internal-service-token-123456";
    private static final String TEST_MODEL_TAG = "P6B_Hardened6B_DualPath_PlattCal_v1";
    private static final AtomicInteger PSEUDONYM_SEQ = new AtomicInteger(10000);

    @TempDir
    static Path tempStorageRoot;

    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("somnisense_advanced")
            .withUsername("somnisense_pg_admin")
            .withPassword("p0_new9_admin_pwd");

    private static HttpServer fastApiServer;
    private static int fastApiPort;
    private static final AtomicLong INFER_SLEEP_MS = new AtomicLong(60L);
    private static final AtomicInteger ACTIVE_INFER = new AtomicInteger();
    private static final AtomicInteger MAX_OBSERVED_CONCURRENT_INFER = new AtomicInteger();
    private static final List<Long> OBSERVED_GPU_FENCING_GENS = Collections.synchronizedList(new ArrayList<>());

    @BeforeAll
    static void startInfra() throws Exception {
        postgres.start();
        try (Connection conn = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement st = conn.createStatement()) {
            st.execute("CREATE ROLE somnisense_migrator WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'p0_new9_mig_pwd'");
            st.execute("CREATE ROLE somnisense_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'p0_new9_app_pwd'");
            st.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC");
            st.execute("REVOKE ALL ON DATABASE somnisense_advanced FROM PUBLIC");
            st.execute("ALTER DATABASE somnisense_advanced OWNER TO somnisense_migrator");
            st.execute("ALTER SCHEMA public OWNER TO somnisense_migrator");
            st.execute("GRANT CONNECT ON DATABASE somnisense_advanced TO somnisense_migrator, somnisense_app");
            st.execute("GRANT USAGE, CREATE ON SCHEMA public TO somnisense_migrator");
            st.execute("GRANT USAGE ON SCHEMA public TO somnisense_app");
        }

        fastApiServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        fastApiServer.setExecutor(Executors.newCachedThreadPool());
        fastApiPort = fastApiServer.getAddress().getPort();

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
                byte[] content = ("PK_FAKE_NPZ_NEW9_" + runId).getBytes(StandardCharsets.UTF_8);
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
                        pseudo.isEmpty() ? "ADV_NEWNINE_10000" : pseudo,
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
                sendJson(ex, 500, "{\"error_code\":\"ERR\"}");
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
        reg.add("spring.datasource.username", () -> "somnisense_app");
        reg.add("spring.datasource.password", () -> "p0_new9_app_pwd");
        reg.add("spring.datasource.hikari.maximum-pool-size", () -> "8");
        reg.add("spring.datasource.hikari.minimum-idle", () -> "2");
        reg.add("spring.flyway.user", () -> "somnisense_migrator");
        reg.add("spring.flyway.password", () -> "p0_new9_mig_pwd");
        reg.add("somnisense.storage.root", () -> tempStorageRoot.toAbsolutePath().toString());
        reg.add("somnisense.security.local-jwt-secret", () -> "p0-new9-local-jwt-hmac-secret-0123456789abcdef");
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

    @Test
    void singleTenantBurstViaMockMvcCoalescesCleanlyAndCompletesAllTwelveRuns() throws Exception {
        MAX_OBSERVED_CONCURRENT_INFER.set(0);
        OBSERVED_GPU_FENCING_GENS.clear();
        INFER_SLEEP_MS.set(55L);

        String adminJwt = mintLocalToken("new9_mvc_admin", "system_admin");
        String resJwt = mintLocalToken("new9_mvc_res", "researcher_analyst");

        List<UUID> sessionIds = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            sessionIds.add(createReadySessionViaMvc(resJwt, null, "ADV_NEWNINE_" + PSEUDONYM_SEQ.incrementAndGet()));
        }

        int genStartIdx = OBSERVED_GPU_FENCING_GENS.size();
        CountDownLatch gate = new CountDownLatch(1);
        List<UUID> runIds = new ArrayList<>();
        try (ExecutorService clients = Executors.newFixedThreadPool(12)) {
            List<Future<MvcResult>> futures = new ArrayList<>();
            for (UUID sid : sessionIds) {
                futures.add(clients.submit(() -> {
                    gate.await(5, TimeUnit.SECONDS);
                    return mockMvc.perform(post("/api/v1/sessions/" + sid + "/runs")
                                    .header("Authorization", "Bearer " + resJwt)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"operatingRegime\":\"MAXF1\",\"calibrationStatus\":\"CALIBRATED_TRAIN_ONLY\",\"applyQualitySafetyRules\":true}"))
                            .andReturn();
                }));
            }
            gate.countDown();
            for (Future<MvcResult> f : futures) {
                MvcResult mvcRes = f.get(15, TimeUnit.SECONDS);
                assertThat(mvcRes.getResponse().getStatus()).isEqualTo(202);
                runIds.add(UUID.fromString(
                        objectMapper.readTree(mvcRes.getResponse().getContentAsString()).get("runId").asString()));
            }
        }

        UUID defaultTenant = UUID.fromString("00000000-0000-4000-8000-000000000001");
        for (UUID runId : runIds) {
            PredictionRunEntity completed = waitForRunStatusInPg(defaultTenant, runId, DomainEnums.JobStatus.COMPLETED, 20_000L);
            assertThat(completed.getErrorCode()).isNull();
        }
        assertThat(MAX_OBSERVED_CONCURRENT_INFER.get()).isEqualTo(1);
        List<Long> slice = new ArrayList<>(OBSERVED_GPU_FENCING_GENS.subList(genStartIdx, OBSERVED_GPU_FENCING_GENS.size()));
        assertStrictlyIncreasing(slice);
        // Ensure admin JWT stays valid / no side-effect on admin tenant ops
        assertThat(adminJwt).isNotBlank();
    }

    @Test
    void multiTenantSaturationBurstSurvivesExecutorRejectionWithoutFailuresAndCompletesAllTwelve() throws Exception {
        MAX_OBSERVED_CONCURRENT_INFER.set(0);
        INFER_SLEEP_MS.set(75L);

        String adminJwt = mintLocalToken("new9_sat_admin", "system_admin");
        ThreadPoolTaskExecutor bounded = new ThreadPoolTaskExecutor();
        bounded.setCorePoolSize(1);
        bounded.setMaxPoolSize(1);
        bounded.setQueueCapacity(2);
        bounded.setThreadNamePrefix("new9-sat-");
        bounded.initialize();

        AtomicInteger acceptedSubmissions = new AtomicInteger();
        AtomicInteger rejectedSubmissions = new AtomicInteger();
        TaskExecutor observingExecutor = runnable -> {
            try {
                bounded.execute(runnable);
                acceptedSubmissions.incrementAndGet();
            } catch (TaskRejectedException ex) {
                rejectedSubmissions.incrementAndGet();
                throw ex;
            }
        };

        try {
            InferenceOrchestrationService orchestrator = createOrchestrator(observingExecutor, queueService);
            orchestrator.setBusyRetryBackoffMillis(150L, 300L);

            List<UUID> tenantIds = new ArrayList<>();
            List<UUID> sessionIds = new ArrayList<>();
            List<String> subjects = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                String slug = "new9_sat_t_" + i + "_" + UUID.randomUUID().toString().substring(0, 6);
                UUID tid = createTenant(adminJwt, slug);
                String sub = "new9_sat_res_" + i;
                String resJwt = mintLocalToken(sub, "researcher_analyst");
                grantResearcherMembership(adminJwt, tid, sub);
                UUID sid = createReadySessionViaMvc(resJwt, tid, "ADV_NEWNINE_" + PSEUDONYM_SEQ.incrementAndGet());
                tenantIds.add(tid);
                sessionIds.add(sid);
                subjects.add(sub);
            }

            CountDownLatch gate = new CountDownLatch(1);
            List<UUID> runIds = Collections.synchronizedList(new ArrayList<>(Collections.nCopies(12, null)));
            int genStartIdx = OBSERVED_GPU_FENCING_GENS.size();

            try (ExecutorService callers = Executors.newFixedThreadPool(12)) {
                List<Future<Void>> futures = new ArrayList<>();
                for (int i = 0; i < 12; i++) {
                    final int idx = i;
                    futures.add(callers.submit((Callable<Void>) () -> {
                        gate.await(5, TimeUnit.SECONDS);
                        UUID tid = tenantIds.get(idx);
                        String sub = subjects.get(idx);
                        Authentication auth = researcherAuth(sub);
                        ApiDtos.PredictionRunResponse resp = DbContextHolder.runWithContext(
                                DbExecutionContext.authenticatedUser(tid, UUID.randomUUID(), sub,
                                        Set.of("ROLE_researcher_analyst"), "somnisense-local-dev", sub),
                                () -> orchestrator.enqueueRun(sessionIds.get(idx), null, auth)
                        );
                        assertThat(resp.jobStatus()).isEqualTo(DomainEnums.JobStatus.QUEUED);
                        runIds.set(idx, resp.runId());
                        return null;
                    }));
                }
                gate.countDown();
                for (Future<Void> f : futures) {
                    f.get(15, TimeUnit.SECONDS);
                }
            }

            // Prove real TaskRejectedException saturation fired under core=1,max=1,queue=2 across 12 concurrent tenants
            assertThat(rejectedSubmissions.get()).isGreaterThan(0);

            for (int i = 0; i < 12; i++) {
                PredictionRunEntity completed = waitForRunStatusInPg(
                        tenantIds.get(i), runIds.get(i), DomainEnums.JobStatus.COMPLETED, 25_000L);
                assertThat(completed.getErrorCode()).isNull();
            }

            // Verify zero EXECUTOR_QUEUE_FULL errors & strict single-GPU concurrency
            assertThat(MAX_OBSERVED_CONCURRENT_INFER.get()).isEqualTo(1);
            List<Long> slice = new ArrayList<>(OBSERVED_GPU_FENCING_GENS.subList(genStartIdx, OBSERVED_GPU_FENCING_GENS.size()));
            assertStrictlyIncreasing(slice);

            // RLS tenant-isolation check: Tenant 0 researcher cannot see Tenant 1's run
            Optional<PredictionRunEntity> crossTenantRead = DbContextHolder.runWithContext(
                    DbExecutionContext.authenticatedUser(tenantIds.get(0), UUID.randomUUID(), subjects.get(0),
                            Set.of("ROLE_researcher_analyst"), "somnisense-local-dev", subjects.get(0)),
                    () -> new TransactionTemplate(txManager).execute(s -> runRepository.findById(runIds.get(1)))
            );
            assertThat(crossTenantRead).isEmpty();
        } finally {
            bounded.shutdown();
        }
    }

    @Test
    void deterministicEnqueueDuringDrainExitRaceCompletesInPostgres() throws Exception {
        INFER_SLEEP_MS.set(20L);
        String adminJwt = mintLocalToken("new9_race_admin", "system_admin");
        UUID tenantRace = createTenant(adminJwt, "new9_race_" + UUID.randomUUID().toString().substring(0, 6));
        String resSub = "new9_race_res";
        String resJwt = mintLocalToken(resSub, "researcher_analyst");
        grantResearcherMembership(adminJwt, tenantRace, resSub);

        UUID sid1 = createReadySessionViaMvc(resJwt, tenantRace, "ADV_NEWNINE_" + PSEUDONYM_SEQ.incrementAndGet());
        UUID sid2 = createReadySessionViaMvc(resJwt, tenantRace, "ADV_NEWNINE_" + PSEUDONYM_SEQ.incrementAndGet());

        ThreadPoolTaskExecutor bounded = new ThreadPoolTaskExecutor();
        bounded.setCorePoolSize(1);
        bounded.setMaxPoolSize(1);
        bounded.setQueueCapacity(2);
        bounded.setThreadNamePrefix("new9-race-");
        bounded.initialize();

        AtomicInteger submissions = new AtomicInteger();
        TaskExecutor countingExec = runnable -> {
            submissions.incrementAndGet();
            bounded.execute(runnable);
        };

        DurableInferenceQueueService queueSpy = spy(queueService);
        CountDownLatch inExitWindow = new CountDownLatch(1);
        CountDownLatch releaseExitWindow = new CountDownLatch(1);
        AtomicInteger exitCheckCount = new AtomicInteger();
        doAnswer(inv -> {
            Optional<java.time.Duration> realResult = (Optional<java.time.Duration>) inv.callRealMethod();
            if (realResult.isEmpty() && exitCheckCount.incrementAndGet() == 1) {
                inExitWindow.countDown();
                if (!releaseExitWindow.await(10, TimeUnit.SECONDS)) {
                    throw new AssertionError("Timed out waiting to release exit window");
                }
            }
            return realResult;
        }).when(queueSpy).findNextDelayedRetryWait(tenantRace);

        try {
            InferenceOrchestrationService orchestrator = createOrchestrator(countingExec, queueSpy);
            Authentication auth = researcherAuth(resSub);

            UUID run1Id = DbContextHolder.runWithContext(
                    DbExecutionContext.authenticatedUser(tenantRace, UUID.randomUUID(), resSub,
                            Set.of("ROLE_researcher_analyst"), "somnisense-local-dev", resSub),
                    () -> orchestrator.enqueueRun(sid1, null, auth).runId()
            );

            // Wait until Run 1 completes cleanly and Drain 1 sits inside findNextDelayedRetryWait right before exit
            assertThat(inExitWindow.await(15, TimeUnit.SECONDS)).isTrue();
            assertThat(submissions.get()).isEqualTo(1);
            assertThat(waitForRunStatusInPg(tenantRace, run1Id, DomainEnums.JobStatus.COMPLETED, 5_000L).getErrorCode())
                    .isNull();

            // Enqueue Run 2 right inside the drain-exit race window -> coalesced with 0 additional submissions
            UUID run2Id = DbContextHolder.runWithContext(
                    DbExecutionContext.authenticatedUser(tenantRace, UUID.randomUUID(), resSub,
                            Set.of("ROLE_researcher_analyst"), "somnisense-local-dev", resSub),
                    () -> orchestrator.enqueueRun(sid2, null, auth).runId()
            );
            assertThat(submissions.get()).isEqualTo(1);

            releaseExitWindow.countDown();
            PredictionRunEntity run2 = waitForRunStatusInPg(tenantRace, run2Id, DomainEnums.JobStatus.COMPLETED, 15_000L);
            assertThat(run2.getErrorCode()).isNull();
            assertThat(submissions.get()).isEqualTo(1);
        } finally {
            bounded.shutdown();
        }
    }

    @Test
    void rejectedDispatchRemainsQueuedThroughExecutorShutdownAndRecoversOnStartup() throws Exception {
        INFER_SLEEP_MS.set(20L);
        String adminJwt = mintLocalToken("new9_shut_admin", "system_admin");
        UUID tenantShut = createTenant(adminJwt, "new9_shut_" + UUID.randomUUID().toString().substring(0, 6));
        String resSub = "new9_shut_res";
        String resJwt = mintLocalToken(resSub, "researcher_analyst");
        grantResearcherMembership(adminJwt, tenantShut, resSub);

        UUID sid = createReadySessionViaMvc(resJwt, tenantShut, "ADV_NEWNINE_" + PSEUDONYM_SEQ.incrementAndGet());

        AtomicBoolean shuttingDown = new AtomicBoolean(true);
        AtomicInteger rejections = new AtomicInteger();
        ThreadPoolTaskExecutor healthyExecutor = new ThreadPoolTaskExecutor();
        healthyExecutor.setCorePoolSize(1);
        healthyExecutor.setMaxPoolSize(1);
        healthyExecutor.setQueueCapacity(2);
        healthyExecutor.setThreadNamePrefix("new9-recover-");
        healthyExecutor.initialize();

        TaskExecutor shutdownThenHealthy = runnable -> {
            if (shuttingDown.get()) {
                rejections.incrementAndGet();
                throw new TaskRejectedException("Executor shutdown in progress");
            }
            healthyExecutor.execute(runnable);
        };

        try {
            InferenceOrchestrationService downOrchestrator = createOrchestrator(shutdownThenHealthy, queueService);
            downOrchestrator.setBusyRetryBackoffMillis(25L, 50L);
            Authentication auth = researcherAuth(resSub);

            UUID runId = DbContextHolder.runWithContext(
                    DbExecutionContext.authenticatedUser(tenantShut, UUID.randomUUID(), resSub,
                            Set.of("ROLE_researcher_analyst"), "somnisense-local-dev", resSub),
                    () -> downOrchestrator.enqueueRun(sid, null, auth).runId()
            );

            // Exhaust bounded busy reschedules (1 initial + 8 retries = 9) while executor stays down
            long deadline = System.currentTimeMillis() + 5_000L;
            while (rejections.get() < 9 && System.currentTimeMillis() < deadline) {
                Thread.sleep(15L);
            }
            Thread.sleep(120L);
            assertThat(rejections.get()).isEqualTo(9);

            PredictionRunEntity stillQueued = DbContextHolder.runWithContext(
                    DbExecutionContext.authenticatedUser(tenantShut, UUID.randomUUID(), resSub,
                            Set.of("ROLE_researcher_analyst"), "somnisense-local-dev", resSub),
                    () -> new TransactionTemplate(txManager).execute(s -> runRepository.findById(runId).orElseThrow())
            );
            assertThat(stillQueued.getJobStatus()).isEqualTo(DomainEnums.JobStatus.QUEUED);
            assertThat(stillQueued.getErrorCode()).isNull();

            // Fresh instance startup recovery after restart
            shuttingDown.set(false);
            InferenceOrchestrationService restartedOrchestrator = createOrchestrator(shutdownThenHealthy, queueService);
            restartedOrchestrator.recoverOrphanedRunsOnStartup();

            PredictionRunEntity recovered = waitForRunStatusInPg(tenantShut, runId, DomainEnums.JobStatus.COMPLETED, 15_000L);
            assertThat(recovered.getErrorCode()).isNull();
        } finally {
            healthyExecutor.shutdown();
        }
    }

    private InferenceOrchestrationService createOrchestrator(TaskExecutor executor, DurableInferenceQueueService qService) {
        InferenceOrchestrationService svc = new InferenceOrchestrationService(
                sessionRepository,
                streamAssetRepository,
                qcRepository,
                modelVersionRepository,
                runRepository,
                eventRepository,
                blobStorage,
                streamValidator,
                fastApiClient,
                auditService,
                appProperties,
                objectMapper,
                executor,
                txManager,
                tenantRepositoryProvider,
                sessionTenantMapRepositoryProvider
        );
        svc.setDurableQueueService(qService);
        svc.setGpuLeaseService(gpuLeaseService);
        return svc;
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

    private PredictionRunEntity waitForRunStatusInPg(
            UUID tenantId,
            UUID runId,
            DomainEnums.JobStatus expected,
            long timeoutMillis
    ) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        PredictionRunEntity last = null;
        while (System.currentTimeMillis() < deadline) {
            last = DbContextHolder.runWithContext(
                    DbExecutionContext.authenticatedUser(tenantId, UUID.randomUUID(), "poller",
                            Set.of("ROLE_researcher_analyst"), "somnisense-local-dev", "poller"),
                    () -> new TransactionTemplate(txManager).execute(s -> runRepository.findById(runId).orElseThrow())
            );
            if (last.getJobStatus() == expected) {
                return last;
            }
            assertThat(last.getErrorCode()).isNotEqualTo("EXECUTOR_QUEUE_FULL");
            assertThat(last.getJobStatus()).isNotEqualTo(DomainEnums.JobStatus.FAILED);
            Thread.sleep(40L);
        }
        throw new AssertionError("Timed out waiting for run " + runId + " -> " + expected + ", last=" + (last != null ? last.getJobStatus() : null));
    }

    private static void assertStrictlyIncreasing(List<Long> values) {
        assertThat(values).isNotEmpty();
        for (int i = 1; i < values.size(); i++) {
            assertThat(values.get(i)).isGreaterThan(values.get(i - 1));
        }
    }

    private static Authentication researcherAuth(String subject) {
        return new UsernamePasswordAuthenticationToken(
                subject, "n/a", List.of(new SimpleGrantedAuthority("ROLE_researcher_analyst")));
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
