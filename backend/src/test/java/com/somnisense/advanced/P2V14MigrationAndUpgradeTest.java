package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Isolated PostgreSQL 19 migration, upgrade, checksum, constraint, and adversarial trigger tests for V14.
 */
class P2V14MigrationAndUpgradeTest {

    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("somnisense_advanced")
            .withUsername("somnisense_pg_admin")
            .withPassword("v14_pg_admin_pwd");

    private static final UUID TENANT_A = UUID.fromString("00000000-0000-4000-8000-0000000000a1");
    private static final UUID TENANT_B = UUID.fromString("00000000-0000-4000-8000-0000000000b1");
    private static final UUID SESS_A = UUID.fromString("21000000-0000-4000-8000-000000000001");
    private static final UUID SESS_B = UUID.fromString("21000000-0000-4000-8000-000000000002");
    private static final UUID RUN_V13_QUEUED = UUID.fromString("31000000-0000-4000-8000-000000000001");
    private static final UUID RUN_V13_COMPLETED = UUID.fromString("31000000-0000-4000-8000-000000000002");
    private static final UUID RUN_V13_INFERRING = UUID.fromString("31000000-0000-4000-8000-000000000003");
    private static final UUID RUN_TENANT_B = UUID.fromString("31000000-0000-4000-8000-000000000004");

    private static final Map<Integer, Integer> V1_TO_V13_CHECKSUMS = new LinkedHashMap<>();

