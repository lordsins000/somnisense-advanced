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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * M5 Stage 2 Isolated PostgreSQL 19 Verification Suite for V13:
 * - Clean V1-V13 migration and V12->V13 upgrade without mutating V1-V12 checksums
 * - patient_user_links active 1:1 partial unique indexes and synthetic exclusion
 * - Append-only tenant-isolated patient_consent_events RLS + patient self-withdrawal
 * - Durable prediction_runs worker claims (FOR UPDATE SKIP LOCKED), V9 trigger preservation & fencing
 * - Singleton inference_resource_leases GPU fencing & least privilege
 */
class M5V13DatabaseMigrationTest {

    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("somnisense_advanced")
            .withUsername("somnisense_pg_admin")
            .withPassword("test_admin_pwd_123");

    private static final UUID TENANT_A = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final UUID TENANT_B = UUID.fromString("00000000-0000-4000-8000-000000000002");

    private static final UUID USER_RES_A = UUID.fromString("11111111-1111-4111-8111-111111111101");
    private static final UUID USER_REV_A = UUID.fromString("11111111-1111-4111-8111-111111111102");
    private static final UUID USER_ADMIN = UUID.fromString("11111111-1111-4111-8111-111111111103");
    private static final UUID USER_PAT_A1 = UUID.fromString("11111111-1111-4111-8111-111111111104");
    private static final UUID USER_PAT_A2 = UUID.fromString("11111111-1111-4111-8111-111111111105");
    private static final UUID USER_RES_B = UUID.fromString("11111111-1111-4111-8111-111111111106");
    private static final UUID USER_PAT_B1 = UUID.fromString("11111111-1111-4111-8111-111111111107");

    private static final UUID PAT_A_REAL_1 = UUID.fromString("22222222-2222-4222-8222-222222222201");
    private static final UUID PAT_A_REAL_2 = UUID.fromString("22222222-2222-4222-8222-222222222202");
    private static final UUID PAT_A_SIM = UUID.fromString("22222222-2222-4222-8222-222222222203");
    private static final UUID PAT_B_REAL = UUID.fromString("22222222-2222-4222-8222-222222222204");

    private static final UUID SESS_A1 = UUID.fromString("33333333-3333-4333-8333-333333333301");
    private static final UUID SESS_A2 = UUID.fromString("33333333-3333-4333-8333-333333333302");
    private static final UUID SESS_A3 = UUID.fromString("33333333-3333-4333-8333-333333333303");
    private static final UUID SESS_B1 = UUID.fromString("33333333-3333-4333-8333-333333333304");

    private static final UUID RUN_A_Q1 = UUID.fromString("44444444-4444-4444-8444-444444444401");
    private static final UUID RUN_A_Q2 = UUID.fromString("44444444-4444-4444-8444-444444444402");
    private static final UUID RUN_A_COMPLETED = UUID.fromString("44444444-4444-4444-8444-444444444403");
    private static final UUID RUN_B_Q1 = UUID.fromString("44444444-4444-4444-8444-444444444404");

    private static final List<String> PROTECTED_23_TABLES = List.of(
            "audit_logs",
            "inference_resource_leases",
            "model_versions",
            "oauth2_authorized_client",
            "oidc_provider_sessions",
            "patient_consent_events",
            "patient_user_links",
            "patients",
            "platform_roles",
            "predicted_event_intervals",
            "prediction_runs",
            "recording_sessions",
            "session_owner_user_map",
            "session_reviewer_assignments",
            "session_tenant_map",
            "signal_quality_assessments",
            "spring_session",
            "spring_session_attributes",
            "stream_assets",
            "tenant_memberships",
            "tenant_patient_links",
            "tenants",
            "users"
    );

    private static final Map<Integer, Integer> EXPECTED_V1_TO_V12_CHECKSUMS = new LinkedHashMap<>();

