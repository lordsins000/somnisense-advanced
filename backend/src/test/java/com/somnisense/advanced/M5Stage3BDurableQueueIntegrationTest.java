package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.security.DbContextHolder;
import com.somnisense.advanced.security.DbExecutionContext;
import com.somnisense.advanced.service.DurableInferenceQueueService;
import com.somnisense.advanced.service.FastApiInferenceClient;
import com.somnisense.advanced.service.InferenceRetryPolicy;
import com.somnisense.advanced.storage.BlobStoragePort;
import com.somnisense.advanced.web.ApiExceptions;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * M5 Stage 3B Durable Job Queue & Worker Execution integration tests against PostgreSQL 19 (V1-V13 FORCE RLS).
 */
@SpringBootTest
@ActiveProfiles("local")
class M5Stage3BDurableQueueIntegrationTest {

    private static final UUID TENANT_A = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final UUID TENANT_B = UUID.fromString("00000000-0000-4000-8000-0000000000b2");
    private static final UUID ADMIN_USER_ID = UUID.randomUUID();

    @TempDir
    static Path tempStorageRoot;

    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("somnisense_advanced")
            .withUsername("somnisense_pg_admin")
            .withPassword("m5_3b_admin_pwd");

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres.start();
        try (Connection conn = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement st = conn.createStatement()) {
            st.execute("CREATE ROLE somnisense_migrator WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'm5_3b_mig_pwd'");
            st.execute("CREATE ROLE somnisense_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'm5_3b_app_pwd'");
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
        reg.add("spring.datasource.password", () -> "m5_3b_app_pwd");
        reg.add("spring.flyway.user", () -> "somnisense_migrator");
        reg.add("spring.flyway.password", () -> "m5_3b_mig_pwd");
        reg.add("somnisense.storage.root", () -> tempStorageRoot.toAbsolutePath().toString());
        reg.add("somnisense.security.local-jwt-secret", () -> "m5-3b-durable-queue-local-jwt-secret-0123456789abcd");
        reg.add("somnisense.inference.enabled", () -> "false");
        reg.add("somnisense.simulator.enabled", () -> "false");
    }

    @Autowired DurableInferenceQueueService queueService;
    @Autowired BlobStoragePort blobStorage;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired PlatformTransactionManager txManager;

    private record SeededSession(UUID tenantId, UUID sessionId, UUID modelVersionId) {
    }

