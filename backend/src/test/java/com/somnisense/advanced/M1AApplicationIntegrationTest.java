package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class M1AApplicationIntegrationTest {

    @TempDir
    static Path tempStorageRoot;

    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("somnisense_advanced")
            .withUsername("somnisense_pg_admin")
            .withPassword("test_admin_pwd_123");

    @BeforeAll
    static void startPostgresWithSplitRoles() throws Exception {
        postgres.start();
        try (Connection conn = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement st = conn.createStatement()) {
            st.execute("CREATE ROLE somnisense_migrator WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'test_mig_pwd'");
            st.execute("CREATE ROLE somnisense_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'test_app_pwd'");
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
        reg.add("spring.datasource.password", () -> "test_app_pwd");
        reg.add("spring.flyway.user", () -> "somnisense_migrator");
        reg.add("spring.flyway.password", () -> "test_mig_pwd");
        reg.add("somnisense.storage.root", () -> tempStorageRoot.toAbsolutePath().toString());
        reg.add("somnisense.security.local-jwt-secret", () -> "integration-test-only-hmac-key-0123456789abcdef");
    }

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ObjectMapper objectMapper;

    private String mintToken(String subject, String role) throws Exception {
        String body = """
                {"subject":"%s","roles":["%s"]}
                """.formatted(subject, role);
        MvcResult res = mockMvc.perform(post("/dev-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("accessToken").asText();
    }

    private static byte[] buildValidPcm16Wav(int sampleRateHz, int durationSeconds) throws Exception {
        int channels = 1;
        int bitsPerSample = 16;
        int nSamples = sampleRateHz * durationSeconds;
        int dataBytes = nSamples * channels * (bitsPerSample / 8);
        int byteRate = sampleRateHz * channels * (bitsPerSample / 8);
        int blockAlign = channels * (bitsPerSample / 8);
        ByteArrayOutputStream baos = new ByteArrayOutputStream(44 + dataBytes);
        ByteBuffer hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        hdr.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        hdr.putInt(36 + dataBytes);
        hdr.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        hdr.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        hdr.putInt(16);
        hdr.putShort((short) 1);
        hdr.putShort((short) channels);
        hdr.putInt(sampleRateHz);
        hdr.putInt(byteRate);
        hdr.putShort((short) blockAlign);
        hdr.putShort((short) bitsPerSample);
        hdr.put("data".getBytes(StandardCharsets.US_ASCII));
        hdr.putInt(dataBytes);
        baos.write(hdr.array());
        byte[] pcm = new byte[dataBytes];
        for (int i = 0; i < nSamples; i++) {
            short s = (short) (2000 * Math.sin(2.0 * Math.PI * 180.0 * i / sampleRateHz));
            pcm[2 * i] = (byte) (s & 0xFF);
            pcm[2 * i + 1] = (byte) ((s >>> 8) & 0xFF);
        }
        baos.write(pcm);
        return baos.toByteArray();
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    @Test
    void healthAndOpenApiAreUpAndModelsSeeded() throws Exception {
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));

        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.openapi").exists());

        String researcherJwt = mintToken("researcher_a", "researcher_analyst");
        mockMvc.perform(get("/api/v1/models").header("Authorization", "Bearer " + researcherJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.modelTag == 'P6B_Hardened6B_DualPath_PlattCal_PENDING')].activeForResearch", org.hamcrest.Matchers.contains(false)))
                .andExpect(jsonPath("$[0].manifestUri").doesNotExist());
    }

    @Test
    void databaseAppRolePrivilegesAndAuditImmutabilityEnforced() throws Exception {
        // Trigger an audited write first
        mintToken("researcher_priv", "researcher_analyst");
        String jwt = mintToken("researcher_priv", "researcher_analyst");
        mockMvc.perform(get("/api/v1/models").header("Authorization", "Bearer " + jwt))
                .andExpect(status().isOk());

        try (Connection appConn = DriverManager.getConnection(
                postgres.getJdbcUrl(), "somnisense_app", "test_app_pwd");
             Statement st = appConn.createStatement()) {
            // App role must NOT create tables
            try {
                st.execute("CREATE TABLE unauthorized_ddl_test (id INT)");
                throw new AssertionError("somnisense_app should not have CREATE privilege");
            } catch (SQLException expected) {
                assertThat(expected.getMessage()).containsIgnoringCase("permission denied");
            }

            // App role must NOT update, delete, or truncate audit_logs, nor DELETE operational/registry tables (V4)
            for (String stmt : new String[]{
                    "UPDATE audit_logs SET outcome = 'ERROR'",
                    "DELETE FROM audit_logs",
                    "TRUNCATE audit_logs"
            }) {
                try {
                    st.execute(stmt);
                    throw new AssertionError("audit_logs mutation succeeded unexpectedly: " + stmt);
                } catch (SQLException expected) {
                    assertThat(expected.getMessage()).containsAnyOf("permission denied", "strictly append-only");
                }
            }
            for (String stmt : new String[]{
                    "DELETE FROM patients WHERE false",
                    "DELETE FROM recording_sessions WHERE false",
                    "DELETE FROM stream_assets WHERE false",
                    "DELETE FROM model_versions WHERE false",
                    "DELETE FROM prediction_runs WHERE false"
            }) {
                try {
                    st.execute(stmt);
                    throw new AssertionError("V4 DELETE revocation missing: " + stmt);
                } catch (SQLException expected) {
                    assertThat(expected.getMessage()).containsIgnoringCase("permission denied");
                }
            }

            // Without RLS context, somnisense_app direct writes fail closed with SQLSTATE 42501 (V12 FORCE RLS)
            try {
                st.execute("INSERT INTO patients (tenant_id, patient_pseudonym, cohort_origin) VALUES ('00000000-0000-4000-8000-000000000001'::uuid, 'ADV_SIM_9998', 'SYNTHETIC_SIM')");
                throw new AssertionError("V12 FORCE RLS failed to reject un-contexted write");
            } catch (SQLException expected) {
                assertThat(expected.getSQLState()).isEqualTo("42501");
            }

            // V1/V3 PostgreSQL CHECK constraints reject bad cohort/pseudonym, sync_slope <= 0, purged_at < ingested_at, bad storage_uri, and offset <= onset
            // under active V12 tenant/actor RLS context (rolled back cleanly after verification).
            appConn.setAutoCommit(false);
            try (var ctxPs = appConn.prepareStatement(
                    "SELECT set_config('somnisense.tenant_id', '00000000-0000-4000-8000-000000000001', true), "
                            + "set_config('somnisense.actor_roles', 'ROLE_researcher_analyst', true), "
                            + "set_config('somnisense.actor_subject', 'owner', true)")) {
                ctxPs.execute();
            }
            UUID checkPatientId;
            try (var rs = st.executeQuery(
                    "INSERT INTO patients (tenant_id, patient_pseudonym, cohort_origin) "
                            + "VALUES ('00000000-0000-4000-8000-000000000001'::uuid, 'ADV_SIM_9997', 'SYNTHETIC_SIM') RETURNING patient_id")) {
                rs.next();
                checkPatientId = rs.getObject(1, UUID.class);
            }
            UUID checkSessionId;
            try (var rs = st.executeQuery(
                    "INSERT INTO recording_sessions (tenant_id, patient_id, owner_subject, lifecycle_status, sync_contract, duration_seconds) "
                            + "VALUES ('00000000-0000-4000-8000-000000000001'::uuid, '" + checkPatientId + "'::uuid, 'owner', 'CREATED', 'CONTRACT_A_RETROSPECTIVE', 10.0) RETURNING session_id")) {
                rs.next();
                checkSessionId = rs.getObject(1, UUID.class);
            }
            UUID checkRunId;
            UUID checkModelId;
            try (var rs = st.executeQuery("SELECT model_version_id FROM model_versions LIMIT 1")) {
                rs.next();
                checkModelId = rs.getObject(1, UUID.class);
            }
            UUID leaseTok = UUID.randomUUID();
            try (var rs = st.executeQuery(
                    "INSERT INTO prediction_runs (session_id, model_version_id, job_status, calibration_status, sync_contract_used, operating_regime, qc_rule_profile, apply_quality_safety_rules, hysteresis_config) "
                            + "VALUES ('" + checkSessionId + "'::uuid, '" + checkModelId + "'::uuid, 'QUEUED', 'CALIBRATED_TRAIN_ONLY', 'CONTRACT_A_RETROSPECTIVE', 'MAXF1', 'R6_Composite_Hardened6B', true, '{}'::jsonb) RETURNING run_id")) {
                rs.next();
                checkRunId = rs.getObject(1, UUID.class);
            }
            for (String badSql : new String[]{
                    "INSERT INTO patients (tenant_id, patient_pseudonym, cohort_origin) VALUES ('00000000-0000-4000-8000-000000000001'::uuid, 'ADV_APSAA_9999', 'SYNTHETIC_SIM')",
                    "INSERT INTO recording_sessions (tenant_id, patient_id, owner_subject, lifecycle_status, sync_contract, sync_slope, duration_seconds) " +
                            "VALUES ('00000000-0000-4000-8000-000000000001'::uuid, '" + checkPatientId + "'::uuid, 'owner', 'CREATED', 'CONTRACT_A_RETROSPECTIVE', 0.0, 10.0)",
                    "INSERT INTO recording_sessions (tenant_id, patient_id, owner_subject, lifecycle_status, sync_contract, duration_seconds, ingested_at, purged_at) " +
                            "VALUES ('00000000-0000-4000-8000-000000000001'::uuid, '" + checkPatientId + "'::uuid, 'owner', 'ARCHIVED', 'CONTRACT_A_RETROSPECTIVE', 10.0, '2026-01-02T00:00:00Z', '2026-01-01T00:00:00Z')",
                    "INSERT INTO stream_assets (session_id, stream_kind, storage_uri, sha256_hex, byte_size, sample_rate_hz) " +
                            "VALUES ('" + checkSessionId + "'::uuid, 'RAW_AUDIO_WAV', '/abs/escape.wav', repeat('a', 64), 10, 4000)"
            }) {
                var sp = appConn.setSavepoint();
                try {
                    st.execute(badSql);
                    throw new AssertionError("CHECK constraint failed to reject invalid row: " + badSql);
                } catch (SQLException expected) {
                    appConn.rollback(sp);
                    assertThat(expected.getSQLState()).isIn("23514", "23503");
                }
            }
            // Transition run into active worker claim so V12 RLS + V13 fencing permit testing CHECK constraint offset_rel_s > onset_rel_s
            try (var cPs = appConn.prepareStatement(
                    "SELECT set_config('somnisense.actor_roles', 'ROLE_system_worker', true), "
                            + "set_config('somnisense.worker_lease_token', ?, true), "
                            + "set_config('somnisense.fencing_generation', '1', true)")) {
                cPs.setString(1, leaseTok.toString());
                cPs.execute();
            }
            try (var uPs = appConn.prepareStatement(
                    "UPDATE prediction_runs SET worker_id = 'm1a-worker', worker_lease_token = ?, "
                            + "claimed_at = clock_timestamp(), lease_expires_at = clock_timestamp() + interval '5 minutes', "
                            + "heartbeat_at = clock_timestamp(), attempt_count = 1, fencing_generation = 1, job_status = 'INFERRING' "
                            + "WHERE run_id = ?")) {
                uPs.setObject(1, leaseTok);
                uPs.setObject(2, checkRunId);
                uPs.executeUpdate();
            }
            var spInt = appConn.setSavepoint();
            try {
                st.execute("INSERT INTO predicted_event_intervals (run_id, onset_rel_s, offset_rel_s, peak_prob, mean_prob, used_audio_branch) "
                        + "VALUES ('" + checkRunId + "'::uuid, 20.0, 10.0, 0.8, 0.7, true)");
                throw new AssertionError("CHECK constraint failed to reject offset <= onset");
            } catch (SQLException expected) {
                appConn.rollback(spInt);
                assertThat(expected.getSQLState()).isEqualTo("23514");
            }
            appConn.rollback();
        }
    }

    @Test
    void unauthenticatedAndCrossUserBolaAndRoleChecksEnforced() throws Exception {
        // Unauthenticated -> 401 + DENY logged
        mockMvc.perform(get("/api/v1/sessions")).andExpect(status().isUnauthorized());

        String researcherA = mintToken("researcher_a", "researcher_analyst");
        String researcherB = mintToken("researcher_b", "researcher_analyst");
        String reviewer = mintToken("reviewer_1", "clinician_reviewer");
        String admin = mintToken("sec_admin", "system_admin");

        // Clinician reviewer cannot create sessions
        mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + reviewer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientPseudonym":"ADV_SIM_0001","cohortOrigin":"SYNTHETIC_SIM","syncContract":"CONTRACT_A_RETROSPECTIVE","durationSeconds":60.0}
                                """))
                .andExpect(status().isForbidden());

        // Mismatched synthetic/real cohort vs pseudonym rejected 400
        mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + researcherA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientPseudonym":"ADV_APSAA_0001","cohortOrigin":"SYNTHETIC_SIM","syncContract":"CONTRACT_A_RETROSPECTIVE","durationSeconds":60.0}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("COHORT_PSEUDONYM_MISMATCH"));

        // Researcher A creates valid session
        MvcResult created = mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + researcherA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientPseudonym":"ADV_SIM_0002","cohortOrigin":"SYNTHETIC_SIM","syncContract":"CONTRACT_A_RETROSPECTIVE","syncSlope":1.0,"syncInterceptS":0.0,"durationSeconds":120.0}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.researchDisclaimer").value("NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY"))
                .andReturn();
        String sessionId = objectMapper.readTree(created.getResponse().getContentAsString()).get("sessionId").asText();

        // Cross-researcher B & unassigned reviewer get 403
        mockMvc.perform(get("/api/v1/sessions/" + sessionId).header("Authorization", "Bearer " + researcherB))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/sessions/" + sessionId).header("Authorization", "Bearer " + reviewer))
                .andExpect(status().isForbidden());

        // Researcher A assigns reviewer -> reviewer gets read-only access
        mockMvc.perform(put("/api/v1/sessions/" + sessionId + "/assignments")
                        .header("Authorization", "Bearer " + researcherA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reviewerSubject":"reviewer_1"}
                                """))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/sessions/" + sessionId).header("Authorization", "Bearer " + reviewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessionId").value(sessionId));

        // Reviewer still cannot upload or revoke
        MockMultipartFile wavPart = new MockMultipartFile("file", "a.wav", "audio/wav", buildValidPcm16Wav(4000, 1));
        mockMvc.perform(multipart("/api/v1/sessions/" + sessionId + "/streams/RAW_AUDIO_WAV")
                        .file(wavPart)
                        .with(req -> { req.setMethod("PUT"); return req; })
                        .header("Authorization", "Bearer " + reviewer))
                .andExpect(status().isForbidden());

        // Revoke reviewer -> 403 again
        mockMvc.perform(delete("/api/v1/sessions/" + sessionId + "/assignments/reviewer_1")
                        .header("Authorization", "Bearer " + researcherA))
                .andExpect(status().isNoContent());
        mockMvc.perform(get("/api/v1/sessions/" + sessionId).header("Authorization", "Bearer " + reviewer))
                .andExpect(status().isForbidden());

        // Researcher cannot query audit logs; admin can and sees DENY events
        mockMvc.perform(get("/api/v1/audit-logs").header("Authorization", "Bearer " + researcherA))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/audit-logs?limit=50").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].auditId").exists())
                .andExpect(jsonPath("$[?(@.outcome == 'DENY')]").isNotEmpty());
    }

    @Test
    void streamIngestValidationIdempotencyConflictAndTamperDetection() throws Exception {
        String jwt = mintToken("researcher_stream", "researcher_analyst");
        MvcResult created = mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientPseudonym":"ADV_SIM_0009","cohortOrigin":"SYNTHETIC_SIM","syncContract":"CONTRACT_A_RETROSPECTIVE","syncSlope":1.0,"syncInterceptS":0.0,"durationSeconds":5.0}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String sessionId = objectMapper.readTree(created.getResponse().getContentAsString()).get("sessionId").asText();

        // Malformed WAV (truncated & non-RIFF) -> 400
        mockMvc.perform(multipart("/api/v1/sessions/" + sessionId + "/streams/RAW_AUDIO_WAV")
                        .file(new MockMultipartFile("file", "bad.wav", "audio/wav", "NOT_A_WAV_HEADER".getBytes(StandardCharsets.UTF_8)))
                        .with(req -> { req.setMethod("PUT"); return req; })
                        .header("Authorization", "Bearer " + jwt))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("INVALID_STREAM_FORMAT"));

        // Malformed CSV (header only, negative t_rel_s, non-monotonic t_rel_s, Infinity) -> 400
        for (String badCsv : new String[]{
                "t_rel_s,spo2\n",
                "t_rel_s,spo2\n-1.0,96.0\n",
                "t_rel_s,spo2\n5.0,96.0\n3.0,95.0\n",
                "t_rel_s,spo2\n0.0,Infinity\n"
        }) {
            mockMvc.perform(multipart("/api/v1/sessions/" + sessionId + "/streams/SPO2_1HZ_CSV")
                            .file(new MockMultipartFile("file", "bad.csv", "text/csv", badCsv.getBytes(StandardCharsets.UTF_8)))
                            .with(req -> { req.setMethod("PUT"); return req; })
                            .header("Authorization", "Bearer " + jwt))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.errorCode").value("INVALID_STREAM_FORMAT"));
        }

        // Inconsistent WAV blockAlign (corrupt fmt byte offset 32..33) -> 400
        byte[] corruptWav = buildValidPcm16Wav(4000, 1);
        corruptWav[32] = 0x05;
        corruptWav[33] = 0x00;
        mockMvc.perform(multipart("/api/v1/sessions/" + sessionId + "/streams/RAW_AUDIO_WAV")
                        .file(new MockMultipartFile("file", "badalign.wav", "audio/wav", corruptWav))
                        .with(req -> { req.setMethod("PUT"); return req; })
                        .header("Authorization", "Bearer " + jwt))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("INVALID_STREAM_FORMAT"));

        // Valid 4000 Hz PCM16 WAV -> 201 + exact SHA-256 + no storageKey/storageUri leaked
        byte[] validWav = buildValidPcm16Wav(4000, 2);
        String expectedSha = sha256(validWav);
        MockMultipartFile wavFile = new MockMultipartFile("file", "rec.wav", "audio/wav", validWav);
        mockMvc.perform(multipart("/api/v1/sessions/" + sessionId + "/streams/RAW_AUDIO_WAV")
                        .file(wavFile)
                        .with(req -> { req.setMethod("PUT"); return req; })
                        .header("Authorization", "Bearer " + jwt))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.sha256Hex").value(expectedSha))
                .andExpect(jsonPath("$.sampleRateHz").value(4000))
                .andExpect(jsonPath("$.idempotentReplay").value(false))
                .andExpect(jsonPath("$.checksumVerified").value(true))
                .andExpect(jsonPath("$.storageKey").doesNotExist())
                .andExpect(jsonPath("$.storageUri").doesNotExist());

        // Exact duplicate upload -> 200 idempotent replay
        mockMvc.perform(multipart("/api/v1/sessions/" + sessionId + "/streams/RAW_AUDIO_WAV")
                        .file(new MockMultipartFile("file", "rec.wav", "audio/wav", validWav))
                        .with(req -> { req.setMethod("PUT"); return req; })
                        .header("Authorization", "Bearer " + jwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sha256Hex").value(expectedSha))
                .andExpect(jsonPath("$.idempotentReplay").value(true));

        // Conflicting bytes for same streamKind -> 409 Conflict
        byte[] modifiedWav = buildValidPcm16Wav(4000, 3);
        mockMvc.perform(multipart("/api/v1/sessions/" + sessionId + "/streams/RAW_AUDIO_WAV")
                        .file(new MockMultipartFile("file", "rec2.wav", "audio/wav", modifiedWav))
                        .with(req -> { req.setMethod("PUT"); return req; })
                        .header("Authorization", "Bearer " + jwt))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("STREAM_CONFLICT_CHECKSUM_MISMATCH"));

        // Valid 1 Hz SpO2 CSV -> 201
        byte[] validCsv = "t_rel_s,spo2_pct\n0,97.5\n1,96.0\n2,NaN\n3,94.0\n".getBytes(StandardCharsets.UTF_8);
        mockMvc.perform(multipart("/api/v1/sessions/" + sessionId + "/streams/SPO2_1HZ_CSV")
                        .file(new MockMultipartFile("file", "spo2.csv", "text/csv", validCsv))
                        .with(req -> { req.setMethod("PUT"); return req; })
                        .header("Authorization", "Bearer " + jwt))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.sha256Hex").value(sha256(validCsv)))
                .andExpect(jsonPath("$.sampleRateHz").value(1));

        // Raw octet-stream HR CSV -> 201 and streaming JSON ANNOTATIONS_JSON (reject negative timestamp) -> 400 / 201
        byte[] validHr = "t_rel_s,hr_bpm\n0,71.2\n1,72.0\n".getBytes(StandardCharsets.UTF_8);
        mockMvc.perform(put("/api/v1/sessions/" + sessionId + "/streams/HR_1HZ_CSV")
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content(validHr)
                        .header("Authorization", "Bearer " + jwt))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.sha256Hex").value(sha256(validHr)));

        mockMvc.perform(put("/api/v1/sessions/" + sessionId + "/streams/ANNOTATIONS_JSON")
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content("{\"events\":[{\"onset_rel_s\":-2.0}]}".getBytes(StandardCharsets.UTF_8))
                        .header("Authorization", "Bearer " + jwt))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("INVALID_STREAM_FORMAT"));

        byte[] validAnnot = "{\"events\":[{\"onset_rel_s\":12.5,\"offset_rel_s\":28.0}]}".getBytes(StandardCharsets.UTF_8);
        mockMvc.perform(put("/api/v1/sessions/" + sessionId + "/streams/ANNOTATIONS_JSON")
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content(validAnnot)
                        .header("Authorization", "Bearer " + jwt))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.sha256Hex").value(sha256(validAnnot)));

        // Session now STREAM_VALIDATED with 4 streams
        mockMvc.perform(get("/api/v1/sessions/" + sessionId).header("Authorization", "Bearer " + jwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lifecycleStatus").value("STREAM_VALIDATED"))
                .andExpect(jsonPath("$.streams.length()").value(4));

        // Inference provider stub returns honest 501 (deferred M1-B, no fabricated predictions)
        mockMvc.perform(post("/api/v1/sessions/" + sessionId + "/runs").header("Authorization", "Bearer " + jwt))
                .andExpect(status().isNotImplemented())
                .andExpect(jsonPath("$.errorCode").value("INFERENCE_SERVICE_M1B_PENDING"));

        // Tamper 1 byte of stored WAV -> read endpoint fails closed with 500 STORAGE_CHECKSUM_MISMATCH
        Path storedWav = Files.walk(tempStorageRoot.resolve("sessions").resolve(sessionId))
                .filter(p -> p.getFileName().toString().endsWith("_RAW_AUDIO_WAV"))
                .findFirst()
                .orElseThrow();
        byte[] bytes = Files.readAllBytes(storedWav);
        bytes[bytes.length - 1] ^= 0x01;
        Files.write(storedWav, bytes);

        mockMvc.perform(get("/api/v1/sessions/" + sessionId + "/streams/RAW_AUDIO_WAV")
                        .header("Authorization", "Bearer " + jwt))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.errorCode").value("STORAGE_CHECKSUM_MISMATCH"));
    }
}