    @BeforeAll
    static void migrateCleanAndUpgradeFromV13() throws Exception {
        postgres.start();
        try (Connection admin = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement st = admin.createStatement()) {
            st.execute("CREATE ROLE somnisense_migrator WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'v14_mig_pwd'");
            st.execute("CREATE ROLE somnisense_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'v14_app_pwd'");
            st.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC");
            st.execute("ALTER DATABASE somnisense_advanced OWNER TO somnisense_migrator");
            st.execute("ALTER SCHEMA public OWNER TO somnisense_migrator");
            st.execute("GRANT ALL PRIVILEGES ON DATABASE somnisense_advanced TO somnisense_migrator");
            st.execute("GRANT USAGE, CREATE ON SCHEMA public TO somnisense_migrator");
            st.execute("GRANT CONNECT ON DATABASE somnisense_advanced TO somnisense_app");
            st.execute("GRANT USAGE ON SCHEMA public TO somnisense_app");

            st.execute("CREATE DATABASE somnisense_clean_v14 OWNER somnisense_migrator");
        }

        // 1. Clean V1-V14 migration on fresh DB
        String cleanUrl = postgres.getJdbcUrl().replace("/somnisense_advanced", "/somnisense_clean_v14");
        Flyway cleanFlyway = Flyway.configure()
                .dataSource(cleanUrl, "somnisense_migrator", "v14_mig_pwd")
                .locations("classpath:db/migration")
                .load();
        var cleanRes = cleanFlyway.migrate();
        assertThat(cleanRes.migrationsExecuted).isEqualTo(14);
        assertThat(cleanRes.targetSchemaVersion).isEqualTo("14");

        // 2. Pre-populate V13 database, capture V1-V13 checksums, then apply ONLY V14
        Flyway toV13 = Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), "somnisense_migrator", "v14_mig_pwd")
                .locations("classpath:db/migration")
                .target("13")
                .load();
        var r13 = toV13.migrate();
        assertThat(r13.migrationsExecuted).isEqualTo(13);

        try (Connection mig = openMigrator()) {
            try (Statement st = mig.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT installed_rank, checksum, success FROM flyway_schema_history ORDER BY installed_rank")) {
                while (rs.next()) {
                    assertThat(rs.getBoolean("success")).isTrue();
                    V1_TO_V13_CHECKSUMS.put(rs.getInt("installed_rank"), rs.getInt("checksum"));
                }
            }
            assertThat(V1_TO_V13_CHECKSUMS).hasSize(13);

            mig.setAutoCommit(false);
            bindContext(mig, TENANT_A, "ROLE_system_admin");
            try (Statement st = mig.createStatement()) {
                st.execute("INSERT INTO tenants (tenant_id, tenant_slug, display_name, tenant_status) VALUES "
                        + "('" + TENANT_A + "', 'v14-ta', 'Tenant A', 'ACTIVE'), "
                        + "('" + TENANT_B + "', 'v14-tb', 'Tenant B', 'ACTIVE')");
                UUID patA = UUID.randomUUID();
                UUID patB = UUID.randomUUID();
                st.execute("INSERT INTO patients (patient_id, patient_pseudonym, cohort_origin, tenant_id) VALUES "
                        + "('" + patA + "', 'ADV_V14_10001', 'MESA', '" + TENANT_A + "'), "
                        + "('" + patB + "', 'ADV_V14_10002', 'MESA', '" + TENANT_B + "')");
                st.execute("INSERT INTO recording_sessions (session_id, patient_id, tenant_id, owner_subject, duration_seconds, lifecycle_status, sync_contract, sync_slope, sync_intercept_s) VALUES "
                        + "('" + SESS_A + "', '" + patA + "', '" + TENANT_A + "', 'v14_res', 120.0, 'SYNC_AUDITED', 'CONTRACT_A_RETROSPECTIVE', 1.0, 0.0), "
                        + "('" + SESS_B + "', '" + patB + "', '" + TENANT_B + "', 'v14_res_b', 120.0, 'SYNC_AUDITED', 'CONTRACT_A_RETROSPECTIVE', 1.0, 0.0)");
                UUID modelId;
                try (ResultSet rs = st.executeQuery("SELECT model_version_id FROM model_versions LIMIT 1")) {
                    assertThat(rs.next()).isTrue();
                    modelId = rs.getObject(1, UUID.class);
                }
                st.execute("""
                    INSERT INTO prediction_runs (
                        run_id, session_id, model_version_id, job_status, calibration_status,
                        sync_contract_used, operating_regime, qc_rule_profile, apply_quality_safety_rules,
                        hysteresis_config, max_attempts, attempt_count, output_npz_uri, output_npz_sha256, completed_at
                    ) VALUES
                    ('%s', '%s', '%s', 'QUEUED', 'CALIBRATED_TRAIN_ONLY', 'CONTRACT_A_RETROSPECTIVE', 'MAXF1', 'R6_Composite_Hardened6B', true, '{}'::jsonb, 3, 0, NULL, NULL, NULL),
                    ('%s', '%s', '%s', 'COMPLETED', 'CALIBRATED_TRAIN_ONLY', 'CONTRACT_A_RETROSPECTIVE', 'MAXF1', 'R6_Composite_Hardened6B', true, '{}'::jsonb, 1, 1, 'sessions/s/runs/r/published/1_1_tok.npz', '%s', clock_timestamp()),
                    ('%s', '%s', '%s', 'INFERRING', 'CALIBRATED_TRAIN_ONLY', 'CONTRACT_A_RETROSPECTIVE', 'MAXF1', 'R6_Composite_Hardened6B', true, '{}'::jsonb, 3, 1, NULL, NULL, NULL),
                    ('%s', '%s', '%s', 'QUEUED', 'CALIBRATED_TRAIN_ONLY', 'CONTRACT_A_RETROSPECTIVE', 'MAXF1', 'R6_Composite_Hardened6B', true, '{}'::jsonb, 3, 0, NULL, NULL, NULL)
                    """.formatted(
                        RUN_V13_QUEUED, SESS_A, modelId,
                        RUN_V13_COMPLETED, SESS_A, modelId, "e".repeat(64),
                        RUN_V13_INFERRING, SESS_A, modelId,
                        RUN_TENANT_B, SESS_B, modelId));
            }
            mig.commit();
        }

        Flyway upgradeToV14 = Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), "somnisense_migrator", "v14_mig_pwd")
                .locations("classpath:db/migration")
                .load();
        var r14 = upgradeToV14.migrate();
        assertThat(r14.migrationsExecuted).isEqualTo(1);
        assertThat(r14.targetSchemaVersion).isEqualTo("14");
    }

    @AfterAll
    static void stopPostgres() {
        postgres.stop();
    }

    @Test
    void upgradePreservesV1ToV13ChecksumsExistingRowsAndSecurityInvariants() throws Exception {
        try (Connection admin = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement st = admin.createStatement()) {
            Map<Integer, Integer> actual = new LinkedHashMap<>();
            try (ResultSet rs = st.executeQuery(
                    "SELECT installed_rank, checksum, success FROM flyway_schema_history ORDER BY installed_rank")) {
                while (rs.next()) {
                    assertThat(rs.getBoolean("success")).isTrue();
                    actual.put(rs.getInt("installed_rank"), rs.getInt("checksum"));
                }
            }
            assertThat(actual).hasSize(14);
            V1_TO_V13_CHECKSUMS.forEach((rank, cksum) ->
                    assertThat(actual.get(rank)).as("V%d checksum preserved", rank).isEqualTo(cksum));

            // Pre-existing V13 rows preserved with next_attempt_at NULL and terminal COMPLETED uri untouched
            try (ResultSet rs = st.executeQuery(
                    "SELECT run_id, job_status, output_npz_uri, next_attempt_at FROM public.prediction_runs "
                            + "WHERE run_id IN ('" + RUN_V13_QUEUED + "', '" + RUN_V13_COMPLETED + "', '" + RUN_V13_INFERRING + "')")) {
                int count = 0;
                while (rs.next()) {
                    count++;
                    assertThat(rs.getTimestamp("next_attempt_at")).isNull();
                    if (RUN_V13_COMPLETED.equals(rs.getObject("run_id", UUID.class))) {
                        assertThat(rs.getString("output_npz_uri")).isEqualTo("sessions/s/runs/r/published/1_1_tok.npz");
                    }
                }
                assertThat(count).isEqualTo(3);
            }

            // Force RLS remains enabled on all 23 application tables; somnisense_app remains least-privilege
            try (ResultSet rs = st.executeQuery(
                    "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                            + "WHERE n.nspname = 'public' AND c.relkind = 'r' AND c.relname <> 'flyway_schema_history' "
                            + "AND c.relrowsecurity AND c.relforcerowsecurity")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(23);
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT rolsuper, rolbypassrls, rolinherit FROM pg_roles WHERE rolname = 'somnisense_app'")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getBoolean("rolsuper")).isFalse();
                assertThat(rs.getBoolean("rolbypassrls")).isFalse();
                assertThat(rs.getBoolean("rolinherit")).isFalse();
            }

            // V14 trigger function execute revoked from PUBLIC
            try (ResultSet rs = st.executeQuery(
                    "SELECT has_function_privilege('public', 'public.enforce_prediction_run_worker_fencing()', 'EXECUTE')")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getBoolean(1)).isFalse();
            }
            // 9. Combined worker+recovery and researcher+recovery roles remain forbidden (42501)
            bindContext(app, TENANT_A, "ROLE_system_worker,ROLE_system_recovery");
            assertSqlState("42501", () -> execute(app,
                    "UPDATE public.prediction_runs SET job_status = 'FAILED', error_code = 'ORPHANED_BY_RESTART', completed_at = clock_timestamp() WHERE run_id = '" + RUN_V13_INFERRING + "'"));
            app.rollback();

            bindContext(app, TENANT_A, "ROLE_researcher_analyst,ROLE_system_recovery");
            assertSqlState("42501", () -> execute(app,
                    "UPDATE public.prediction_runs SET job_status = 'FAILED', error_code = 'ORPHANED_BY_RESTART', completed_at = clock_timestamp() WHERE run_id = '" + RUN_V13_INFERRING + "'"));
            app.rollback();
        }
    }

    @Test
    void databaseConstraintsAndTriggersEnforceAtomicRetryOwnershipRevocationAndClockGating() throws Exception {
        UUID token1 = UUID.randomUUID();
        try (Connection app = openApp()) {
            app.setAutoCommit(false);

            // 1. Worker claims RUN_V13_QUEUED
            bindWorker(app, TENANT_A, token1, 1L);
            execute(app, "UPDATE public.prediction_runs SET worker_id = 'w1', worker_lease_token = '" + token1
                    + "', claimed_at = clock_timestamp(), lease_expires_at = clock_timestamp() + interval '60 seconds', "
                    + "heartbeat_at = clock_timestamp(), next_attempt_at = NULL, attempt_count = 1, fencing_generation = 1 "
                    + "WHERE run_id = '" + RUN_V13_QUEUED + "'");
            app.commit();

            // 2. Check constraint rejects next_attempt_at != NULL while worker_lease_token != NULL (23514)
            bindContext(app, TENANT_A, "ROLE_system_admin");
            assertSqlState("23514", () -> execute(app,
                    "UPDATE public.prediction_runs SET next_attempt_at = clock_timestamp() + interval '5 seconds' WHERE run_id = '" + RUN_V13_QUEUED + "'"));
            app.rollback();

            // 3. Partial retry requeue (missing heartbeat_at NULL, or non-future next_attempt_at, or blank error_code) blocked by trigger (42501)
            bindWorker(app, TENANT_A, token1, 1L);
            assertSqlState("42501", () -> execute(app,
                    "UPDATE public.prediction_runs SET job_status = 'QUEUED', worker_id = NULL, worker_lease_token = NULL, "
                            + "claimed_at = NULL, lease_expires_at = NULL, next_attempt_at = clock_timestamp() + interval '5 seconds', "
                            + "error_code = 'CUDA_INFERENCE_BUSY' WHERE run_id = '" + RUN_V13_QUEUED + "'"));
            app.rollback();

            bindWorker(app, TENANT_A, token1, 1L);
            assertSqlState("42501", () -> execute(app,
                    "UPDATE public.prediction_runs SET job_status = 'QUEUED', worker_id = NULL, worker_lease_token = NULL, "
                            + "claimed_at = NULL, lease_expires_at = NULL, heartbeat_at = NULL, "
                            + "next_attempt_at = clock_timestamp() - interval '1 second', "
                            + "error_code = 'CUDA_INFERENCE_BUSY' WHERE run_id = '" + RUN_V13_QUEUED + "'"));
            app.rollback();

            bindWorker(app, TENANT_A, token1, 1L);
            assertSqlState("42501", () -> execute(app,
                    "UPDATE public.prediction_runs SET job_status = 'QUEUED', worker_id = NULL, worker_lease_token = NULL, "
                            + "claimed_at = NULL, lease_expires_at = NULL, heartbeat_at = NULL, "
                            + "next_attempt_at = clock_timestamp() + interval '5 seconds', error_code = '   ' "
                            + "WHERE run_id = '" + RUN_V13_QUEUED + "'"));
            app.rollback();

            // 4. Valid retry requeue atomically clears all 5 ownership fields & sets future next_attempt_at
            bindWorker(app, TENANT_A, token1, 1L);
            execute(app, "UPDATE public.prediction_runs SET job_status = 'QUEUED', worker_id = NULL, worker_lease_token = NULL, "
                    + "claimed_at = NULL, lease_expires_at = NULL, heartbeat_at = NULL, "
                    + "next_attempt_at = clock_timestamp() + interval '3 seconds', error_code = 'CUDA_INFERENCE_BUSY' "
                    + "WHERE run_id = '" + RUN_V13_QUEUED + "'");
            app.commit();

            // Verify all 5 ownership columns are strictly NULL
            bindWorker(app, TENANT_A, null, null);
            try (PreparedStatement ps = app.prepareStatement(
                    "SELECT worker_id, worker_lease_token, claimed_at, lease_expires_at, heartbeat_at, next_attempt_at "
                            + "FROM public.prediction_runs WHERE run_id = ?")) {
                ps.setObject(1, RUN_V13_QUEUED);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString(1)).isNull();
                    assertThat(rs.getObject(2)).isNull();
                    assertThat(rs.getTimestamp(3)).isNull();
                    assertThat(rs.getTimestamp(4)).isNull();
                    assertThat(rs.getTimestamp(5)).isNull();
                    assertThat(rs.getTimestamp(6)).isNotNull();
                }
            }
            app.rollback();

            // 5. Prior worker cannot renew, transition, or publish after ownership revocation (42501)
            bindWorker(app, TENANT_A, token1, 1L);
            assertSqlState("42501", () -> execute(app,
                    "UPDATE public.prediction_runs SET lease_expires_at = clock_timestamp() + interval '60 seconds' WHERE run_id = '" + RUN_V13_QUEUED + "'"));
            app.rollback();

            bindWorker(app, TENANT_A, token1, 1L);
            assertSqlState("42501", () -> execute(app,
                    "UPDATE public.prediction_runs SET job_status = 'INFERRING' WHERE run_id = '" + RUN_V13_QUEUED + "'"));
            app.rollback();

            // 6. Worker cannot claim before next_attempt_at eligibility (42501)
            UUID token2 = UUID.randomUUID();
            bindWorker(app, TENANT_A, token2, 2L);
            assertSqlState("42501", () -> execute(app,
                    "UPDATE public.prediction_runs SET worker_id = 'w2', worker_lease_token = '" + token2
                            + "', claimed_at = clock_timestamp(), lease_expires_at = clock_timestamp() + interval '60 seconds', "
                            + "heartbeat_at = clock_timestamp(), next_attempt_at = NULL, attempt_count = 2, fencing_generation = 2 "
                            + "WHERE run_id = '" + RUN_V13_QUEUED + "'"));
            app.rollback();

            // 7. Researcher and Recovery roles cannot alter next_attempt_at (42501)
            bindContext(app, TENANT_A, "ROLE_researcher_analyst");
            assertSqlState("42501", () -> execute(app,
                    "UPDATE public.prediction_runs SET next_attempt_at = NULL WHERE run_id = '" + RUN_V13_QUEUED + "'"));
            app.rollback();

            bindContext(app, TENANT_A, "ROLE_system_recovery");
            assertSqlState("42501", () -> execute(app,
                    "UPDATE public.prediction_runs SET job_status = 'FAILED', error_code = 'ORPHANED_BY_RESTART', completed_at = clock_timestamp(), next_attempt_at = NULL WHERE run_id = '" + RUN_V13_INFERRING + "'"));
            app.rollback();

            // 8. Tenant RLS blocks Tenant A worker from viewing or updating Tenant B's run
            bindWorker(app, TENANT_A, null, null);
            try (PreparedStatement ps = app.prepareStatement(
                    "SELECT count(*) FROM public.prediction_runs WHERE run_id = ?")) {
                ps.setObject(1, RUN_TENANT_B);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getInt(1)).isZero();
                }
            }
            app.rollback();
            // 9. Combined worker+recovery and researcher+recovery roles remain forbidden (42501)
            bindContext(app, TENANT_A, "ROLE_system_worker,ROLE_system_recovery");
            assertSqlState("42501", () -> execute(app,
                    "UPDATE public.prediction_runs SET job_status = 'FAILED', error_code = 'ORPHANED_BY_RESTART', completed_at = clock_timestamp() WHERE run_id = '" + RUN_V13_INFERRING + "'"));
            app.rollback();

            bindContext(app, TENANT_A, "ROLE_researcher_analyst,ROLE_system_recovery");
            assertSqlState("42501", () -> execute(app,
                    "UPDATE public.prediction_runs SET job_status = 'FAILED', error_code = 'ORPHANED_BY_RESTART', completed_at = clock_timestamp() WHERE run_id = '" + RUN_V13_INFERRING + "'"));
            app.rollback();
        }
    }

    private static Connection openMigrator() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), "somnisense_migrator", "v14_mig_pwd");
    }

    private static Connection openApp() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), "somnisense_app", "v14_app_pwd");
    }

    private static void bindContext(Connection conn, UUID tenantId, String roles) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT pg_catalog.set_config('somnisense.tenant_id', ?, true), "
                        + "pg_catalog.set_config('somnisense.actor_roles', ?, true), "
                        + "pg_catalog.set_config('somnisense.actor_subject', 'v14-test', true)")) {
            ps.setString(1, tenantId.toString());
            ps.setString(2, roles);
            ps.executeQuery();
            // 9. Combined worker+recovery and researcher+recovery roles remain forbidden (42501)
            bindContext(app, TENANT_A, "ROLE_system_worker,ROLE_system_recovery");
            assertSqlState("42501", () -> execute(app,
                    "UPDATE public.prediction_runs SET job_status = 'FAILED', error_code = 'ORPHANED_BY_RESTART', completed_at = clock_timestamp() WHERE run_id = '" + RUN_V13_INFERRING + "'"));
            app.rollback();

            bindContext(app, TENANT_A, "ROLE_researcher_analyst,ROLE_system_recovery");
            assertSqlState("42501", () -> execute(app,
                    "UPDATE public.prediction_runs SET job_status = 'FAILED', error_code = 'ORPHANED_BY_RESTART', completed_at = clock_timestamp() WHERE run_id = '" + RUN_V13_INFERRING + "'"));
            app.rollback();
        }
    }

    private static void bindWorker(Connection conn, UUID tenantId, UUID token, Long gen) throws SQLException {
        bindContext(conn, tenantId, "ROLE_system_worker");
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT pg_catalog.set_config('somnisense.worker_lease_token', ?, true), "
                        + "pg_catalog.set_config('somnisense.fencing_generation', ?, true)")) {
            ps.setString(1, token != null ? token.toString() : "");
            ps.setString(2, gen != null ? gen.toString() : "");
            ps.executeQuery();
            // 9. Combined worker+recovery and researcher+recovery roles remain forbidden (42501)
            bindContext(app, TENANT_A, "ROLE_system_worker,ROLE_system_recovery");
            assertSqlState("42501", () -> execute(app,
                    "UPDATE public.prediction_runs SET job_status = 'FAILED', error_code = 'ORPHANED_BY_RESTART', completed_at = clock_timestamp() WHERE run_id = '" + RUN_V13_INFERRING + "'"));
            app.rollback();

            bindContext(app, TENANT_A, "ROLE_researcher_analyst,ROLE_system_recovery");
            assertSqlState("42501", () -> execute(app,
                    "UPDATE public.prediction_runs SET job_status = 'FAILED', error_code = 'ORPHANED_BY_RESTART', completed_at = clock_timestamp() WHERE run_id = '" + RUN_V13_INFERRING + "'"));
            app.rollback();
        }
    }

    private static void execute(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate(sql);
            // 9. Combined worker+recovery and researcher+recovery roles remain forbidden (42501)
            bindContext(app, TENANT_A, "ROLE_system_worker,ROLE_system_recovery");
            assertSqlState("42501", () -> execute(app,
                    "UPDATE public.prediction_runs SET job_status = 'FAILED', error_code = 'ORPHANED_BY_RESTART', completed_at = clock_timestamp() WHERE run_id = '" + RUN_V13_INFERRING + "'"));
            app.rollback();

            bindContext(app, TENANT_A, "ROLE_researcher_analyst,ROLE_system_recovery");
            assertSqlState("42501", () -> execute(app,
                    "UPDATE public.prediction_runs SET job_status = 'FAILED', error_code = 'ORPHANED_BY_RESTART', completed_at = clock_timestamp() WHERE run_id = '" + RUN_V13_INFERRING + "'"));
            app.rollback();
        }
    }

    private static void assertSqlState(String expectedState, ThrowingSql block) {
        assertThatThrownBy(block::run)
                .isInstanceOf(SQLException.class)
                .extracting(ex -> ((SQLException) ex).getSQLState())
                .isEqualTo(expectedState);
    }

    @FunctionalInterface
    private interface ThrowingSql {
        void run() throws SQLException;
    }
}