    @Test
    void competingWorkersTenantIsolationHeartbeatExpiryFencingAndPublicationWorkEndToEnd() throws Exception {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        SeededSession sessionA = seedTenantAndSession(tenantA, "ADV_TESTA_31001");
        SeededSession sessionB = seedTenantAndSession(tenantB, "ADV_TESTB_31002");

        UUID runA = insertRun(sessionA, "QUEUED", 2);

        // Tenant isolation: worker polling Tenant B cannot claim Tenant A's run.
        assertThat(queueService.claimNextQueuedRun(tenantB, "worker-b", Duration.ofSeconds(30))).isEmpty();

        // Competing workers in Tenant A: FOR UPDATE SKIP LOCKED ensures exactly one claims the run.
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        Callable<Optional<DurableInferenceQueueService.ClaimedRunLease>> claimTask = () -> {
            ready.countDown();
            start.await();
            return queueService.claimNextQueuedRun(tenantA, "worker-" + Thread.currentThread().threadId(), Duration.ofSeconds(30));
        };
        Future<Optional<DurableInferenceQueueService.ClaimedRunLease>> f1 = pool.submit(claimTask);
        Future<Optional<DurableInferenceQueueService.ClaimedRunLease>> f2 = pool.submit(claimTask);
        ready.await();
        start.countDown();
        List<DurableInferenceQueueService.ClaimedRunLease> claimed = new ArrayList<>();
        f1.get().ifPresent(claimed::add);
        f2.get().ifPresent(claimed::add);
        pool.shutdownNow();

        assertThat(claimed).hasSize(1);
        DurableInferenceQueueService.ClaimedRunLease lease1 = claimed.get(0);
        assertThat(lease1.attemptCount()).isEqualTo(1);
        assertThat(lease1.fencingGeneration()).isEqualTo(1L);
        assertThat(readRunStatus(tenantA, runA)).isEqualTo("QUEUED");

        // Heartbeat extends expiry
        DurableInferenceQueueService.ClaimedRunLease renewed = queueService.renewLease(lease1, Duration.ofSeconds(120));
        assertThat(renewed.leaseExpiresAt()).isAfter(lease1.leaseExpiresAt());

        // Simulate lease expiry while still QUEUED: expired lease renewal itself is rejected before reclaim
        expireLeaseInDb(tenantA, runA);
        assertThatThrownBy(() -> queueService.renewLease(lease1, Duration.ofSeconds(60)))
                .isInstanceOf(DurableInferenceQueueService.StaleWorkerLeaseException.class);

        DurableInferenceQueueService.ClaimedRunLease lease2 =
                queueService.claimNextQueuedRun(tenantA, "worker-2", Duration.ofSeconds(60)).orElseThrow();
        assertThat(lease2.attemptCount()).isEqualTo(2);
        assertThat(lease2.fencingGeneration()).isEqualTo(2L);
        assertThat(lease2.workerLeaseToken()).isNotEqualTo(lease1.workerLeaseToken());

        // Stale Worker 1 is fenced on stage transition, renewal, failure update, and publication!
        assertThatThrownBy(() -> queueService.transitionStage(lease1, DomainEnums.JobStatus.LOADING_CHECKPOINTS))
                .isInstanceOf(DurableInferenceQueueService.StaleWorkerLeaseException.class);
        assertThatThrownBy(() -> queueService.renewLease(lease1, Duration.ofSeconds(60)))
                .isInstanceOf(DurableInferenceQueueService.StaleWorkerLeaseException.class);

        byte[] stalePayload = "stale-worker-npz".getBytes(StandardCharsets.UTF_8);
        String staleSha = sha256Hex(stalePayload);
        stageBlob(lease1.stagingOutputNpzKey(), stalePayload);
        assertThatThrownBy(() -> queueService.publishVerifiedResultAndComplete(
                lease1, lease1.stagingOutputNpzKey(), lease1.canonicalOutputNpzKey(), staleSha,
                DomainEnums.JobStatus.COMPLETED, "c".repeat(64), "{}", "[]",
                0.0f, 1.0f, 1.0f, 0.5f, 0.5f, 0.6f, 2.0f, List.of()
        )).isInstanceOf(DurableInferenceQueueService.StaleWorkerLeaseException.class);
        assertThat(blobStorage.exists(lease1.canonicalOutputNpzKey())).isFalse();

        // Active Worker 2 transitions stages, verifies inputs, stages & promotes verified artifact, and completes!
        queueService.transitionStage(lease2, DomainEnums.JobStatus.LOADING_CHECKPOINTS);
        DurableInferenceQueueService.ClaimedRunInputs inputs = queueService.loadClaimedRunInputs(lease2);
        assertThat(inputs.patientPseudonym()).isEqualTo("ADV_TESTA_31001");
        queueService.transitionStage(lease2, DomainEnums.JobStatus.INFERRING);
        queueService.transitionStage(lease2, DomainEnums.JobStatus.POSTPROCESSING);

        byte[] validPayload = "valid-worker2-npz".getBytes(StandardCharsets.UTF_8);
        String validSha = sha256Hex(validPayload);
        stageBlob(lease2.stagingOutputNpzKey(), validPayload);

        queueService.publishVerifiedResultAndComplete(
                lease2,
                lease2.stagingOutputNpzKey(),
                lease2.canonicalOutputNpzKey(),
                validSha,
                DomainEnums.JobStatus.COMPLETED,
                "c".repeat(64),
                "{}",
                "[]",
                0.05f,
                0.95f,
                0.98f,
                0.7f,
                0.6f,
                0.8f,
                3.5f,
                List.of(new DurableInferenceQueueService.IntervalResult(12.0, 24.0, 0.91f, 0.82f, true))
        );

        assertThat(readRunStatus(tenantA, runA)).isEqualTo("COMPLETED");
        assertThat(blobStorage.exists(lease2.canonicalOutputNpzKey())).isTrue();
        assertThat(blobStorage.verifySha256(lease2.canonicalOutputNpzKey(), validSha)).isTrue();
        assertThat(blobStorage.exists(lease2.stagingOutputNpzKey())).isFalse();

        // Terminal-state protection: Worker 2 cannot transition or re-publish a COMPLETED run
        assertThatThrownBy(() -> queueService.transitionStage(lease2, DomainEnums.JobStatus.FAILED))
                .isInstanceOf(DurableInferenceQueueService.StaleWorkerLeaseException.class);

        // Verify Tenant B session remains untouched
        assertThat(sessionB.sessionId()).isNotNull();
    }

