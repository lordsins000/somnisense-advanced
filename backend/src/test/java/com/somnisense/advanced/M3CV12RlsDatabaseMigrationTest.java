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
 * M3-C-I2 Isolated PostgreSQL 19 Database & RLS Policy Verification Suite.
 * Tests V1-V12 migration checksums, FORCE RLS coverage across all 21 tables,
 * pg_policy.polpermissive, hardened functions/triggers, and database-level AT-1..AT-20 scenarios.
 */
class M3CV12RlsDatabaseMigrationTest {

    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("somnisense_advanced")
            .withUsername("somnisense_pg_admin")
            .withPassword("test_admin_pwd_123");

    private static final UUID TENANT_DEFAULT = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final UUID TENANT_B = UUID.fromString("00000000-0000-4000-8000-000000000002");

    private static final UUID USER_RES_A = UUID.fromString("11111111-1111-4111-8111-111111111101");
    private static final UUID USER_REV_A = UUID.fromString("11111111-1111-4111-8111-111111111102");
    private static final UUID USER_ADMIN = UUID.fromString("11111111-1111-4111-8111-111111111103");
    private static final UUID USER_PAT_A = UUID.fromString("11111111-1111-4111-8111-111111111104");
    private static final UUID USER_RES_B = UUID.fromString("11111111-1111-4111-8111-111111111105");

    private static final UUID PAT_A_LEGACY = UUID.fromString("22222222-2222-4222-8222-222222222201");
    private static final UUID PAT_A_NEW = UUID.fromString("22222222-2222-4222-8222-222222222202");
    private static final UUID PAT_B = UUID.fromString("22222222-2222-4222-8222-222222222203");

    private static final UUID SESS_A1_ASSIGNED = UUID.fromString("33333333-3333-4333-8333-333333333301");
    private static final UUID SESS_A2_UNASSIGNED = UUID.fromString("33333333-3333-4333-8333-333333333302");
    private static final UUID SESS_B1 = UUID.fromString("33333333-3333-4333-8333-333333333303");

    private static final UUID RUN_A1_QUEUED = UUID.fromString("44444444-4444-4444-8444-444444444401");
    private static final UUID RUN_A2_COMPLETED = UUID.fromString("44444444-4444-4444-8444-444444444402");
    private static final UUID RUN_B1_INFERRING = UUID.fromString("44444444-4444-4444-8444-444444444403");

    private static final List<String> PROTECTED_21_TABLES = List.of(
            "audit_logs",
            "model_versions",
            "oauth2_authorized_client",
            "oidc_provider_sessions",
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

    @BeforeAll
    static void initDatabaseAndSeedFixtureData() throws Exception {
        postgres.start();
        try (Connection admin = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement st = admin.createStatement()) {
            st.execute("CREATE ROLE somnisense_migrator WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'test_mig_pwd'");
            st.execute("CREATE ROLE somnisense_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'test_app_pwd'");
            st.execute("GRANT ALL PRIVILEGES ON DATABASE somnisense_advanced TO somnisense_migrator");
            st.execute("GRANT ALL ON SCHEMA public TO somnisense_migrator");
            st.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT ALL ON TABLES TO somnisense_migrator");
        }

        Flyway flywayTo11 = Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), "somnisense_migrator", "test_mig_pwd")
                .locations("classpath:db/migration")
                .target("11")
                .load();
        var r11 = flywayTo11.migrate();
        assertThat(r11.migrationsExecuted).isEqualTo(11);

