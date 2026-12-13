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
import com.somnisense.advanced.storage.LocalFilesystemBlobStorageAdapter;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * P2-QC Stage 1 test-only characterization of V13 scheduling and publication crash windows.
 * Uses a disposable PostgreSQL 19 container and a synthetic temporary filesystem root.
 */
@SpringBootTest
@ActiveProfiles("local")
@Import(P2QcStage1QualificationTest.FaultInjectionConfiguration.class)
class P2QcStage1QualificationTest {

    private static final UUID ADMIN_USER_ID = UUID.randomUUID();
    private static final AtomicInteger PATIENT_SEQUENCE = new AtomicInteger(50000);
    private static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("p2qc_qualification")
            .withUsername("p2qc_admin")
            .withPassword("p2qc_admin_pwd");

    @TempDir
    static Path tempStorageRoot;

    @BeforeAll
    static void startDisposableDatabase() throws Exception {
        postgres.start();
        try (Connection conn = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement st = conn.createStatement()) {
            st.execute("CREATE ROLE somnisense_migrator WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'p2qc_mig_pwd'");
            st.execute("CREATE ROLE somnisense_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'p2qc_app_pwd'");
            st.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC");
            st.execute("REVOKE ALL ON DATABASE p2qc_qualification FROM PUBLIC");
            st.execute("ALTER DATABASE p2qc_qualification OWNER TO somnisense_migrator");
            st.execute("ALTER SCHEMA public OWNER TO somnisense_migrator");
            st.execute("GRANT CONNECT ON DATABASE p2qc_qualification TO somnisense_migrator, somnisense_app");
            st.execute("GRANT USAGE, CREATE ON SCHEMA public TO somnisense_migrator");
            st.execute("GRANT USAGE ON SCHEMA public TO somnisense_app");
        }
    }

    @AfterAll
    static void stopDisposableDatabase() {
        postgres.stop();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry reg) {
        reg.add("spring.datasource.url", postgres::getJdbcUrl);
        reg.add("spring.datasource.username", () -> "somnisense_app");
        reg.add("spring.datasource.password", () -> "p2qc_app_pwd");
        reg.add("spring.flyway.enabled", () -> true);
        reg.add("spring.flyway.user", () -> "somnisense_migrator");
        reg.add("spring.flyway.password", () -> "p2qc_mig_pwd");
        reg.add("somnisense.storage.root", () -> tempStorageRoot.toAbsolutePath().toString());
        reg.add("somnisense.security.local-jwt-secret", () -> "p2qc-qualification-only-local-jwt-secret-0123456789");
        reg.add("somnisense.inference.enabled", () -> "false");
        reg.add("somnisense.simulator.enabled", () -> "false");
    }

    @Autowired DurableInferenceQueueService queueService;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired PlatformTransactionManager txManager;
    @Autowired LocalFilesystemBlobStorageAdapter filesystem;
    @Autowired PromotionFaultControl promotionFault;

    private record Seed(UUID tenantId, UUID sessionId, UUID modelVersionId) {}

