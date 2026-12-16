package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.somnisense.advanced.config.AppProperties;
import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.ModelVersionEntity;
import com.somnisense.advanced.domain.PredictionRunEntity;
import com.somnisense.advanced.domain.RecordingSessionEntity;
import com.somnisense.advanced.repository.ModelVersionRepository;
import com.somnisense.advanced.repository.PredictedEventIntervalRepository;
import com.somnisense.advanced.repository.PredictionRunRepository;
import com.somnisense.advanced.repository.RecordingSessionRepository;
import com.somnisense.advanced.repository.SessionTenantMapRepository;
import com.somnisense.advanced.repository.StreamAssetRepository;
import com.somnisense.advanced.repository.SignalQualityAssessmentRepository;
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
import com.somnisense.advanced.web.ApiExceptions;
import com.sun.net.httpserver.HttpServer;
import jakarta.persistence.EntityManager;
import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.task.TaskExecutor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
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
 * Isolated PostgreSQL 19 (V1-V14) Spring + queue + orchestration verification suite.
 * Covers Requirements 4-15: default maxAttempts=1 preservation, atomic 5-field ownership revocation,
 * PG clock eligibility (app clock skew immunity), full-jitter 3-attempt bound, permanent/ambiguous
 * exclusions, recovery isolation, bounded wake-up without hot loops/lost signals, 10-thread racing,
 * and tenant RLS.
 */
@SpringBootTest
@ActiveProfiles("local")
class P2V14DurableRetrySchedulingIntegrationTest {

    private static final UUID ADMIN_USER_ID = UUID.randomUUID();
    private static final AtomicInteger SEQ = new AtomicInteger(70000);