        // Seed pre-V12 multi-tenant + legacy V10 NULL-tenant fixture data before applying V12 FORCE RLS
        try (Connection mig = openMigratorConnection()) {
            mig.setAutoCommit(false);
            try (Statement st = mig.createStatement()) {

                st.execute("""
                    INSERT INTO tenants (tenant_id, tenant_slug, display_name, tenant_status)
                    VALUES ('%s', 'tenant_beta', 'Tenant Beta', 'ACTIVE')
                    """.formatted(TENANT_B));

                st.execute("""
                    INSERT INTO users (user_id, oidc_issuer, oidc_subject, display_name, account_status) VALUES
                    ('%s', 'https://idp.test/realms/r', 'res-a', 'Researcher A', 'ACTIVE'),
                    ('%s', 'https://idp.test/realms/r', 'rev-a', 'Reviewer A', 'ACTIVE'),
                    ('%s', 'https://idp.test/realms/r', 'admin-1', 'Admin 1', 'ACTIVE'),
                    ('%s', 'https://idp.test/realms/r', 'pat-a', 'Patient A', 'ACTIVE'),
                    ('%s', 'https://idp.test/realms/r', 'res-b', 'Researcher B', 'ACTIVE')
                    """.formatted(USER_RES_A, USER_REV_A, USER_ADMIN, USER_PAT_A, USER_RES_B));

                st.execute("""
                    INSERT INTO platform_roles (user_id, role_name) VALUES ('%s', 'system_admin')
                    """.formatted(USER_ADMIN));

                st.execute("""
                    INSERT INTO tenant_memberships (tenant_id, user_id, tenant_role, membership_status) VALUES
                    ('%s', '%s', 'researcher_analyst', 'ACTIVE'),
                    ('%s', '%s', 'clinician_reviewer', 'ACTIVE'),
                    ('%s', '%s', 'patient', 'ACTIVE'),
                    ('%s', '%s', 'researcher_analyst', 'ACTIVE')
                    """.formatted(
                        TENANT_DEFAULT, USER_RES_A,
                        TENANT_DEFAULT, USER_REV_A,
                        TENANT_DEFAULT, USER_PAT_A,
                        TENANT_B, USER_RES_B));

                // Legacy patient (tenant_id IS NULL -> mapped in tenant_patient_links), New patient (direct tenant_id), Tenant B patient
                st.execute("""
                    INSERT INTO patients (patient_id, patient_pseudonym, cohort_origin, tenant_id) VALUES
                    ('%s', 'ADV_APSAA_0001', 'APSAA_V2', NULL),
                    ('%s', 'ADV_APSAA_0002', 'APSAA_V2', '%s'),
                    ('%s', 'ADV_APSAA_0003', 'APSAA_V2', '%s')
                    """.formatted(PAT_A_LEGACY, PAT_A_NEW, TENANT_DEFAULT, PAT_B, TENANT_B));
                st.execute("""
                    INSERT INTO tenant_patient_links (tenant_id, patient_id)
                    VALUES ('%s', '%s')
                    ON CONFLICT (patient_id) DO NOTHING
                    """.formatted(TENANT_DEFAULT, PAT_A_LEGACY));

                // Legacy session A1 (NULL tenant_id, finalized), New session A2 (direct tenant_id), Tenant B session B1
                st.execute("""
                    INSERT INTO recording_sessions (
                        session_id, patient_id, owner_subject, sync_contract, duration_seconds,
                        lifecycle_status, ingested_at, finalized_at, tenant_id
                    ) VALUES
                    ('%s', '%s', 'res-a', 'CONTRACT_A_RETROSPECTIVE', 60.0, 'READY', now() - interval '1 hour', now() - interval '30 minutes', NULL),
                    ('%s', '%s', 'res-a', 'CONTRACT_A_RETROSPECTIVE', 45.0, 'STREAM_VALIDATED', now(), NULL, '%s'),
                    ('%s', '%s', 'res-b', 'CONTRACT_A_RETROSPECTIVE', 50.0, 'STREAM_VALIDATED', now(), NULL, '%s')
                    """.formatted(
                        SESS_A1_ASSIGNED, PAT_A_LEGACY,
                        SESS_A2_UNASSIGNED, PAT_A_NEW, TENANT_DEFAULT,
                        SESS_B1, PAT_B, TENANT_B));
                st.execute("""
                    INSERT INTO session_tenant_map (session_id, tenant_id)
                    VALUES ('%s', '%s')
                    ON CONFLICT (session_id) DO NOTHING
                    """.formatted(SESS_A1_ASSIGNED, TENANT_DEFAULT));

                st.execute("""
                    INSERT INTO session_reviewer_assignments (session_id, reviewer_subject)
                    VALUES ('%s', 'rev-a')
                    """.formatted(SESS_A1_ASSIGNED));

                st.execute("""
                    INSERT INTO session_owner_user_map (session_id, owner_user_id) VALUES
                    ('%s', '%s'),
                    ('%s', '%s'),
                    ('%s', '%s')
                    """.formatted(
                        SESS_A1_ASSIGNED, USER_RES_A,
                        SESS_A2_UNASSIGNED, USER_RES_A,
                        SESS_B1, USER_RES_B));

                st.execute("""
                    INSERT INTO patient_user_links (patient_id, user_id, link_status) VALUES
                    ('%s', '%s', 'ACTIVE'),
                    ('%s', '%s', 'REVOKED')
                    """.formatted(PAT_A_NEW, USER_PAT_A, PAT_A_LEGACY, USER_PAT_A));

                UUID modelId = querySingleUuid(mig, "SELECT model_version_id FROM model_versions ORDER BY created_at LIMIT 1");

                st.execute("""
                    INSERT INTO prediction_runs (
                        run_id, session_id, model_version_id, sync_contract_used, operating_regime,
                        qc_rule_profile, calibration_status, apply_quality_safety_rules, job_status, hysteresis_config
                    ) VALUES
                    ('%s', '%s', '%s', 'CONTRACT_A_RETROSPECTIVE', 'FA_LE_5', 'R6_Composite_Hardened6B', 'CALIBRATED_TRAIN_ONLY', true, 'QUEUED', '{}'::jsonb),
                    ('%s', '%s', '%s', 'CONTRACT_A_RETROSPECTIVE', 'FA_LE_5', 'R6_Composite_Hardened6B', 'CALIBRATED_TRAIN_ONLY', true, 'COMPLETED', '{}'::jsonb),
                    ('%s', '%s', '%s', 'CONTRACT_A_RETROSPECTIVE', 'FA_LE_5', 'R6_Composite_Hardened6B', 'CALIBRATED_TRAIN_ONLY', true, 'INFERRING', '{}'::jsonb)
                    """.formatted(
                        RUN_A1_QUEUED, SESS_A2_UNASSIGNED, modelId,
                        RUN_A2_COMPLETED, SESS_A1_ASSIGNED, modelId,
                        RUN_B1_INFERRING, SESS_B1, modelId));

                st.execute("""
                    INSERT INTO predicted_event_intervals (run_id, onset_rel_s, offset_rel_s, peak_prob, mean_prob, used_audio_branch)
                    VALUES ('%s', 10.0, 22.0, 0.91, 0.85, true)
                    """.formatted(RUN_A2_COMPLETED));

                st.execute("""
                    INSERT INTO spring_session (primary_id, session_id, creation_time, last_access_time, max_inactive_interval, expiry_time, principal_name)
                    VALUES ('11111111-1111-1111-1111-111111111111', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 1000, 1000, 1800, 9999999999999, 'res-a')
                    """);
                st.execute("""
                    INSERT INTO spring_session_attributes (session_primary_id, attribute_name, attribute_bytes)
                    VALUES ('11111111-1111-1111-1111-111111111111', 'ATTR', '\\x0102'::bytea)
                    """);
                st.execute("""
                    INSERT INTO oauth2_authorized_client (client_registration_id, principal_name, access_token_type, access_token_value, access_token_issued_at, access_token_expires_at)
                    VALUES ('keycloak', 'res-a', 'Bearer', '\\x0304'::bytea, now(), now() + interval '5 minutes')
                    """);
                st.execute("""
                    INSERT INTO oidc_provider_sessions (client_session_id, oidc_issuer, oidc_subject, oidc_session_id, oidc_audiences_json, principal_name, authorities_json, id_token_value, id_token_issued_at, id_token_claims_json)
                    VALUES ('cs-1', 'https://idp.test/realms/r', 'res-a', 'sid-1', '["c"]', 'res-a', '[]', 'tok', now(), '{}')
                    """);
            }
            mig.commit();
        }

