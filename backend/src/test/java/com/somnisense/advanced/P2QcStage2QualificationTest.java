package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.somnisense.advanced.config.AppProperties;
import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.repository.ModelVersionRepository;
import com.somnisense.advanced.repository.PredictedEventIntervalRepository;
import com.somnisense.advanced.repository.PredictionRunRepository;
import com.somnisense.advanced.repository.RecordingSessionRepository;
import com.somnisense.advanced.repository.StreamAssetRepository;
import com.somnisense.advanced.security.DbContextHolder;
import com.somnisense.advanced.security.DbExecutionContext;
import com.somnisense.advanced.service.AuditService;
import com.somnisense.advanced.service.DurableInferenceQueueService;
import com.somnisense.advanced.service.GpuResourceLeaseService;
import com.somnisense.advanced.service.InferenceRetryPolicy;
import com.somnisense.advanced.storage.BlobStoragePort;
import com.somnisense.advanced.storage.LocalFilesystemBlobStorageAdapter;
import com.somnisense.advanced.web.ApiExceptions;
import jakarta.persistence.EntityManager;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 * P2-QC Stage 2 isolated PostgreSQL 19 (V1-V13 FORCE RLS) qualification suite:
 * - Empirical Workstream A V13 Decision Gate verification (SQLSTATE proofs).
 * - Workstream B NEW-5 immutable attempt-specific canonical publication & non-overwrite.
 * - Real OS child-process SIGKILL (Process.destroyForcibly) crash/recovery tests.
 */
@SpringBootTest
@ActiveProfiles("local")
class P2QcStage2QualificationTest {

    private static final Logger log = LoggerFactory.getLogger(P2QcStage2QualificationTest.class);
    private static final UUID ADMIN_USER_ID = UUID.randomUUID();
    private static final String APP_USER = "somnisense_app";
    private static final String APP_PASS = "p2qc_s2_app_pwd";
    private static final String MIG_USER = "somnisense_migrator";
    private static final String MIG_PASS = "p2qc_s2_mig_pwd";
    private static final AtomicInteger PSEUDONYM_SEQ = new AtomicInteger(60000);

    @TempDir
    static Path tempStorageRoot;

    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("somnisense_advanced")
            .withUsername("somnisense_pg_admin")
            .withPassword("p2qc_s2_admin_pwd");

    @BeforeAll
    static void startPostgres() throws Exception {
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
        reg.add("spring.flyway.user", () -> MIG_USER);
        reg.add("spring.flyway.password", () -> MIG_PASS);
        reg.add("somnisense.storage.root", () -> tempStorageRoot.toAbsolutePath().toString());
        reg.add("somnisense.security.local-jwt-secret", () -> "p2qc-stage2-test-only-hmac-key-0123456789abcd");
        reg.add("somnisense.inference.enabled", () -> "false");
    }

    @Autowired EntityManager entityManager;
    @Autowired PredictionRunRepository runRepository;
    @Autowired RecordingSessionRepository sessionRepository;
    @Autowired StreamAssetRepository streamAssetRepository;
    @Autowired ModelVersionRepository modelVersionRepository;
    @Autowired PredictedEventIntervalRepository eventRepository;
    @Autowired AuditService auditService;
    @Autowired PlatformTransactionManager txManager;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired LocalFilesystemBlobStorageAdapter filesystem;
    @Autowired DurableInferenceQueueService queueService;
    @Autowired GpuResourceLeaseService gpuLeaseService;

    private record SeededRun(UUID tenantId, UUID sessionId, UUID runId) {
    }

    private static final class PromotionFaultException extends RuntimeException {
        PromotionFaultException(String msg) {
            super(msg);
        }
    }