    @BeforeAll
    static void initUpgradeAndCleanDatabases() throws Exception {
        postgres.start();
        try (Connection admin = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement st = admin.createStatement()) {
            st.execute("CREATE ROLE somnisense_migrator WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'test_mig_pwd'");
            st.execute("CREATE ROLE somnisense_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'test_app_pwd'");
            st.execute("GRANT ALL PRIVILEGES ON DATABASE somnisense_advanced TO somnisense_migrator");
            st.execute("GRANT ALL ON SCHEMA public TO somnisense_migrator");
            st.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT ALL ON TABLES TO somnisense_migrator");

            st.execute("CREATE DATABASE somnisense_clean_v13 OWNER somnisense_migrator");
        }

        // Verify clean V1-V13 migration from empty DB first
        String cleanUrl = postgres.getJdbcUrl().replace("/somnisense_advanced", "/somnisense_clean_v13");
        try (Connection cleanAdmin = DriverManager.getConnection(cleanUrl, postgres.getUsername(), postgres.getPassword());
             Statement st = cleanAdmin.createStatement()) {
            st.execute("GRANT ALL ON SCHEMA public TO somnisense_migrator");
        }
        Flyway cleanFlyway = Flyway.configure()
                .dataSource(cleanUrl, "somnisense_migrator", "test_mig_pwd")
                .locations("classpath:db/migration")
                .target("13")
                .load();
        var cleanRes = cleanFlyway.migrate();
        assertThat(cleanRes.migrationsExecuted).isEqualTo(13);
        try (Connection cleanAdmin = DriverManager.getConnection(cleanUrl, postgres.getUsername(), postgres.getPassword());
             Statement st = cleanAdmin.createStatement();
             ResultSet rs = st.executeQuery("""
                SELECT c.relname, c.relrowsecurity, c.relforcerowsecurity
                FROM pg_class c
                JOIN pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname = 'public' AND c.relkind = 'r' AND c.relname <> 'flyway_schema_history'
                ORDER BY c.relname
                """)) {
            int cleanTableCount = 0;
            while (rs.next()) {
                String tbl = rs.getString("relname");
                cleanTableCount++;
                assertThat(PROTECTED_23_TABLES).contains(tbl);
                assertThat(rs.getBoolean("relrowsecurity")).as("Clean DB RLS on %s", tbl).isTrue();
                assertThat(rs.getBoolean("relforcerowsecurity")).as("Clean DB FORCE RLS on %s", tbl).isTrue();
            }
            assertThat(cleanTableCount).isEqualTo(23);
        }

        // Now run V1 -> V12 on primary Testcontainer database, record exact checksums, seed V12 fixtures, then upgrade to V13
        Flyway flywayTo12 = Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), "somnisense_migrator", "test_mig_pwd")
                .locations("classpath:db/migration")
                .target("12")
                .load();
        var r12 = flywayTo12.migrate();
        assertThat(r12.migrationsExecuted).isEqualTo(12);

        try (Connection mig = openMigratorConnection();
             Statement st = mig.createStatement()) {
            try (ResultSet rs = st.executeQuery(
                    "SELECT installed_rank, checksum, success FROM flyway_schema_history ORDER BY installed_rank")) {
                while (rs.next()) {
                    assertThat(rs.getBoolean("success")).isTrue();
                    EXPECTED_V1_TO_V12_CHECKSUMS.put(rs.getInt("installed_rank"), rs.getInt("checksum"));
                }
            }
            assertThat(EXPECTED_V1_TO_V12_CHECKSUMS).hasSize(12);

            mig.setAutoCommit(false);
            bindContext(mig, null, null, "mig-seed", "ROLE_system_admin", null, null);
            st.execute("""
                INSERT INTO tenants (tenant_id, tenant_slug, display_name, tenant_status)
                VALUES ('%s', 'tenant_beta', 'Tenant Beta', 'ACTIVE')
                """.formatted(TENANT_B));
            st.execute("""
                INSERT INTO users (user_id, oidc_issuer, oidc_subject, display_name, account_status) VALUES
                ('%s', 'https://idp.test/realms/r', 'res-a', 'Researcher A', 'ACTIVE'),
                ('%s', 'https://idp.test/realms/r', 'rev-a', 'Reviewer A', 'ACTIVE'),
                ('%s', 'https://idp.test/realms/r', 'admin-1', 'Admin 1', 'ACTIVE'),
                ('%s', 'https://idp.test/realms/r', 'pat-a1', 'Patient A1', 'ACTIVE'),
                ('%s', 'https://idp.test/realms/r', 'pat-a2', 'Patient A2', 'ACTIVE'),
                ('%s', 'https://idp.test/realms/r', 'res-b', 'Researcher B', 'ACTIVE'),
                ('%s', 'https://idp.test/realms/r', 'pat-b1', 'Patient B1', 'ACTIVE')
                """.formatted(USER_RES_A, USER_REV_A, USER_ADMIN, USER_PAT_A1, USER_PAT_A2, USER_RES_B, USER_PAT_B1));
            st.execute("INSERT INTO platform_roles (user_id, role_name) VALUES ('%s', 'system_admin')".formatted(USER_ADMIN));
            st.execute("""
                INSERT INTO tenant_memberships (tenant_id, user_id, tenant_role, membership_status) VALUES
                ('%s', '%s', 'researcher_analyst', 'ACTIVE'),
                ('%s', '%s', 'clinician_reviewer', 'ACTIVE'),
                ('%s', '%s', 'patient', 'ACTIVE'),
                ('%s', '%s', 'patient', 'ACTIVE'),
                ('%s', '%s', 'researcher_analyst', 'ACTIVE'),
                ('%s', '%s', 'patient', 'ACTIVE')
                """.formatted(
                    TENANT_A, USER_RES_A,
                    TENANT_A, USER_REV_A,
                    TENANT_A, USER_PAT_A1,
                    TENANT_A, USER_PAT_A2,
                    TENANT_B, USER_RES_B,
                    TENANT_B, USER_PAT_B1));

            // Patients, sessions & runs in Tenant A (bind Tenant A context for FORCE RLS inserts)
            bindContext(mig, TENANT_A.toString(), USER_ADMIN.toString(), "admin-1", "ROLE_system_admin,ROLE_researcher_analyst", null, null);
            st.execute("""
                INSERT INTO patients (patient_id, patient_pseudonym, cohort_origin, tenant_id) VALUES
                ('%s', 'ADV_APSAA_0101', 'APSAA_V2', '%s'),
                ('%s', 'ADV_APSAA_0102', 'APSAA_V2', '%s'),
                ('%s', 'ADV_SIM_9001', 'SYNTHETIC_SIM', '%s')
                """.formatted(PAT_A_REAL_1, TENANT_A, PAT_A_REAL_2, TENANT_A, PAT_A_SIM, TENANT_A));

            st.execute("""
                INSERT INTO recording_sessions (
                    session_id, patient_id, owner_subject, sync_contract, duration_seconds,
                    lifecycle_status, ingested_at, finalized_at, tenant_id
                ) VALUES
                ('%s', '%s', 'res-a', 'CONTRACT_A_RETROSPECTIVE', 120.0, 'READY', now() - interval '2 hours', now() - interval '1 hour', '%s'),
                ('%s', '%s', 'res-a', 'CONTRACT_A_RETROSPECTIVE', 90.0, 'SYNC_AUDITED', now() - interval '1 hour', now() - interval '30 minutes', '%s'),
                ('%s', '%s', 'res-a', 'CONTRACT_A_RETROSPECTIVE', 60.0, 'SYNC_AUDITED', now() - interval '30 minutes', now() - interval '10 minutes', '%s')
                """.formatted(
                    SESS_A1, PAT_A_REAL_1, TENANT_A,
                    SESS_A2, PAT_A_REAL_2, TENANT_A,
                    SESS_A3, PAT_A_SIM, TENANT_A));

            UUID modelId = querySingleUuid(mig, "SELECT model_version_id FROM model_versions ORDER BY created_at LIMIT 1");

            st.execute("""
                INSERT INTO prediction_runs (
                    run_id, session_id, model_version_id, sync_contract_used, operating_regime,
                    qc_rule_profile, calibration_status, apply_quality_safety_rules, job_status, hysteresis_config, created_at
                ) VALUES
                ('%s', '%s', '%s', 'CONTRACT_A_RETROSPECTIVE', 'FA_LE_5', 'R6_Composite_Hardened6B', 'CALIBRATED_TRAIN_ONLY', true, 'QUEUED', '{}'::jsonb, now() - interval '5 minutes'),
                ('%s', '%s', '%s', 'CONTRACT_A_RETROSPECTIVE', 'FA_LE_5', 'R6_Composite_Hardened6B', 'CALIBRATED_TRAIN_ONLY', true, 'QUEUED', '{}'::jsonb, now() - interval '4 minutes'),
                ('%s', '%s', '%s', 'CONTRACT_A_RETROSPECTIVE', 'FA_LE_5', 'R6_Composite_Hardened6B', 'CALIBRATED_TRAIN_ONLY', true, 'COMPLETED', '{}'::jsonb, now() - interval '10 minutes')
                """.formatted(
                    RUN_A_Q1, SESS_A2, modelId,
                    RUN_A_Q2, SESS_A3, modelId,
                    RUN_A_COMPLETED, SESS_A1, modelId));

            // Tenant B patient, session, run & patient_user_link
            bindContext(mig, TENANT_B.toString(), USER_ADMIN.toString(), "admin-1", "ROLE_system_admin,ROLE_researcher_analyst", null, null);
            st.execute("""
                INSERT INTO patients (patient_id, patient_pseudonym, cohort_origin, tenant_id)
                VALUES ('%s', 'ADV_APSAA_0201', 'APSAA_V2', '%s')
                """.formatted(PAT_B_REAL, TENANT_B));
            st.execute("""
                INSERT INTO recording_sessions (
                    session_id, patient_id, owner_subject, sync_contract, duration_seconds,
                    lifecycle_status, ingested_at, finalized_at, tenant_id
                ) VALUES ('%s', '%s', 'res-b', 'CONTRACT_A_RETROSPECTIVE', 75.0, 'SYNC_AUDITED', now() - interval '1 hour', now() - interval '20 minutes', '%s')
                """.formatted(SESS_B1, PAT_B_REAL, TENANT_B));
            st.execute("""
                INSERT INTO prediction_runs (
                    run_id, session_id, model_version_id, sync_contract_used, operating_regime,
                    qc_rule_profile, calibration_status, apply_quality_safety_rules, job_status, hysteresis_config
                ) VALUES ('%s', '%s', '%s', 'CONTRACT_A_RETROSPECTIVE', 'FA_LE_5', 'R6_Composite_Hardened6B', 'CALIBRATED_TRAIN_ONLY', true, 'QUEUED', '{}'::jsonb)
                """.formatted(RUN_B_Q1, SESS_B1, modelId));
            st.execute("""
                INSERT INTO patient_user_links (patient_id, user_id, link_status)
                VALUES ('%s', '%s', 'ACTIVE')
                """.formatted(PAT_B_REAL, USER_PAT_B1));

            mig.commit();
        }

        // Apply V13 onto the pre-populated V12 database
        Flyway flywayTo13 = Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), "somnisense_migrator", "test_mig_pwd")
                .locations("classpath:db/migration")
                .target("13")
                .load();
        var r13 = flywayTo13.migrate();
        assertThat(r13.migrationsExecuted).isEqualTo(1);
    }

    @AfterAll
    static void stopContainer() {
        postgres.stop();
    }

    @Test
    void verifyV1ToV12ChecksumsPreservedForceRls23TablesAndLeastPrivilegeGrants() throws Exception {
        try (Connection admin = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement st = admin.createStatement()) {

            // 1. V1-V12 checksums untouched, V13 succeeded
            Map<Integer, Integer> actual = new LinkedHashMap<>();
            try (ResultSet rs = st.executeQuery(
                    "SELECT installed_rank, checksum, success FROM flyway_schema_history ORDER BY installed_rank")) {
                while (rs.next()) {
                    assertThat(rs.getBoolean("success")).isTrue();
                    actual.put(rs.getInt("installed_rank"), rs.getInt("checksum"));
                }
            }
            assertThat(actual).hasSize(13);
            EXPECTED_V1_TO_V12_CHECKSUMS.forEach((rank, cksum) ->
                    assertThat(actual.get(rank)).as("V%d checksum preserved", rank).isEqualTo(cksum));

            // 2. M1 frozen model artifacts preserved
            assertThat(querySingleInt(admin, "SELECT count(*) FROM model_versions WHERE active_for_research = true"))
                    .isEqualTo(1);

            // 3. somnisense_app remains non-superuser, NOBYPASSRLS, NOINHERIT
            try (ResultSet rs = st.executeQuery(
                    "SELECT rolsuper, rolbypassrls, rolinherit FROM pg_roles WHERE rolname = 'somnisense_app'")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getBoolean("rolsuper")).isFalse();
                assertThat(rs.getBoolean("rolbypassrls")).isFalse();
                assertThat(rs.getBoolean("rolinherit")).isFalse();
            }

            // 4. All 23 application tables have ENABLE + FORCE RLS
            try (ResultSet rs = st.executeQuery("""
                SELECT t.tablename, t.tableowner, t.rowsecurity, c.relforcerowsecurity
                FROM pg_tables t
                JOIN pg_class c ON c.relname = t.tablename
                JOIN pg_namespace n ON n.oid = c.relnamespace AND n.nspname = t.schemaname
                WHERE t.schemaname = 'public'
                ORDER BY t.tablename
                """)) {
                int tableCount = 0;
                while (rs.next()) {
                    tableCount++;
                    String tbl = rs.getString("tablename");
                    assertThat(rs.getString("tableowner")).isEqualTo("somnisense_migrator");
                    if ("flyway_schema_history".equals(tbl)) {
                        assertThat(rs.getBoolean("rowsecurity")).isFalse();
                    } else {
                        assertThat(PROTECTED_23_TABLES).contains(tbl);
                        assertThat(rs.getBoolean("rowsecurity")).as("ENABLE RLS on %s", tbl).isTrue();
                        assertThat(rs.getBoolean("relforcerowsecurity")).as("FORCE RLS on %s", tbl).isTrue();
                    }
                }
                assertThat(tableCount).isEqualTo(24);
            }

            // 5. V13 somnisense_app grants
            assertThat(querySingleString(admin, """
                SELECT string_agg(privilege_type, ',' ORDER BY privilege_type)
                FROM information_schema.role_table_grants
                WHERE grantee = 'somnisense_app' AND table_schema = 'public' AND table_name = 'patient_consent_events'
                """)).isEqualTo("INSERT,SELECT");
            assertThat(querySingleString(admin, """
                SELECT string_agg(privilege_type, ',' ORDER BY privilege_type)
                FROM information_schema.role_table_grants
                WHERE grantee = 'somnisense_app' AND table_schema = 'public' AND table_name = 'inference_resource_leases'
                """)).isEqualTo("SELECT,UPDATE");
            assertThat(querySingleInt(admin, "SELECT count(*) FROM public.inference_resource_leases WHERE resource_key = 'primary_cuda_gpu'"))
                    .isEqualTo(1);

            // 6. V13 function ownership, search_path, PUBLIC revocations, and SET ROLE denial
            try (Statement fnSt = admin.createStatement();
                 ResultSet fnRs = fnSt.executeQuery("""
                    SELECT p.proname,
                           pg_get_userbyid(p.proowner) AS owner_name,
                           p.prosecdef,
                           array_to_string(p.proconfig, ',') AS proconfig,
                           has_function_privilege('public', p.oid, 'EXECUTE') AS pub_exec,
                           has_function_privilege('somnisense_app', p.oid, 'EXECUTE') AS app_exec
                    FROM pg_proc p
                    JOIN pg_namespace n ON n.oid = p.pronamespace
                    WHERE n.nspname = 'public'
                      AND p.proname IN (
                        'current_somnisense_worker_lease_token',
                        'current_somnisense_fencing_generation',
                        'current_somnisense_gpu_lease_token',
                        'enforce_patient_user_link_non_synthetic',
                        'enforce_patient_consent_event_invariants',
                        'reject_patient_consent_mutation',
                        'enforce_prediction_run_worker_fencing',
                        'enforce_predicted_event_interval_fencing',
                        'enforce_inference_lease_monotonicity'
                      )
                    ORDER BY p.proname
                    """)) {
                int fnCount = 0;
                while (fnRs.next()) {
                    fnCount++;
                    String proname = fnRs.getString("proname");
                    assertThat(fnRs.getString("owner_name")).as("Owner of %s", proname).isEqualTo("somnisense_migrator");
                    assertThat(fnRs.getBoolean("pub_exec")).as("PUBLIC EXECUTE revoked on %s", proname).isFalse();
                    if (proname.startsWith("current_somnisense_")) {
                        assertThat(fnRs.getBoolean("app_exec")).as("somnisense_app EXECUTE on %s", proname).isTrue();
                    } else {
                        boolean expectSecDef = proname.equals("enforce_patient_consent_event_invariants")
                                || proname.equals("enforce_predicted_event_interval_fencing");
                        assertThat(fnRs.getBoolean("prosecdef")).as("SECURITY DEFINER on %s", proname).isEqualTo(expectSecDef);
                        assertThat(fnRs.getString("proconfig")).as("Fixed search_path on %s", proname).contains("search_path=pg_catalog, public");
                        assertThat(fnRs.getBoolean("app_exec")).as("somnisense_app EXECUTE revoked on %s", proname).isFalse();
                    }
                }
                assertThat(fnCount).isEqualTo(9);
            }
            try (Connection app = openAppConnection()) {
                assertThatThrownBy(() -> executeSql(app, "SET ROLE somnisense_migrator"))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            }
        }
    }

    @Test
    void verifyActiveLinkOneToOneSyntheticExclusionAndConsentRlsAppendOnly() throws Exception {
        try (Connection app = openAppConnection();
             Connection mig = openMigratorConnection()) {
            app.setAutoCommit(false);

            // Admin binds PAT_A_REAL_1 <-> USER_PAT_A1 in Tenant A
            bindContext(app, TENANT_A.toString(), USER_ADMIN.toString(), "admin-1", "ROLE_system_admin", null, null);
            executeSql(app, "INSERT INTO patient_user_links (patient_id, user_id, link_status) VALUES ('%s', '%s', 'ACTIVE')"
                    .formatted(PAT_A_REAL_1, USER_PAT_A1));
            app.commit();

            // 1. 1:1 partial unique index blocks second ACTIVE user on same patient
            bindContext(app, TENANT_A.toString(), USER_ADMIN.toString(), "admin-1", "ROLE_system_admin", null, null);
            assertThatThrownBy(() -> executeSql(app,
                    "INSERT INTO patient_user_links (patient_id, user_id, link_status) VALUES ('%s', '%s', 'ACTIVE')"
                            .formatted(PAT_A_REAL_1, USER_PAT_A2)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("23505");
            app.rollback();

            // 2. 1:1 partial unique index blocks second ACTIVE patient for same user
            bindContext(app, TENANT_A.toString(), USER_ADMIN.toString(), "admin-1", "ROLE_system_admin", null, null);
            assertThatThrownBy(() -> executeSql(app,
                    "INSERT INTO patient_user_links (patient_id, user_id, link_status) VALUES ('%s', '%s', 'ACTIVE')"
                            .formatted(PAT_A_REAL_2, USER_PAT_A1)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("23505");
            app.rollback();

            // 3. Synthetic patient rejected at patient_user_links trigger
            bindContext(app, TENANT_A.toString(), USER_ADMIN.toString(), "admin-1", "ROLE_system_admin", null, null);
            assertThatThrownBy(() -> executeSql(app,
                    "INSERT INTO patient_user_links (patient_id, user_id, link_status) VALUES ('%s', '%s', 'ACTIVE')"
                            .formatted(PAT_A_SIM, USER_PAT_A2)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("23514");
            app.rollback();

            // 4. Consent GRANTED by researcher in Tenant A succeeds; cross-tenant & synthetic consent fail
            bindContext(app, TENANT_A.toString(), USER_RES_A.toString(), "res-a", "ROLE_researcher_analyst", null, null);
            executeSql(app, """
                INSERT INTO patient_consent_events (tenant_id, patient_id, user_id, consent_scope, event_type, policy_version, actor_subject)
                VALUES ('%s', '%s', '%s', 'PORTAL_SUMMARY_READ', 'GRANTED', 'v1.0', 'res-a')
                """.formatted(TENANT_A, PAT_A_REAL_1, USER_PAT_A1));
            app.commit();

            // Synthetic consent denied even as researcher/admin
            bindContext(app, TENANT_A.toString(), USER_RES_A.toString(), "res-a", "ROLE_researcher_analyst", null, null);
            assertThatThrownBy(() -> executeSql(app, """
                INSERT INTO patient_consent_events (tenant_id, patient_id, user_id, consent_scope, event_type, policy_version, actor_subject)
                VALUES ('%s', '%s', '%s', 'PORTAL_SUMMARY_READ', 'GRANTED', 'v1.0', 'res-a')
                """.formatted(TENANT_A, PAT_A_SIM, USER_PAT_A2)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("23514");
            app.rollback();

            // Cross-tenant consent insert denied
            bindContext(app, TENANT_B.toString(), USER_RES_B.toString(), "res-b", "ROLE_researcher_analyst", null, null);
            assertThatThrownBy(() -> executeSql(app, """
                INSERT INTO patient_consent_events (tenant_id, patient_id, user_id, consent_scope, event_type, policy_version, actor_subject)
                VALUES ('%s', '%s', '%s', 'PORTAL_SUMMARY_READ', 'GRANTED', 'v1.0', 'res-b')
                """.formatted(TENANT_A, PAT_A_REAL_1, USER_PAT_A1)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            app.rollback();

            // 5. Patient permissions: SELECT own active tenant rows only, INSERT WITHDRAWN allowed, INSERT GRANTED rejected, zero clinical access
            bindContext(app, TENANT_A.toString(), USER_PAT_A1.toString(), "pat-a1", "ROLE_patient", null, null);
            assertThat(querySingleInt(app, "SELECT count(*) FROM patient_consent_events")).isEqualTo(1);
            assertThat(querySingleInt(app, "SELECT count(*) FROM patients")).isZero();
            assertThat(querySingleInt(app, "SELECT count(*) FROM recording_sessions")).isZero();
            assertThat(querySingleInt(app, "SELECT count(*) FROM prediction_runs")).isZero();
            assertThat(querySingleInt(app, "SELECT count(*) FROM inference_resource_leases")).isZero();

            // Patient cannot self-grant
            assertThatThrownBy(() -> executeSql(app, """
                INSERT INTO patient_consent_events (tenant_id, patient_id, user_id, consent_scope, event_type, policy_version, actor_subject)
                VALUES ('%s', '%s', '%s', 'PORTAL_SUMMARY_READ', 'GRANTED', 'v1.0', 'pat-a1')
                """.formatted(TENANT_A, PAT_A_REAL_1, USER_PAT_A1)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            app.rollback();

            // Patient cannot withdraw another patient's consent (unlinked target -> 23514; active linked target by wrong user -> 42501 RLS)
            bindContext(app, TENANT_A.toString(), USER_PAT_A1.toString(), "pat-a1", "ROLE_patient", null, null);
            assertThatThrownBy(() -> executeSql(app, """
                INSERT INTO patient_consent_events (tenant_id, patient_id, user_id, consent_scope, event_type, policy_version, actor_subject)
                VALUES ('%s', '%s', '%s', 'PORTAL_SUMMARY_READ', 'WITHDRAWN', 'v1.0', 'pat-a1')
                """.formatted(TENANT_A, PAT_A_REAL_2, USER_PAT_A2)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("23514");
            app.rollback();

            bindContext(app, TENANT_A.toString(), USER_PAT_A2.toString(), "pat-a2", "ROLE_patient", null, null);
            assertThatThrownBy(() -> executeSql(app, """
                INSERT INTO patient_consent_events (tenant_id, patient_id, user_id, consent_scope, event_type, policy_version, actor_subject)
                VALUES ('%s', '%s', '%s', 'PORTAL_SUMMARY_READ', 'WITHDRAWN', 'v1.0', 'pat-a2')
                """.formatted(TENANT_A, PAT_A_REAL_1, USER_PAT_A1)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isIn("23514", "42501");
            app.rollback();

            // Patient self-withdrawal succeeds cleanly
            bindContext(app, TENANT_A.toString(), USER_PAT_A1.toString(), "pat-a1", "ROLE_patient", null, null);
            executeSql(app, """
                INSERT INTO patient_consent_events (tenant_id, patient_id, user_id, consent_scope, event_type, policy_version, actor_subject)
                VALUES ('%s', '%s', '%s', 'PORTAL_SUMMARY_READ', 'WITHDRAWN', 'v1.0', 'pat-a1')
                """.formatted(TENANT_A, PAT_A_REAL_1, USER_PAT_A1));
            app.commit();

            // Unrelated patient in Tenant A & Patient B see 0 rows of PAT_A_REAL_1
            bindContext(app, TENANT_A.toString(), USER_PAT_A2.toString(), "pat-a2", "ROLE_patient", null, null);
            assertThat(querySingleInt(app, "SELECT count(*) FROM patient_consent_events")).isZero();
            app.rollback();
            bindContext(app, TENANT_B.toString(), USER_PAT_B1.toString(), "pat-b1", "ROLE_patient", null, null);
            assertThat(querySingleInt(app, "SELECT count(*) FROM patient_consent_events")).isZero();
            app.rollback();

            // 6. Append-only enforcement on patient_consent_events (blocked for app AND migrator)
            bindContext(app, TENANT_A.toString(), USER_ADMIN.toString(), "admin-1", "ROLE_system_admin", null, null);
            assertThatThrownBy(() -> executeSql(app, "UPDATE patient_consent_events SET event_type = 'GRANTED'"))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            app.rollback();

            mig.setAutoCommit(false);
            bindContext(mig, TENANT_A.toString(), USER_ADMIN.toString(), "admin-1", "ROLE_system_admin", null, null);
            assertThat(executeUpdateSql(mig, "DELETE FROM patient_consent_events")).isZero();
            mig.rollback();
            assertThatThrownBy(() -> executeSql(mig, "TRUNCATE TABLE patient_consent_events"))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            mig.rollback();

            // 7. Revoking PAT_A_REAL_1 link hides PAT_A_REAL_1 consent events from USER_PAT_A1 and unlocks PAT_A_REAL_1 for USER_PAT_A2
            bindContext(app, TENANT_A.toString(), USER_ADMIN.toString(), "admin-1", "ROLE_system_admin", null, null);
            executeSql(app, "UPDATE patient_user_links SET link_status = 'REVOKED' WHERE patient_id = '%s' AND user_id = '%s'"
                    .formatted(PAT_A_REAL_1, USER_PAT_A1));
            executeSql(app, "INSERT INTO patient_user_links (patient_id, user_id, link_status) VALUES ('%s', '%s', 'ACTIVE')"
                    .formatted(PAT_A_REAL_1, USER_PAT_A2));
            app.commit();

            bindContext(app, TENANT_A.toString(), USER_PAT_A1.toString(), "pat-a1", "ROLE_patient", null, null);
            assertThat(querySingleInt(app, "SELECT count(*) FROM patient_consent_events")).isZero();
            app.rollback();

            // 8. Adversarial Finding 8 checks on patient_user_links & patient_consent_events
            // 8a. UPDATE patient_user_links.patient_id -> synthetic patient blocked (23514)
            bindContext(app, TENANT_A.toString(), USER_ADMIN.toString(), "admin-1", "ROLE_system_admin", null, null);
            assertThatThrownBy(() -> executeSql(app, "UPDATE patient_user_links SET patient_id = '%s' WHERE patient_id = '%s' AND user_id = '%s'"
                    .formatted(PAT_A_SIM, PAT_A_REAL_1, USER_PAT_A2)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("23514");
            app.rollback();

            // 8b. Multi-role ROLE_researcher_analyst,ROLE_patient cannot insert synthetic patient consent (23514)
            bindContext(app, TENANT_A.toString(), USER_PAT_A2.toString(), "pat-a2", "ROLE_researcher_analyst,ROLE_patient", null, null);
            assertThatThrownBy(() -> executeSql(app, """
                INSERT INTO patient_consent_events (tenant_id, patient_id, user_id, consent_scope, event_type, policy_version, actor_subject)
                VALUES ('%s', '%s', '%s', 'PORTAL_SUMMARY_READ', 'GRANTED', 'v1.0', 'pat-a2')
                """.formatted(TENANT_A, PAT_A_SIM, USER_PAT_A2)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("23514");
            app.rollback();

            // 8c. Spoofed actor_subject, NULL actor_subject GUC, and cross-tenant patient_id oracle blocked (42501)
            bindContext(app, TENANT_A.toString(), USER_PAT_A2.toString(), "pat-a2", "ROLE_patient", null, null);
            assertThatThrownBy(() -> executeSql(app, """
                INSERT INTO patient_consent_events (tenant_id, patient_id, user_id, consent_scope, event_type, policy_version, actor_subject)
                VALUES ('%s', '%s', '%s', 'PORTAL_SUMMARY_READ', 'WITHDRAWN', 'v1.0', 'spoofed-actor')
                """.formatted(TENANT_A, PAT_A_REAL_1, USER_PAT_A2)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            app.rollback();

            bindContext(app, TENANT_A.toString(), USER_PAT_A2.toString(), null, "ROLE_patient", null, null);
            assertThatThrownBy(() -> executeSql(app, """
                INSERT INTO patient_consent_events (tenant_id, patient_id, user_id, consent_scope, event_type, policy_version, actor_subject)
                VALUES ('%s', '%s', '%s', 'PORTAL_SUMMARY_READ', 'WITHDRAWN', 'v1.0', 'pat-a2')
                """.formatted(TENANT_A, PAT_A_REAL_1, USER_PAT_A2)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            app.rollback();

            bindContext(app, TENANT_A.toString(), USER_ADMIN.toString(), "admin-1", "ROLE_system_admin", null, null);
            assertThatThrownBy(() -> executeSql(app, """
                INSERT INTO patient_consent_events (tenant_id, patient_id, user_id, consent_scope, event_type, policy_version, actor_subject)
                VALUES ('%s', '%s', '%s', 'PORTAL_SUMMARY_READ', 'GRANTED', 'v1.0', 'admin-1')
                """.formatted(TENANT_A, PAT_B_REAL, USER_PAT_A2)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            app.rollback();

            // 8d. Suspended user / tenant / membership blocked from consent INSERT (23514), then restored
            mig.setAutoCommit(false);
            bindContext(mig, TENANT_A.toString(), USER_ADMIN.toString(), "admin-1", "ROLE_system_admin", null, null);
            assertThat(executeUpdateSql(mig, "UPDATE users SET account_status = 'SUSPENDED' WHERE user_id = '%s'".formatted(USER_PAT_A2))).isEqualTo(1);
            mig.commit();
            bindContext(app, TENANT_A.toString(), USER_ADMIN.toString(), "admin-1", "ROLE_system_admin", null, null);
            assertThatThrownBy(() -> executeSql(app, """
                INSERT INTO patient_consent_events (tenant_id, patient_id, user_id, consent_scope, event_type, policy_version, actor_subject)
                VALUES ('%s', '%s', '%s', 'PORTAL_SUMMARY_READ', 'GRANTED', 'v1.0', 'admin-1')
                """.formatted(TENANT_A, PAT_A_REAL_1, USER_PAT_A2)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("23514");
            app.rollback();
            bindContext(mig, TENANT_A.toString(), USER_ADMIN.toString(), "admin-1", "ROLE_system_admin", null, null);
            assertThat(executeUpdateSql(mig, "UPDATE users SET account_status = 'ACTIVE' WHERE user_id = '%s'".formatted(USER_PAT_A2))).isEqualTo(1);
            mig.commit();

            // 8e. Unprivileged roles denied SELECT & INSERT on patient_consent_events; somnisense_app DELETE denied (42501)
            for (String role : List.of("ROLE_clinician_reviewer", "ROLE_ml_operator", "ROLE_system_worker")) {
                bindContext(app, TENANT_A.toString(), USER_REV_A.toString(), "rev-a", role, null, null);
                assertThat(querySingleInt(app, "SELECT count(*) FROM patient_consent_events")).isZero();
                assertThatThrownBy(() -> executeSql(app, """
                    INSERT INTO patient_consent_events (tenant_id, patient_id, user_id, consent_scope, event_type, policy_version, actor_subject)
                    VALUES ('%s', '%s', '%s', 'PORTAL_SUMMARY_READ', 'GRANTED', 'v1.0', 'rev-a')
                    """.formatted(TENANT_A, PAT_A_REAL_1, USER_PAT_A2)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isIn("42501", "23514");
                app.rollback();
            }
            bindContext(app, TENANT_A.toString(), USER_ADMIN.toString(), "admin-1", "ROLE_system_admin", null, null);
            assertThatThrownBy(() -> executeSql(app, "DELETE FROM patient_consent_events"))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            app.rollback();
        }
    }

    @Test
    void verifySkipLockedTenantClaimsV9CompatibilityFencingRecoveryAndGpuLease() throws Exception {
        try (Connection worker1 = openAppConnection();
             Connection worker2 = openAppConnection();
             Connection researcher = openAppConnection();
             Connection recovery = openAppConnection()) {
            worker1.setAutoCommit(false);
            worker2.setAutoCommit(false);
            researcher.setAutoCommit(false);
            recovery.setAutoCommit(false);

            // 1. Concurrent FOR UPDATE SKIP LOCKED claims in Tenant A prevent duplicate claims & never leak Tenant B
            bindContext(worker1, TENANT_A.toString(), null, "system_worker", "ROLE_system_worker", null, null);
            bindContext(worker2, TENANT_A.toString(), null, "system_worker", "ROLE_system_worker", null, null);

            String claimSql = """
                SELECT run_id
                FROM prediction_runs
                WHERE job_status = 'QUEUED' AND lease_expires_at IS NULL
                ORDER BY created_at ASC, run_id ASC
                FOR UPDATE SKIP LOCKED
                LIMIT 1
                """;
            UUID claimedBy1 = queryOptionalUuid(worker1, claimSql);
            UUID claimedBy2 = queryOptionalUuid(worker2, claimSql);
            assertThat(claimedBy1).isEqualTo(RUN_A_Q1);
            assertThat(claimedBy2).isEqualTo(RUN_A_Q2);

            // Both workers hold claims; a 3rd claim in Tenant A gets null (Tenant B RUN_B_Q1 is isolated!)
            try (Connection worker3 = openAppConnection()) {
                worker3.setAutoCommit(false);
                bindContext(worker3, TENANT_A.toString(), null, "system_worker", "ROLE_system_worker", null, null);
                assertThat(queryOptionalUuid(worker3, claimSql)).isNull();
                worker3.rollback();
            }

            UUID leaseToken1 = UUID.randomUUID();
            UUID leaseToken2 = UUID.randomUUID();
            executeSql(worker1, """
                UPDATE prediction_runs
                SET worker_id = 'worker-1',
                    worker_lease_token = '%s',
                    claimed_at = clock_timestamp(),
                    lease_expires_at = clock_timestamp() + interval '5 minutes',
                    heartbeat_at = clock_timestamp(),
                    attempt_count = attempt_count + 1,
                    fencing_generation = 1,
                    job_status = 'INFERRING'
                WHERE run_id = '%s'
                """.formatted(leaseToken1, RUN_A_Q1));
            worker1.commit();

            // Set expired lease on RUN_A_Q2 to test stale worker fencing + recovery
            executeSql(worker2, """
                UPDATE prediction_runs
                SET worker_id = 'worker-2',
                    worker_lease_token = '%s',
                    claimed_at = clock_timestamp() - interval '10 minutes',
                    lease_expires_at = clock_timestamp() - interval '1 minute',
                    heartbeat_at = clock_timestamp() - interval '10 minutes',
                    attempt_count = attempt_count + 1,
                    fencing_generation = 1,
                    job_status = 'INFERRING'
                WHERE run_id = '%s'
                """.formatted(leaseToken2, RUN_A_Q2));
            worker2.commit();

            // 2. Expired worker cannot mutate RUN_A_Q2 or insert predicted_event_intervals
            bindContext(worker2, TENANT_A.toString(), null, "system_worker", "ROLE_system_worker", null, null);
            assertThatThrownBy(() -> executeSql(worker2,
                    "UPDATE prediction_runs SET job_status = 'COMPLETED' WHERE run_id = '%s'".formatted(RUN_A_Q2)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            worker2.rollback();

            bindContext(worker2, TENANT_A.toString(), null, "system_worker", "ROLE_system_worker", null, null);
            assertThatThrownBy(() -> executeSql(worker2, """
                INSERT INTO predicted_event_intervals (run_id, onset_rel_s, offset_rel_s, peak_prob, mean_prob, used_audio_branch)
                VALUES ('%s', 1.0, 12.0, 0.9, 0.8, true)
                """.formatted(RUN_A_Q2)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            worker2.rollback();

            // 3. Stale/unset/blank/malformed worker GUCs on active RUN_A_Q1 & unclaimed RUN_B_Q1 blocked (42501)
            bindContext(worker1, TENANT_A.toString(), null, "system_worker", "ROLE_system_worker", null, null);
            executeSql(worker1, "SELECT set_config('somnisense.worker_lease_token', '%s', true)".formatted(UUID.randomUUID()));
            assertThatThrownBy(() -> executeSql(worker1,
                    "UPDATE prediction_runs SET job_status = 'POSTPROCESSING' WHERE run_id = '%s'".formatted(RUN_A_Q1)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            worker1.rollback();

            for (String badGen : List.of("", "not-a-number", "99999999999999999999")) {
                bindContext(worker1, TENANT_A.toString(), null, "system_worker", "ROLE_system_worker", null, null);
                executeSql(worker1, "SELECT set_config('somnisense.worker_lease_token', '%s', true)".formatted(leaseToken1));
                executeSql(worker1, "SELECT set_config('somnisense.fencing_generation', '%s', true)".formatted(badGen));
                assertThatThrownBy(() -> executeSql(worker1,
                        "UPDATE prediction_runs SET job_status = 'POSTPROCESSING' WHERE run_id = '%s'".formatted(RUN_A_Q1)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
                worker1.rollback();
            }

            // Unclaimed QUEUED run cannot accept predicted_event_intervals (42501)
            bindContext(worker2, TENANT_B.toString(), null, "system_worker", "ROLE_system_worker", null, null);
            assertThatThrownBy(() -> executeSql(worker2, """
                INSERT INTO predicted_event_intervals (run_id, onset_rel_s, offset_rel_s, peak_prob, mean_prob, used_audio_branch)
                VALUES ('%s', 1.0, 12.0, 0.9, 0.8, true)
                """.formatted(RUN_B_Q1)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            worker2.rollback();

            // Valid GUC + active lease succeeds: insert predicted events -> mark COMPLETED -> V9 terminal immutability holds
            bindContext(worker1, TENANT_A.toString(), null, "system_worker", "ROLE_system_worker", null, null);
            executeSql(worker1, "SELECT set_config('somnisense.worker_lease_token', '%s', true)".formatted(leaseToken1));
            executeSql(worker1, "SELECT set_config('somnisense.fencing_generation', '1', true)");
            executeSql(worker1, """
                INSERT INTO predicted_event_intervals (run_id, onset_rel_s, offset_rel_s, peak_prob, mean_prob, used_audio_branch)
                VALUES ('%s', 5.0, 18.0, 0.92, 0.88, true)
                """.formatted(RUN_A_Q1));
            executeSql(worker1,
                    "UPDATE prediction_runs SET job_status = 'COMPLETED', completed_at = clock_timestamp() WHERE run_id = '%s'".formatted(RUN_A_Q1));
            worker1.commit();

            // V9 immutability preserved: terminal RUN_A_Q1 & RUN_A_COMPLETED remain immutable
            bindContext(worker1, TENANT_A.toString(), null, "system_worker", "ROLE_system_worker", null, null);
            assertThatThrownBy(() -> executeSql(worker1,
                    "UPDATE prediction_runs SET error_code = 'TAMPER' WHERE run_id = '%s'".formatted(RUN_A_Q1)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("23514");
            worker1.rollback();

            // 4. ROLE_system_recovery cannot mutate output/metric/execution columns or use unpermitted error_code on expired RUN_A_Q2
            bindContext(recovery, TENANT_A.toString(), null, "system_recovery", "ROLE_system_recovery", null, null);
            assertThatThrownBy(() -> executeSql(recovery, """
                UPDATE prediction_runs
                SET job_status = 'FAILED', error_code = 'WORKER_LEASE_EXPIRED', completed_at = clock_timestamp(),
                    output_npz_uri = 's3://tampered/out.npz', abstain_pct = 0.99, calibrator_sha256 = 'tamper'
                WHERE run_id = '%s'
                """.formatted(RUN_A_Q2)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            recovery.rollback();

            bindContext(recovery, TENANT_A.toString(), null, "system_recovery", "ROLE_system_recovery", null, null);
            assertThatThrownBy(() -> executeSql(recovery, """
                UPDATE prediction_runs
                SET job_status = 'FAILED', error_code = 'MANUAL_TAMPER', completed_at = clock_timestamp()
                WHERE run_id = '%s'
                """.formatted(RUN_A_Q2)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            recovery.rollback();

            // ROLE_system_recovery reconciles expired RUN_A_Q2 with WORKER_LEASE_EXPIRED safely without touching unclaimed Tenant B RUN_B_Q1
            bindContext(recovery, TENANT_A.toString(), null, "system_recovery", "ROLE_system_recovery", null, null);
            executeSql(recovery, """
                UPDATE prediction_runs
                SET job_status = 'FAILED', error_code = 'WORKER_LEASE_EXPIRED', completed_at = clock_timestamp()
                WHERE run_id = '%s'
                """.formatted(RUN_A_Q2));
            recovery.commit();

            bindContext(recovery, TENANT_A.toString(), null, "system_recovery", "ROLE_system_recovery", null, null);
            assertThat(querySingleString(recovery, "SELECT job_status || ':' || error_code FROM prediction_runs WHERE run_id = '%s'".formatted(RUN_A_Q2)))
                    .isEqualTo("FAILED:WORKER_LEASE_EXPIRED");
            recovery.rollback();

            bindContext(recovery, TENANT_B.toString(), null, "system_recovery", "ROLE_system_recovery", null, null);
            assertThat(querySingleString(recovery, "SELECT job_status FROM prediction_runs WHERE run_id = '%s'".formatted(RUN_B_Q1)))
                    .isEqualTo("QUEUED");
            recovery.rollback();

            // Verify recovery re-queues an expired QUEUED claim in Tenant B cleanly back to unclaimed QUEUED
            UUID bLease = UUID.randomUUID();
            bindContext(worker2, TENANT_B.toString(), null, "system_worker", "ROLE_system_worker", null, null);
            executeSql(worker2, """
                UPDATE prediction_runs
                SET worker_id = 'worker-b-crashed',
                    worker_lease_token = '%s',
                    claimed_at = clock_timestamp() - interval '10 minutes',
                    lease_expires_at = clock_timestamp() - interval '2 minutes',
                    heartbeat_at = clock_timestamp() - interval '10 minutes',
                    attempt_count = 1,
                    fencing_generation = 1
                WHERE run_id = '%s'
                """.formatted(bLease, RUN_B_Q1));
            worker2.commit();

            bindContext(recovery, TENANT_B.toString(), null, "system_recovery", "ROLE_system_recovery", null, null);
            int requeued = executeUpdateSql(recovery, """
                UPDATE prediction_runs
                SET worker_id = NULL, worker_lease_token = NULL, claimed_at = NULL, lease_expires_at = NULL, heartbeat_at = NULL
                WHERE run_id = '%s'
                """.formatted(RUN_B_Q1));
            assertThat(requeued).isEqualTo(1);
            assertThat(querySingleString(recovery, "SELECT job_status || ':' || COALESCE(worker_id,'NONE') FROM prediction_runs WHERE run_id = '%s'".formatted(RUN_B_Q1)))
                    .isEqualTo("QUEUED:NONE");
            recovery.commit();

            // 5. Singleton GPU lease: non-worker denied, worker-1 claims gen 1, worker-2 blocked until expiry, gen strictly +1
            bindContext(researcher, TENANT_A.toString(), USER_RES_A.toString(), "res-a", "ROLE_researcher_analyst", null, null);
            assertThat(querySingleInt(researcher, "SELECT count(*) FROM inference_resource_leases")).isZero();
            assertThat(executeUpdateSql(researcher,
                    "UPDATE inference_resource_leases SET owner_id = 'res-a' WHERE resource_key = 'primary_cuda_gpu'")).isZero();
            assertThatThrownBy(() -> executeSql(researcher,
                    "INSERT INTO inference_resource_leases (resource_key) VALUES ('primary_cuda_gpu')"))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            researcher.rollback();

            bindContext(researcher, TENANT_A.toString(), USER_ADMIN.toString(), "admin-1", "ROLE_system_admin", null, null);
            assertThat(querySingleInt(researcher, "SELECT count(*) FROM inference_resource_leases")).isEqualTo(1);
            assertThat(executeUpdateSql(researcher,
                    "UPDATE inference_resource_leases SET owner_id = 'admin-1' WHERE resource_key = 'primary_cuda_gpu'")).isZero();
            researcher.rollback();

            UUID gpuToken1 = UUID.randomUUID();
            bindContext(worker1, TENANT_A.toString(), null, "system_worker", "ROLE_system_worker", null, null);
            int claimedGpu1 = executeUpdateSql(worker1, """
                UPDATE inference_resource_leases
                SET owner_id = 'worker-1',
                    lease_token = '%s',
                    fencing_generation = fencing_generation + 1,
                    acquired_at = clock_timestamp(),
                    heartbeat_at = clock_timestamp(),
                    expires_at = clock_timestamp() + interval '5 minutes'
                WHERE resource_key = 'primary_cuda_gpu'
                  AND (lease_token IS NULL OR expires_at < clock_timestamp())
                """.formatted(gpuToken1));
            assertThat(claimedGpu1).isEqualTo(1);
            assertThat(querySingleInt(worker1, "SELECT fencing_generation FROM inference_resource_leases WHERE resource_key = 'primary_cuda_gpu'"))
                    .isEqualTo(1);
            worker1.commit();

            // Worker 2 concurrent claim returns 0 rows cleanly AND unconditional overwrite triggers 42501 preemption error
            UUID gpuToken2 = UUID.randomUUID();
            bindContext(worker2, TENANT_B.toString(), null, "system_worker", "ROLE_system_worker", null, null);
            int claimedGpu2 = executeUpdateSql(worker2, """
                UPDATE inference_resource_leases
                SET owner_id = 'worker-2',
                    lease_token = '%s',
                    fencing_generation = fencing_generation + 1,
                    acquired_at = clock_timestamp(),
                    heartbeat_at = clock_timestamp(),
                    expires_at = clock_timestamp() + interval '5 minutes'
                WHERE resource_key = 'primary_cuda_gpu'
                  AND (lease_token IS NULL OR expires_at < clock_timestamp())
                """.formatted(gpuToken2));
            assertThat(claimedGpu2).isZero();
            assertThatThrownBy(() -> executeSql(worker2, """
                UPDATE inference_resource_leases
                SET owner_id = 'worker-2',
                    lease_token = '%s',
                    fencing_generation = 2
                WHERE resource_key = 'primary_cuda_gpu'
                """.formatted(gpuToken2)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            worker2.rollback();

            // Worker 1 releases GPU lease cleanly -> Worker 2 acquires with fencing_generation = 2 -> Worker 1 stale GUC rejected
            bindContext(worker1, TENANT_A.toString(), null, "system_worker", "ROLE_system_worker", null, null);
            executeSql(worker1, "SELECT set_config('somnisense.gpu_lease_token', '%s', true)".formatted(gpuToken1));
            executeSql(worker1, """
                UPDATE inference_resource_leases
                SET owner_id = NULL, lease_token = NULL, acquired_at = NULL, heartbeat_at = NULL, expires_at = NULL
                WHERE resource_key = 'primary_cuda_gpu' AND lease_token = '%s'
                """.formatted(gpuToken1));
            worker1.commit();

            bindContext(worker2, TENANT_B.toString(), null, "system_worker", "ROLE_system_worker", null, null);
            int reClaimed = executeUpdateSql(worker2, """
                UPDATE inference_resource_leases
                SET owner_id = 'worker-2',
                    lease_token = '%s',
                    fencing_generation = fencing_generation + 1,
                    acquired_at = clock_timestamp(),
                    heartbeat_at = clock_timestamp(),
                    expires_at = clock_timestamp() + interval '5 minutes'
                WHERE resource_key = 'primary_cuda_gpu'
                  AND (lease_token IS NULL OR expires_at < clock_timestamp())
                """.formatted(gpuToken2));
            assertThat(reClaimed).isEqualTo(1);
            assertThat(querySingleInt(worker2, "SELECT fencing_generation FROM inference_resource_leases WHERE resource_key = 'primary_cuda_gpu'"))
                    .isEqualTo(2);
            worker2.commit();

            // Stale worker 1 GPU token cannot renew/release Worker 2's lease
            bindContext(worker1, TENANT_A.toString(), null, "system_worker", "ROLE_system_worker", null, null);
            executeSql(worker1, "SELECT set_config('somnisense.gpu_lease_token', '%s', true)".formatted(gpuToken1));
            assertThatThrownBy(() -> executeSql(worker1, """
                UPDATE inference_resource_leases
                SET heartbeat_at = clock_timestamp()
                WHERE resource_key = 'primary_cuda_gpu'
                """))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            worker1.rollback();

            // 6. Finding 8 adversarial checks: researcher column guard, multi-role GUC, reclaim/max_attempts, recovery INFERRING->QUEUED, and GPU lease hardening
            // 6a. ROLE_researcher_analyst cannot mutate worker/lease/execution/output columns on QUEUED RUN_B_Q1, but CAN fail unleased QUEUED run with EXECUTOR_QUEUE_FULL
            bindContext(researcher, TENANT_B.toString(), USER_RES_B.toString(), "res-b", "ROLE_researcher_analyst", null, null);
            assertThatThrownBy(() -> executeSql(researcher,
                    "UPDATE prediction_runs SET worker_id = 'forged', job_status = 'COMPLETED' WHERE run_id = '%s'".formatted(RUN_B_Q1)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            researcher.rollback();

            UUID resQueueFullRun = UUID.randomUUID();
            bindContext(researcher, TENANT_A.toString(), USER_RES_A.toString(), "res-a", "ROLE_researcher_analyst", null, null);
            UUID modelId = querySingleUuid(researcher, "SELECT model_version_id FROM model_versions ORDER BY created_at LIMIT 1");
            executeSql(researcher, """
                INSERT INTO prediction_runs (
                    run_id, session_id, model_version_id, sync_contract_used, operating_regime,
                    qc_rule_profile, calibration_status, apply_quality_safety_rules, job_status, hysteresis_config
                ) VALUES (
                    '%s', '%s', '%s', 'CONTRACT_A_RETROSPECTIVE', 'FA_LE_5',
                    'R6_Composite_Hardened6B', 'CALIBRATED_TRAIN_ONLY', true, 'QUEUED', '{}'::jsonb
                )
                """.formatted(resQueueFullRun, SESS_A2, modelId));
            executeSql(researcher, """
                UPDATE prediction_runs
                SET job_status = 'FAILED', error_code = 'EXECUTOR_QUEUE_FULL'
                WHERE run_id = '%s'
                """.formatted(resQueueFullRun));
            assertThat(querySingleString(researcher, "SELECT job_status || ':' || error_code FROM prediction_runs WHERE run_id = '%s'".formatted(resQueueFullRun)))
                    .isEqualTo("FAILED:EXECUTOR_QUEUE_FULL");
            researcher.commit();

            // 6b. Combined ROLE_system_worker,ROLE_system_recovery & ROLE_researcher_analyst,ROLE_system_recovery GUC blocked
            bindContext(worker2, TENANT_B.toString(), null, "dual", "ROLE_system_worker,ROLE_system_recovery", null, null);
            assertThatThrownBy(() -> executeSql(worker2,
                    "UPDATE prediction_runs SET worker_id = 'dual-worker' WHERE run_id = '%s'".formatted(RUN_B_Q1)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            worker2.rollback();
            bindContext(researcher, TENANT_B.toString(), USER_RES_B.toString(), "res-b", "ROLE_researcher_analyst,ROLE_system_recovery", null, null);
            assertThatThrownBy(() -> executeSql(researcher,
                    "UPDATE prediction_runs SET job_status = 'FAILED', error_code = 'WORKER_LEASE_EXPIRED', completed_at = clock_timestamp() WHERE run_id = '%s'".formatted(RUN_B_Q1)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            researcher.rollback();
            bindContext(worker2, TENANT_B.toString(), null, "dual", "ROLE_system_worker,ROLE_system_recovery", null, null);
            assertThatThrownBy(() -> executeSql(worker2,
                    "UPDATE inference_resource_leases SET heartbeat_at = clock_timestamp() WHERE resource_key = 'primary_cuda_gpu'"))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            worker2.rollback();

            // 6c. Default max_attempts=1 blocks attempt_count=2 (42501); worker cannot tamper max_attempts; admin raises max_attempts=3 -> reclaim requires new token + attempt_count+1 + gen+1
            UUID crashedToken = UUID.randomUUID();
            bindContext(worker2, TENANT_B.toString(), null, "system_worker", "ROLE_system_worker", null, null);
            assertThatThrownBy(() -> executeSql(worker2, """
                UPDATE prediction_runs
                SET worker_id = 'worker-b-crashed-2',
                    worker_lease_token = '%s',
                    claimed_at = clock_timestamp() - interval '10 minutes',
                    lease_expires_at = clock_timestamp() - interval '2 minutes',
                    heartbeat_at = clock_timestamp() - interval '10 minutes',
                    attempt_count = 2,
                    fencing_generation = 2
                WHERE run_id = '%s'
                """.formatted(crashedToken, RUN_B_Q1)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            worker2.rollback();

            bindContext(worker2, TENANT_B.toString(), null, "system_worker", "ROLE_system_worker", null, null);
            assertThatThrownBy(() -> executeSql(worker2, "UPDATE prediction_runs SET max_attempts = 5 WHERE run_id = '%s'".formatted(RUN_B_Q1)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            worker2.rollback();

            bindContext(researcher, TENANT_B.toString(), USER_ADMIN.toString(), "admin-1", "ROLE_system_admin", null, null);
            executeSql(researcher, "UPDATE prediction_runs SET max_attempts = 3 WHERE run_id = '%s'".formatted(RUN_B_Q1));
            researcher.commit();

            bindContext(worker2, TENANT_B.toString(), null, "system_worker", "ROLE_system_worker", null, null);
            executeSql(worker2, """
                UPDATE prediction_runs
                SET worker_id = 'worker-b-crashed-2',
                    worker_lease_token = '%s',
                    claimed_at = clock_timestamp() - interval '10 minutes',
                    lease_expires_at = clock_timestamp() - interval '2 minutes',
                    heartbeat_at = clock_timestamp() - interval '10 minutes',
                    attempt_count = 2,
                    fencing_generation = 2
                WHERE run_id = '%s'
                """.formatted(crashedToken, RUN_B_Q1));
            worker2.commit();

            // Reusing same lease token on expired reclaim fails closed (42501)
            bindContext(worker1, TENANT_B.toString(), null, "system_worker", "ROLE_system_worker", null, null);
            assertThatThrownBy(() -> executeSql(worker1, """
                UPDATE prediction_runs
                SET worker_id = 'worker-b-reclaim',
                    worker_lease_token = '%s',
                    claimed_at = clock_timestamp(),
                    lease_expires_at = clock_timestamp() + interval '5 minutes',
                    heartbeat_at = clock_timestamp(),
                    attempt_count = 3,
                    fencing_generation = 3
                WHERE run_id = '%s'
                """.formatted(crashedToken, RUN_B_Q1)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            worker1.rollback();

            // Valid reclaim increments attempt_count -> 3 and fencing_generation -> 3; then GUC-bound transition to INFERRING; recovery cannot reset INFERRING -> QUEUED
            UUID reclaimToken = UUID.randomUUID();
            bindContext(worker1, TENANT_B.toString(), null, "system_worker", "ROLE_system_worker", null, null);
            executeSql(worker1, """
                UPDATE prediction_runs
                SET worker_id = 'worker-b-reclaim',
                    worker_lease_token = '%s',
                    claimed_at = clock_timestamp(),
                    lease_expires_at = clock_timestamp() + interval '5 minutes',
                    heartbeat_at = clock_timestamp(),
                    attempt_count = 3,
                    fencing_generation = 3
                WHERE run_id = '%s'
                """.formatted(reclaimToken, RUN_B_Q1));
            executeSql(worker1, "SELECT set_config('somnisense.worker_lease_token', '%s', true)".formatted(reclaimToken));
            executeSql(worker1, "SELECT set_config('somnisense.fencing_generation', '3', true)");
            executeSql(worker1, "UPDATE prediction_runs SET job_status = 'INFERRING' WHERE run_id = '%s'".formatted(RUN_B_Q1));
            worker1.commit();

            bindContext(recovery, TENANT_B.toString(), null, "system_recovery", "ROLE_system_recovery", null, null);
            assertThatThrownBy(() -> executeSql(recovery, """
                UPDATE prediction_runs
                SET job_status = 'QUEUED', worker_id = NULL, worker_lease_token = NULL, lease_expires_at = NULL
                WHERE run_id = '%s'
                """.formatted(RUN_B_Q1)))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            recovery.rollback();

            // 6d. GPU lease: unset/blank GUC blocked on renewal & release; recovery blocked on unexpired lease; unleased gen mutation blocked
            bindContext(worker2, TENANT_B.toString(), null, "system_worker", "ROLE_system_worker", null, null);
            assertThatThrownBy(() -> executeSql(worker2, "UPDATE inference_resource_leases SET heartbeat_at = clock_timestamp() WHERE resource_key = 'primary_cuda_gpu'"))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            worker2.rollback();

            bindContext(recovery, TENANT_B.toString(), null, "system_recovery", "ROLE_system_recovery", null, null);
            assertThatThrownBy(() -> executeSql(recovery, """
                UPDATE inference_resource_leases
                SET owner_id = NULL, lease_token = NULL, acquired_at = NULL, heartbeat_at = NULL, expires_at = NULL
                WHERE resource_key = 'primary_cuda_gpu'
                """))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            recovery.rollback();

            // Clean release with gpuToken2, then unleased fencing_generation tamper blocked, then unprivileged roles denied
            bindContext(worker2, TENANT_B.toString(), null, "system_worker", "ROLE_system_worker", null, null);
            executeSql(worker2, "SELECT set_config('somnisense.gpu_lease_token', '%s', true)".formatted(gpuToken2));
            executeSql(worker2, """
                UPDATE inference_resource_leases
                SET owner_id = NULL, lease_token = NULL, acquired_at = NULL, heartbeat_at = NULL, expires_at = NULL
                WHERE resource_key = 'primary_cuda_gpu'
                """);
            worker2.commit();

            bindContext(worker2, TENANT_B.toString(), null, "system_worker", "ROLE_system_worker", null, null);
            assertThatThrownBy(() -> executeSql(worker2, "UPDATE inference_resource_leases SET fencing_generation = 99 WHERE resource_key = 'primary_cuda_gpu'"))
                    .isInstanceOf(SQLException.class)
                    .extracting(ex -> ((SQLException) ex).getSQLState())
                    .isEqualTo("42501");
            worker2.rollback();

            for (String role : List.of("ROLE_patient", "ROLE_clinician_reviewer")) {
                bindContext(researcher, TENANT_A.toString(), USER_REV_A.toString(), "unpriv", role, null, null);
                assertThat(querySingleInt(researcher, "SELECT count(*) FROM inference_resource_leases")).isZero();
                assertThat(executeUpdateSql(researcher, "UPDATE inference_resource_leases SET owner_id = 'x' WHERE resource_key = 'primary_cuda_gpu'"))
                        .isZero();
                researcher.rollback();
            }
        }
    }

    private static Connection openAppConnection() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), "somnisense_app", "test_app_pwd");
    }

    private static Connection openMigratorConnection() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), "somnisense_migrator", "test_mig_pwd");
    }

    private static void bindContext(
            Connection conn,
            String tenantId,
            String userId,
            String actorSubject,
            String actorRoles,
            String authIssuer,
            String authSubject
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
            SELECT set_config('somnisense.tenant_id', COALESCE(?, ''), true),
                   set_config('somnisense.user_id', COALESCE(?, ''), true),
                   set_config('somnisense.actor_subject', COALESCE(?, ''), true),
                   set_config('somnisense.actor_roles', COALESCE(?, ''), true),
                   set_config('somnisense.auth_issuer', COALESCE(?, ''), true),
                   set_config('somnisense.auth_subject', COALESCE(?, ''), true)
            """)) {
            ps.setString(1, tenantId);
            ps.setString(2, userId);
            ps.setString(3, actorSubject);
            ps.setString(4, actorRoles);
            ps.setString(5, authIssuer);
            ps.setString(6, authSubject);
            ps.execute();
        }
    }

    private static void executeSql(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    private static int executeUpdateSql(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            return st.executeUpdate(sql);
        }
    }

    private static int querySingleInt(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getInt(1);
        }
    }

    private static String querySingleString(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getString(1);
        }
    }

    private static UUID querySingleUuid(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getObject(1, UUID.class);
        }
    }

    private static UUID queryOptionalUuid(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getObject(1, UUID.class) : null;
        }
    }
}