    @Test
    void v13LeaseExpiryCanPersistAsDelayedQueuedEligibilityButStillRepresentsWorkerOwnership() throws Exception {
        UUID tenant = UUID.randomUUID();
        Seed seed = seed(tenant);
        UUID runId = insertRun(seed, 3);
        var first = queueService.claimNextQueuedRun(tenant, "p2qc-worker-1", Duration.ofSeconds(30)).orElseThrow();
        assertThat(first.attemptCount()).isEqualTo(1);
        assertThat(queueService.handleRunExecutionFailure(first,
                new FastApiInferenceClient.InferenceConnectException("synthetic pre-dispatch connect failure"),
                InferenceRetryPolicy.ExecutionPhase.BEFORE_DISPATCH))
                .isEqualTo(DurableInferenceQueueService.FailureDisposition.RETRY_QUEUED);

        // This test-only UPDATE asks V13 whether a future lease expiry can encode not-before.
        // The row remains owned by the prior token, which is the semantic coupling under review.
        runAsAdmin(tenant, () -> jdbcTemplate.update(
                "UPDATE public.prediction_runs SET lease_expires_at = pg_catalog.clock_timestamp() + interval '2 seconds' WHERE run_id = ?",
                runId));
        UUID retainedToken = readLeaseToken(tenant, runId);
        assertThat(retainedToken).isEqualTo(first.workerLeaseToken());

        assertThat(queueService.claimNextQueuedRun(tenant, "p2qc-worker-2", Duration.ofSeconds(30))).isEmpty();
        assertThat(queueService.claimNextQueuedRun(tenant, "p2qc-worker-2", Duration.ofSeconds(30))).isEmpty();
        assertThat(readAttemptCount(tenant, runId)).isEqualTo(1);
        queueService.recoverTenantRuns(tenant);
        assertThat(readLeaseToken(tenant, runId)).isEqualTo(retainedToken);
        assertThat(readAttemptCount(tenant, runId)).isEqualTo(1);

        // A still-running/stale heartbeat can extend the same QUEUED row's expiry, coupling
        // retry timing to worker lease renewal. This is recorded as a qualification limitation.
        var renewed = queueService.renewLease(first, Duration.ofSeconds(30));
        assertThat(renewed.leaseExpiresAt()).isAfter(first.leaseExpiresAt());
        assertThat(queueService.claimNextQueuedRun(tenant, "p2qc-worker-2", Duration.ofSeconds(30))).isEmpty();

        runAsAdmin(tenant, () -> jdbcTemplate.update(
                "UPDATE public.prediction_runs SET lease_expires_at = pg_catalog.clock_timestamp() + interval '1 second' WHERE run_id = ?",
                runId));
        assertThat(queueService.claimNextQueuedRun(tenant, "p2qc-worker-2", Duration.ofSeconds(30))).isEmpty();
        assertThat(readAttemptCount(tenant, runId)).isEqualTo(1);
        awaitDatabaseExpiry(tenant, runId);
        var recovered = queueService.recoverTenantRuns(tenant);
        assertThat(recovered.requeuedExpiredQueued()).isEqualTo(1);
        assertThat(readLeaseToken(tenant, runId)).isNull();
        assertThat(queueService.recoverTenantRuns(tenant).requeuedExpiredQueued()).isZero();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Optional<DurableInferenceQueueService.ClaimedRunLease>>> futures = new ArrayList<>();
            for (int n = 0; n < 2; n++) {
                int worker = n;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return queueService.claimNextQueuedRun(tenant, "p2qc-worker-" + worker, Duration.ofSeconds(30));
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<DurableInferenceQueueService.ClaimedRunLease> claims = new ArrayList<>();
            for (Future<Optional<DurableInferenceQueueService.ClaimedRunLease>> future : futures) {
                future.get(20, TimeUnit.SECONDS).ifPresent(claims::add);
            }
            assertThat(claims).hasSize(1);
            assertThat(claims.getFirst().runId()).isEqualTo(runId);
            assertThat(claims.getFirst().attemptCount()).isEqualTo(2);
            assertThat(claims.getFirst().fencingGeneration()).isEqualTo(first.fencingGeneration() + 1);
            System.out.println("P2QC_OBS test=v13LeaseExpiry state=" + readRunState(tenant, runId)
                    + " attemptCount=" + readAttemptCount(tenant, runId)
                    + " renewedExpiryAfterInitial=" + renewed.leaseExpiresAt().isAfter(first.leaseExpiresAt())
                    + " recoveredExpiredQueued=" + recovered.requeuedExpiredQueued()
                    + " finalGeneration=" + claims.getFirst().fencingGeneration());
        } finally {
            start.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void failedPromotionBeforeCanonicalMovePreservesExistingCanonicalBytesAndDatabaseState() throws Exception {
        UUID tenant = UUID.randomUUID();
        Seed seed = seed(tenant);
        UUID runId = insertRun(seed, 1);
        var lease = prepareForPublication(tenant, runId);
        byte[] oldBytes = bytes("existing-canonical-old");
        byte[] stagedBytes = bytes("staged-new-content");
        stage(lease.canonicalOutputNpzKey(), oldBytes);
        stage(lease.stagingOutputNpzKey(), stagedBytes);

        assertThatThrownBy(() -> publish(lease, sha256(bytes("different-payload"))))
                .isInstanceOf(RuntimeException.class);
        assertThat(readBlob(lease.canonicalOutputNpzKey(), sha256(oldBytes))).containsExactly(oldBytes);
        assertThat(readBlob(lease.stagingOutputNpzKey(), sha256(stagedBytes))).containsExactly(stagedBytes);
        assertThat(readRunState(tenant, runId)).isEqualTo("POSTPROCESSING");
        System.out.println("P2QC_OBS test=failedPromotionBeforeCanonicalMove state=" + readRunState(tenant, runId)
                + " canonicalBytes=" + oldBytes.length + " canonicalSha256=" + sha256(oldBytes)
                + " stagingBytes=" + stagedBytes.length + " stagingSha256=" + sha256(stagedBytes));
    }

    @Test
    void exceptionImmediatelyAfterPromotionLeavesCanonicalOrphanAndRollsBackDatabase() throws Exception {
        UUID tenant = UUID.randomUUID();
        Seed seed = seed(tenant);
        UUID runId = insertRun(seed, 1);
        var lease = prepareForPublication(tenant, runId);
        byte[] oldBytes = bytes("existing-canonical-old");
        byte[] newBytes = bytes("new-canonical-bytes");
        stage(lease.canonicalOutputNpzKey(), oldBytes);
        stage(lease.stagingOutputNpzKey(), newBytes);
        promotionFault.failAfterNextPromotion.set(true);

        assertThatThrownBy(() -> publish(lease, sha256(newBytes)))
                .hasMessageContaining("P2QC_TEST_AFTER_PROMOTION");
        assertThat(readRunState(tenant, runId)).isEqualTo("POSTPROCESSING");
        assertThat(readBlob(lease.canonicalOutputNpzKey(), sha256(newBytes))).containsExactly(newBytes);
        assertThat(filesystem.exists(lease.stagingOutputNpzKey())).isFalse();
        System.out.println("P2QC_OBS test=exceptionImmediatelyAfterPromotion state=" + readRunState(tenant, runId)
                + " canonicalBytes=" + newBytes.length + " canonicalSha256=" + sha256(newBytes)
                + " replacedOldSha256=" + sha256(oldBytes) + " stagingExists=" + filesystem.exists(lease.stagingOutputNpzKey()));
    }

    @Test
    void databaseFlushFailureAfterPromotionLeavesCanonicalOrphan() throws Exception {
        UUID tenant = UUID.randomUUID();
        Seed seed = seed(tenant);
        UUID runId = insertRun(seed, 1);
        var lease = prepareForPublication(tenant, runId);
        byte[] payload = bytes("flush-failure-payload");
        stage(lease.stagingOutputNpzKey(), payload);
        installCompletedUpdateFailure(false);
        try {
            assertThatThrownBy(() -> publish(lease, sha256(payload))).isInstanceOf(RuntimeException.class);
        } finally {
            removeFailureTrigger();
        }
        assertThat(readRunState(tenant, runId)).isEqualTo("POSTPROCESSING");
        assertThat(readBlob(lease.canonicalOutputNpzKey(), sha256(payload))).containsExactly(payload);
        System.out.println("P2QC_OBS test=databaseFlushFailureAfterPromotion state=" + readRunState(tenant, runId)
                + " canonicalBytes=" + payload.length + " canonicalSha256=" + sha256(payload));
    }

    @Test
    void deferredCommitFailureAfterPromotionLeavesCanonicalOrphan() throws Exception {
        UUID tenant = UUID.randomUUID();
        Seed seed = seed(tenant);
        UUID runId = insertRun(seed, 1);
        var lease = prepareForPublication(tenant, runId);
        byte[] payload = bytes("commit-failure-payload");
        stage(lease.stagingOutputNpzKey(), payload);
        installCompletedUpdateFailure(true);
        try {
            assertThatThrownBy(() -> publish(lease, sha256(payload))).isInstanceOf(RuntimeException.class);
        } finally {
            removeFailureTrigger();
        }
        assertThat(readRunState(tenant, runId)).isEqualTo("POSTPROCESSING");
        assertThat(readBlob(lease.canonicalOutputNpzKey(), sha256(payload))).containsExactly(payload);
        System.out.println("P2QC_OBS test=deferredCommitFailureAfterPromotion state=" + readRunState(tenant, runId)
                + " canonicalBytes=" + payload.length + " canonicalSha256=" + sha256(payload));
    }

    @Test
    void staleWorkerCannotPublishAndRepeatedRecoveryDoesNotAlterCommittedArtifact() throws Exception {
        UUID tenant = UUID.randomUUID();
        Seed seed = seed(tenant);
        UUID runId = insertRun(seed, 2);
        var oldLease = queueService.claimNextQueuedRun(tenant, "p2qc-obsolete-owner", Duration.ofSeconds(30)).orElseThrow();
        expireLease(tenant, runId);
        var currentLease = queueService.claimNextQueuedRun(tenant, "p2qc-current", Duration.ofSeconds(30)).orElseThrow();
        byte[] payload = bytes("new-owner-output");
        stage(currentLease.stagingOutputNpzKey(), payload);

        assertThatThrownBy(() -> publish(oldLease, sha256(payload)))
                .isInstanceOf(DurableInferenceQueueService.StaleWorkerLeaseException.class);
        assertThat(filesystem.exists(oldLease.canonicalOutputNpzKey())).isFalse();

        queueService.transitionStage(currentLease, DomainEnums.JobStatus.LOADING_CHECKPOINTS);
        queueService.transitionStage(currentLease, DomainEnums.JobStatus.INFERRING);
        queueService.transitionStage(currentLease, DomainEnums.JobStatus.POSTPROCESSING);
        publish(currentLease, sha256(payload));
        assertThat(readRunState(tenant, runId)).isEqualTo("COMPLETED");
        assertThat(readBlob(currentLease.canonicalOutputNpzKey(), sha256(payload))).containsExactly(payload);
        queueService.recoverTenantRuns(tenant);
        queueService.recoverTenantRuns(tenant);
        assertThat(readRunState(tenant, runId)).isEqualTo("COMPLETED");
        assertThat(readBlob(currentLease.canonicalOutputNpzKey(), sha256(payload))).containsExactly(payload);
        assertThatThrownBy(() -> publish(currentLease, sha256(payload)))
                .isInstanceOf(DurableInferenceQueueService.StaleWorkerLeaseException.class);
        assertThat(readBlob(currentLease.canonicalOutputNpzKey(), sha256(payload))).containsExactly(payload);
        System.out.println("P2QC_OBS test=staleWorkerCannotPublishAndRepeatedRecovery state=" + readRunState(tenant, runId)
                + " attemptCount=" + readAttemptCount(tenant, runId)
                + " canonicalBytes=" + payload.length + " canonicalSha256=" + sha256(payload));
    }

    @Test
    void simulatedLostResponseAfterCommitLeavesConsistentCommittedState() throws Exception {
        UUID tenant = UUID.randomUUID();
        Seed seed = seed(tenant);
        UUID runId = insertRun(seed, 1);
        var lease = prepareForPublication(tenant, runId);
        byte[] payload = bytes("commit-then-response-loss");
        stage(lease.stagingOutputNpzKey(), payload);

        assertThatThrownBy(() -> {
            publish(lease, sha256(payload)); // The transaction committed before this simulated response failure.
            throw new SimulatedResponseLoss();
        }).isInstanceOf(SimulatedResponseLoss.class);
        assertThat(readRunState(tenant, runId)).isEqualTo("COMPLETED");
        assertThat(readBlob(lease.canonicalOutputNpzKey(), sha256(payload))).containsExactly(payload);
        assertThat(filesystem.exists(lease.stagingOutputNpzKey())).isFalse();
        assertThat(readRunState(tenant, runId)).isEqualTo("COMPLETED");
        assertThat(readBlob(lease.canonicalOutputNpzKey(), sha256(payload))).containsExactly(payload);
        System.out.println("P2QC_OBS test=simulatedLostResponseAfterCommit state=" + readRunState(tenant, runId)
                + " attemptCount=" + readAttemptCount(tenant, runId)
                + " canonicalBytes=" + payload.length + " canonicalSha256=" + sha256(payload)
                + " stagingExists=" + filesystem.exists(lease.stagingOutputNpzKey()));
    }

    private DurableInferenceQueueService.ClaimedRunLease prepareForPublication(UUID tenant, UUID runId) {
        var lease = queueService.claimNextQueuedRun(tenant, "p2qc-publisher", Duration.ofSeconds(30)).orElseThrow();
        assertThat(lease.runId()).isEqualTo(runId);
        queueService.transitionStage(lease, DomainEnums.JobStatus.LOADING_CHECKPOINTS);
        queueService.transitionStage(lease, DomainEnums.JobStatus.INFERRING);
        queueService.transitionStage(lease, DomainEnums.JobStatus.POSTPROCESSING);
        return lease;
    }

    private void publish(DurableInferenceQueueService.ClaimedRunLease lease, String hash) {
        queueService.publishVerifiedResultAndComplete(lease, lease.stagingOutputNpzKey(), lease.canonicalOutputNpzKey(), hash,
                DomainEnums.JobStatus.COMPLETED, "c".repeat(64), "{}", "[]",
                0.0f, 1.0f, 1.0f, 0.5f, 0.5f, 0.6f, 2.0f, List.of());
    }

    private void stage(String key, byte[] payload) {
        BlobStoragePort.StagedBlob staged = filesystem.stageValidatedStream(
                new ByteArrayInputStream(payload), Math.max(payload.length + 1, 1024), ignored -> 4000);
        filesystem.commitStagedBlob(staged, key);
    }

    private byte[] readBlob(String key, String expectedSha256) throws Exception {
        try (InputStream stream = filesystem.openReadStream(key, expectedSha256)) {
            return stream.readAllBytes();
        }
    }

    private Seed seed(UUID tenant) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        return DbContextHolder.runWithContext(DbExecutionContext.authenticatedUser(
                tenant, ADMIN_USER_ID, "p2qc_admin", Set.of("ROLE_system_admin"), "somnisense-local-dev", "p2qc_admin"),
                () -> tx.execute(status -> {
                    jdbcTemplate.update("INSERT INTO public.tenants (tenant_id, tenant_slug, display_name, tenant_status) VALUES (?, ?, ?, 'ACTIVE')",
                            tenant, "p2qc-" + tenant.toString().substring(0, 8), "P2QC qualification tenant");
                    UUID patient = UUID.randomUUID();
                    jdbcTemplate.update("INSERT INTO public.patients (patient_id, patient_pseudonym, cohort_origin, tenant_id) VALUES (?, ?, 'APSAA_V2', ?)",
                            patient, "ADV_PQC_" + PATIENT_SEQUENCE.incrementAndGet(), tenant);
                    UUID session = UUID.randomUUID();
                    jdbcTemplate.update("INSERT INTO public.recording_sessions (session_id, patient_id, tenant_id, owner_subject, duration_seconds, lifecycle_status, sync_contract, sync_slope, sync_intercept_s) "
                                    + "VALUES (?, ?, ?, 'p2qc-test-owner', 600.0, 'SYNC_AUDITED', 'CONTRACT_A_RETROSPECTIVE', 1.0, 0.0)",
                            session, patient, tenant);
                    jdbcTemplate.update("INSERT INTO public.stream_assets (asset_id, session_id, stream_kind, storage_uri, sha256_hex, sample_rate_hz, byte_size) "
                                    + "VALUES (?, ?, 'RAW_AUDIO_WAV', ?, ?, 4000, 128), (?, ?, 'SPO2_1HZ_CSV', ?, ?, 1, 64)",
                            UUID.randomUUID(), session, "sessions/" + session + "/streams/audio.wav", "a".repeat(64),
                            UUID.randomUUID(), session, "sessions/" + session + "/streams/spo2.csv", "b".repeat(64));
                    UUID model = jdbcTemplate.query("SELECT model_version_id FROM public.model_versions ORDER BY created_at ASC LIMIT 1", rs ->
                            rs.next() ? rs.getObject(1, UUID.class) : null);
                    if (model == null) {
                        model = UUID.randomUUID();
                        jdbcTemplate.update("INSERT INTO public.model_versions (model_version_id, model_tag, bundle_sha256, calibrator_sha256, qualification_status) VALUES (?, 'p2qc_stage1_test_model', ?, ?, 'QUALIFIED')",
                                model, "d".repeat(64), "e".repeat(64));
                    }
                    return new Seed(tenant, session, model);
                }));
    }

    private UUID insertRun(Seed seed, int maxAttempts) {
        UUID run = UUID.randomUUID();
        TransactionTemplate tx = new TransactionTemplate(txManager);
        DbContextHolder.runWithContextVoid(DbExecutionContext.authenticatedUser(
                seed.tenantId(), ADMIN_USER_ID, "p2qc_admin", Set.of("ROLE_system_admin"), "somnisense-local-dev", "p2qc_admin"),
                () -> tx.executeWithoutResult(status -> jdbcTemplate.update(
                        "INSERT INTO public.prediction_runs (run_id, session_id, model_version_id, job_status, calibration_status, sync_contract_used, operating_regime, qc_rule_profile, apply_quality_safety_rules, hysteresis_config, max_attempts) "
                                + "VALUES (?, ?, ?, 'QUEUED', 'UNCALIBRATED_RAW', 'CONTRACT_A_RETROSPECTIVE', 'MAXF1', 'v1', true, '{}'::jsonb, ?)",
                        run, seed.sessionId(), seed.modelVersionId(), maxAttempts)));
        return run;
    }

    private String readRunState(UUID tenant, UUID run) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setReadOnly(true);
        return DbContextHolder.runWithContext(DbExecutionContext.authenticatedUser(
                tenant, ADMIN_USER_ID, "p2qc_admin", Set.of("ROLE_system_admin"), "somnisense-local-dev", "p2qc_admin"),
                () -> tx.execute(status -> jdbcTemplate.queryForObject("SELECT job_status FROM public.prediction_runs WHERE run_id = ?", String.class, run)));
    }