    private SeededRun seedQueuedRun(int maxAttempts) {
        UUID tenantId = UUID.randomUUID();
        UUID patientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        String pseudonym = "ADV_PQC_" + PSEUDONYM_SEQ.incrementAndGet();
        TransactionTemplate tx = new TransactionTemplate(txManager);
        DbContextHolder.runWithContextVoid(
                DbExecutionContext.authenticatedUser(tenantId, ADMIN_USER_ID, "p2qc_s2_admin",
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", "p2qc_s2_admin"),
                () -> tx.executeWithoutResult(s -> {
                    jdbcTemplate.update(
                            "INSERT INTO public.tenants (tenant_id, tenant_slug, display_name, tenant_status) VALUES (?, ?, ?, 'ACTIVE')",
                            tenantId, "s2-" + tenantId.toString().substring(0, 8), "P2QC Stage 2 Tenant"
                    );
                    jdbcTemplate.update(
                            "INSERT INTO public.patients (patient_id, patient_pseudonym, cohort_origin, tenant_id) VALUES (?, ?, 'MESA', ?)",
                            patientId, pseudonym, tenantId
                    );
                    jdbcTemplate.update(
                            "INSERT INTO public.recording_sessions (session_id, patient_id, tenant_id, owner_subject, duration_seconds, lifecycle_status, sync_contract, sync_slope, sync_intercept_s) "
                                    + "VALUES (?, ?, ?, 'p2qc_s2_res', 120.0, 'SYNC_AUDITED', 'CONTRACT_A_RETROSPECTIVE', 1.0, 0.0)",
                            sessionId, patientId, tenantId
                    );
                    jdbcTemplate.update(
                            "INSERT INTO public.stream_assets (asset_id, session_id, stream_kind, storage_uri, sha256_hex, sample_rate_hz, byte_size) "
                                    + "VALUES (?, ?, 'RAW_AUDIO_WAV', ?, ?, 4000, 128), (?, ?, 'SPO2_1HZ_CSV', ?, ?, 1, 64)",
                            UUID.randomUUID(), sessionId, "sessions/" + sessionId + "/streams/audio.wav", "a".repeat(64),
                            UUID.randomUUID(), sessionId, "sessions/" + sessionId + "/streams/spo2.csv", "b".repeat(64)
                    );
                    UUID modelId = jdbcTemplate.queryForObject(
                            "SELECT model_version_id FROM public.model_versions LIMIT 1", UUID.class
                    );
                    jdbcTemplate.update(
                            "INSERT INTO public.prediction_runs (run_id, session_id, model_version_id, job_status, calibration_status, sync_contract_used, operating_regime, qc_rule_profile, apply_quality_safety_rules, hysteresis_config, max_attempts) "
                                    + "VALUES (?, ?, ?, 'QUEUED', 'UNCALIBRATED_RAW', 'CONTRACT_A_RETROSPECTIVE', 'MAXF1', 'R6_Composite_Hardened6B', true, '{}'::jsonb, ?)",
                            runId, sessionId, modelId, maxAttempts
                    );
                })
        );
        return new SeededRun(tenantId, sessionId, runId);
    }

    private void seedAdditionalQueuedRun(UUID tenantId, UUID sessionId, UUID runId, int maxAttempts) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        DbContextHolder.runWithContextVoid(
                DbExecutionContext.authenticatedUser(tenantId, ADMIN_USER_ID, "p2qc_s2_admin",
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", "p2qc_s2_admin"),
                () -> tx.executeWithoutResult(s -> {
                    UUID modelId = jdbcTemplate.queryForObject(
                            "SELECT model_version_id FROM public.model_versions LIMIT 1", UUID.class
                    );
                    jdbcTemplate.update(
                            "INSERT INTO public.prediction_runs (run_id, session_id, model_version_id, job_status, calibration_status, sync_contract_used, operating_regime, qc_rule_profile, apply_quality_safety_rules, hysteresis_config, max_attempts) "
                                    + "VALUES (?, ?, ?, 'QUEUED', 'UNCALIBRATED_RAW', 'CONTRACT_A_RETROSPECTIVE', 'MAXF1', 'R6_Composite_Hardened6B', true, '{}'::jsonb, ?)",
                            runId, sessionId, modelId, maxAttempts
                    );
                })
        );
    }

    private void expireRunLeaseInDb(UUID tenantId, UUID runId) throws InterruptedException {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        DbContextHolder.runWithContextVoid(
                DbExecutionContext.authenticatedUser(tenantId, ADMIN_USER_ID, "p2qc_s2_admin",
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", "p2qc_s2_admin"),
                () -> tx.executeWithoutResult(s -> jdbcTemplate.update(
                        "UPDATE public.prediction_runs SET lease_expires_at = claimed_at WHERE run_id = ?", runId))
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

    private DurableInferenceQueueService wrapQueueWithPostPromoteFault() {
        BlobStoragePort throwingStorage = new BlobStoragePort() {
            @Override
            public StagedBlob stageValidatedStream(InputStream inputStream, long maxBytes, ValidatedMetaExtractor validator) {
                return filesystem.stageValidatedStream(inputStream, maxBytes, validator);
            }

            @Override
            public void commitStagedBlob(StagedBlob staged, String logicalKey) {
                filesystem.commitStagedBlob(staged, logicalKey);
            }

            @Override
            public void discardStagedBlob(StagedBlob staged) {
                filesystem.discardStagedBlob(staged);
            }

            @Override
            public void deleteCommittedBlob(String logicalKey) {
                filesystem.deleteCommittedBlob(logicalKey);
            }

            @Override
            public void promoteVerifiedBlob(String sourceLogicalKey, String targetLogicalKey, String expectedSha256Hex) {
                filesystem.promoteVerifiedBlob(sourceLogicalKey, targetLogicalKey, expectedSha256Hex);
                throw new PromotionFaultException("P2QC_TEST_AFTER_PROMOTION");
            }

            @Override
            public boolean verifySha256(String logicalKey, String expectedSha256Hex) {
                return filesystem.verifySha256(logicalKey, expectedSha256Hex);
            }

            @Override
            public InputStream openReadStream(String logicalKey, String expectedSha256Hex) {
                return filesystem.openReadStream(logicalKey, expectedSha256Hex);
            }

            @Override
            public boolean exists(String logicalKey) {
                return filesystem.exists(logicalKey);
            }

            @Override
            public <T> T inspectVerifiedAsset(String logicalKey, String expectedSha256Hex, Function<Path, T> inspector) {
                return filesystem.inspectVerifiedAsset(logicalKey, expectedSha256Hex, inspector);
            }
        };
        return new DurableInferenceQueueService(
                entityManager, runRepository, sessionRepository, streamAssetRepository,
                modelVersionRepository, eventRepository, throwingStorage, auditService, txManager
        );
    }

    private void stageBytes(String key, byte[] payload) {
        var staged = filesystem.stageValidatedStream(new ByteArrayInputStream(payload), 4096, p -> 4000);
        filesystem.commitStagedBlob(staged, key);
    }

    private record RunDbSnapshot(String status, int attemptCount, long fencingGen, String outputUri, String outputSha, String errorCode) {
    }

    private RunDbSnapshot readRunSnapshot(UUID tenantId, UUID runId) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        return DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(tenantId, ADMIN_USER_ID, "p2qc_s2_admin",
                        Set.of("ROLE_system_admin"), "somnisense-local-dev", "p2qc_s2_admin"),
                () -> tx.execute(s -> jdbcTemplate.queryForObject(
                        "SELECT job_status, attempt_count, fencing_generation, output_npz_uri, output_npz_sha256, error_code "
                                + "FROM public.prediction_runs WHERE run_id = ?",
                        (rs, i) -> new RunDbSnapshot(
                                rs.getString(1), rs.getInt(2), rs.getLong(3),
                                rs.getString(4), rs.getString(5), rs.getString(6)),
                        runId))
        );
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private void installTestFlushFailTrigger(UUID targetRunId) throws Exception {
        try (Connection conn = DriverManager.getConnection(postgres.getJdbcUrl(), MIG_USER, MIG_PASS);
             Statement st = conn.createStatement()) {
            st.execute("CREATE OR REPLACE FUNCTION public.p2qc_s2_fail_on_completed() RETURNS TRIGGER LANGUAGE plpgsql AS $$ "
                    + "BEGIN IF NEW.run_id = '" + targetRunId + "' AND NEW.job_status = 'COMPLETED' THEN "
                    + "RAISE EXCEPTION 'P2QC_S2_INJECTED_FLUSH_FAILURE'; END IF; RETURN NEW; END $$;");
            st.execute("DROP TRIGGER IF EXISTS trg_z_p2qc_s2_flush_fail ON public.prediction_runs");
            st.execute("CREATE TRIGGER trg_z_p2qc_s2_flush_fail BEFORE UPDATE ON public.prediction_runs "
                    + "FOR EACH ROW EXECUTE FUNCTION public.p2qc_s2_fail_on_completed()");
        }
    }

    private void dropTestFlushFailTrigger() throws Exception {
        try (Connection conn = DriverManager.getConnection(postgres.getJdbcUrl(), MIG_USER, MIG_PASS);
             Statement st = conn.createStatement()) {
            st.execute("DROP TRIGGER IF EXISTS trg_z_p2qc_s2_flush_fail ON public.prediction_runs");
            st.execute("DROP FUNCTION IF EXISTS public.p2qc_s2_fail_on_completed()");
        }
    }

    private void installDeferredCommitFailTrigger(UUID targetRunId) throws Exception {
        try (Connection conn = DriverManager.getConnection(postgres.getJdbcUrl(), MIG_USER, MIG_PASS);
             Statement st = conn.createStatement()) {
            st.execute("CREATE OR REPLACE FUNCTION public.p2qc_s2_fail_deferred() RETURNS TRIGGER LANGUAGE plpgsql AS $$ "
                    + "BEGIN IF NEW.run_id = '" + targetRunId + "' AND NEW.job_status = 'COMPLETED' THEN "
                    + "RAISE EXCEPTION 'P2QC_S2_INJECTED_DEFERRED_COMMIT_FAILURE'; END IF; RETURN NEW; END $$;");
            st.execute("DROP TRIGGER IF EXISTS trg_z_p2qc_s2_commit_fail ON public.prediction_runs");
            st.execute("CREATE CONSTRAINT TRIGGER trg_z_p2qc_s2_commit_fail AFTER UPDATE ON public.prediction_runs "
                    + "DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.p2qc_s2_fail_deferred()");
        }
    }

    private void dropDeferredCommitFailTrigger() throws Exception {
        try (Connection conn = DriverManager.getConnection(postgres.getJdbcUrl(), MIG_USER, MIG_PASS);
             Statement st = conn.createStatement()) {
            st.execute("DROP TRIGGER IF EXISTS trg_z_p2qc_s2_commit_fail ON public.prediction_runs");
            st.execute("DROP FUNCTION IF EXISTS public.p2qc_s2_fail_deferred()");
        }
    }

    @Test
    void workstreamADecisionGate_v13CouplingProhibitsSafeOwnershipFreeBackoffWithoutV14() throws Exception {
        SeededRun seeded = seedQueuedRun(3);
        var first = queueService.claimNextQueuedRun(seeded.tenantId(), "worker-gate-1", Duration.ofSeconds(30)).orElseThrow();

        // 1. V13 CHECK chk_prediction_runs_lease_window rejects lease_expires_at != NULL when worker_lease_token IS NULL (23514)
        String nullTokenSqlState = null;
        try (Connection conn = DriverManager.getConnection(postgres.getJdbcUrl(), APP_USER, APP_PASS)) {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT pg_catalog.set_config('somnisense.tenant_id', ?, true), "
                            + "pg_catalog.set_config('somnisense.actor_roles', 'ROLE_system_worker', true), "
                            + "pg_catalog.set_config('somnisense.worker_lease_token', ?, true), "
                            + "pg_catalog.set_config('somnisense.fencing_generation', ?, true)")) {
                ps.setString(1, seeded.tenantId().toString());
                ps.setString(2, first.workerLeaseToken().toString());
                ps.setString(3, Long.toString(first.fencingGeneration()));
                ps.executeQuery();
            }
            try (PreparedStatement upd = conn.prepareStatement(
                    "UPDATE public.prediction_runs SET worker_lease_token = NULL, worker_id = NULL, "
                            + "lease_expires_at = pg_catalog.clock_timestamp() + interval '15 seconds' WHERE run_id = ?")) {
                upd.setObject(1, seeded.runId());
                upd.executeUpdate();
            } catch (SQLException ex) {
                nullTokenSqlState = ex.getSQLState();
            }
            conn.rollback();
        }
        assertThat(nullTokenSqlState).isEqualTo("42501"); // V13 worker trigger forbids clearing active ownership first

        // 2. Even under admin context bypassing worker trigger, chk_prediction_runs_lease_window rejects lease_expires_at != NULL without worker_lease_token (23514)
        String checkConstraintSqlState = null;
        try (Connection conn = DriverManager.getConnection(postgres.getJdbcUrl(), APP_USER, APP_PASS)) {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT pg_catalog.set_config('somnisense.tenant_id', ?, true), "
                            + "pg_catalog.set_config('somnisense.actor_roles', 'ROLE_system_admin', true)")) {
                ps.setString(1, seeded.tenantId().toString());
                ps.executeQuery();
            }
            try (PreparedStatement upd = conn.prepareStatement(
                    "UPDATE public.prediction_runs SET worker_lease_token = NULL, worker_id = NULL, "
                            + "lease_expires_at = pg_catalog.clock_timestamp() + interval '15 seconds' WHERE run_id = ?")) {
                upd.setObject(1, seeded.runId());
                upd.executeUpdate();
            } catch (SQLException ex) {
                checkConstraintSqlState = ex.getSQLState();
            }
            conn.rollback();
        }
        assertThat(checkConstraintSqlState).isEqualTo("23514");

