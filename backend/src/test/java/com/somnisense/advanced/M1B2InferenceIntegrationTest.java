package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.ModelVersionEntity;
import com.somnisense.advanced.domain.PredictionRunEntity;
import com.somnisense.advanced.repository.ModelVersionRepository;
import com.somnisense.advanced.repository.PredictionRunRepository;
import com.somnisense.advanced.repository.RecordingSessionRepository;
import com.somnisense.advanced.security.DbContextHolder;
import com.somnisense.advanced.security.DbExecutionContext;
import com.somnisense.advanced.service.IdentityLifecycleService;
import com.somnisense.advanced.service.InferenceOrchestrationService;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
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
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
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
class M1B2InferenceIntegrationTest {

    private static final String TEST_INTERNAL_TOKEN = "test-internal-fastapi-secret-token-1234";
    private static final String TEST_MODEL_TAG = "P6B_Hardened6B_DualPath_PlattCal_v1";
    private static final String TEST_BUNDLE_SHA = "8c4b01697e95153748f55a6fc8c93f3fb1b5f14b391fb24a76343fa11eda7358";
    private static final String TEST_CAL_SHA = "30c8c8a2d3e16862e33d9e3729097e08c47bf70242481c8e56aca9e29fa7fd34";

    @TempDir
    static Path tempStorageRoot;

    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("somnisense_advanced")
            .withUsername("somnisense_pg_admin")
            .withPassword("test_admin_pwd_123");

    static HttpServer mockFastApiServer;
    static int fastApiPort;
    static final AtomicReference<String> inferBehavior = new AtomicReference<>("NORMAL");
    static final AtomicReference<CountDownLatch> slowInferEntered = new AtomicReference<>();
    static final AtomicReference<CountDownLatch> slowInferRelease = new AtomicReference<>();
    static final AtomicBoolean abstainedTimelineMode = new AtomicBoolean(false);

    @BeforeAll
    static void startInfra() throws Exception {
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

        mockFastApiServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fastApiPort = mockFastApiServer.getAddress().getPort();
        mockFastApiServer.createContext("/internal/v1/quality-audit", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            String token = exchange.getRequestHeaders().getFirst("X-Internal-Service-Token");
            if (!TEST_INTERNAL_TOKEN.equals(token)) {
                sendJson(exchange, 401, "{\"error_code\":\"INVALID_INTERNAL_TOKEN\",\"detail\":\"Unauthorized\",\"request_id\":\"r1\",\"research_disclaimer\":\"NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY\"}");
                return;
            }
            String reqStr = new String(reqBytes, StandardCharsets.UTF_8);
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
            sendJson(exchange, 200, body);
        });