    private UUID readLeaseToken(UUID tenant, UUID run) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setReadOnly(true);
        return DbContextHolder.runWithContext(DbExecutionContext.authenticatedUser(
                tenant, ADMIN_USER_ID, "p2qc_admin", Set.of("ROLE_system_admin"), "somnisense-local-dev", "p2qc_admin"),
                () -> tx.execute(status -> jdbcTemplate.queryForObject("SELECT worker_lease_token FROM public.prediction_runs WHERE run_id = ?", UUID.class, run)));
    }

    private int readAttemptCount(UUID tenant, UUID run) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setReadOnly(true);
        return DbContextHolder.runWithContext(DbExecutionContext.authenticatedUser(
                tenant, ADMIN_USER_ID, "p2qc_admin", Set.of("ROLE_system_admin"), "somnisense-local-dev", "p2qc_admin"),
                () -> tx.execute(status -> jdbcTemplate.queryForObject("SELECT attempt_count FROM public.prediction_runs WHERE run_id = ?", Integer.class, run)));
    }

    private void expireLease(UUID tenant, UUID run) throws InterruptedException {
        runAsAdmin(tenant, () -> jdbcTemplate.update("UPDATE public.prediction_runs SET lease_expires_at = claimed_at WHERE run_id = ?", run));
        awaitDatabaseExpiry(tenant, run);
    }

    private void awaitDatabaseExpiry(UUID tenant, UUID run) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            TransactionTemplate tx = new TransactionTemplate(txManager);
            tx.setReadOnly(true);
            Boolean stillFuture = DbContextHolder.runWithContext(DbExecutionContext.authenticatedUser(
                    tenant, ADMIN_USER_ID, "p2qc_admin", Set.of("ROLE_system_admin"), "somnisense-local-dev", "p2qc_admin"),
                    () -> tx.execute(status -> jdbcTemplate.queryForObject(
                            "SELECT lease_expires_at >= pg_catalog.clock_timestamp() FROM public.prediction_runs WHERE run_id = ?",
                            Boolean.class, run)));
            if (!Boolean.TRUE.equals(stillFuture)) return;
            Thread.sleep(50L);
        }
        throw new AssertionError("Database-time retry eligibility did not become due within the test bound");
    }

    private void runAsAdmin(UUID tenant, Runnable action) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        DbContextHolder.runWithContextVoid(DbExecutionContext.authenticatedUser(
                tenant, ADMIN_USER_ID, "p2qc_admin", Set.of("ROLE_system_admin"), "somnisense-local-dev", "p2qc_admin"),
                () -> tx.executeWithoutResult(status -> action.run()));
    }

    private void installCompletedUpdateFailure(boolean deferred) {
        try (Connection conn = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement st = conn.createStatement()) {
            st.execute("CREATE OR REPLACE FUNCTION public.p2qc_reject_completed() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                    + "IF NEW.job_status IN ('COMPLETED','ABSTAINED_FULL') THEN RAISE EXCEPTION 'P2QC_TEST_DB_COMMIT_FAILURE'; END IF; RETURN NEW; END $$");
            if (deferred) {
                st.execute("CREATE CONSTRAINT TRIGGER p2qc_reject_completed_trigger AFTER UPDATE ON public.prediction_runs "
                        + "DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.p2qc_reject_completed()");
            } else {
                st.execute("CREATE TRIGGER p2qc_reject_completed_trigger BEFORE UPDATE ON public.prediction_runs "
                        + "FOR EACH ROW EXECUTE FUNCTION public.p2qc_reject_completed()");
            }
        } catch (Exception ex) {
            throw new IllegalStateException("Could not install isolated P2-QC test trigger", ex);
        }
    }

    private void removeFailureTrigger() {
        try (Connection conn = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement st = conn.createStatement()) {
            st.execute("DROP TRIGGER IF EXISTS p2qc_reject_completed_trigger ON public.prediction_runs");
            st.execute("DROP FUNCTION IF EXISTS public.p2qc_reject_completed()");
        } catch (Exception ex) {
            throw new IllegalStateException("Could not remove isolated P2-QC test trigger", ex);
        }
    }

    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static final class SimulatedResponseLoss extends RuntimeException {}

    static final class PromotionFaultControl {
        private final AtomicBoolean failAfterNextPromotion = new AtomicBoolean();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FaultInjectionConfiguration {
        @Bean PromotionFaultControl promotionFaultControl() { return new PromotionFaultControl(); }

        @Bean
        @Primary
        BlobStoragePort faultInjectingStorage(LocalFilesystemBlobStorageAdapter delegate, PromotionFaultControl fault) {
            return new BlobStoragePort() {
                @Override public StagedBlob stageValidatedStream(InputStream input, long limit, ValidatedMetaExtractor validator) {
                    return delegate.stageValidatedStream(input, limit, validator);
                }
                @Override public void commitStagedBlob(StagedBlob staged, String key) { delegate.commitStagedBlob(staged, key); }
                @Override public void discardStagedBlob(StagedBlob staged) { delegate.discardStagedBlob(staged); }
                @Override public void deleteCommittedBlob(String key) { delegate.deleteCommittedBlob(key); }
                @Override public void promoteVerifiedBlob(String source, String target, String expectedSha) {
                    delegate.promoteVerifiedBlob(source, target, expectedSha);
                    if (fault.failAfterNextPromotion.compareAndSet(true, false)) {
                        throw new IllegalStateException("P2QC_TEST_AFTER_PROMOTION");
                    }
                }
                @Override public boolean verifySha256(String key, String expected) { return delegate.verifySha256(key, expected); }
                @Override public InputStream openReadStream(String key, String expected) { return delegate.openReadStream(key, expected); }
                @Override public boolean exists(String key) { return delegate.exists(key); }
                @Override public <T> T inspectVerifiedAsset(String key, String expected, Function<Path, T> inspector) {
                    return delegate.inspectVerifiedAsset(key, expected, inspector);
                }
            };
        }
    }
}