        // Apply V12 onto the populated pre-V12 database
        Flyway flywayTo12 = Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), "somnisense_migrator", "test_mig_pwd")
                .locations("classpath:db/migration")
                .target("12")
                .load();
        var r12 = flywayTo12.migrate();
        assertThat(r12.migrationsExecuted).isEqualTo(1);
    }

    @AfterAll
    static void stopContainer() {
        postgres.stop();
    }

    @Test
    void verifyV1ToV12ChecksumsRoleAttributesTableOwnershipRlsAndPolicies() throws Exception {
        try (Connection admin = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement st = admin.createStatement()) {

            // 1. V1-V12 Flyway history & preserved V1-V11 checksums
            Map<Integer, Integer> expectedV1To11 = Map.ofEntries(
                    Map.entry(1, -1124165246),
                    Map.entry(2, -731442091),
                    Map.entry(3, -1630563801),
                    Map.entry(4, 720961346),
                    Map.entry(5, 1247567945),
                    Map.entry(6, -1012441674),
                    Map.entry(7, -1046713075),
                    Map.entry(8, 1792989447),
                    Map.entry(9, 1122426373),
                    Map.entry(10, 1562719537),
                    Map.entry(11, -1873138272)
            );
            Map<Integer, Integer> actualChecksums = new LinkedHashMap<>();
            try (ResultSet rs = st.executeQuery(
                    "SELECT installed_rank, checksum, success FROM flyway_schema_history ORDER BY installed_rank")) {
                while (rs.next()) {
                    assertThat(rs.getBoolean("success")).isTrue();
                    actualChecksums.put(rs.getInt("installed_rank"), rs.getInt("checksum"));
                }
            }
            assertThat(actualChecksums).hasSize(12);
            expectedV1To11.forEach((rank, cksum) -> assertThat(actualChecksums.get(rank)).isEqualTo(cksum));

            // 2. somnisense_app and somnisense_migrator role invariants
            try (ResultSet rs = st.executeQuery("""
                SELECT rolname, rolsuper, rolbypassrls, rolcreatedb, rolcreaterole, rolinherit
                FROM pg_roles
                WHERE rolname IN ('somnisense_app', 'somnisense_migrator')
                ORDER BY rolname
                """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("rolname")).isEqualTo("somnisense_app");
                assertThat(rs.getBoolean("rolsuper")).isFalse();
                assertThat(rs.getBoolean("rolbypassrls")).isFalse();
                assertThat(rs.getBoolean("rolinherit")).isFalse();

                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("rolname")).isEqualTo("somnisense_migrator");
                assertThat(rs.getBoolean("rolsuper")).isFalse();
                assertThat(rs.getBoolean("rolbypassrls")).isFalse();
                assertThat(rs.getBoolean("rolinherit")).isFalse();
            }

            // 3. All 21 application tables have ENABLE + FORCE RLS and owner = somnisense_migrator
            try (ResultSet rs = st.executeQuery("""
                SELECT t.tablename, t.tableowner, t.rowsecurity, c.relforcerowsecurity
                FROM pg_tables t
                JOIN pg_class c ON c.relname = t.tablename
                JOIN pg_namespace n ON n.oid = c.relnamespace AND n.nspname = t.schemaname
                WHERE t.schemaname = 'public'
                ORDER BY t.tablename
                """)) {
                int count = 0;
                while (rs.next()) {
                    count++;
                    String tbl = rs.getString("tablename");
                    assertThat(rs.getString("tableowner")).isEqualTo("somnisense_migrator");
                    if ("flyway_schema_history".equals(tbl)) {
                        assertThat(rs.getBoolean("rowsecurity")).isFalse();
                    } else {
                        assertThat(PROTECTED_21_TABLES).contains(tbl);
                        assertThat(rs.getBoolean("rowsecurity")).as("ENABLE RLS on %s", tbl).isTrue();
                        assertThat(rs.getBoolean("relforcerowsecurity")).as("FORCE RLS on %s", tbl).isTrue();
                    }
                }
                assertThat(count).isEqualTo(22);
            }

            // 4. pg_policy polpermissive checks (6 RESTRICTIVE policies on patients & recording_sessions)
            int restrictiveCount = querySingleInt(admin, """
                SELECT count(*) FROM pg_policy p
                JOIN pg_class c ON c.oid = p.polrelid
                JOIN pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname = 'public' AND NOT p.polpermissive
                """);
            assertThat(restrictiveCount).isEqualTo(6);

            // 5. V12 functions: owner, prosecdef, search_path, PUBLIC revoked, EXECUTE grants
            try (ResultSet rs = st.executeQuery("""
                SELECT p.proname, pg_get_userbyid(p.proowner) AS owner, p.prosecdef, p.proconfig,
                       has_function_privilege('public', p.oid, 'EXECUTE') AS pub_exec,
                       has_function_privilege('somnisense_app', p.oid, 'EXECUTE') AS app_exec
                FROM pg_proc p
                JOIN pg_namespace n ON n.oid = p.pronamespace
                WHERE n.nspname = 'public'
                  AND p.proname IN (
                      'current_somnisense_tenant_id',
                      'current_somnisense_user_id',
                      'current_somnisense_actor_subject',
                      'current_somnisense_auth_issuer',
                      'current_somnisense_auth_subject',
                      'has_somnisense_role',
                      'internal_session_in_active_tenant',
                      'internal_patient_in_active_tenant',
                      'clinical_session_readable',
                      'sync_patient_tenant_link_after_insert',
                      'sync_recording_session_tenant_map_after_insert',
                      'enforce_recording_session_role_column_guards'
                  )
                ORDER BY p.proname
                """)) {
                int fnCount = 0;
                while (rs.next()) {
                    fnCount++;
                    String fn = rs.getString("proname");
                    assertThat(rs.getString("owner")).isEqualTo("somnisense_migrator");
                    assertThat(rs.getBoolean("pub_exec")).as("PUBLIC EXECUTE revoked on %s", fn).isFalse();
                    String[] cfg = (String[]) rs.getArray("proconfig").getArray();
                    assertThat(List.of(cfg)).contains("search_path=pg_catalog, public");

                    boolean expectedSecDef = fn.startsWith("internal_") || fn.startsWith("sync_");
                    assertThat(rs.getBoolean("prosecdef")).as("SECURITY DEFINER on %s", fn).isEqualTo(expectedSecDef);

                    boolean expectedAppExec = !fn.startsWith("sync_") && !fn.startsWith("enforce_");
                    assertThat(rs.getBoolean("app_exec")).as("somnisense_app EXECUTE on %s", fn).isEqualTo(expectedAppExec);
                }
                assertThat(fnCount).isEqualTo(12);
            }

            // 6. V12 REVOKE INSERT on session_tenant_map & tenant_patient_links verified
            assertThat(querySingleInt(admin, """
                SELECT count(*) FROM information_schema.role_table_grants
                WHERE table_schema = 'public' AND grantee = 'somnisense_app'
                  AND table_name IN ('session_tenant_map', 'tenant_patient_links')
                  AND privilege_type <> 'SELECT'
                """)).isZero();
        }
    }

    @Test
    void at2AndAt10MissingBlankAndMalformedContextFailClosedAcrossAll21Tables() throws Exception {
        for (String[] ctx : new String[][]{
                {null, null, null, null},
                {"", "", "", ""},
                {"not-a-uuid", "still-bad", "res-a", "ROLE_researcher_analyst"}
        }) {
            try (Connection app = openAppConnection()) {
                app.setAutoCommit(false);
                bindContext(app, ctx[0], ctx[1], ctx[2], ctx[3], null, null);
                for (String table : PROTECTED_21_TABLES) {
                    if ("model_versions".equals(table) && "ROLE_researcher_analyst".equals(ctx[3])) {
                        // Global read-only catalog is accessible to authenticated research roles without tenant_id
                        assertThat(querySingleInt(app, "SELECT count(*) FROM public." + table)).isEqualTo(2);
                    } else {
                        assertThat(querySingleInt(app, "SELECT count(*) FROM public." + table))
                                .as("Fail-closed 0 rows on %s for context (%s, %s)", table, ctx[0], ctx[3])
                                .isZero();
                    }
                }
                assertThatThrownBy(() -> executeSql(app, """
                        INSERT INTO patients (patient_pseudonym, cohort_origin, tenant_id)
                        VALUES ('ADV_APSAA_0099', 'APSAA_V2', '%s')
                        """.formatted(TENANT_DEFAULT)))
                        .isInstanceOf(SQLException.class)
                        .satisfies(ex -> assertThat(((SQLException) ex).getSQLState()).isEqualTo("42501"));
                app.rollback();
            }
        }
    }

    @Test
    void at1At4At5At6At9TenantIsolationSequentialConnectionReuseAndImmutability() throws Exception {
        try (Connection app = openAppConnection()) {
            app.setAutoCommit(false);

            // TX1: Tenant A sees ONLY Tenant A rows (D2: system_admin without tid() sees 0 clinical rows; with tid()=A sees A)
            bindContext(app, TENANT_DEFAULT.toString(), USER_RES_A.toString(), "res-a", "ROLE_researcher_analyst", null, null);
            assertThat(querySingleInt(app, "SELECT count(*) FROM patients")).isEqualTo(2);
            assertThat(querySingleInt(app, "SELECT count(*) FROM recording_sessions")).isEqualTo(2);
            assertThat(querySingleInt(app, "SELECT count(*) FROM recording_sessions WHERE session_id = '%s'".formatted(SESS_B1))).isZero();
            // Cross-tenant INSERT / reassignment rejected (42501)
            assertThatThrownBy(() -> executeSql(app, """
                    INSERT INTO patients (patient_pseudonym, cohort_origin, tenant_id)
                    VALUES ('ADV_APSAA_0098', 'APSAA_V2', '%s')
                    """.formatted(TENANT_B)))
                    .isInstanceOf(SQLException.class)
                    .satisfies(ex -> assertThat(((SQLException) ex).getSQLState()).isEqualTo("42501"));
            app.rollback();

            // TX2: Verify TX1 rollback cleared all is_local=true GUCs completely
            assertThat(querySingleInt(app, "SELECT count(*) FROM recording_sessions")).isZero();
            app.rollback();

            // TX3: AT-9 Foreign-key cross-tenant parent UUID probe fails closed (42501)
            bindContext(app, TENANT_DEFAULT.toString(), USER_RES_A.toString(), "res-a", "ROLE_researcher_analyst", null, null);
            assertThatThrownBy(() -> executeSql(app, """
                    INSERT INTO recording_sessions (patient_id, owner_subject, lifecycle_status, sync_contract, duration_seconds, tenant_id)
                    VALUES ('%s', 'res-a', 'CREATED', 'CONTRACT_A_RETROSPECTIVE', 30.0, '%s')
                    """.formatted(PAT_B, TENANT_DEFAULT)))
                    .isInstanceOf(SQLException.class)
                    .satisfies(ex -> assertThat(((SQLException) ex).getSQLState()).isEqualTo("42501"));
            app.rollback();

            // TX4: D2 system_admin with NO tenant_id sees 0 clinical sessions, with tenant_id=B sees B
            bindContext(app, null, USER_ADMIN.toString(), "admin-1", "ROLE_system_admin", null, null);
            assertThat(querySingleInt(app, "SELECT count(*) FROM recording_sessions")).isZero();
            assertThat(querySingleInt(app, "SELECT count(*) FROM tenants")).isEqualTo(2);
            app.commit();

            bindContext(app, TENANT_B.toString(), USER_ADMIN.toString(), "admin-1", "ROLE_system_admin", null, null);
            assertThat(querySingleInt(app, "SELECT count(*) FROM recording_sessions")).isEqualTo(1);
            assertThat(querySingleInt(app, "SELECT count(*) FROM recording_sessions WHERE session_id = '%s'".formatted(SESS_A1_ASSIGNED))).isZero();
            app.commit();

            // TX5: AT-5 Tenant ownership reassignment, cross-tenant patient_id re-binding, and V7/V9 immutability under RLS
            bindContext(app, TENANT_DEFAULT.toString(), USER_RES_A.toString(), "res-a", "ROLE_researcher_analyst", null, null);
            assertThatThrownBy(() -> executeSql(app,
                    "UPDATE patients SET tenant_id = '%s' WHERE patient_id = '%s'".formatted(TENANT_B, PAT_A_NEW)))
                    .isInstanceOf(SQLException.class)
                    .satisfies(ex -> assertThat(((SQLException) ex).getSQLState()).isEqualTo("42501"));
            app.rollback();

            bindContext(app, TENANT_DEFAULT.toString(), USER_RES_A.toString(), "res-a", "ROLE_researcher_analyst", null, null);
            assertThatThrownBy(() -> executeSql(app,
                    "UPDATE recording_sessions SET tenant_id = '%s' WHERE session_id = '%s'".formatted(TENANT_B, SESS_A2_UNASSIGNED)))
                    .isInstanceOf(SQLException.class)
                    .satisfies(ex -> assertThat(((SQLException) ex).getSQLState()).isEqualTo("42501"));
            app.rollback();

            bindContext(app, TENANT_DEFAULT.toString(), USER_RES_A.toString(), "res-a", "ROLE_researcher_analyst", null, null);
            assertThatThrownBy(() -> executeSql(app,
                    "UPDATE recording_sessions SET patient_id = '%s' WHERE session_id = '%s'".formatted(PAT_B, SESS_A2_UNASSIGNED)))
                    .isInstanceOf(SQLException.class)
                    .satisfies(ex -> assertThat(((SQLException) ex).getSQLState()).isEqualTo("42501"));
            app.rollback();

            bindContext(app, TENANT_DEFAULT.toString(), USER_RES_A.toString(), "res-a", "ROLE_researcher_analyst", null, null);
            assertThatThrownBy(() -> executeSql(app,
                    "UPDATE recording_sessions SET duration_seconds = 999.0 WHERE session_id = '%s'".formatted(SESS_A1_ASSIGNED)))
                    .isInstanceOf(SQLException.class)
                    .satisfies(ex -> assertThat(((SQLException) ex).getSQLState()).isEqualTo("23514"));
            app.rollback();

            bindContext(app, TENANT_DEFAULT.toString(), USER_ADMIN.toString(), "admin-1", "ROLE_system_admin", null, null);
            assertThatThrownBy(() -> executeSql(app,
                    "UPDATE prediction_runs SET job_status = 'FAILED' WHERE run_id = '%s'".formatted(RUN_A2_COMPLETED)))
                    .isInstanceOf(SQLException.class)
                    .satisfies(ex -> assertThat(((SQLException) ex).getSQLState()).isEqualTo("23514"));
            app.rollback();
        }
    }

    @Test
    void at12At13At16ReviewerPatientAndSecurityDefinerContractWithoutRecursion() throws Exception {
        try (Connection app = openAppConnection()) {
            app.setAutoCommit(false);

            // AT-12 & AT-16: Acyclic clinician_reviewer evaluation, session_owner_user_map & mapping denial
            bindContext(app, TENANT_DEFAULT.toString(), USER_REV_A.toString(), "rev-a", "ROLE_clinician_reviewer", null, null);
            // Zero 42P17 recursion; sees ONLY assigned SESS_A1_ASSIGNED and its linked patient PAT_A_LEGACY
            assertThat(querySingleInt(app, "SELECT count(*) FROM recording_sessions")).isEqualTo(1);
            assertThat(querySingleUuid(app, "SELECT session_id FROM recording_sessions")).isEqualTo(SESS_A1_ASSIGNED);
            assertThat(querySingleInt(app, "SELECT count(*) FROM patients")).isEqualTo(1);
            assertThat(querySingleUuid(app, "SELECT patient_id FROM patients")).isEqualTo(PAT_A_LEGACY);
            assertThat(querySingleInt(app, "SELECT count(*) FROM session_reviewer_assignments")).isEqualTo(1);
            assertThat(querySingleInt(app, "SELECT count(*) FROM predicted_event_intervals")).isEqualTo(1);
            // Denied on session_owner_user_map and direct mapping tables
            assertThat(querySingleInt(app, "SELECT count(*) FROM session_owner_user_map")).isZero();
            assertThat(querySingleInt(app, "SELECT count(*) FROM session_tenant_map")).isZero();
            assertThat(querySingleInt(app, "SELECT count(*) FROM tenant_patient_links")).isZero();
            try (Statement st = app.createStatement()) {
                assertThat(st.executeUpdate("UPDATE recording_sessions SET lifecycle_status = 'READY' WHERE session_id = '%s'".formatted(SESS_A1_ASSIGNED))).isZero();
            }
            app.rollback();

            // AT-13 & AT-16: Patient denied base clinical/model/mapping tables; sees ONLY own ACTIVE link in active tid()
            bindContext(app, TENANT_DEFAULT.toString(), USER_PAT_A.toString(), "pat-a", "ROLE_patient", null, null);
            for (String deniedTable : List.of(
                    "patients", "recording_sessions", "stream_assets", "signal_quality_assessments",
                    "prediction_runs", "predicted_event_intervals", "session_reviewer_assignments",
                    "session_owner_user_map", "model_versions", "session_tenant_map", "tenant_patient_links"
            )) {
                assertThat(querySingleInt(app, "SELECT count(*) FROM public." + deniedTable))
                        .as("ROLE_patient sees 0 rows on %s", deniedTable)
                        .isZero();
            }
            assertThat(querySingleInt(app, "SELECT count(*) FROM patient_user_links")).isEqualTo(1);
            assertThat(querySingleUuid(app, "SELECT patient_id FROM patient_user_links")).isEqualTo(PAT_A_NEW);
            app.rollback();

            // Bound to Tenant B -> patient sees 0 rows on patient_user_links too
            bindContext(app, TENANT_B.toString(), USER_PAT_A.toString(), "pat-a", "ROLE_patient", null, null);
            assertThat(querySingleInt(app, "SELECT count(*) FROM patient_user_links")).isZero();
            app.rollback();

            // AT-16: Direct SECURITY DEFINER boolean helper contract + SET ROLE somnisense_migrator denial
            bindContext(app, TENANT_DEFAULT.toString(), USER_REV_A.toString(), "rev-a", "ROLE_clinician_reviewer", null, null);
            assertThat(querySingleBoolean(app, "SELECT public.internal_session_in_active_tenant('%s')".formatted(SESS_A1_ASSIGNED))).isTrue();
            assertThat(querySingleBoolean(app, "SELECT public.internal_session_in_active_tenant('%s')".formatted(SESS_B1))).isFalse();
            assertThat(querySingleBoolean(app, "SELECT public.internal_session_in_active_tenant(NULL)")).isFalse();
            assertThat(querySingleBoolean(app, "SELECT public.internal_patient_in_active_tenant('%s')".formatted(PAT_A_LEGACY))).isTrue();
            assertThat(querySingleBoolean(app, "SELECT public.internal_patient_in_active_tenant('%s')".formatted(PAT_B))).isFalse();
            assertThat(querySingleBoolean(app, "SELECT public.internal_patient_in_active_tenant(NULL)")).isFalse();
            assertThatThrownBy(() -> executeSql(app, "SET ROLE somnisense_migrator"))
                    .isInstanceOf(SQLException.class)
                    .satisfies(ex -> assertThat(((SQLException) ex).getSQLState()).isEqualTo("42501"));
            app.rollback();
        }
    }

    @Test
    void at8At14AuthResolverAndTenantBoundSystemRecoveryWithoutRecursion() throws Exception {
        try (Connection app = openAppConnection()) {
            app.setAutoCommit(false);

            // AT-14(a) & AT-8/W2/W3: Non-admin sees 0 on audit_logs & other tenant_memberships
            bindContext(app, TENANT_DEFAULT.toString(), USER_RES_A.toString(), "res-a", "ROLE_researcher_analyst", null, null);
            assertThat(querySingleInt(app, "SELECT count(*) FROM audit_logs")).isZero();
            assertThat(querySingleInt(app, "SELECT count(*) FROM tenant_memberships")).isEqualTo(1);
            assertThat(querySingleUuid(app, "SELECT user_id FROM tenant_memberships")).isEqualTo(USER_RES_A);
            app.rollback();

            // ROLE_auth_resolver: SELECT own identity, INSERT PENDING_ACTIVATION, ZERO UPDATE users, ZERO INSERT platform_roles
            bindContext(app, null, null, "auth_resolver", "ROLE_auth_resolver", "https://idp.test/realms/r", "new-oidc-sub");
            executeSql(app, """
                INSERT INTO users (oidc_issuer, oidc_subject, display_name, account_status)
                VALUES ('https://idp.test/realms/r', 'new-oidc-sub', 'Pending OIDC', 'PENDING_ACTIVATION')
                """);
            assertThat(querySingleInt(app, "SELECT count(*) FROM users")).isEqualTo(1);
            try (Statement st = app.createStatement()) {
                assertThat(st.executeUpdate("UPDATE users SET account_status = 'ACTIVE' WHERE oidc_subject = 'new-oidc-sub'")).isZero();
            }
            assertThatThrownBy(() -> executeSql(app, """
                    INSERT INTO platform_roles (user_id, role_name)
                    SELECT user_id, 'system_admin' FROM users WHERE oidc_subject = 'new-oidc-sub'
                    """))
                    .isInstanceOf(SQLException.class)
                    .satisfies(ex -> assertThat(((SQLException) ex).getSQLState()).isEqualTo("42501"));
            app.rollback();

            // AT-14(b): ROLE_system_recovery scoped strictly by tid() + non-terminal only -> FAILED (ORPHANED_BY_RESTART); denied on predicted_event_intervals
            bindContext(app, TENANT_DEFAULT.toString(), null, "system_recovery", "ROLE_system_recovery", null, null);
            assertThat(querySingleInt(app, "SELECT count(*) FROM predicted_event_intervals")).isZero();
            assertThat(querySingleInt(app, "SELECT count(*) FROM prediction_runs")).isEqualTo(1);
            assertThat(querySingleUuid(app, "SELECT run_id FROM prediction_runs")).isEqualTo(RUN_A1_QUEUED);

            // Disallowed transitions (COMPLETED or arbitrary FAILED error_code) must fail closed (42501)
            assertThatThrownBy(() -> executeSql(app,
                    "UPDATE prediction_runs SET job_status = 'COMPLETED' WHERE run_id = '%s'".formatted(RUN_A1_QUEUED)))
                    .isInstanceOf(SQLException.class)
                    .satisfies(ex -> assertThat(((SQLException) ex).getSQLState()).isEqualTo("42501"));
            app.rollback();

            bindContext(app, TENANT_DEFAULT.toString(), null, "system_recovery", "ROLE_system_recovery", null, null);
            assertThatThrownBy(() -> executeSql(app,
                    "UPDATE prediction_runs SET job_status = 'FAILED', error_code = 'ARBITRARY_ERROR' WHERE run_id = '%s'".formatted(RUN_A1_QUEUED)))
                    .isInstanceOf(SQLException.class)
                    .satisfies(ex -> assertThat(((SQLException) ex).getSQLState()).isEqualTo("42501"));
            app.rollback();

            // Valid orphan recovery transition -> FAILED + ORPHANED_BY_RESTART succeeds; terminal COMPLETED / Tenant B runs remain untouched
            bindContext(app, TENANT_DEFAULT.toString(), null, "system_recovery", "ROLE_system_recovery", null, null);
            executeSql(app,
                    "UPDATE prediction_runs SET job_status = 'FAILED', error_code = 'ORPHANED_BY_RESTART' WHERE run_id = '%s'".formatted(RUN_A1_QUEUED));
            try (Statement st = app.createStatement()) {
                assertThat(st.executeUpdate(
                        "UPDATE prediction_runs SET job_status = 'FAILED', error_code = 'ORPHANED_BY_RESTART' WHERE run_id = '%s'".formatted(RUN_A2_COMPLETED)))
                        .isZero();
                assertThat(st.executeUpdate(
                        "UPDATE prediction_runs SET job_status = 'FAILED', error_code = 'ORPHANED_BY_RESTART' WHERE run_id = '%s'".formatted(RUN_B1_INFERRING)))
                        .isZero();
            }
            app.rollback();
        }
    }

    @Test
    void at11At15At17At18At19At20MappingContinuityBffIsolationAndWorkerOwnershipGuards() throws Exception {
        try (Connection app = openAppConnection()) {
            app.setAutoCommit(false);

            // AT-15: somnisense_app direct INSERT on session_tenant_map / tenant_patient_links denied (42501)
            bindContext(app, TENANT_B.toString(), USER_RES_B.toString(), "res-b", "ROLE_researcher_analyst", null, null);
            assertThatThrownBy(() -> executeSql(app,
                    "INSERT INTO session_tenant_map (session_id, tenant_id) VALUES ('%s', '%s')".formatted(SESS_A1_ASSIGNED, TENANT_B)))
                    .isInstanceOf(SQLException.class)
                    .satisfies(ex -> assertThat(((SQLException) ex).getSQLState()).isEqualTo("42501"));
            app.rollback();

            bindContext(app, TENANT_B.toString(), USER_RES_B.toString(), "res-b", "ROLE_researcher_analyst", null, null);
            assertThatThrownBy(() -> executeSql(app,
                    "INSERT INTO tenant_patient_links (tenant_id, patient_id) VALUES ('%s', '%s')".formatted(TENANT_B, PAT_A_LEGACY)))
                    .isInstanceOf(SQLException.class)
                    .satisfies(ex -> assertThat(((SQLException) ex).getSQLState()).isEqualTo("42501"));
            app.rollback();

            // AT-18: Researcher cannot forge owner_subject on INSERT or reassign owner_subject on UPDATE
            bindContext(app, TENANT_DEFAULT.toString(), USER_RES_A.toString(), "res-a", "ROLE_researcher_analyst", null, null);
            assertThatThrownBy(() -> executeSql(app, """
                    INSERT INTO recording_sessions (patient_id, owner_subject, lifecycle_status, sync_contract, duration_seconds, tenant_id)
                    VALUES ('%s', 'forged-other', 'CREATED', 'CONTRACT_A_RETROSPECTIVE', 20.0, '%s')
                    """.formatted(PAT_A_NEW, TENANT_DEFAULT)))
                    .isInstanceOf(SQLException.class)
                    .satisfies(ex -> assertThat(((SQLException) ex).getSQLState()).isEqualTo("42501"));
            app.rollback();

            bindContext(app, TENANT_DEFAULT.toString(), USER_RES_A.toString(), "res-a", "ROLE_researcher_analyst", null, null);
            assertThatThrownBy(() -> executeSql(app,
                    "UPDATE recording_sessions SET owner_subject = 'res-b' WHERE session_id = '%s'".formatted(SESS_A2_UNASSIGNED)))
                    .isInstanceOf(SQLException.class)
                    .satisfies(ex -> assertThat(((SQLException) ex).getSQLState()).isEqualTo("42501"));
            app.rollback();

            // AT-19: New-record continuity via AFTER INSERT triggers -> downstream assignments, recovery, patient_user_links
            bindContext(app, TENANT_DEFAULT.toString(), USER_RES_A.toString(), "res-a", "ROLE_researcher_analyst", null, null);
            UUID newPat = querySingleUuid(app, """
                    INSERT INTO patients (patient_pseudonym, cohort_origin, tenant_id)
                    VALUES ('ADV_APSAA_0004', 'APSAA_V2', '%s')
                    RETURNING patient_id
                    """.formatted(TENANT_DEFAULT));
            UUID newSess = querySingleUuid(app, """
                    INSERT INTO recording_sessions (patient_id, owner_subject, lifecycle_status, sync_contract, duration_seconds, tenant_id)
                    VALUES ('%s', 'res-a', 'CREATED', 'CONTRACT_A_RETROSPECTIVE', 25.0, '%s')
                    RETURNING session_id
                    """.formatted(newPat, TENANT_DEFAULT));
            assertThat(querySingleInt(app, "SELECT count(*) FROM tenant_patient_links WHERE patient_id = '%s'".formatted(newPat))).isEqualTo(1);
            assertThat(querySingleInt(app, "SELECT count(*) FROM session_tenant_map WHERE session_id = '%s'".formatted(newSess))).isEqualTo(1);
            executeSql(app, "INSERT INTO session_reviewer_assignments (session_id, reviewer_subject) VALUES ('%s', 'rev-a')".formatted(newSess));
            executeSql(app, "INSERT INTO session_owner_user_map (session_id, owner_user_id) VALUES ('%s', '%s')".formatted(newSess, USER_RES_A));
            app.commit();

            // Verify reviewer sees the newly assigned newSess & newPat with zero 42P17 recursion
            bindContext(app, TENANT_DEFAULT.toString(), USER_REV_A.toString(), "rev-a", "ROLE_clinician_reviewer", null, null);
            assertThat(querySingleInt(app, "SELECT count(*) FROM recording_sessions WHERE session_id = '%s'".formatted(newSess))).isEqualTo(1);
            assertThat(querySingleInt(app, "SELECT count(*) FROM patients WHERE patient_id = '%s'".formatted(newPat))).isEqualTo(1);
            app.rollback();

            // Verify admin links newPat -> USER_PAT_A and patient sees ACTIVE link via pat_in_tid()
            bindContext(app, TENANT_DEFAULT.toString(), USER_ADMIN.toString(), "admin-1", "ROLE_system_admin", null, null);
            executeSql(app, "INSERT INTO patient_user_links (patient_id, user_id, link_status) VALUES ('%s', '%s', 'ACTIVE')".formatted(newPat, USER_PAT_A));
            app.commit();

            bindContext(app, TENANT_DEFAULT.toString(), USER_PAT_A.toString(), "pat-a", "ROLE_patient", null, null);
            assertThat(querySingleInt(app, "SELECT count(*) FROM patient_user_links WHERE patient_id = '%s'".formatted(newPat))).isEqualTo(1);
            app.rollback();

            // AT-11 & AT-20: Worker minimal scope + owner_subject column guard
            bindContext(app, TENANT_DEFAULT.toString(), null, "system_worker", "ROLE_system_worker", null, null);
            assertThat(querySingleInt(app, "SELECT count(*) FROM predicted_event_intervals")).isZero();
            assertThat(querySingleInt(app, "SELECT count(*) FROM patients")).isZero();
            assertThat(querySingleInt(app, "SELECT count(*) FROM stream_assets")).isZero();
            assertThat(querySingleInt(app, "SELECT count(*) FROM signal_quality_assessments")).isZero();
            assertThat(querySingleInt(app, "SELECT count(*) FROM model_versions")).isZero();
            executeSql(app, """
                INSERT INTO predicted_event_intervals (run_id, onset_rel_s, offset_rel_s, peak_prob, mean_prob, used_audio_branch)
                VALUES ('%s', 1.0, 5.0, 0.80, 0.75, false)
                """.formatted(RUN_A1_QUEUED));
            executeSql(app, "UPDATE recording_sessions SET lifecycle_status = 'READY' WHERE session_id = '%s'".formatted(SESS_A2_UNASSIGNED));
            assertThatThrownBy(() -> executeSql(app,
                    "UPDATE recording_sessions SET owner_subject = 'res-b' WHERE session_id = '%s'".formatted(SESS_A2_UNASSIGNED)))
                    .isInstanceOf(SQLException.class)
                    .satisfies(ex -> assertThat(((SQLException) ex).getSQLState()).isEqualTo("42501"));
            app.rollback();

            bindContext(app, TENANT_DEFAULT.toString(), null, "system_worker", "ROLE_system_worker", null, null);
            assertThatThrownBy(() -> executeSql(app,
                    "UPDATE recording_sessions SET patient_id = '%s' WHERE session_id = '%s'".formatted(PAT_A_LEGACY, SESS_A2_UNASSIGNED)))
                    .isInstanceOf(SQLException.class)
                    .satisfies(ex -> assertThat(((SQLException) ex).getSQLState()).isEqualTo("42501"));
            app.rollback();

            // AT-17: system_admin has ZERO BFF SELECT/DELETE access; ROLE_bff_session_store has full BFF CRUD
            bindContext(app, TENANT_DEFAULT.toString(), USER_ADMIN.toString(), "admin-1", "ROLE_system_admin", null, null);
            assertThat(querySingleInt(app, "SELECT count(*) FROM spring_session")).isZero();
            assertThat(querySingleInt(app, "SELECT count(*) FROM spring_session_attributes")).isZero();
            assertThat(querySingleInt(app, "SELECT count(*) FROM oauth2_authorized_client")).isZero();
            assertThat(querySingleInt(app, "SELECT count(*) FROM oidc_provider_sessions")).isZero();
            try (Statement st = app.createStatement()) {
                assertThat(st.executeUpdate("DELETE FROM spring_session")).isZero();
                assertThat(st.executeUpdate("DELETE FROM oauth2_authorized_client")).isZero();
                assertThat(st.executeUpdate("DELETE FROM oidc_provider_sessions")).isZero();
            }
            app.rollback();

            bindContext(app, null, null, "bff_session_store", "ROLE_bff_session_store", null, null);
            assertThat(querySingleInt(app, "SELECT count(*) FROM spring_session")).isEqualTo(1);
            assertThat(querySingleInt(app, "SELECT count(*) FROM oauth2_authorized_client")).isEqualTo(1);
            assertThat(querySingleInt(app, "SELECT count(*) FROM oidc_provider_sessions")).isEqualTo(1);
            app.rollback();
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

    private static int querySingleInt(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getInt(1);
        }
    }

    private static boolean querySingleBoolean(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getBoolean(1);
        }
    }

    private static String querySingleString(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getString(1);
        }
    }

    private static UUID querySingleUuid(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getObject(1, UUID.class);
        }
    }
}