    @TempDir
    static Path tempStorageRoot;

    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("somnisense_advanced")
            .withUsername("somnisense_pg_admin")
            .withPassword("p2v14_admin_pwd");

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres.start();
        try (Connection conn = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement st = conn.createStatement()) {
            st.execute("CREATE ROLE somnisense_migrator WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'p2v14_mig_pwd'");
            st.execute("CREATE ROLE somnisense_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'p2v14_app_pwd'");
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
        reg.add("spring.datasource.password", () -> "p2v14_app_pwd");
        reg.add("spring.flyway.user", () -> "somnisense_migrator");
        reg.add("spring.flyway.password", () -> "p2v14_mig_pwd");
        reg.add("somnisense.storage.root", () -> tempStorageRoot.toAbsolutePath().toString());
        reg.add("somnisense.security.local-jwt-secret", () -> "p2-v14-test-only-hmac-key-0123456789abcdef");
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

    private record Seeded(UUID tenantId, UUID sessionId, UUID runId, String[] modelInfo) {
    }

    private Seeded seedRun(int maxAttempts) {
        return seedRunInTenant(UUID.randomUUID(), true, maxAttempts, 0L);
    }

    private Seeded seedRunInTenant(UUID tenantId, boolean createTenant, int maxAttempts, long delayMillis) {
        UUID patientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        String pseudo = "ADV_VFOUR_" + SEQ.incrementAndGet();
        TransactionTemplate tx = new TransactionTemplate(txManager);
        String[] modelInfo = DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(tenantId, ADMIN_USER_ID, "v14_admin",
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", "v14_admin"),
                () -> tx.execute(s -> {
                    if (createTenant) {
                        jdbcTemplate.update(
                                "INSERT INTO public.tenants (tenant_id, tenant_slug, display_name, tenant_status) VALUES (?, ?, ?, 'ACTIVE')",
                                tenantId, "v14-" + tenantId.toString().substring(0, 8), "V14 Tenant"
                        );
                    }
                    jdbcTemplate.update(
                            "INSERT INTO public.patients (patient_id, patient_pseudonym, cohort_origin, tenant_id) VALUES (?, ?, 'APSAA_V2', ?)",
                            patientId, pseudo, tenantId
                    );
                    jdbcTemplate.update(
                            "INSERT INTO public.recording_sessions (session_id, patient_id, tenant_id, owner_subject, duration_seconds, lifecycle_status, sync_contract, sync_slope, sync_intercept_s) "
                                    + "VALUES (?, ?, ?, 'v14_res', 120.0, 'SYNC_AUDITED', 'CONTRACT_A_RETROSPECTIVE', 1.0, 0.0)",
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

    private DurableInferenceQueueService isolatedQueueWithPolicy(InferenceRetryPolicy policy) {
        DurableInferenceQueueService svc = new DurableInferenceQueueService(
                entityManager, runRepository, sessionRepository, streamAssetRepository,
                modelVersionRepository, eventRepository, blobStorage, auditService, txManager
        );
        svc.setRetryPolicy(policy);
        return svc;
    }

    private Map<String, Object> readRow(UUID tenantId, UUID runId) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        return DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(tenantId, ADMIN_USER_ID, "v14_admin",
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", "v14_admin"),
                () -> tx.execute(s -> jdbcTemplate.queryForMap(
                        "SELECT job_status, worker_id, worker_lease_token, claimed_at, lease_expires_at, heartbeat_at, "
                                + "next_attempt_at, attempt_count, max_attempts, fencing_generation, error_code, output_npz_uri "
                                + "FROM public.prediction_runs WHERE run_id = ?",
                        runId
                ))
        );
    }

    @Test
    void defaultEntityMaxAttemptsRemainsOneAndTransientFailureWithoutActivationFailsImmediately() {
        PredictionRunEntity fresh = new PredictionRunEntity(
                null, null, DomainEnums.JobStatus.QUEUED, DomainEnums.CalibrationStatus.CALIBRATED_TRAIN_ONLY,
                DomainEnums.SyncContract.CONTRACT_A_RETROSPECTIVE, DomainEnums.OperatingRegime.MAXF1,
                "R6_Composite_Hardened6B", true, null, "{}"
        );
        assertThat(fresh.getMaxAttempts()).isEqualTo(1);
        assertThat(fresh.getAttemptCount()).isZero();
        assertThat(fresh.getNextAttemptAt()).isNull();

        Seeded seeded = seedRun(1);
        var lease = queueService.claimNextQueuedRun(seeded.tenantId(), "worker-def", Duration.ofSeconds(60)).orElseThrow();
        assertThat(lease.maxAttempts()).isEqualTo(1);
        var disp = queueService.handleRunExecutionFailure(
                lease,
                new ApiExceptions.UpstreamInferenceException(HttpStatus.SERVICE_UNAVAILABLE, "CUDA_INFERENCE_BUSY", "busy"),
                InferenceRetryPolicy.ExecutionPhase.REQUEST_SENT
        );
        assertThat(disp).isEqualTo(DurableInferenceQueueService.FailureDisposition.TERMINAL_FAILED);
        assertThat(readRow(seeded.tenantId(), seeded.runId()).get("job_status")).isEqualTo("FAILED");
        assertThat(readRow(seeded.tenantId(), seeded.runId()).get("next_attempt_at")).isNull();
    }

    @Test
    void atomicOwnershipRevocationClockSkewImmunityAndThreeAttemptBoundWithFullJitter() throws Exception {
        Seeded seeded = seedRun(3);

        // Skewed application clock (+1h in the future) MUST NOT cause early claim before PostgreSQL next_attempt_at
        Clock skewedFutureClock = Clock.fixed(Instant.now().plusSeconds(3600), ZoneOffset.UTC);
        long expectedNsAttempt1 = 600_000_000L; // 600 ms
        long expectedNsAttempt2 = 400_000_000L; // 400 ms
        DurableInferenceQueueService deterministicQueue = isolatedQueueWithPolicy(
                new InferenceRetryPolicy(skewedFutureClock, bound -> Math.min(bound - 1L, expectedNsAttempt1))
        );

        var lease1 = deterministicQueue.claimNextQueuedRun(seeded.tenantId(), "worker-v14-1", Duration.ofSeconds(60)).orElseThrow();
        deterministicQueue.transitionStage(lease1, DomainEnums.JobStatus.INFERRING);

        var disp1 = deterministicQueue.handleRunExecutionFailure(
                lease1,
                new ApiExceptions.UpstreamInferenceException(HttpStatus.SERVICE_UNAVAILABLE, "CUDA_INFERENCE_BUSY", "slot busy"),
                InferenceRetryPolicy.ExecutionPhase.REQUEST_SENT
        );
        assertThat(disp1).isEqualTo(DurableInferenceQueueService.FailureDisposition.RETRY_QUEUED);

        // 1. All 5 ownership columns cleared; next_attempt_at set via PG clock
        Map<String, Object> rowAfter1 = readRow(seeded.tenantId(), seeded.runId());
        assertThat(rowAfter1.get("job_status")).isEqualTo("QUEUED");
        assertThat(rowAfter1.get("worker_id")).isNull();
        assertThat(rowAfter1.get("worker_lease_token")).isNull();
        assertThat(rowAfter1.get("claimed_at")).isNull();
        assertThat(rowAfter1.get("lease_expires_at")).isNull();
        assertThat(rowAfter1.get("heartbeat_at")).isNull();
        assertThat(rowAfter1.get("next_attempt_at")).isNotNull();
        assertThat(rowAfter1.get("attempt_count")).isEqualTo(1);
        assertThat(rowAfter1.get("error_code")).isEqualTo("CUDA_INFERENCE_BUSY");

        // 2. Previous worker rejected on renew, transition, failure, and publish after revocation
        assertThatThrownBy(() -> deterministicQueue.renewLease(lease1, Duration.ofSeconds(60)))
                .isInstanceOf(DurableInferenceQueueService.StaleWorkerLeaseException.class);
        assertThatThrownBy(() -> deterministicQueue.transitionStage(lease1, DomainEnums.JobStatus.INFERRING))
                .isInstanceOf(DurableInferenceQueueService.StaleWorkerLeaseException.class);
        assertThatThrownBy(() -> deterministicQueue.handleRunExecutionFailure(
                lease1, new FastApiInferenceClient.InferenceConnectException("refused"), InferenceRetryPolicy.ExecutionPhase.REQUEST_SENT))
                .isInstanceOf(DurableInferenceQueueService.StaleWorkerLeaseException.class);
        assertThatThrownBy(() -> deterministicQueue.publishVerifiedResultAndComplete(
                lease1, lease1.stagingOutputNpzKey(), lease1.canonicalOutputNpzKey(), "f".repeat(64),
                DomainEnums.JobStatus.COMPLETED, "c".repeat(64), "{}", "[]",
                0.0f, 1.0f, 1.0f, 0.5f, 0.5f, 0.6f, 1.0f, List.of()))
                .isInstanceOf(DurableInferenceQueueService.StaleWorkerLeaseException.class);

        // 3. Recovery does NOT treat delayed QUEUED retry as expired active lease
        var rec = deterministicQueue.recoverTenantRuns(seeded.tenantId());
        assertThat(rec.untouchedUnclaimedQueued()).isEqualTo(1);
        assertThat(rec.requeuedExpiredQueued()).isZero();
        assertThat(rec.failedExpiredOrOrphanedRuns()).isZero();

        // 4. Cannot claim before next_attempt_at even with skewed JVM clock
        assertThat(deterministicQueue.hasClaimableQueuedRuns(seeded.tenantId())).isFalse();
        assertThat(deterministicQueue.claimNextQueuedRun(seeded.tenantId(), "worker-early", Duration.ofSeconds(60))).isEmpty();
        assertThat(deterministicQueue.findNextDelayedRetryWait(seeded.tenantId())).isPresent();

        // 5. Claim succeeds cleanly once PG clock passes next_attempt_at, clearing next_attempt_at atomically
        Thread.sleep(700L);
        assertThat(deterministicQueue.hasClaimableQueuedRuns(seeded.tenantId())).isTrue();
        var lease2 = deterministicQueue.claimNextQueuedRun(seeded.tenantId(), "worker-v14-2", Duration.ofSeconds(60)).orElseThrow();
        assertThat(lease2.attemptCount()).isEqualTo(2);
        assertThat(lease2.fencingGeneration()).isEqualTo(2L);
        assertThat(readRow(seeded.tenantId(), seeded.runId()).get("next_attempt_at")).isNull();

        // 6. Attempt 2 fails with skewed past clock -> PG clock still gates retry eligibility safely; Attempt 3 reaches terminal FAILED
        Clock skewedPastClock = Clock.fixed(Instant.now().minusSeconds(3600), ZoneOffset.UTC);
        DurableInferenceQueueService pastClockQueue = isolatedQueueWithPolicy(
                new InferenceRetryPolicy(skewedPastClock, bound -> Math.min(bound - 1L, expectedNsAttempt2))
        );
        pastClockQueue.transitionStage(lease2, DomainEnums.JobStatus.INFERRING);
        assertThat(pastClockQueue.handleRunExecutionFailure(
                lease2, new FastApiInferenceClient.InferenceConnectException("refused"), InferenceRetryPolicy.ExecutionPhase.REQUEST_SENT))
                .isEqualTo(DurableInferenceQueueService.FailureDisposition.RETRY_QUEUED);
        assertThat(pastClockQueue.claimNextQueuedRun(seeded.tenantId(), "worker-early-2", Duration.ofSeconds(60))).isEmpty();

        Thread.sleep(500L);
        var lease3 = pastClockQueue.claimNextQueuedRun(seeded.tenantId(), "worker-v14-3", Duration.ofSeconds(60)).orElseThrow();
        assertThat(lease3.attemptCount()).isEqualTo(3);
        pastClockQueue.transitionStage(lease3, DomainEnums.JobStatus.INFERRING);
        assertThat(pastClockQueue.handleRunExecutionFailure(
                lease3, new FastApiInferenceClient.InferenceConnectException("exhausted"), InferenceRetryPolicy.ExecutionPhase.REQUEST_SENT))
                .isEqualTo(DurableInferenceQueueService.FailureDisposition.TERMINAL_FAILED);

        Map<String, Object> finalRow = readRow(seeded.tenantId(), seeded.runId());
        assertThat(finalRow.get("job_status")).isEqualTo("FAILED");
        assertThat(finalRow.get("attempt_count")).isEqualTo(3);
        assertThat(finalRow.get("next_attempt_at")).isNull();
        assertThat(pastClockQueue.claimNextQueuedRun(seeded.tenantId(), "worker-4", Duration.ofSeconds(60))).isEmpty();
    }

    @Test
    void permanentAndAmbiguousOutcomesBypassRetryAndRespectFullJitterBounds() {
        List<Throwable> nonRetryables = List.of(
                new ApiExceptions.ChecksumMismatchException("bad sha"),
                new ApiExceptions.InvalidStreamException("corrupt input"),
                new ApiExceptions.UpstreamInferenceException(HttpStatus.BAD_GATEWAY, "INFERENCE_AUTH_FAILED", "auth"),
                new FastApiInferenceClient.InferenceReadTimeoutException("read timeout after post"),
                new DataAccessResourceFailureException("db error")
        );
        for (Throwable ex : nonRetryables) {
            Seeded seeded = seedRun(3);
            var lease = queueService.claimNextQueuedRun(seeded.tenantId(), "worker-nr", Duration.ofSeconds(60)).orElseThrow();
            InferenceRetryPolicy.ExecutionPhase phase = (ex instanceof FastApiInferenceClient.InferenceReadTimeoutException)
                    ? InferenceRetryPolicy.ExecutionPhase.REQUEST_SENT
                    : InferenceRetryPolicy.ExecutionPhase.RESPONSE_RECEIVED;
            var disp = queueService.handleRunExecutionFailure(lease, ex, phase);
            assertThat(disp).as("Non-retryable %s", ex.getClass().getSimpleName())
                    .isEqualTo(DurableInferenceQueueService.FailureDisposition.TERMINAL_FAILED);
            Map<String, Object> row = readRow(seeded.tenantId(), seeded.runId());
            assertThat(row.get("job_status")).isEqualTo("FAILED");
            assertThat(row.get("attempt_count")).isEqualTo(1);
            assertThat(row.get("next_attempt_at")).isNull();
        }
    }

    @Test
    void tenCompetingClaimersYieldSingleWinnerAfterEligibilityAndTenantRlsIsolatesTenants() throws Exception {
        Seeded seededA = seedRun(2);
        Seeded seededB = seedRun(2);
        DurableInferenceQueueService q = isolatedQueueWithPolicy(
                new InferenceRetryPolicy(Clock.systemUTC(), bound -> Math.min(bound - 1L, 250_000_000L))
        );
        var lease1 = q.claimNextQueuedRun(seededA.tenantId(), "winner-init", Duration.ofSeconds(30)).orElseThrow();
        assertThat(q.handleRunExecutionFailure(
                lease1, new FastApiInferenceClient.InferenceConnectException("refused"), InferenceRetryPolicy.ExecutionPhase.REQUEST_SENT))
                .isEqualTo(DurableInferenceQueueService.FailureDisposition.RETRY_QUEUED);

        // Tenant B sees neither Tenant A's delayed run nor any claimable run when paused
        assertThat(q.findNextDelayedRetryWait(seededA.tenantId())).isPresent();
        var otherTenantCheck = q.claimNextQueuedRun(seededB.tenantId(), "tenantB-worker", Duration.ofSeconds(30)).orElseThrow();
        assertThat(otherTenantCheck.runId()).isEqualTo(seededB.runId());
        assertThat(q.claimNextQueuedRun(seededB.tenantId(), "tenantB-worker-2", Duration.ofSeconds(30))).isEmpty();

        Thread.sleep(350L);
        int threads = 10;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<Optional<DurableInferenceQueueService.ClaimedRunLease>>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final String worker = "racer-" + i;
            futures.add(pool.submit((Callable<Optional<DurableInferenceQueueService.ClaimedRunLease>>) () -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return q.claimNextQueuedRun(seededA.tenantId(), worker, Duration.ofSeconds(30));
            }));
        }
        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        go.countDown();
        List<DurableInferenceQueueService.ClaimedRunLease> winners = new ArrayList<>();
        for (Future<Optional<DurableInferenceQueueService.ClaimedRunLease>> f : futures) {
            f.get(15, TimeUnit.SECONDS).ifPresent(winners::add);
        }
        pool.shutdownNow();
        assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();

        assertThat(winners).hasSize(1);
        assertThat(winners.get(0).attemptCount()).isEqualTo(2);
        assertThat(winners.get(0).fencingGeneration()).isEqualTo(2L);
        assertThat(readRow(seededA.tenantId(), seededA.runId()).get("next_attempt_at")).isNull();
    }

    @Test
    void boundedWakeupCompletesDelayedRetryAfterRestartAndInitialBusyWithoutHotLoop() throws Exception {
        Seeded seeded = seedRun(3);
        DurableInferenceQueueService q = isolatedQueueWithPolicy(
                new InferenceRetryPolicy(Clock.systemUTC(), bound -> Math.min(bound - 1L, 550_000_000L))
        );
        AtomicInteger calls = new AtomicInteger(0);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/infer", ex -> {
            int call = calls.incrementAndGet();
            if (call == 1) {
                byte[] busy = "{\"error_code\":\"CUDA_INFERENCE_BUSY\",\"detail\":\"busy\",\"request_id\":\"r1\"}"
                        .getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(503, busy.length);
                try (var os = ex.getResponseBody()) {
                    os.write(busy);
                }
                return;
            }
            try {
                JsonNode reqJson = objectMapper.readTree(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                String outputUri = reqJson.get("output_npz_uri").asString();
                byte[] npz = "v14-restart-wakeup-npz".getBytes(StandardCharsets.UTF_8);
                String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(npz));
                var staged = blobStorage.stageValidatedStream(new ByteArrayInputStream(npz), 4096, p -> 4000);
                blobStorage.commitStagedBlob(staged, outputUri);
                String calSha = seeded.modelInfo()[2].isBlank() ? "c".repeat(64) : seeded.modelInfo()[2];
                String ok = """
                        {
                          "run_id":"%s","session_id":"%s","patient_pseudonym":"ADV_VFOUR_90001","cohort_origin":"APSAA_V2",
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
                        """.formatted(
                        seeded.runId(), seeded.sessionId(), seeded.modelInfo()[0], seeded.modelInfo()[0],
                        seeded.modelInfo()[1], calSha, outputUri, sha);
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
        InferenceOrchestrationService restartedOrchestrator = null;
        try {
            int port = server.getAddress().getPort();
            AppProperties props = new AppProperties(
                    appProperties.storage(),
                    appProperties.security(),
                    new AppProperties.AsyncProperties(1, 1, 4, 300),
                    new AppProperties.InferenceProperties(true, "http://127.0.0.1:" + port, "v14-internal-token-0123456789", 5, 240)
            );
            FastApiInferenceClient client = new FastApiInferenceClient(
                    RestClient.builder().baseUrl("http://127.0.0.1:" + port).build(), props, objectMapper
            );
            orchestrator = new InferenceOrchestrationService(
                    sessionRepository, streamAssetRepository, qcRepository, modelVersionRepository,
                    runRepository, eventRepository, blobStorage, streamValidator, client, auditService,
                    props, objectMapper, inferenceExecutor, txManager, tenantRepositoryProvider, sessionTenantMapRepositoryProvider
            );
            orchestrator.setDurableQueueService(q);
            orchestrator.setGpuLeaseService(gpuLeaseService);

            // Call #1 hits 503 CUDA_INFERENCE_BUSY and persists ~550ms next_attempt_at
            orchestrator.drainTenantQueue(seeded.tenantId());
            // Simulate restart immediately: shut down old orchestrator scheduler, start fresh orchestrator calling startup recovery
            orchestrator.shutdownHeartbeatScheduler();

            Map<String, Object> delayedRow = readRow(seeded.tenantId(), seeded.runId());
            assertThat(delayedRow.get("job_status")).isEqualTo("QUEUED");
            assertThat(delayedRow.get("worker_lease_token")).isNull();
            assertThat(delayedRow.get("next_attempt_at")).isNotNull();
            assertThat(calls.get()).isEqualTo(1);

            restartedOrchestrator = new InferenceOrchestrationService(
                    sessionRepository, streamAssetRepository, qcRepository, modelVersionRepository,
                    runRepository, eventRepository, blobStorage, streamValidator, client, auditService,
                    props, objectMapper, inferenceExecutor, txManager, tenantRepositoryProvider, sessionTenantMapRepositoryProvider
            );
            restartedOrchestrator.setDurableQueueService(q);
            restartedOrchestrator.setGpuLeaseService(gpuLeaseService);
            restartedOrchestrator.recoverOrphanedRunsOnStartup();

            long deadline = System.currentTimeMillis() + 5_000L;
            Map<String, Object> doneRow = Map.of();
            while (System.currentTimeMillis() < deadline) {
                doneRow = readRow(seeded.tenantId(), seeded.runId());
                if ("COMPLETED".equals(doneRow.get("job_status"))) {
                    break;
                }
                Thread.sleep(30L);
            }

            assertThat(doneRow.get("job_status")).isEqualTo("COMPLETED");
            assertThat(doneRow.get("attempt_count")).isEqualTo(2);
            assertThat(doneRow.get("next_attempt_at")).isNull();
            assertThat(String.valueOf(doneRow.get("output_npz_uri")))
                    .startsWith("sessions/" + seeded.sessionId() + "/runs/" + seeded.runId() + "/published/");
            assertThat(calls.get()).isEqualTo(2);
        } finally {
            if (orchestrator != null) {
                orchestrator.shutdownHeartbeatScheduler();
            }
            if (restartedOrchestrator != null) {
                restartedOrchestrator.shutdownHeartbeatScheduler();
            }
            server.stop(0);
        }
    }

    @Test
    void earlierDelayedRetryPreemptsLongerWakeupWithoutHotLoop() throws Exception {
        UUID tenantId = UUID.randomUUID();
        Seeded longRunA = seedRunInTenant(tenantId, true, 3, 15_000L);
        DurableInferenceQueueService queueSpy = Mockito.spy(
                isolatedQueueWithPolicy(new InferenceRetryPolicy(Clock.systemUTC(), bound -> 0L))
        );
        AtomicInteger calls = new AtomicInteger(0);
        AtomicReference<String> calledRunId = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/infer", ex -> {
            calls.incrementAndGet();
            try {
                JsonNode reqJson = objectMapper.readTree(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                String reqRunId = reqJson.get("run_id").asString();
                calledRunId.set(reqRunId);
                String reqSessionId = reqJson.get("session_id").asString();
                String outputUri = reqJson.get("output_npz_uri").asString();
                byte[] npz = "v14-preempt-wakeup-npz".getBytes(StandardCharsets.UTF_8);
                String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(npz));
                var staged = blobStorage.stageValidatedStream(new ByteArrayInputStream(npz), 4096, p -> 4000);
                blobStorage.commitStagedBlob(staged, outputUri);
                String calSha = longRunA.modelInfo()[2].isBlank() ? "c".repeat(64) : longRunA.modelInfo()[2];
                String ok = """
                        {
                          "run_id":"%s","session_id":"%s","patient_pseudonym":"ADV_VFOUR_PREEMPT","cohort_origin":"APSAA_V2",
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
                        """.formatted(
                        reqRunId, reqSessionId, longRunA.modelInfo()[0], longRunA.modelInfo()[0],
                        longRunA.modelInfo()[1], calSha, outputUri, sha);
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
            int port = server.getAddress().getPort();
            AppProperties props = new AppProperties(
                    appProperties.storage(),
                    appProperties.security(),
                    new AppProperties.AsyncProperties(1, 1, 4, 300),
                    new AppProperties.InferenceProperties(true, "http://127.0.0.1:" + port, "v14-internal-token-0123456789", 5, 240)
            );
            FastApiInferenceClient client = new FastApiInferenceClient(
                    RestClient.builder().baseUrl("http://127.0.0.1:" + port).build(), props, objectMapper
            );
            orchestrator = new InferenceOrchestrationService(
                    sessionRepository, streamAssetRepository, qcRepository, modelVersionRepository,
                    runRepository, eventRepository, blobStorage, streamValidator, client, auditService,
                    props, objectMapper, inferenceExecutor, txManager, tenantRepositoryProvider, sessionTenantMapRepositoryProvider
            );
            orchestrator.setDurableQueueService(queueSpy);
            orchestrator.setGpuLeaseService(gpuLeaseService);

            // 1. Drain with only 15s-delayed Run A -> schedules ~15s wakeup timer, zero HTTP calls
            orchestrator.drainTenantQueue(tenantId);
            assertThat(calls.get()).isZero();

            // 2. Seed strictly earlier 450ms-delayed Run B in the same tenant -> drain preempts 15s timer
            Seeded shortRunB = seedRunInTenant(tenantId, false, 3, 450L);
            long startedMs = System.currentTimeMillis();
            orchestrator.drainTenantQueue(tenantId);

            long deadline = startedMs + 4_000L;
            Map<String, Object> doneRowB = Map.of();
            while (System.currentTimeMillis() < deadline) {
                doneRowB = readRow(tenantId, shortRunB.runId());
                if ("COMPLETED".equals(doneRowB.get("job_status"))) {
                    break;
                }
                Thread.sleep(30L);
            }
            long elapsedMs = System.currentTimeMillis() - startedMs;

            assertThat(doneRowB.get("job_status")).isEqualTo("COMPLETED");
            assertThat(elapsedMs).isLessThan(4_000L);
            assertThat(doneRowB.get("attempt_count")).isEqualTo(1);
            assertThat(doneRowB.get("next_attempt_at")).isNull();
            assertThat(calls.get()).isEqualTo(1);
            assertThat(calledRunId.get()).isEqualTo(shortRunB.runId().toString());

            // Longer-delayed Run A remains untouched in QUEUED
            Map<String, Object> rowA = readRow(tenantId, longRunA.runId());
            assertThat(rowA.get("job_status")).isEqualTo("QUEUED");
            assertThat(rowA.get("attempt_count")).isEqualTo(0);
            assertThat(rowA.get("next_attempt_at")).isNotNull();

            // Quantitative hot-loop check: single-shot wakeup checks DB only on drain + wakeup, not busy-polling
            Mockito.verify(queueSpy, Mockito.atMost(6)).hasClaimableQueuedRuns(tenantId);
            Mockito.verify(queueSpy, Mockito.atMost(6)).findNextDelayedRetryWait(tenantId);
        } finally {
            if (orchestrator != null) {
                orchestrator.shutdownHeartbeatScheduler();
            }
            server.stop(0);
        }
    }
}