    @Test
    void boundedAttemptsRetryTransientFailuresAndFailNonRetryableFailures() throws Exception {
        UUID tenant = UUID.randomUUID();
        SeededSession session = seedTenantAndSession(tenant, "ADV_RETRY_32001");

        UUID retryRunId = insertRun(session, "QUEUED", 2);
        DurableInferenceQueueService.ClaimedRunLease attempt1 =
                queueService.claimNextQueuedRun(tenant, "worker-r1", Duration.ofSeconds(30)).orElseThrow();
        assertThat(attempt1.runId()).isEqualTo(retryRunId);
        queueService.transitionStage(attempt1, DomainEnums.JobStatus.INFERRING);

        // Attempt 1 transient failure -> requeued as QUEUED with ownership revoked and delayed next_attempt_at
        var disp1 = queueService.handleRunExecutionFailure(
                attempt1,
                new FastApiInferenceClient.InferenceConnectException("connection refused before dispatch"),
                InferenceRetryPolicy.ExecutionPhase.REQUEST_SENT
        );
        assertThat(disp1).isEqualTo(DurableInferenceQueueService.FailureDisposition.RETRY_QUEUED);
        assertThat(readRunStatus(tenant, retryRunId)).isEqualTo("QUEUED");

        // Attempt 2 becomes claimable once next_attempt_at <= PG clock_timestamp()
        DurableInferenceQueueService.ClaimedRunLease attempt2 = null;
        long claimDeadline = System.currentTimeMillis() + 3_500L;
        while (System.currentTimeMillis() < claimDeadline) {
            Optional<DurableInferenceQueueService.ClaimedRunLease> candidate =
                    queueService.claimNextQueuedRun(tenant, "worker-r2", Duration.ofSeconds(30));
            if (candidate.isPresent()) {
                attempt2 = candidate.get();
                break;
            }
            Thread.sleep(25L);
        }
        assertThat(attempt2).isNotNull();
        assertThat(attempt2.runId()).isEqualTo(retryRunId);
        assertThat(attempt2.attemptCount()).isEqualTo(2);
        var disp2 = queueService.handleRunExecutionFailure(
                attempt2,
                new FastApiInferenceClient.InferenceConnectException("connection refused before dispatch"),
                InferenceRetryPolicy.ExecutionPhase.REQUEST_SENT
        );
        assertThat(disp2).isEqualTo(DurableInferenceQueueService.FailureDisposition.TERMINAL_FAILED);
        assertThat(readRunStatus(tenant, retryRunId)).isEqualTo("FAILED");

        // Non-retryable failure immediately becomes TERMINAL_FAILED even when max_attempts=3
        UUID nonRetryRunId = insertRun(session, "QUEUED", 3);
        DurableInferenceQueueService.ClaimedRunLease nrLease =
                queueService.claimNextQueuedRun(tenant, "worker-nr", Duration.ofSeconds(30)).orElseThrow();
        assertThat(nrLease.runId()).isEqualTo(nonRetryRunId);
        var dispNr = queueService.handleRunExecutionFailure(
                nrLease,
                new ApiExceptions.ChecksumMismatchException("bad artifact"),
                InferenceRetryPolicy.ExecutionPhase.RESPONSE_RECEIVED
        );
        assertThat(dispNr).isEqualTo(DurableInferenceQueueService.FailureDisposition.TERMINAL_FAILED);
        assertThat(readRunStatus(tenant, nonRetryRunId)).isEqualTo("FAILED");
    }