        // 3. Recovery cannot touch unexpired leased run (42501)
        assertThatThrownBy(() -> DbContextHolder.runWithContextVoid(
                DbExecutionContext.systemRecovery(seeded.tenantId()),
                () -> new TransactionTemplate(txManager).executeWithoutResult(s ->
                        jdbcTemplate.update("UPDATE public.prediction_runs SET worker_id = NULL, worker_lease_token = NULL, claimed_at = NULL, lease_expires_at = NULL, heartbeat_at = NULL WHERE run_id = ?", seeded.runId()))
        )).hasStackTraceContaining("Recovery cannot touch an unexpired leased prediction run")
                .satisfies(throwable -> {
                    Throwable cur = throwable;
                    String sqlState = null;
                    while (cur != null) {
                        if (cur instanceof SQLException sqlEx) {
                            sqlState = sqlEx.getSQLState();
                            break;
                        }
                        cur = cur.getCause();
                    }
                    assertThat(sqlState).isEqualTo("42501");
                });

        // 4. Storing future delay in lease_expires_at keeps prior worker ownership live, allowing prior renewLease on QUEUED
        var renewed = queueService.renewLease(first, Duration.ofSeconds(45));
        assertThat(renewed.leaseExpiresAt()).isAfter(first.leaseExpiresAt());
        log.info("P2QC_S2_OBS test=workstreamADecisionGate workerTriggerSqlState={} chkSqlState={} renewedWhileQueued=true",
                nullTokenSqlState, checkConstraintSqlState);
    }

    @Test
    void failedPromotionBeforeCanonicalMovePreservesDbStateAndWritesZeroPublishedFiles() throws Exception {
        SeededRun seeded = seedQueuedRun(1);
        var lease = queueService.claimNextQueuedRun(seeded.tenantId(), "worker-precheck", Duration.ofSeconds(60)).orElseThrow();
        queueService.transitionStage(lease, DomainEnums.JobStatus.LOADING_CHECKPOINTS);
        queueService.transitionStage(lease, DomainEnums.JobStatus.INFERRING);
        queueService.transitionStage(lease, DomainEnums.JobStatus.POSTPROCESSING);

        byte[] stagedBytes = "bad-hash-payload".getBytes(StandardCharsets.UTF_8);
        stageBytes(lease.stagingOutputNpzKey(), stagedBytes);

        assertThatThrownBy(() -> queueService.publishVerifiedResultAndComplete(
                lease, lease.stagingOutputNpzKey(), lease.canonicalOutputNpzKey(), "0".repeat(64),
                DomainEnums.JobStatus.COMPLETED, "c".repeat(64), "{}", "[]",
                0.0f, 1.0f, 1.0f, 0.5f, 0.5f, 0.6f, 1.0f, List.of()
        )).isInstanceOf(ApiExceptions.ChecksumMismatchException.class);

        RunDbSnapshot snap = readRunSnapshot(seeded.tenantId(), seeded.runId());
        assertThat(snap.status()).isEqualTo("POSTPROCESSING");
        assertThat(snap.outputUri()).isNull();
        assertThat(filesystem.exists(lease.canonicalOutputNpzKey())).isFalse();
        assertThat(filesystem.exists(lease.stagingOutputNpzKey())).isTrue();
    }

    @Test
    void postPromotionExceptionRollsBackDatabaseWhileNextAttemptPublishesDisjointImmutableKeyWithoutOverwrite() throws Exception {
        SeededRun seeded = seedQueuedRun(2);
        var lease1 = queueService.claimNextQueuedRun(seeded.tenantId(), "worker-ex-1", Duration.ofSeconds(60)).orElseThrow();
        queueService.transitionStage(lease1, DomainEnums.JobStatus.INFERRING);
        queueService.transitionStage(lease1, DomainEnums.JobStatus.POSTPROCESSING);

        byte[] bytes1 = "attempt1-aborted-post-promotion".getBytes(StandardCharsets.UTF_8);
        String sha1 = sha256(bytes1);
        stageBytes(lease1.stagingOutputNpzKey(), bytes1);

        DurableInferenceQueueService faultQueue = wrapQueueWithPostPromoteFault();
        assertThatThrownBy(() -> faultQueue.publishVerifiedResultAndComplete(
                lease1, lease1.stagingOutputNpzKey(), lease1.canonicalOutputNpzKey(), sha1,
                DomainEnums.JobStatus.COMPLETED, "c".repeat(64), "{}", "[]",
                0.0f, 1.0f, 1.0f, 0.5f, 0.5f, 0.6f, 1.0f, List.of()
        )).isInstanceOf(PromotionFaultException.class);

        RunDbSnapshot afterEx = readRunSnapshot(seeded.tenantId(), seeded.runId());
        assertThat(afterEx.status()).isEqualTo("POSTPROCESSING");
        assertThat(afterEx.outputUri()).isNull();
        assertThat(filesystem.verifySha256(lease1.canonicalOutputNpzKey(), sha1)).isTrue();

        // Retry with clean run on same session or recovered new attempt
        expireRunLeaseInDb(seeded.tenantId(), seeded.runId());
        assertThat(queueService.recoverTenantRuns(seeded.tenantId()).failedExpiredOrOrphanedRuns()).isEqualTo(1);
        assertThat(readRunSnapshot(seeded.tenantId(), seeded.runId()).status()).isEqualTo("FAILED");

        // Fresh run on same session uses its own disjoint immutable published path; attempt1 orphan remains untouched
        UUID run2Id = UUID.randomUUID();
        seedAdditionalQueuedRun(seeded.tenantId(), seeded.sessionId(), run2Id, 1);
        var lease2 = queueService.claimNextQueuedRun(seeded.tenantId(), "worker-ex-2", Duration.ofSeconds(60)).orElseThrow();
        queueService.transitionStage(lease2, DomainEnums.JobStatus.INFERRING);
        queueService.transitionStage(lease2, DomainEnums.JobStatus.POSTPROCESSING);
        byte[] bytes2 = "clean-run2-published-bytes".getBytes(StandardCharsets.UTF_8);
        String sha2 = sha256(bytes2);
        stageBytes(lease2.stagingOutputNpzKey(), bytes2);
        queueService.publishVerifiedResultAndComplete(
                lease2, lease2.stagingOutputNpzKey(), lease2.canonicalOutputNpzKey(), sha2,
                DomainEnums.JobStatus.COMPLETED, "c".repeat(64), "{}", "[]",
                0.0f, 1.0f, 1.0f, 0.5f, 0.5f, 0.6f, 2.0f, List.of()
        );

        RunDbSnapshot run2Snap = readRunSnapshot(seeded.tenantId(), run2Id);
        assertThat(run2Snap.status()).isEqualTo("COMPLETED");
        assertThat(run2Snap.outputUri()).isEqualTo(lease2.canonicalOutputNpzKey());
        assertThat(lease2.canonicalOutputNpzKey()).isNotEqualTo(lease1.canonicalOutputNpzKey());
        assertThat(filesystem.verifySha256(lease1.canonicalOutputNpzKey(), sha1)).isTrue();
        assertThat(filesystem.verifySha256(lease2.canonicalOutputNpzKey(), sha2)).isTrue();
        log.info("P2QC_S2_OBS test=postPromotionNoOverwrite orphanKey={} committedKey={}",
                lease1.canonicalOutputNpzKey(), run2Snap.outputUri());
    }

    @Test
    void databaseFlushFailureAndDeferredCommitFailureLeaveDisjointAttemptOrphansWithoutCorruption() throws Exception {
        // Part A: BEFORE UPDATE flush failure after promotion
        SeededRun flushRun = seedQueuedRun(2);
        var lease1 = queueService.claimNextQueuedRun(flushRun.tenantId(), "worker-flush-1", Duration.ofSeconds(60)).orElseThrow();
        queueService.transitionStage(lease1, DomainEnums.JobStatus.POSTPROCESSING);
        byte[] flushBytes = "attempt1-flush-fail-bytes".getBytes(StandardCharsets.UTF_8);
        String flushSha = sha256(flushBytes);
        stageBytes(lease1.stagingOutputNpzKey(), flushBytes);

        installTestFlushFailTrigger(flushRun.runId());
        try {
            assertThatThrownBy(() -> queueService.publishVerifiedResultAndComplete(
                    lease1, lease1.stagingOutputNpzKey(), lease1.canonicalOutputNpzKey(), flushSha,
                    DomainEnums.JobStatus.COMPLETED, "c".repeat(64), "{}", "[]",
                    0.0f, 1.0f, 1.0f, 0.5f, 0.5f, 0.6f, 1.0f, List.of()
            )).isInstanceOf(RuntimeException.class);
        } finally {
            dropTestFlushFailTrigger();
        }
        RunDbSnapshot afterFlushFail = readRunSnapshot(flushRun.tenantId(), flushRun.runId());
        assertThat(afterFlushFail.status()).isEqualTo("POSTPROCESSING");
        assertThat(afterFlushFail.outputUri()).isNull();
        assertThat(filesystem.verifySha256(lease1.canonicalOutputNpzKey(), flushSha)).isTrue();

        // Part B: DEFERRABLE INITIALLY DEFERRED commit failure after promotion
        SeededRun deferRun = seedQueuedRun(2);
        var leaseD = queueService.claimNextQueuedRun(deferRun.tenantId(), "worker-defer-1", Duration.ofSeconds(60)).orElseThrow();
        queueService.transitionStage(leaseD, DomainEnums.JobStatus.POSTPROCESSING);
        byte[] deferBytes = "attempt1-deferred-commit-bytes".getBytes(StandardCharsets.UTF_8);
        String deferSha = sha256(deferBytes);
        stageBytes(leaseD.stagingOutputNpzKey(), deferBytes);

        installDeferredCommitFailTrigger(deferRun.runId());
        try {
            assertThatThrownBy(() -> queueService.publishVerifiedResultAndComplete(
                    leaseD, leaseD.stagingOutputNpzKey(), leaseD.canonicalOutputNpzKey(), deferSha,
                    DomainEnums.JobStatus.COMPLETED, "c".repeat(64), "{}", "[]",
                    0.0f, 1.0f, 1.0f, 0.5f, 0.5f, 0.6f, 1.0f, List.of()
            )).isInstanceOf(RuntimeException.class);
        } finally {
            dropDeferredCommitFailTrigger();
        }
        assertThat(readRunSnapshot(deferRun.tenantId(), deferRun.runId()).status()).isEqualTo("POSTPROCESSING");
        assertThat(readRunSnapshot(deferRun.tenantId(), deferRun.runId()).outputUri()).isNull();
        assertThat(filesystem.verifySha256(leaseD.canonicalOutputNpzKey(), deferSha)).isTrue();
    }

    @Test
    void publishVerifiedResultRefusesPreExistingImmutablePublishedFileWithoutOverwrite() throws Exception {
        SeededRun seeded = seedQueuedRun(1);
        var lease = queueService.claimNextQueuedRun(seeded.tenantId(), "worker-collide", Duration.ofSeconds(60)).orElseThrow();
        queueService.transitionStage(lease, DomainEnums.JobStatus.POSTPROCESSING);

        byte[] preExisting = "existing-immutable-published".getBytes(StandardCharsets.UTF_8);
        String preSha = sha256(preExisting);
        stageBytes(lease.canonicalOutputNpzKey(), preExisting);

        byte[] newStaging = "attempted-overwrite-staging".getBytes(StandardCharsets.UTF_8);
        String newSha = sha256(newStaging);
        stageBytes(lease.stagingOutputNpzKey(), newStaging);

        assertThatThrownBy(() -> queueService.publishVerifiedResultAndComplete(
                lease, lease.stagingOutputNpzKey(), lease.canonicalOutputNpzKey(), newSha,
                DomainEnums.JobStatus.COMPLETED, "c".repeat(64), "{}", "[]",
                0.0f, 1.0f, 1.0f, 0.5f, 0.5f, 0.6f, 1.0f, List.of()
        )).isInstanceOf(ApiExceptions.StorageFailureException.class);

        assertThat(readRunSnapshot(seeded.tenantId(), seeded.runId()).outputUri()).isNull();
        assertThat(filesystem.verifySha256(lease.canonicalOutputNpzKey(), preSha)).isTrue();
    }

    @Test
    void tenCompetingClaimersYieldSingleWinnerAndRepeatedRecoveryPreservesImmutablePublishedArtifact() throws Exception {
        SeededRun seeded = seedQueuedRun(2);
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
                return queueService.claimNextQueuedRun(seeded.tenantId(), worker, Duration.ofSeconds(30));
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
        var lease1 = winners.get(0);
        assertThat(lease1.attemptCount()).isEqualTo(1);
        assertThat(lease1.fencingGeneration()).isEqualTo(1L);

        // Expire lease1 while QUEUED, recover/reclaim as lease2, verify lease1 cannot publish, lease2 commits /published/2_2_*
        expireRunLeaseInDb(seeded.tenantId(), seeded.runId());
        var lease2 = queueService.claimNextQueuedRun(seeded.tenantId(), "winner-2", Duration.ofSeconds(60)).orElseThrow();
        assertThat(lease2.attemptCount()).isEqualTo(2);
        assertThat(lease2.fencingGeneration()).isEqualTo(2L);
        assertThat(lease2.canonicalOutputNpzKey()).isNotEqualTo(lease1.canonicalOutputNpzKey());

        byte[] staleBytes = "stale-worker-attempt1".getBytes(StandardCharsets.UTF_8);
        stageBytes(lease1.stagingOutputNpzKey(), staleBytes);
        assertThatThrownBy(() -> queueService.publishVerifiedResultAndComplete(
                lease1, lease1.stagingOutputNpzKey(), lease1.canonicalOutputNpzKey(), sha256(staleBytes),
                DomainEnums.JobStatus.COMPLETED, "c".repeat(64), "{}", "[]",
                0.0f, 1.0f, 1.0f, 0.5f, 0.5f, 0.6f, 1.0f, List.of()
        )).isInstanceOf(DurableInferenceQueueService.StaleWorkerLeaseException.class);
        assertThat(filesystem.exists(lease1.canonicalOutputNpzKey())).isFalse();

        queueService.transitionStage(lease2, DomainEnums.JobStatus.INFERRING);
        queueService.transitionStage(lease2, DomainEnums.JobStatus.POSTPROCESSING);
        byte[] validBytes = "committed-attempt2-npz".getBytes(StandardCharsets.UTF_8);
        String validSha = sha256(validBytes);
        stageBytes(lease2.stagingOutputNpzKey(), validBytes);
        queueService.publishVerifiedResultAndComplete(
                lease2, lease2.stagingOutputNpzKey(), lease2.canonicalOutputNpzKey(), validSha,
                DomainEnums.JobStatus.COMPLETED, "c".repeat(64), "{}", "[]",
                0.0f, 1.0f, 1.0f, 0.5f, 0.5f, 0.6f, 2.0f, List.of()
        );

        var rec1 = queueService.recoverTenantRuns(seeded.tenantId());
        var rec2 = queueService.recoverTenantRuns(seeded.tenantId());
        assertThat(rec1.requeuedExpiredQueued()).isZero();
        assertThat(rec2.failedExpiredOrOrphanedRuns()).isZero();

        RunDbSnapshot finalSnap = readRunSnapshot(seeded.tenantId(), seeded.runId());
        assertThat(finalSnap.status()).isEqualTo("COMPLETED");
        assertThat(finalSnap.outputUri()).isEqualTo(lease2.canonicalOutputNpzKey());
        assertThat(filesystem.verifySha256(lease2.canonicalOutputNpzKey(), validSha)).isTrue();
    }

    @Test
    void permanentFailureCausesZeroRequeuesAndRetryPolicyBoundsAreEnforced() {
        SeededRun seeded = seedQueuedRun(3);
        var lease = queueService.claimNextQueuedRun(seeded.tenantId(), "worker-perm", Duration.ofSeconds(60)).orElseThrow();
        queueService.transitionStage(lease, DomainEnums.JobStatus.INFERRING);

        var disposition = queueService.handleRunExecutionFailure(
                lease,
                new ApiExceptions.InvalidStreamException("corrupt input wav"),
                InferenceRetryPolicy.ExecutionPhase.RESPONSE_RECEIVED
        );
        assertThat(disposition).isEqualTo(DurableInferenceQueueService.FailureDisposition.TERMINAL_FAILED);

        RunDbSnapshot snap = readRunSnapshot(seeded.tenantId(), seeded.runId());
        assertThat(snap.status()).isEqualTo("FAILED");
        assertThat(snap.attemptCount()).isEqualTo(1);
        assertThat(snap.errorCode()).isEqualTo("INVALID_STREAM_INPUT");
        assertThat(snap.outputUri()).isNull();

        InferenceRetryPolicy policy = new InferenceRetryPolicy(
                Clock.fixed(Instant.parse("2026-12-13T12:00:00Z"), ZoneOffset.UTC),
                bound -> Math.max(0L, bound - 1L)
        );
        assertThat(policy.evaluate(new ApiExceptions.ChecksumMismatchException("bad"),
                InferenceRetryPolicy.ExecutionPhase.RESPONSE_RECEIVED, 1, 3).retryEligible()).isFalse();
        assertThat(policy.evaluate(new ApiExceptions.UpstreamInferenceException(
                        org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "CUDA_INFERENCE_BUSY", "busy"),
                InferenceRetryPolicy.ExecutionPhase.REQUEST_SENT, 3, 3).retryEligible()).isFalse();
        assertThat(policy.evaluate(new ApiExceptions.UpstreamInferenceException(
                        org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "CUDA_INFERENCE_BUSY", "busy"),
                InferenceRetryPolicy.ExecutionPhase.REQUEST_SENT, 1, 3).delay())
                .isBetween(Duration.ZERO, InferenceRetryPolicy.MAX_BACKOFF);
    }

    @Test
    void simulatedPostCommitResponseLossLeavesConsistentDatabaseAndPublishedArtifact() throws Exception {
        SeededRun seeded = seedQueuedRun(1);
        var lease = queueService.claimNextQueuedRun(seeded.tenantId(), "worker-postcommit", Duration.ofSeconds(60)).orElseThrow();
        queueService.transitionStage(lease, DomainEnums.JobStatus.POSTPROCESSING);
        byte[] payload = "committed-before-response-loss".getBytes(StandardCharsets.UTF_8);
        String sha = sha256(payload);
        stageBytes(lease.stagingOutputNpzKey(), payload);

        assertThatThrownBy(() -> {
            queueService.publishVerifiedResultAndComplete(
                    lease, lease.stagingOutputNpzKey(), lease.canonicalOutputNpzKey(), sha,
                    DomainEnums.JobStatus.COMPLETED, "c".repeat(64), "{}", "[]",
                    0.0f, 1.0f, 1.0f, 0.5f, 0.5f, 0.6f, 1.0f, List.of()
            );
            throw new IllegalStateException("SimulatedResponseLossAfterCommit");
        }).hasMessage("SimulatedResponseLossAfterCommit");

        RunDbSnapshot snap = readRunSnapshot(seeded.tenantId(), seeded.runId());
        assertThat(snap.status()).isEqualTo("COMPLETED");
        assertThat(snap.outputUri()).isEqualTo(lease.canonicalOutputNpzKey());
        assertThat(filesystem.verifySha256(snap.outputUri(), sha)).isTrue();
        assertThat(filesystem.exists(lease.stagingOutputNpzKey())).isFalse();
    }

    @Test
    void realChildProcessKillAfterQueuedClaimAllowsSafeRecoveryAndCleanAttempt2Publication() throws Exception {
        SeededRun seeded = seedQueuedRun(2);
        Process child = launchCrashChild(seeded.tenantId(), "CRASH_AFTER_CLAIM_QUEUED");
        int exitCode;
        try {
            String readyLine = awaitChildReady(child);
            assertThat(readyLine).startsWith("CHILD_READY:" + seeded.runId() + ":");

            child.destroyForcibly();
            exitCode = child.waitFor();
            assertThat(exitCode).isNotZero();
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
            }
        }

        // Unexpired lease is preserved by recovery
        var beforeExpiry = queueService.recoverTenantRuns(seeded.tenantId());
        assertThat(beforeExpiry.requeuedExpiredQueued()).isZero();

        // After lease expiry, recovery clears dead child claim; attempt 2 completes cleanly
        expireRunLeaseInDb(seeded.tenantId(), seeded.runId());
        var afterExpiry = queueService.recoverTenantRuns(seeded.tenantId());
        assertThat(afterExpiry.requeuedExpiredQueued()).isEqualTo(1);

        var lease2 = queueService.claimNextQueuedRun(seeded.tenantId(), "parent-recovery-2", Duration.ofSeconds(60)).orElseThrow();
        assertThat(lease2.attemptCount()).isEqualTo(2);
        assertThat(lease2.fencingGeneration()).isEqualTo(2L);
        queueService.transitionStage(lease2, DomainEnums.JobStatus.INFERRING);
        queueService.transitionStage(lease2, DomainEnums.JobStatus.POSTPROCESSING);
        byte[] payload2 = "attempt2-after-child-sigkill".getBytes(StandardCharsets.UTF_8);
        String sha2 = sha256(payload2);
        stageBytes(lease2.stagingOutputNpzKey(), payload2);
        queueService.publishVerifiedResultAndComplete(
                lease2, lease2.stagingOutputNpzKey(), lease2.canonicalOutputNpzKey(), sha2,
                DomainEnums.JobStatus.COMPLETED, "c".repeat(64), "{}", "[]",
                0.0f, 1.0f, 1.0f, 0.5f, 0.5f, 0.6f, 2.0f, List.of()
        );

        RunDbSnapshot snap = readRunSnapshot(seeded.tenantId(), seeded.runId());
        assertThat(snap.status()).isEqualTo("COMPLETED");
        assertThat(snap.outputUri()).isEqualTo(lease2.canonicalOutputNpzKey());
        assertThat(filesystem.verifySha256(snap.outputUri(), sha2)).isTrue();
        log.info("P2QC_S2_OBS test=realChildProcessKillQueued childExitCode={} committedUri={}", exitCode, snap.outputUri());
    }

    @Test
    void realChildProcessKillMidInferenceFailsRunSafelyPreservesStagingOrphanAndFreesExpiredGpuLease() throws Exception {
        expireGpuLeaseDirectly();
        gpuLeaseService.recoverExpiredGpuLease();

        SeededRun seeded = seedQueuedRun(2);
        Process child = launchCrashChild(seeded.tenantId(), "CRASH_MID_INFERENCE");
        String childToken;
        int exitCode;
        try {
            String readyLine = awaitChildReady(child);
            String[] parts = readyLine.split(":");
            assertThat(parts).hasSizeGreaterThanOrEqualTo(7);
            childToken = parts[5];

            child.destroyForcibly();
            exitCode = child.waitFor();
            assertThat(exitCode).isNotZero();
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
            }
        }

        // Before expiry: neither GPU lease nor mid-inference run is cleared prematurely
        assertThat(gpuLeaseService.tryAcquire(seeded.tenantId(), "impatient-worker", Duration.ofSeconds(30))).isEmpty();
        assertThat(queueService.recoverTenantRuns(seeded.tenantId()).failedExpiredOrOrphanedRuns()).isZero();

        // After expiry: recovery fails ambiguous mid-inference run safely and leaves staging artifact untouched (read-only)
        expireRunLeaseInDb(seeded.tenantId(), seeded.runId());
        expireGpuLeaseDirectly();
        var rec = queueService.recoverTenantRuns(seeded.tenantId());
        assertThat(rec.failedExpiredOrOrphanedRuns()).isEqualTo(1);
        assertThat(gpuLeaseService.recoverExpiredGpuLease()).isTrue();

        RunDbSnapshot failedRun = readRunSnapshot(seeded.tenantId(), seeded.runId());
        assertThat(failedRun.status()).isEqualTo("FAILED");
        assertThat(failedRun.errorCode()).isEqualTo("WORKER_LEASE_EXPIRED");
        assertThat(failedRun.outputUri()).isNull();

        String stagingOrphanKey = "sessions/" + seeded.sessionId() + "/runs/" + seeded.runId() + "/attempts/1_1_" + childToken + ".npz";
        assertThat(filesystem.exists(stagingOrphanKey)).isTrue();
        Path publishedDir = tempStorageRoot.resolve("sessions").resolve(seeded.sessionId().toString())
                .resolve("runs").resolve(seeded.runId().toString()).resolve("published");
        assertThat(Files.exists(publishedDir)).isFalse();

        // Subsequent new run acquires freed GPU lease and completes independently
        UUID run2Id = UUID.randomUUID();
        seedAdditionalQueuedRun(seeded.tenantId(), seeded.sessionId(), run2Id, 1);
        var gpu2 = gpuLeaseService.tryAcquire(seeded.tenantId(), "post-crash-worker", Duration.ofSeconds(60)).orElseThrow();
        var run2Lease = queueService.claimNextQueuedRun(seeded.tenantId(), "post-crash-worker", Duration.ofSeconds(60)).orElseThrow();
        queueService.transitionStage(run2Lease, DomainEnums.JobStatus.INFERRING);
        queueService.transitionStage(run2Lease, DomainEnums.JobStatus.POSTPROCESSING);
        byte[] payload2 = "clean-run2-after-mid-infer-kill".getBytes(StandardCharsets.UTF_8);
        String sha2 = sha256(payload2);
        stageBytes(run2Lease.stagingOutputNpzKey(), payload2);
        queueService.publishVerifiedResultAndComplete(
                run2Lease, run2Lease.stagingOutputNpzKey(), run2Lease.canonicalOutputNpzKey(), sha2,
                DomainEnums.JobStatus.COMPLETED, "c".repeat(64), "{}", "[]",
                0.0f, 1.0f, 1.0f, 0.5f, 0.5f, 0.6f, 2.0f, List.of()
        );
        gpuLeaseService.releaseLeaseSafely(gpu2);

        assertThat(readRunSnapshot(seeded.tenantId(), run2Id).status()).isEqualTo("COMPLETED");
        assertThat(filesystem.verifySha256(run2Lease.canonicalOutputNpzKey(), sha2)).isTrue();
        assertThat(filesystem.exists(stagingOrphanKey)).isTrue(); // Never auto-deleted
        log.info("P2QC_S2_OBS test=realChildProcessKillMidInference childExitCode={} preservedStagingOrphan={}",
                exitCode, stagingOrphanKey);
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

    private String awaitChildReady(Process child) throws Exception {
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