        mockFastApiServer.createContext("/internal/v1/infer", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            String token = exchange.getRequestHeaders().getFirst("X-Internal-Service-Token");
            if (!TEST_INTERNAL_TOKEN.equals(token)) {
                sendJson(exchange, 401, "{\"error_code\":\"INVALID_INTERNAL_TOKEN\",\"detail\":\"Unauthorized\",\"request_id\":\"r2\",\"research_disclaimer\":\"NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY\"}");
                return;
            }
            String behavior = inferBehavior.get();
            if ("HOLD".equals(behavior)) {
                CountDownLatch entered = slowInferEntered.get();
                if (entered != null) {
                    entered.countDown();
                }
                CountDownLatch release = slowInferRelease.get();
                if (release != null) {
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                }
            }
            if ("UPSTREAM_FAIL".equals(behavior)) {
                sendJson(exchange, 500, "{\"error_code\":\"UPSTREAM_MODEL_FAIL\",\"detail\":\"Simulated failure\",\"request_id\":\"r3\",\"research_disclaimer\":\"NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY\"}");
                return;
            }
            try {
                String reqStr = new String(reqBytes, StandardCharsets.UTF_8);
                String runId = extractJsonString(reqStr, "run_id");
                String sid = extractJsonString(reqStr, "session_id");
                String outUri = extractJsonString(reqStr, "output_npz_uri");
                String bundleSha = extractJsonString(reqStr, "bundle_sha256");
                Path npzFile = tempStorageRoot.resolve(outUri).normalize();
                Files.createDirectories(npzFile.getParent());
                byte[] fakeNpz = ("PK_SIMULATED_NPZ_" + runId).getBytes(StandardCharsets.UTF_8);
                Files.write(npzFile, fakeNpz);
                String sha = sha256(fakeNpz);
                boolean abstainAll = "ABSTAIN_ALL".equals(behavior);
                abstainedTimelineMode.set(abstainAll);
                String eventsJson = abstainAll
                        ? "[]"
                        : "[{\"onset_rel_s\":10.0,\"offset_rel_s\":26.0,\"duration_s\":16.0,\"peak_prob\":0.84,\"mean_prob\":0.71,\"modality_mode\":\"MULTIMODAL\"}]";
                String resp = """
                        {
                          "run_id": "%s",
                          "session_id": "%s",
                          "patient_pseudonym": "ADV_SIM_0100",
                          "cohort_origin": "SYNTHETIC_SIM",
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
                          "n_seconds_abstained": %d,
                          "abstained_full": %s,
                          "abstain_pct": %s,
                          "valid_phys_pct": %s,
                          "valid_audio_pct": %s,
                          "effective_audio_pct": %s,
                          "rule_masked_pct": %s,
                          "mean_gate_phys": %s,
                          "mean_gate_audio": %s,
                          "max_gate_audio_observed": %s,
                          "event_rate_per_valid_hour": %s,
                          "hard_quality_masked_reasons": %s,
                          "predicted_events": %s,
                          "research_disclaimer": "NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY"
                        }
                        """.formatted(
                        runId, sid, TEST_MODEL_TAG, TEST_MODEL_TAG, bundleSha, TEST_CAL_SHA,
                        outUri, sha,
                        abstainAll ? 60 : 0,
                        abstainAll,
                        abstainAll ? "100.0" : "0.0",
                        abstainAll ? "0.0" : "100.0",
                        abstainAll ? "0.0" : "100.0",
                        abstainAll ? "0.0" : "98.5",
                        abstainAll ? "0.0" : "1.5",
                        abstainAll ? "0.0" : "1.12",
                        abstainAll ? "0.0" : "0.87",
                        abstainAll ? "0.0" : "1.45",
                        abstainAll ? "0.0" : "60.0",
                        abstainAll ? "[\"spo2_unavailable_or_all_missing\",\"audio_stream_absent\"]" : "[]",
                        eventsJson
                );
                sendJson(exchange, 200, resp);
            } catch (Exception ex) {
                sendJson(exchange, 500, "{\"error_code\":\"MOCK_ERROR\",\"detail\":\"Failed\"}");
            }
        });

        mockFastApiServer.createContext("/internal/v1/timeline-slice", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            String reqStr = new String(reqBytes, StandardCharsets.UTF_8);
            String runId = extractJsonString(reqStr, "run_id");
            String npzUri = extractJsonString(reqStr, "npz_uri");
            boolean abstainAll = abstainedTimelineMode.get();
            String probs = abstainAll ? "[null,null,null]" : "[0.15,null,0.82]";
            String absts = abstainAll ? "[true,true,true]" : "[false,true,false]";
            String spo2s = abstainAll ? "[null,null,null]" : "[97.0,96.5,91.0]";
            String body = """
                    {
                      "run_id": "%s",
                      "npz_uri": "%s",
                      "n_points": 3,
                      "start_s": 0.0,
                      "end_s": 3.0,
                      "downsample_factor": 1,
                      "t_rel_s": [0.0, 1.0, 2.0],
                      "spo2_1hz": %s,
                      "prob_1hz": %s,
                      "abstain_mask": %s,
                      "gate_phys": [1.1, 0.0, 1.2],
                      "gate_audio": [0.8, 0.0, 0.9],
                      "phys_mask_effective": [true, false, true],
                      "audio_mask_effective": [true, false, true],
                      "research_disclaimer": "NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY"
                    }
                    """.formatted(runId, npzUri, spo2s, probs, absts);
            sendJson(exchange, 200, body);
        });
        mockFastApiServer.start();
    }

    @AfterAll
    static void stopInfra() {
        if (mockFastApiServer != null) {
            mockFastApiServer.stop(0);
        }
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
        reg.add("somnisense.inference.enabled", () -> "true");
        reg.add("somnisense.inference.base-url", () -> "http://127.0.0.1:" + fastApiPort);
        reg.add("somnisense.inference.internal-service-token", () -> TEST_INTERNAL_TOKEN);
    }

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired ModelVersionRepository modelVersionRepository;
    @Autowired PredictionRunRepository runRepository;
    @Autowired RecordingSessionRepository sessionRepository;
    @Autowired InferenceOrchestrationService orchestrationService;
    @Autowired org.springframework.transaction.PlatformTransactionManager txManager;

    @BeforeEach
    void ensureActiveModel() {
        inferBehavior.set("NORMAL");
        ModelVersionEntity seeded = DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(
                        IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID,
                        null,
                        "m1b2-setup",
                        java.util.Set.of("ROLE_researcher_analyst"),
                        null,
                        null
                ),
                () -> new org.springframework.transaction.support.TransactionTemplate(txManager)
                        .execute(s -> modelVersionRepository.findByModelTag(TEST_MODEL_TAG)
                                .orElseThrow(() -> new IllegalStateException("Expected Flyway V6 model_versions row: " + TEST_MODEL_TAG)))
        );
        assertThat(seeded.getBundleSha256()).isEqualTo(TEST_BUNDLE_SHA);
        assertThat(seeded.getCalibratorSha256()).isEqualTo(TEST_CAL_SHA);
        assertThat(seeded.isActiveForResearch()).isTrue();
    }

    private String mintToken(String subject, String role) throws Exception {
        MvcResult res = mockMvc.perform(post("/dev-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\":\"" + subject + "\",\"roles\":[\"" + role + "\"]}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("accessToken").asText();
    }

    private String createAndUploadSession(String jwt, String pseudonym, String syncContract) throws Exception {
        MvcResult created = mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientPseudonym":"%s","cohortOrigin":"SYNTHETIC_SIM","syncContract":"%s","syncSlope":1.0,"syncInterceptS":0.0,"durationSeconds":60.0}
                                """.formatted(pseudonym, syncContract)))
                .andExpect(status().isCreated())
                .andReturn();
        String sid = objectMapper.readTree(created.getResponse().getContentAsString()).get("sessionId").asText();

        byte[] validWav = buildValidPcm16Wav(4000, 1);
        mockMvc.perform(multipart("/api/v1/sessions/" + sid + "/streams/RAW_AUDIO_WAV")
                        .file(new MockMultipartFile("file", "rec.wav", "audio/wav", validWav))
                        .with(r -> { r.setMethod("PUT"); return r; })
                        .header("Authorization", "Bearer " + jwt))
                .andExpect(status().isCreated());

        byte[] validCsv = "t_rel_s,spo2_pct\n0,97.0\n1,96.5\n2,91.0\n".getBytes(StandardCharsets.UTF_8);
        mockMvc.perform(multipart("/api/v1/sessions/" + sid + "/streams/SPO2_1HZ_CSV")
                        .file(new MockMultipartFile("file", "spo2.csv", "text/csv", validCsv))
                        .with(r -> { r.setMethod("PUT"); return r; })
                        .header("Authorization", "Bearer " + jwt))
                .andExpect(status().isCreated());

        if ("CONTRACT_A_RETROSPECTIVE".equals(syncContract)) {
            mockMvc.perform(post("/api/v1/sessions/" + sid + "/finalize")
                            .header("Authorization", "Bearer " + jwt))
                    .andExpect(status().isOk());
        }
        return sid;
    }

    private void runQualityCheck(String jwt, String sid) throws Exception {
        mockMvc.perform(post("/api/v1/sessions/" + sid + "/quality-check")
                        .header("Authorization", "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"qcRuleProfile\":\"R6_Composite_Hardened6B\"}"))
                .andExpect(status().isCreated());
    }

    @Test
    void fullEndToEndQualityRunEventsTimelineAndBolaProtection() throws Exception {
        String ownerJwt = mintToken("researcher_e2e", "researcher_analyst");
        String otherJwt = mintToken("researcher_other", "researcher_analyst");
        String sid = createAndUploadSession(ownerJwt, "ADV_SIM_0100", "CONTRACT_A_RETROSPECTIVE");

        // 1. Quality check + persistence
        mockMvc.perform(post("/api/v1/sessions/" + sid + "/quality-check")
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"qcRuleProfile\":\"R6_Composite_Hardened6B\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.validAudioPct").value(100.0))
                .andExpect(jsonPath("$.featureQuantiles.qc6b_clip_frac_30s_rail.support_s").value(30.0));

        mockMvc.perform(get("/api/v1/sessions/" + sid + "/quality").header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));

        // 2. Cross-user BOLA rejected 403
        mockMvc.perform(post("/api/v1/sessions/" + sid + "/runs").header("Authorization", "Bearer " + otherJwt))
                .andExpect(status().isForbidden());

        // 3. Enqueue run -> 202 Accepted, poll until COMPLETED
        MvcResult enq = mockMvc.perform(post("/api/v1/sessions/" + sid + "/runs")
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"operatingRegime\":\"MAXF1\",\"calibrationMode\":\"CALIBRATED_TRAIN_ONLY\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.jobStatus").value("QUEUED"))
                .andReturn();
        String runId = objectMapper.readTree(enq.getResponse().getContentAsString()).get("runId").asText();

        String terminalStatus = pollRunUntilTerminal(ownerJwt, sid, runId);
        assertThat(terminalStatus).isEqualTo("COMPLETED");

        // 4. Events & Timeline (verifying null preserved in prob1hz!)
        mockMvc.perform(get("/api/v1/sessions/" + sid + "/runs/" + runId + "/events").header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].onsetRelS").value(10.0))
                .andExpect(jsonPath("$[0].offsetRelS").value(26.0))
                .andExpect(jsonPath("$[0].usedAudioBranch").value(true));

        MvcResult tl = mockMvc.perform(get("/api/v1/sessions/" + sid + "/runs/" + runId + "/timeline?startS=0&endS=3")
                        .header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nPoints").value(3))
                .andExpect(jsonPath("$.abstainMask[1]").value(true))
                .andReturn();
        JsonNode tlJson = objectMapper.readTree(tl.getResponse().getContentAsString());
        assertThat(tlJson.get("prob1hz").get(1).isNull()).isTrue();
        assertThat(tlJson.get("prob1hz").get(0).asDouble()).isEqualTo(0.15);

        // Cross-user cannot read timeline or events
        mockMvc.perform(get("/api/v1/sessions/" + sid + "/runs/" + runId + "/timeline").header("Authorization", "Bearer " + otherJwt))
                .andExpect(status().isForbidden());
    }

    @Test
    void abstainedFullFailureConcurrencyConflictOrphanRecoveryAndSyncRejection() throws Exception {
        String jwt = mintToken("researcher_edge", "researcher_analyst");

        // Unapproved sync contract rejected 400
        String badSyncSid = createAndUploadSession(jwt, "ADV_SIM_0101", "CONTRACT_B_STREAMING");
        mockMvc.perform(post("/api/v1/sessions/" + badSyncSid + "/runs").header("Authorization", "Bearer " + jwt))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("UNAPPROVED_SYNC_CONTRACT"));

        // Full abstention -> ABSTAINED_FULL & 0 events
        String sidAbs = createAndUploadSession(jwt, "ADV_SIM_0102", "CONTRACT_A_RETROSPECTIVE");
        runQualityCheck(jwt, sidAbs);
        inferBehavior.set("ABSTAIN_ALL");
        MvcResult absRes = mockMvc.perform(post("/api/v1/sessions/" + sidAbs + "/runs").header("Authorization", "Bearer " + jwt))
                .andExpect(status().isAccepted())
                .andReturn();
        String absRunId = objectMapper.readTree(absRes.getResponse().getContentAsString()).get("runId").asText();
        assertThat(pollRunUntilTerminal(jwt, sidAbs, absRunId)).isEqualTo("ABSTAINED_FULL");
        mockMvc.perform(get("/api/v1/sessions/" + sidAbs + "/runs/" + absRunId + "/events").header("Authorization", "Bearer " + jwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));

        // Duplicate concurrent run conflict (409 RUN_ALREADY_IN_PROGRESS)
        String sidConc = createAndUploadSession(jwt, "ADV_SIM_0103", "CONTRACT_A_RETROSPECTIVE");
        runQualityCheck(jwt, sidConc);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        slowInferEntered.set(entered);
        slowInferRelease.set(release);
        inferBehavior.set("HOLD");
        try {
            MvcResult c1 = mockMvc.perform(post("/api/v1/sessions/" + sidConc + "/runs").header("Authorization", "Bearer " + jwt))
                    .andExpect(status().isAccepted())
                    .andReturn();
            String c1RunId = objectMapper.readTree(c1.getResponse().getContentAsString()).get("runId").asText();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            mockMvc.perform(post("/api/v1/sessions/" + sidConc + "/runs").header("Authorization", "Bearer " + jwt))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("RUN_ALREADY_IN_PROGRESS"));

            release.countDown();
            assertThat(pollRunUntilTerminal(jwt, sidConc, c1RunId)).isEqualTo("COMPLETED");
        } finally {
            release.countDown();
            inferBehavior.set("NORMAL");
        }

        // Upstream failure -> FAILED terminal status cleanly
        String sidFail = createAndUploadSession(jwt, "ADV_SIM_0104", "CONTRACT_A_RETROSPECTIVE");
        runQualityCheck(jwt, sidFail);
        inferBehavior.set("UPSTREAM_FAIL");
        MvcResult fRes = mockMvc.perform(post("/api/v1/sessions/" + sidFail + "/runs").header("Authorization", "Bearer " + jwt))
                .andExpect(status().isAccepted())
                .andReturn();
        String failRunId = objectMapper.readTree(fRes.getResponse().getContentAsString()).get("runId").asText();
        assertThat(pollRunUntilTerminal(jwt, sidFail, failRunId)).isEqualTo("FAILED");
        inferBehavior.set("NORMAL");

        // Startup orphan recovery marks stale QUEUED/INFERRING run FAILED (ORPHANED_BY_RESTART)
        PredictionRunEntity orphan = DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(
                        IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID,
                        null,
                        "researcher_edge",
                        java.util.Set.of("ROLE_system_admin"),
                        null,
                        null
                ),
                () -> new org.springframework.transaction.support.TransactionTemplate(txManager)
                        .execute(s -> runRepository.save(new PredictionRunEntity(
                                sessionRepository.findById(UUID.fromString(sidFail)).orElseThrow(),
                                modelVersionRepository.findByModelTag(TEST_MODEL_TAG).orElseThrow(),
                                DomainEnums.JobStatus.INFERRING,
                                DomainEnums.CalibrationStatus.CALIBRATED_TRAIN_ONLY,
                                DomainEnums.SyncContract.CONTRACT_A_RETROSPECTIVE,
                                DomainEnums.OperatingRegime.MAXF1,
                                "R6_Composite_Hardened6B",
                                true,
                                TEST_CAL_SHA,
                                "{}"
                        )))
        );
        orchestrationService.executeIdempotentRecoveryPass();
        PredictionRunEntity recovered = DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(
                        IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID,
                        null,
                        "researcher_edge",
                        java.util.Set.of("ROLE_researcher_analyst"),
                        null,
                        null
                ),
                () -> new org.springframework.transaction.support.TransactionTemplate(txManager)
                        .execute(s -> runRepository.findById(orphan.getRunId()).orElseThrow())
        );
        assertThat(recovered.getJobStatus()).isEqualTo(DomainEnums.JobStatus.FAILED);
        assertThat(recovered.getErrorCode()).isEqualTo("ORPHANED_BY_RESTART");

        // Pre-commit concurrency race test: 2 simultaneous POST /runs -> strictly one 202 and one 409
        String sidRace = createAndUploadSession(jwt, "ADV_SIM_0105", "CONTRACT_A_RETROSPECTIVE");
        runQualityCheck(jwt, sidRace);
        CountDownLatch raceEntered = new CountDownLatch(1);
        CountDownLatch raceRelease = new CountDownLatch(1);
        slowInferEntered.set(raceEntered);
        slowInferRelease.set(raceRelease);
        inferBehavior.set("HOLD");
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            CountDownLatch startGate = new CountDownLatch(1);
            var f1 = pool.submit(() -> {
                startGate.await();
                return mockMvc.perform(post("/api/v1/sessions/" + sidRace + "/runs")
                                .header("Authorization", "Bearer " + jwt))
                        .andReturn().getResponse().getStatus();
            });
            var f2 = pool.submit(() -> {
                startGate.await();
                return mockMvc.perform(post("/api/v1/sessions/" + sidRace + "/runs")
                                .header("Authorization", "Bearer " + jwt))
                        .andReturn().getResponse().getStatus();
            });
            startGate.countDown();
            int s1Code = f1.get(10, TimeUnit.SECONDS);
            int s2Code = f2.get(10, TimeUnit.SECONDS);
            assertThat(java.util.List.of(s1Code, s2Code)).containsExactlyInAnyOrder(202, 409);
            assertThat(raceEntered.await(5, TimeUnit.SECONDS)).isTrue();
            raceRelease.countDown();
            String raceRunId = objectMapper.readTree(
                    mockMvc.perform(get("/api/v1/sessions/" + sidRace + "/runs").header("Authorization", "Bearer " + jwt))
                            .andExpect(status().isOk())
                            .andReturn().getResponse().getContentAsString()
            ).get(0).get("runId").asText();
            assertThat(pollRunUntilTerminal(jwt, sidRace, raceRunId)).isEqualTo("COMPLETED");
        } finally {
            raceRelease.countDown();
            pool.shutdownNow();
            inferBehavior.set("NORMAL");
        }
    }

    private String pollRunUntilTerminal(String jwt, String sid, String runId) throws Exception {
        for (int i = 0; i < 60; i++) {
            MvcResult res = mockMvc.perform(get("/api/v1/sessions/" + sid + "/runs/" + runId)
                            .header("Authorization", "Bearer " + jwt))
                    .andExpect(status().isOk())
                    .andReturn();
            String st = objectMapper.readTree(res.getResponse().getContentAsString()).get("jobStatus").asText();
            if ("COMPLETED".equals(st) || "ABSTAINED_FULL".equals(st) || "FAILED".equals(st)) {
                return st;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out polling run " + runId);
    }

    private static void sendJson(com.sun.net.httpserver.HttpExchange exchange, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(code, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String extractJsonString(String json, String key) {
        String pat = "\"" + key + "\":\"";
        int idx = json.indexOf(pat);
        if (idx < 0) {
            return "";
        }
        int start = idx + pat.length();
        int end = json.indexOf('"', start);
        return end > start ? json.substring(start, end) : "";
    }

    private static String sha256(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(md.digest(data));
    }

    private static byte[] buildValidPcm16Wav(int sampleRateHz, int durationSeconds) throws Exception {
        int channels = 1;
        int bitsPerSample = 16;
        int nSamples = sampleRateHz * durationSeconds;
        int dataBytes = nSamples * channels * 2;
        int byteRate = sampleRateHz * channels * 2;
        int blockAlign = channels * 2;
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
}