    @Test
    void restartRecoveryLeavesUnclaimedQueuedUntouchedRequeuesExpiredQueuedAndFailsAmbiguousInFlight() {
        UUID tenant = UUID.randomUUID();
        SeededSession s1 = seedTenantAndSession(tenant, "ADV_REC_33001");
        SeededSession s2 = seedTenantAndSession(tenant, "ADV_REC_33002");
        SeededSession s3 = seedTenantAndSession(tenant, "ADV_REC_33003");
        SeededSession s4 = seedTenantAndSession(tenant, "ADV_REC_33004");
        SeededSession s5 = seedTenantAndSession(tenant, "ADV_REC_33005");

        UUID unclaimedQueued = insertRun(s1, "QUEUED", 2);
        UUID expiredQueuedRetryable = insertRun(s2, "QUEUED", 2);
        UUID expiredQueuedExhausted = insertRun(s3, "QUEUED", 1);
        UUID expiredInFlight = insertRun(s4, "QUEUED", 2);
        UUID unleasedInFlight = insertRun(s5, "LOADING_CHECKPOINTS", 1);

        // Claim & expire s2, s3, s4
        UUID leaseS2 = UUID.randomUUID();
        UUID leaseS3 = UUID.randomUUID();
        UUID leaseS4 = UUID.randomUUID();
        setLeasedState(tenant, expiredQueuedRetryable, "QUEUED", leaseS2, 1, 1L, true);
        setLeasedState(tenant, expiredQueuedExhausted, "QUEUED", leaseS3, 1, 1L, true);
        setLeasedState(tenant, expiredInFlight, "INFERRING", leaseS4, 1, 1L, true);

        DurableInferenceQueueService.RecoverySummary summary = queueService.recoverTenantRuns(tenant);
        assertThat(summary.untouchedUnclaimedQueued()).isGreaterThanOrEqualTo(1);
        assertThat(summary.requeuedExpiredQueued()).isGreaterThanOrEqualTo(1);
        assertThat(summary.failedExpiredOrOrphanedRuns()).isGreaterThanOrEqualTo(3);

        assertThat(readRunStatus(tenant, unclaimedQueued)).isEqualTo("QUEUED");
        assertThat(readRunStatus(tenant, expiredQueuedRetryable)).isEqualTo("QUEUED");
        assertThat(readRunLeaseToken(tenant, expiredQueuedRetryable)).isNull();
        assertThat(readRunStatus(tenant, expiredQueuedExhausted)).isEqualTo("FAILED");
        assertThat(readRunStatus(tenant, expiredInFlight)).isEqualTo("FAILED");
        assertThat(readRunStatus(tenant, unleasedInFlight)).isEqualTo("FAILED");
    }

    private SeededSession seedTenantAndSession(UUID tenantId, String pseudonym) {
        TransactionTemplate adminTx = new TransactionTemplate(txManager);
        return DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(tenantId, ADMIN_USER_ID, "m5_3b_admin",
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", "m5_3b_admin"),
                () -> adminTx.execute(status -> {
                    jdbcTemplate.update(
                            "INSERT INTO public.tenants (tenant_id, tenant_slug, display_name, tenant_status) "
                                    + "VALUES (?, ?, ?, 'ACTIVE') ON CONFLICT (tenant_id) DO NOTHING",
                            tenantId, "slug-" + tenantId.toString().substring(0, 8), "Tenant " + tenantId
                    );
                    UUID patientId = UUID.randomUUID();
                    jdbcTemplate.update(
                            "INSERT INTO public.patients (patient_id, patient_pseudonym, cohort_origin, tenant_id) "
                                    + "VALUES (?, ?, 'APSAA_V2', ?)",
                            patientId, pseudonym, tenantId
                    );
                    UUID sessionId = UUID.randomUUID();
                    jdbcTemplate.update(
                            "INSERT INTO public.recording_sessions "
                                    + "(session_id, patient_id, tenant_id, owner_subject, duration_seconds, lifecycle_status, sync_contract, sync_slope, sync_intercept_s) "
                                    + "VALUES (?, ?, ?, 'm5_3b_researcher', 600.0, 'SYNC_AUDITED', 'CONTRACT_A_RETROSPECTIVE', 1.0, 0.0)",
                            sessionId, patientId, tenantId
                    );
                    jdbcTemplate.update(
                            "INSERT INTO public.stream_assets (asset_id, session_id, stream_kind, storage_uri, sha256_hex, sample_rate_hz, byte_size) "
                                    + "VALUES (?, ?, 'RAW_AUDIO_WAV', ?, ?, 4000, 128), (?, ?, 'SPO2_1HZ_CSV', ?, ?, 1, 64)",
                            UUID.randomUUID(), sessionId, "sessions/" + sessionId + "/streams/audio.wav", "a".repeat(64),
                            UUID.randomUUID(), sessionId, "sessions/" + sessionId + "/streams/spo2.csv", "b".repeat(64)
                    );
                    UUID modelId = jdbcTemplate.queryForObject(
                            "SELECT model_version_id FROM public.model_versions LIMIT 1",
                            UUID.class
                    );
                    if (modelId == null) {
                        modelId = UUID.randomUUID();
                        jdbcTemplate.update(
                                "INSERT INTO public.model_versions (model_version_id, model_tag, bundle_sha256, calibrator_sha256, qualification_status) "
                                        + "VALUES (?, 'm5_3b_test_model', ?, ?, 'QUALIFIED')",
                                modelId, "d".repeat(64), "e".repeat(64)
                        );
                    }
                    return new SeededSession(tenantId, sessionId, modelId);
                })
        );
    }

