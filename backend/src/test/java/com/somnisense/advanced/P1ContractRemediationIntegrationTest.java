package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.UserEntity;
import com.somnisense.advanced.security.DbContextHolder;
import com.somnisense.advanced.security.DbExecutionContext;
import com.somnisense.advanced.service.IdentityLifecycleService;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Phase 1 PostgreSQL 19 integration suite covering P1-B contract remediations C-01 through C-06.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class P1ContractRemediationIntegrationTest {

    private static final String BUNDLE_SHA = "8c4b01697e95153748f55a6fc8c93f3fb1b5f14b391fb24a76343fa11eda7358";
    private static final String CAL_SHA = "30c8c8a2d3e16862e33d9e3729097e08c47bf70242481c8e56aca9e29fa7fd34";
    private static final String INF_TOKEN = "p1-remediation-internal-token-8090";
    private static final ObjectMapper STATIC_MAPPER = new ObjectMapper();

    @TempDir
    static java.nio.file.Path tempStorageRoot;

    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("somnisense_advanced")
            .withUsername("somnisense_pg_admin")
            .withPassword("p1_test_admin_pwd");

    static HttpServer stubInferenceServer;
    static int stubPort;
    static final List<JsonNode> capturedInferPayloads = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void startPostgresAndStubInference() throws Exception {
        postgres.start();
        try (Connection conn = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement st = conn.createStatement()) {
            st.execute("CREATE ROLE somnisense_migrator WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'p1_test_mig_pwd'");
            st.execute("CREATE ROLE somnisense_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'p1_test_app_pwd'");
            st.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC");
            st.execute("REVOKE ALL ON DATABASE somnisense_advanced FROM PUBLIC");
            st.execute("ALTER DATABASE somnisense_advanced OWNER TO somnisense_migrator");
            st.execute("ALTER SCHEMA public OWNER TO somnisense_migrator");
            st.execute("GRANT CONNECT ON DATABASE somnisense_advanced TO somnisense_migrator, somnisense_app");
            st.execute("GRANT USAGE, CREATE ON SCHEMA public TO somnisense_migrator");
            st.execute("GRANT USAGE ON SCHEMA public TO somnisense_app");
        }

        stubInferenceServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubPort = stubInferenceServer.getAddress().getPort();
        stubInferenceServer.createContext("/internal/v1/readiness", ex -> {
            byte[] body = "{\"status\":\"UP\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        stubInferenceServer.createContext("/internal/v1/cuda-status", ex -> {
            byte[] body = "{\"busy\":false,\"active_slot\":null}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        stubInferenceServer.createContext("/internal/v1/quality-audit", ex -> {
            JsonNode req = STATIC_MAPPER.readTree(ex.getRequestBody().readAllBytes());
            String respJson = """
                    {
                      "session_id": "%s",
                      "qc_schema_version": "phase6b_qc_24_v1",
                      "qc_rule_profile": "%s",
                      "audio_present": true,
                      "spo2_present": true,
                      "sample_rate_hz_input": 4000,
                      "sample_rate_hz_canonical": 4000,
                      "n_seconds_audio": 10,
                      "n_seconds_spo2": 10,
                      "n_seconds_evaluated": 10,
                      "valid_audio_pct": 88.5,
                      "effective_audio_pct": 61.25,
                      "valid_spo2_pct": 95.0,
                      "clipped_masked_pct": 1.5,
                      "rule_masked_pct": 5.0,
                      "zero_pct": 0.0,
                      "silence_pct": 0.0,
                      "spectral_flatness_mean": 0.25,
                      "stream_quality_flag": "OK",
                      "sync_slope_used": %.6f,
                      "sync_intercept_s_used": %.6f,
                      "feature_quantiles": {},
                      "research_disclaimer": "NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY"
                    }
                    """.formatted(
                    req.get("session_id").asText(),
                    req.get("qc_rule_profile").asText(),
                    req.get("sync_slope").asDouble(),
                    req.get("sync_intercept_s").asDouble()
            );
            byte[] body = respJson.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        stubInferenceServer.createContext("/internal/v1/infer", ex -> {
            JsonNode req = STATIC_MAPPER.readTree(ex.getRequestBody().readAllBytes());
            capturedInferPayloads.add(req);
            String outKey = req.get("output_npz_uri").asText();
            java.nio.file.Path outFile = tempStorageRoot.resolve(outKey);
            java.nio.file.Files.createDirectories(outFile.getParent());
            byte[] npzBytes = ("P1_STUB_NPZ_" + req.get("run_id").asText()).getBytes(StandardCharsets.UTF_8);
            java.nio.file.Files.write(outFile, npzBytes);
            String hexStr;
            try {
                byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(npzBytes);
                StringBuilder hex = new StringBuilder();
                for (byte b : digest) {
                    hex.append(String.format("%02x", b));
                }
                hexStr = hex.toString();
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
            String respJson = """
                    {
                      "run_id": "%s",
                      "session_id": "%s",
                      "patient_pseudonym": "%s",
                      "cohort_origin": "%s",
                      "model_tag": "%s",
                      "bundle_id": "P6B_Hardened6B_DualPath_PlattCal_v1",
                      "bundle_sha256": "%s",
                      "calibrator_sha256": "%s",
                      "calibration_mode": "CALIBRATED_TRAIN_ONLY",
                      "aggregation_policy": "paired_4fold_calibrated_prob_mean",
                      "folds_executed": [0, 1, 2, 3],
                      "operating_regime": "MAXF1",
                      "qc_rule_profile": "R6_Composite_Hardened6B",
                      "apply_quality_safety_rules": true,
                      "sync_contract_used": "CONTRACT_A_RETROSPECTIVE",
                      "output_npz_uri": "%s",
                      "output_npz_sha256": "%s",
                      "n_seconds_total": 10,
                      "n_seconds_abstained": 0,
                      "abstained_full": false,
                      "abstain_pct": 0.0,
                      "valid_phys_pct": 95.0,
                      "valid_audio_pct": 88.5,
                      "effective_audio_pct": 61.25,
                      "rule_masked_pct": 5.0,
                      "hard_quality_masked_reasons": [],
                      "mean_gate_phys": 0.6,
                      "mean_gate_audio": 0.4,
                      "max_gate_audio_observed": 0.8,
                      "event_rate_per_valid_hour": 0.0,
                      "hysteresis_used": {
                        "smooth_s": 5,
                        "t_enter": 0.5,
                        "t_exit": 0.35,
                        "merge_gap_s": 5,
                        "min_dur_s": 10.0
                      },
                      "predicted_events": [],
                      "research_disclaimer": "NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY"
                    }
                    """.formatted(
                    req.get("run_id").asText(),
                    req.get("session_id").asText(),
                    req.get("patient_pseudonym").asText(),
                    req.get("cohort_origin").asText(),
                    req.get("model_tag").asText(),
                    BUNDLE_SHA,
                    CAL_SHA,
                    outKey,
                    hexStr
            );
            byte[] body = respJson.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        stubInferenceServer.start();
    }

    @AfterAll
    static void tearDown() {
        if (stubInferenceServer != null) {
            stubInferenceServer.stop(0);
        }
        postgres.stop();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry reg) {
        reg.add("spring.datasource.url", postgres::getJdbcUrl);
        reg.add("spring.flyway.enabled", () -> true);
        reg.add("spring.datasource.username", () -> "somnisense_app");
        reg.add("spring.datasource.password", () -> "p1_test_app_pwd");
        reg.add("spring.flyway.user", () -> "somnisense_migrator");
        reg.add("spring.flyway.password", () -> "p1_test_mig_pwd");
        reg.add("somnisense.storage.root", () -> tempStorageRoot.toAbsolutePath().toString());
        reg.add("somnisense.security.local-jwt-secret", () -> "p1-remediation-local-jwt-secret-0123456789abcd");
        reg.add("somnisense.inference.enabled", () -> "true");
        reg.add("somnisense.inference.base-url", () -> "http://127.0.0.1:" + stubPort);
        reg.add("somnisense.inference.internal-service-token", () -> INF_TOKEN);
        reg.add("somnisense.simulator.enabled", () -> "false");
    }

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired IdentityLifecycleService identityLifecycleService;

    @Test
    void c01QueuedInferenceHandlesNullAndExplicitSyncParametersWhilePreservingDbNullsAndC05Projection() throws Exception {
        String researcherJwt = mintLocalToken("p1_c01_researcher", "researcher_analyst");
        capturedInferPayloads.clear();

        // Session A: omit syncSlope and syncInterceptS (stored as NULL in PostgreSQL)
        UUID sessionNullSync = createSessionWithAssetsAndQc(researcherJwt, "ADV_SIM_1101", null, null);
        // Session B: explicit non-identity sync parameters
        UUID sessionExplicitSync = createSessionWithAssetsAndQc(researcherJwt, "ADV_SIM_1102", 1.05, -2.5);

        UUID runA = enqueueAndWaitTerminal(researcherJwt, sessionNullSync);
        UUID runB = enqueueAndWaitTerminal(researcherJwt, sessionExplicitSync);

        JsonNode payloadA = capturedInferPayloads.stream()
                .filter(n -> runA.toString().equals(n.get("run_id").asText()))
                .findFirst().orElseThrow();
        JsonNode payloadB = capturedInferPayloads.stream()
                .filter(n -> runB.toString().equals(n.get("run_id").asText()))
                .findFirst().orElseThrow();

        assertThat(payloadA.get("sync_slope").asDouble()).isEqualTo(1.0);
        assertThat(payloadA.get("sync_intercept_s").asDouble()).isEqualTo(0.0);
        assertThat(payloadB.get("sync_slope").asDouble()).isEqualTo(1.05);
        assertThat(payloadB.get("sync_intercept_s").asDouble()).isEqualTo(-2.5);

        // Database null history in recording_sessions must remain untouched
        try (Connection conn = DriverManager.getConnection(
                postgres.getJdbcUrl(), "somnisense_migrator", "p1_test_mig_pwd")) {
            conn.setAutoCommit(false);
            try (PreparedStatement guc = conn.prepareStatement(
                    "SELECT set_config('somnisense.tenant_id', ?, true), set_config('somnisense.actor_subject', 'p1_c01_researcher', true), set_config('somnisense.actor_roles', 'ROLE_system_admin', true)")) {
                guc.setString(1, IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID.toString());
                guc.execute();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT sync_slope, sync_intercept_s FROM recording_sessions WHERE session_id = ?")) {
                ps.setObject(1, sessionNullSync);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getObject("sync_slope")).isNull();
                    assertThat(rs.getObject("sync_intercept_s")).isNull();
                }
            }
            conn.commit();
        }

        // C-05: audioActivePct equals effective_audio_pct (61.25) rather than valid_audio_pct (88.5)
        mockMvc.perform(get("/api/v1/sessions/" + sessionNullSync + "/runs/" + runA)
                        .header("Authorization", "Bearer " + researcherJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobStatus").value("COMPLETED"))
                .andExpect(jsonPath("$.audioActivePct").value(61.25));
    }

    @Test
    void c02MesaHoldBlocksNewPatientSessionQualityAndInferenceWhilePreservingHistoricalReads() throws Exception {
        String researcherJwt = mintLocalToken("p1_c02_researcher", "researcher_analyst");

        // Reject new MESA patient registration
        mockMvc.perform(post("/api/v1/patients")
                        .header("Authorization", "Bearer " + researcherJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"patientPseudonym\":\"ADV_MESA_9001\",\"cohortOrigin\":\"MESA\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("COHORT_ON_HOLD"));

        // Reject new MESA recording session creation
        mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + researcherJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientPseudonym": "ADV_MESA_9001",
                                  "cohortOrigin": "MESA",
                                  "syncContract": "CONTRACT_A_RETROSPECTIVE",
                                  "durationSeconds": 60.0
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("COHORT_ON_HOLD"));

        // Insert historical MESA patient + session + QC + completed run via migrator fixture
        UUID histPatientId = UUID.randomUUID();
        UUID histSessionId = UUID.randomUUID();
        UUID histQcId = UUID.randomUUID();
        UUID histRunId = UUID.randomUUID();
        try (Connection conn = DriverManager.getConnection(
                postgres.getJdbcUrl(), "somnisense_migrator", "p1_test_mig_pwd")) {
            conn.setAutoCommit(false);
            try (PreparedStatement guc = conn.prepareStatement(
                    "SELECT set_config('somnisense.tenant_id', ?, true), set_config('somnisense.actor_subject', 'p1_c02_researcher', true), set_config('somnisense.actor_roles', 'ROLE_system_admin', true)")) {
                guc.setString(1, IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID.toString());
                guc.execute();
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO patients (patient_id, tenant_id, patient_pseudonym, cohort_origin)
                    VALUES (?, ?, 'ADV_MESA_0001', 'MESA')
                    """)) {
                ps.setObject(1, histPatientId);
                ps.setObject(2, IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO recording_sessions (session_id, tenant_id, patient_id, owner_subject, lifecycle_status, sync_contract, sync_slope, sync_intercept_s, duration_seconds, ingested_at, finalized_at)
                    VALUES (?, ?, ?, 'p1_c02_researcher', 'READY', 'CONTRACT_A_RETROSPECTIVE', 1.0, 0.0, 10.0, now(), now())
                    """)) {
                ps.setObject(1, histSessionId);
                ps.setObject(2, IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID);
                ps.setObject(3, histPatientId);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO signal_quality_assessments (qc_id, session_id, qc_schema_version, valid_audio_pct, valid_spo2_pct, clipped_masked_pct, feature_quantiles)
                    VALUES (?, ?, 'phase6b_qc_24_v1', 88.5, 95.0, 1.5, '{}'::jsonb)
                    """)) {
                ps.setObject(1, histQcId);
                ps.setObject(2, histSessionId);
                ps.executeUpdate();
            }
            UUID modelId;
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT model_version_id FROM model_versions WHERE model_tag = 'P6B_Hardened6B_DualPath_PlattCal_v1'")) {
                rs.next();
                modelId = UUID.fromString(rs.getString(1));
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO prediction_runs (run_id, session_id, model_version_id, quality_assessment_id, job_status, calibration_status, sync_contract_used, operating_regime, qc_rule_profile, apply_quality_safety_rules, hysteresis_config)
                    VALUES (?, ?, ?, ?, 'COMPLETED', 'CALIBRATED_TRAIN_ONLY', 'CONTRACT_A_RETROSPECTIVE', 'MAXF1', 'R6_Composite_Hardened6B', true, '{}'::jsonb)
                    """)) {
                ps.setObject(1, histRunId);
                ps.setObject(2, histSessionId);
                ps.setObject(3, modelId);
                ps.setObject(4, histQcId);
                ps.executeUpdate();
            }
            conn.commit();
        }

        // Historical MESA reads/lists remain intact
        mockMvc.perform(get("/api/v1/patients?cohortOrigin=MESA")
                        .header("Authorization", "Bearer " + researcherJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].patientPseudonym", hasItem("ADV_MESA_0001")));
        mockMvc.perform(get("/api/v1/patients/" + histPatientId)
                        .header("Authorization", "Bearer " + researcherJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cohortOrigin").value("MESA"));
        mockMvc.perform(get("/api/v1/sessions/" + histSessionId)
                        .header("Authorization", "Bearer " + researcherJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cohortOrigin").value("MESA"));
        mockMvc.perform(get("/api/v1/sessions/" + histSessionId + "/quality")
                        .header("Authorization", "Bearer " + researcherJwt))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/sessions/" + histSessionId + "/runs/" + histRunId)
                        .header("Authorization", "Bearer " + researcherJwt))
                .andExpect(status().isOk());

        // New MESA quality-check and inference operations on historical MESA session are rejected
        mockMvc.perform(post("/api/v1/sessions/" + histSessionId + "/quality-check")
                        .header("Authorization", "Bearer " + researcherJwt))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("COHORT_ON_HOLD"));
        mockMvc.perform(post("/api/v1/sessions/" + histSessionId + "/runs")
                        .header("Authorization", "Bearer " + researcherJwt))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("COHORT_ON_HOLD"));
    }

    @Test
    void c03ReviewerAssignmentHandles128To255UrlEncodingAndRejectsBlankOr256() throws Exception {
        String researcherJwt = mintLocalToken("p1_c03_owner", "researcher_analyst");
        UUID sessionId = createSessionWithAssetsAndQc(researcherJwt, "ADV_SIM_1301", 1.0, 0.0);

        String sub128 = "r128_" + "x".repeat(123);
        String sub129 = "r129_" + "x".repeat(124);
        String sub255 = "r255_" + "x".repeat(250);
        String subEncoded = "rev+plus@example.org";

        for (String s : List.of(sub128, sub129, sub255, subEncoded)) {
            mintLocalToken(s, "clinician_reviewer");
            mockMvc.perform(put("/api/v1/sessions/" + sessionId + "/assignments")
                            .header("Authorization", "Bearer " + researcherJwt)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("reviewerSubject", s))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.reviewerSubject").value(s));

            mockMvc.perform(delete(URI.create("/api/v1/sessions/" + sessionId + "/assignments/"
                            + java.net.URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20")))
                            .header("Authorization", "Bearer " + researcherJwt))
                    .andExpect(status().isNoContent());
        }

        // Blank & 256-char rejected cleanly on assign and revoke
        mockMvc.perform(put("/api/v1/sessions/" + sessionId + "/assignments")
                        .header("Authorization", "Bearer " + researcherJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reviewerSubject\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_ERROR"));

        String sub256 = "r".repeat(256);
        mockMvc.perform(put("/api/v1/sessions/" + sessionId + "/assignments")
                        .header("Authorization", "Bearer " + researcherJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("reviewerSubject", sub256))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_ERROR"));

        mockMvc.perform(delete("/api/v1/sessions/" + sessionId + "/assignments/" + sub256)
                        .header("Authorization", "Bearer " + researcherJwt))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("INVALID_REVIEWER_SUBJECT"));
    }

    @Test
    void c04AndC06ActuatorInfoFailsClosedAcrossChainsAndMlOperatorRemainsReadOnly() throws Exception {
        String adminJwt = mintLocalToken("p1_c04_admin", "system_admin");
        String mlOpJwt = mintLocalToken("p1_c06_mlop", "ml_operator");

        // C-04: /actuator/health permitAll, /actuator/metrics admin-only, /actuator/info denied on Bearer chain
        mockMvc.perform(get("/actuator/health")).andExpect(status().isOk());
        mockMvc.perform(get("/actuator/metrics").header("Authorization", "Bearer " + adminJwt)).andExpect(status().isOk());
        mockMvc.perform(get("/actuator/metrics").header("Authorization", "Bearer " + mlOpJwt)).andExpect(status().isForbidden());
        mockMvc.perform(get("/actuator/info")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/actuator/info").header("Authorization", "Bearer " + adminJwt)).andExpect(status().isUnauthorized());

        // C-04: BFF session chain denies /actuator/info (403 even for active system_admin) while permitting /actuator/metrics
        UserEntity adminUser = resolveUserBySubject("p1_c04_admin");
        var bffAdminAuth = new UsernamePasswordAuthenticationToken(
                adminUser.getOidcSubject(),
                "n/a",
                List.of(new SimpleGrantedAuthority("ROLE_system_admin"))
        );

        mockMvc.perform(get("/actuator/metrics").with(authentication(bffAdminAuth))).andExpect(status().isOk());
        mockMvc.perform(get("/actuator/info").with(authentication(bffAdminAuth))).andExpect(status().isForbidden());

        // C-06: ml_operator has read-only /models and /auth/me, and zero clinical/research/admin write access
        mockMvc.perform(get("/api/v1/models").header("Authorization", "Bearer " + mlOpJwt)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + mlOpJwt)).andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/patients")
                        .header("Authorization", "Bearer " + mlOpJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"patientPseudonym\":\"ADV_APSAA_7701\",\"cohortOrigin\":\"APSAA_V2\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + mlOpJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientPseudonym": "ADV_SIM_7701",
                                  "cohortOrigin": "SYNTHETIC_SIM",
                                  "syncContract": "CONTRACT_A_RETROSPECTIVE",
                                  "durationSeconds": 60.0
                                }
                                """))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/admin/users").header("Authorization", "Bearer " + mlOpJwt)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/patient/summary").header("Authorization", "Bearer " + mlOpJwt)).andExpect(status().isForbidden());
    }

    private UserEntity resolveUserBySubject(String subject) {
        return DbContextHolder.runWithContext(
                DbExecutionContext.authResolver(IdentityLifecycleService.LOCAL_DEV_ISSUER, subject),
                () -> identityLifecycleService.ensureLocalDevUserProvisioned(subject, List.of("system_admin"))
        );
    }

    private String mintLocalToken(String subject, String role) throws Exception {
        MvcResult res = mockMvc.perform(post("/dev-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("subject", subject, "roles", List.of(role)))))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("accessToken").asText();
    }

    private UUID createSessionWithAssetsAndQc(String jwt, String pseudonym, Double slope, Double intercept) throws Exception {
        java.util.LinkedHashMap<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("patientPseudonym", pseudonym);
        body.put("cohortOrigin", "SYNTHETIC_SIM");
        body.put("syncContract", "CONTRACT_A_RETROSPECTIVE");
        if (slope != null) body.put("syncSlope", slope);
        if (intercept != null) body.put("syncInterceptS", intercept);
        body.put("durationSeconds", 10.0);

        MvcResult createRes = mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        UUID sessionId = UUID.fromString(objectMapper.readTree(createRes.getResponse().getContentAsString()).get("sessionId").asText());

        byte[] wav = buildPcm16Wav(4000, 10);
        byte[] csv = "t_rel_s,spo2\n0,97.0\n1,96.8\n2,96.5\n9,97.1\n".getBytes(StandardCharsets.UTF_8);

        mockMvc.perform(put("/api/v1/sessions/" + sessionId + "/streams/RAW_AUDIO_WAV")
                        .header("Authorization", "Bearer " + jwt)
                        .with(request -> { request.setMethod("PUT"); return request; })
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content(wav))
                .andExpect(status().isCreated());
        mockMvc.perform(put("/api/v1/sessions/" + sessionId + "/streams/SPO2_1HZ_CSV")
                        .header("Authorization", "Bearer " + jwt)
                        .with(request -> { request.setMethod("PUT"); return request; })
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content(csv))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/v1/sessions/" + sessionId + "/finalize")
                        .header("Authorization", "Bearer " + jwt))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/sessions/" + sessionId + "/quality-check")
                        .header("Authorization", "Bearer " + jwt))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.validAudioPct").value(88.5))
                .andExpect(jsonPath("$.validSpo2Pct").value(95.0))
                .andExpect(jsonPath("$.clippedMaskedPct").value(1.5));

        return sessionId;
    }

    private UUID enqueueAndWaitTerminal(String jwt, UUID sessionId) throws Exception {
        MvcResult enq = mockMvc.perform(post("/api/v1/sessions/" + sessionId + "/runs")
                        .header("Authorization", "Bearer " + jwt))
                .andExpect(status().isAccepted())
                .andReturn();
        UUID runId = UUID.fromString(objectMapper.readTree(enq.getResponse().getContentAsString()).get("runId").asText());

        Instant deadline = Instant.now().plusSeconds(20);
        while (Instant.now().isBefore(deadline)) {
            MvcResult poll = mockMvc.perform(get("/api/v1/sessions/" + sessionId + "/runs/" + runId)
                            .header("Authorization", "Bearer " + jwt))
                    .andExpect(status().isOk())
                    .andReturn();
            String st = objectMapper.readTree(poll.getResponse().getContentAsString()).get("jobStatus").asText();
            if ("COMPLETED".equals(st) || "ABSTAINED_FULL".equals(st) || "FAILED".equals(st)) {
                assertThat(st).isEqualTo("COMPLETED");
                return runId;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Timed out waiting for run " + runId + " completion");
    }

    private static byte[] buildPcm16Wav(int sampleRate, int seconds) {
        int frames = sampleRate * seconds;
        int dataSize = frames * 2;
        ByteBuffer bb = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN);
        bb.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        bb.putInt(36 + dataSize);
        bb.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        bb.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        bb.putInt(16);
        bb.putShort((short) 1);
        bb.putShort((short) 1);
        bb.putInt(sampleRate);
        bb.putInt(sampleRate * 2);
        bb.putShort((short) 2);
        bb.putShort((short) 16);
        bb.put("data".getBytes(StandardCharsets.US_ASCII));
        bb.putInt(dataSize);
        for (int i = 0; i < frames; i++) {
            bb.putShort((short) ((i % 200) - 100));
        }
        return bb.array();
    }
}