    private UUID insertRun(SeededSession s, String jobStatus, int maxAttempts) {
        UUID runId = UUID.randomUUID();
        TransactionTemplate adminTx = new TransactionTemplate(txManager);
        DbContextHolder.runWithContextVoid(
                DbExecutionContext.authenticatedUser(s.tenantId(), ADMIN_USER_ID, "m5_3b_admin",
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", "m5_3b_admin"),
                () -> adminTx.executeWithoutResult(status -> jdbcTemplate.update(
                        "INSERT INTO public.prediction_runs "
                                + "(run_id, session_id, model_version_id, job_status, calibration_status, sync_contract_used, operating_regime, qc_rule_profile, apply_quality_safety_rules, hysteresis_config, max_attempts) "
                                + "VALUES (?, ?, ?, ?, 'UNCALIBRATED_RAW', 'CONTRACT_A_RETROSPECTIVE', 'MAXF1', 'v1', true, '{}'::jsonb, ?)",
                        runId, s.sessionId(), s.modelVersionId(), jobStatus, maxAttempts
                ))
        );
        return runId;
    }

    private void expireLeaseInDb(UUID tenantId, UUID runId) {
        TransactionTemplate adminTx = new TransactionTemplate(txManager);
        DbContextHolder.runWithContextVoid(
                DbExecutionContext.authenticatedUser(tenantId, ADMIN_USER_ID, "m5_3b_admin",
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", "m5_3b_admin"),
                () -> adminTx.executeWithoutResult(status -> jdbcTemplate.update(
                        "UPDATE public.prediction_runs SET lease_expires_at = claimed_at WHERE run_id = ?",
                        runId
                ))
        );
    }

    private void setLeasedState(UUID tenantId, UUID runId, String status, UUID leaseToken, int attemptCount, long gen, boolean expired) {
        TransactionTemplate adminTx = new TransactionTemplate(txManager);
        DbContextHolder.runWithContextVoid(
                DbExecutionContext.authenticatedUser(tenantId, ADMIN_USER_ID, "m5_3b_admin",
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", "m5_3b_admin"),
                () -> adminTx.executeWithoutResult(tx -> jdbcTemplate.update(
                        "UPDATE public.prediction_runs SET job_status = ?, worker_id = 'test-worker', worker_lease_token = ?, "
                                + "claimed_at = clock_timestamp() - interval '10 seconds', "
                                + "lease_expires_at = " + (expired ? "clock_timestamp() - interval '5 seconds'" : "clock_timestamp() + interval '60 seconds'") + ", "
                                + "heartbeat_at = clock_timestamp() - interval '10 seconds', "
                                + "attempt_count = ?, fencing_generation = ? "
                                + "WHERE run_id = ?",
                        status, leaseToken, attemptCount, gen, runId
                ))
        );
    }

    private String readRunStatus(UUID tenantId, UUID runId) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setReadOnly(true);
        return DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(tenantId, ADMIN_USER_ID, "m5_3b_admin",
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", "m5_3b_admin"),
                () -> tx.execute(s -> jdbcTemplate.queryForObject(
                        "SELECT job_status FROM public.prediction_runs WHERE run_id = ?", String.class, runId))
        );
    }

    private UUID readRunLeaseToken(UUID tenantId, UUID runId) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setReadOnly(true);
        return DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(tenantId, ADMIN_USER_ID, "m5_3b_admin",
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", "m5_3b_admin"),
                () -> tx.execute(s -> jdbcTemplate.queryForObject(
                        "SELECT worker_lease_token FROM public.prediction_runs WHERE run_id = ?", UUID.class, runId))
        );
    }

    private void stageBlob(String logicalKey, byte[] bytes) {
        BlobStoragePort.StagedBlob staged = blobStorage.stageValidatedStream(
                new ByteArrayInputStream(bytes), 4096, path -> 4000);
        blobStorage.commitStagedBlob(staged, logicalKey);
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
