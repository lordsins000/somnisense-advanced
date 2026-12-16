package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.somnisense.advanced.config.AppProperties;
import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.ModelVersionEntity;
import com.somnisense.advanced.domain.PredictionRunEntity;
import com.somnisense.advanced.domain.RecordingSessionEntity;
import com.somnisense.advanced.domain.SignalQualityAssessmentEntity;
import com.somnisense.advanced.repository.ModelVersionRepository;
import com.somnisense.advanced.repository.PredictedEventIntervalRepository;
import com.somnisense.advanced.repository.PredictionRunRepository;
import com.somnisense.advanced.repository.RecordingSessionRepository;
import com.somnisense.advanced.repository.SessionTenantMapRepository;
import com.somnisense.advanced.repository.SignalQualityAssessmentRepository;
import com.somnisense.advanced.repository.StreamAssetRepository;
import com.somnisense.advanced.repository.TenantRepository;
import com.somnisense.advanced.security.DbContextHolder;
import com.somnisense.advanced.security.DbExecutionContext;
import com.somnisense.advanced.service.AuditService;
import com.somnisense.advanced.service.FastApiInferenceClient;
import com.somnisense.advanced.service.IdentityLifecycleService;
import com.somnisense.advanced.service.InferenceOrchestrationService;
import com.somnisense.advanced.service.StreamValidator;
import com.somnisense.advanced.storage.BlobStoragePort;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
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
import java.time.Instant;
import java.util.Date;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.task.TaskExecutor;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * M3-C-I3 Comprehensive Spring Boot + PostgreSQL 19 RLS Integration Suite.
 * Validates pool>=2 concurrency + REQUIRES_NEW, D2 tenant isolation, inactive memberships,
 * suspended accounts, forged headers, read-only OIDC repeat login, BFF ROLE_bff_session_store
 * targeted revocation, V12 trigger continuity, async worker context & cleanup, and
 * single-shot per-tenant startup recovery.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class M3CRlsSpringIntegrationTest {

    private static final String TEST_INTERNAL_TOKEN = "m3c-i3-internal-service-token-123456";
    private static final String TEST_MODEL_TAG = "P6B_Hardened6B_DualPath_PlattCal_v1";
    private static final String TEST_BUNDLE_SHA = "b".repeat(64);
    private static final String TEST_CAL_SHA = "c".repeat(64);
    private static final String CLIENT_ID = "somnisense-bff-client";
    private static final String CLIENT_SECRET = "test-oidc-client-secret-32-chars-min";
    private static final String EXPECTED_AUDIENCE = "somnisense-advanced-api";

    @TempDir
    static Path tempStorageRoot;

    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("somnisense_advanced")
            .withUsername("somnisense_pg_admin")
            .withPassword("test_admin_pwd_123");

    private static HttpServer oidcServer;
    private static HttpServer fastApiServer;
    private static RSAKey rsaJwk;
    private static String issuerUri;
    private static int fastApiPort;

    private static final AtomicReference<String> NEXT_SUB = new AtomicReference<>("oidc-rls-user");
    private static final AtomicReference<String> NEXT_SID = new AtomicReference<>("kc-rls-sid-1");
    private static final AtomicReference<String> NEXT_NAME = new AtomicReference<>("OIDC User Initial");
    private static final AtomicReference<String> LAST_AUTH_NONCE = new AtomicReference<>("m3c-nonce");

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

        rsaJwk = new RSAKeyGenerator(2048).keyID("m3c-rsa-key-1").generate();
        oidcServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int oidcPort = oidcServer.getAddress().getPort();
        issuerUri = "http://127.0.0.1:" + oidcPort + "/realms/test-m3c";

        oidcServer.createContext("/realms/test-m3c/protocol/openid-connect/certs", ex -> {
            byte[] body = new JWKSet(rsaJwk.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            try (var os = ex.getResponseBody()) {
                os.write(body);
            }
        });
        oidcServer.createContext("/realms/test-m3c/protocol/openid-connect/token", ex -> {
            String form = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> params = parseForm(form);
            try {
                Instant now = Instant.now();
                JWTClaimsSet claims = new JWTClaimsSet.Builder()
                        .issuer(issuerUri)
                        .subject(NEXT_SUB.get())
                        .audience(List.of(CLIENT_ID))
                        .issueTime(Date.from(now))
                        .expirationTime(Date.from(now.plusSeconds(300)))
                        .claim("sid", NEXT_SID.get())
                        .claim("azp", CLIENT_ID)
                        .claim("nonce", LAST_AUTH_NONCE.get())
                        .claim("name", NEXT_NAME.get())
                        .claim("email", NEXT_SUB.get() + "@research.local")
                        .build();
                SignedJWT idJwt = new SignedJWT(
                        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(rsaJwk.getKeyID()).build(), claims);
                idJwt.sign(new RSASSASigner(rsaJwk));
                String json = """
                        {"access_token":"opaque-bff-access-token","token_type":"Bearer","expires_in":300,"id_token":"%s","scope":"openid profile email"}
                        """.formatted(idJwt.serialize());
                byte[] out = json.getBytes(StandardCharsets.UTF_8);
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
        oidcServer.start();

        fastApiServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fastApiPort = fastApiServer.getAddress().getPort();
        fastApiServer.createContext("/internal/v1/quality-audit", ex -> {
            String reqStr = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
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
            sendJson(ex, 200, body);
        });
        fastApiServer.createContext("/internal/v1/infer", ex -> {
            try {
                String reqStr = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String runId = extractJsonString(reqStr, "run_id");
                String sid = extractJsonString(reqStr, "session_id");
                String outUri = extractJsonString(reqStr, "output_npz_uri");
                String reqBundleSha = extractJsonString(reqStr, "bundle_sha256");
                Path npzFile = tempStorageRoot.resolve(outUri).normalize();
                Files.createDirectories(npzFile.getParent());
                byte[] content = ("PK_FAKE_NPZ_M3C_" + runId).getBytes(StandardCharsets.UTF_8);
                Files.write(npzFile, content);
                String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
                String body = """
                        {
                          "run_id": "%s",
                          "session_id": "%s",
                          "patient_pseudonym": "ADV_SIM_8201",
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
                          "n_seconds_abstained": 0,
                          "abstained_full": false,
                          "abstain_pct": 0.0,
                          "valid_phys_pct": 100.0,
                          "valid_audio_pct": 100.0,
                          "effective_audio_pct": 98.5,
                          "rule_masked_pct": 1.5,
                          "mean_gate_phys": 1.12,
                          "mean_gate_audio": 0.87,
                          "max_gate_audio_observed": 1.45,
                          "event_rate_per_valid_hour": 60.0,
                          "hard_quality_masked_reasons": [],
                          "predicted_events": [{"onset_rel_s":10.0,"offset_rel_s":26.0,"duration_s":16.0,"peak_prob":0.91,"mean_prob":0.84,"modality_mode":"MULTIMODAL"}],
                          "research_disclaimer": "NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY"
                        }
                        """.formatted(runId, sid, TEST_MODEL_TAG, TEST_MODEL_TAG, reqBundleSha, TEST_CAL_SHA, outUri, sha);
                sendJson(ex, 200, body);
            } catch (Exception e) {
                sendJson(ex, 500, "{\"error_code\":\"ERR\"}");
            }
        });
        fastApiServer.start();
    }

    @AfterAll
    static void stopInfra() {
        DbContextHolder.clear();
        if (fastApiServer != null) fastApiServer.stop(0);
        if (oidcServer != null) oidcServer.stop(0);
        postgres.stop();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry reg) {
        reg.add("spring.datasource.url", postgres::getJdbcUrl);
        reg.add("spring.flyway.enabled", () -> true);
        reg.add("spring.datasource.username", () -> "somnisense_app");
        reg.add("spring.datasource.password", () -> "test_app_pwd");
        reg.add("spring.datasource.hikari.maximum-pool-size", () -> "8");
        reg.add("spring.datasource.hikari.minimum-idle", () -> "2");
        reg.add("spring.flyway.user", () -> "somnisense_migrator");
        reg.add("spring.flyway.password", () -> "test_mig_pwd");
        reg.add("somnisense.storage.root", () -> tempStorageRoot.toAbsolutePath().toString());
        reg.add("somnisense.security.local-jwt-secret", () -> "m3c-i3-local-jwt-hmac-secret-0123456789abcdef");
        reg.add("somnisense.inference.enabled", () -> "true");
        reg.add("somnisense.inference.base-url", () -> "http://127.0.0.1:" + fastApiPort);
        reg.add("somnisense.inference.internal-service-token", () -> TEST_INTERNAL_TOKEN);
        reg.add("somnisense.security.oidc.enabled", () -> "true");
        reg.add("somnisense.security.oidc.issuer-uri", () -> issuerUri);
        reg.add("somnisense.security.oidc.authorization-uri", () -> issuerUri + "/protocol/openid-connect/auth");
        reg.add("somnisense.security.oidc.token-uri", () -> issuerUri + "/protocol/openid-connect/token");
        reg.add("somnisense.security.oidc.jwk-set-uri", () -> issuerUri + "/protocol/openid-connect/certs");
        reg.add("somnisense.security.oidc.client-id", () -> CLIENT_ID);
        reg.add("somnisense.security.oidc.client-secret", () -> CLIENT_SECRET);
        reg.add("somnisense.security.oidc.expected-audience", () -> EXPECTED_AUDIENCE);
        reg.add("somnisense.security.oidc.redirect-uri", () -> "{baseUrl}/login/oauth2/code/{registrationId}");
        reg.add("somnisense.security.oidc.post-login-redirect-uri", () -> "http://localhost:5173/");
    }

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired PlatformTransactionManager txManager;
    @Autowired AuditService auditService;
    @Autowired IdentityLifecycleService identityLifecycleService;
    @Autowired RecordingSessionRepository sessionRepository;
    @Autowired SessionTenantMapRepository sessionTenantMapRepository;
    @Autowired SignalQualityAssessmentRepository qcRepository;
    @Autowired ModelVersionRepository modelVersionRepository;
    @Autowired PredictionRunRepository runRepository;
    @Autowired PredictedEventIntervalRepository eventRepository;
    @Autowired StreamAssetRepository streamAssetRepository;
    @Autowired BlobStoragePort blobStorage;
    @Autowired StreamValidator streamValidator;
    @Autowired FastApiInferenceClient fastApiClient;
    @Autowired AppProperties appProperties;
    @Autowired @Qualifier("inferenceExecutor") TaskExecutor inferenceExecutor;
    @Autowired TenantRepository tenantRepository;
    @Autowired ObjectProvider<TenantRepository> tenantRepositoryProvider;
    @Autowired ObjectProvider<SessionTenantMapRepository> sessionTenantMapRepositoryProvider;
    @Autowired InferenceOrchestrationService liveOrchestrationService;

    @Test
    void concurrentTenantsRequiresNewD2IsolationMembershipStatusAndTriggerContinuity() throws Exception {
        String adminJwt = mintLocalToken("m3c_admin", "system_admin");
        String resAJwt = mintLocalToken("m3c_res_a", "researcher_analyst");
        String resBJwt = mintLocalToken("m3c_res_b", "researcher_analyst");
        String revAJwt = mintLocalToken("m3c_rev_a", "clinician_reviewer");
        String patAJwt = mintLocalToken("m3c_pat_a", "patient");

        // Create Tenant B and grant m3c_res_b researcher_analyst in Tenant B
        MvcResult tRes = mockMvc.perform(post("/api/v1/admin/tenants")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tenantSlug\":\"m3c_tenant_b\",\"displayName\":\"M3C Tenant B\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        UUID tenantBId = UUID.fromString(objectMapper.readTree(tRes.getResponse().getContentAsString()).get("tenantId").asString());

        UUID resBUserId = DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(null, UUID.randomUUID(), "m3c_admin", List.of("ROLE_system_admin"), null, null),
                () -> new TransactionTemplate(txManager).execute(s -> jdbcTemplate.queryForObject(
                        "SELECT user_id FROM users WHERE oidc_subject = 'm3c_res_b'", UUID.class))
        );
        mockMvc.perform(put("/api/v1/admin/tenants/" + tenantBId + "/memberships")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":\"" + resBUserId + "\",\"tenantRole\":\"researcher_analyst\"}"))
                .andExpect(status().isOk());

        // AT-15: Create sessions -> relies strictly on V12 AFTER INSERT triggers (SessionService removed save calls!)
        String sessAId = createSession(resAJwt, null, "ADV_MESA_8101", "APSAA_V2");
        String sessBId = createSession(resBJwt, tenantBId, "ADV_MESA_8102", "APSAA_V2");

        // D2: Pure system_admin WITHOUT X-Tenant-ID sees 0 clinical sessions; WITH X-Tenant-ID sees only that tenant
        mockMvc.perform(get("/api/v1/sessions")
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));

        mockMvc.perform(get("/api/v1/sessions")
                        .header("Authorization", "Bearer " + adminJwt)
                        .header("X-Tenant-ID", tenantBId.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.sessionId=='" + sessBId + "')]").exists())
                .andExpect(jsonPath("$[?(@.sessionId=='" + sessAId + "')]").isEmpty());

        // Cross-tenant header spoofing by resA onto Tenant B returns 403 / 0 Tenant B rows (no role elevation!)
        mockMvc.perform(get("/api/v1/sessions/" + sessBId)
                        .header("Authorization", "Bearer " + resAJwt)
                        .header("X-Tenant-ID", tenantBId.toString()))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/sessions/" + sessBId)
                        .header("Authorization", "Bearer " + resAJwt))
                .andExpect(status().isForbidden());

        // Malformed X-Tenant-ID rejected 400 INVALID_TENANT_ID before clinical SQL
        mockMvc.perform(get("/api/v1/sessions")
                        .header("Authorization", "Bearer " + resAJwt)
                        .header("X-Tenant-ID", "not-a-valid-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("INVALID_TENANT_ID"));

        // Assigned reviewer sees ONLY assigned session; ROLE_patient denied base clinical routes
        mockMvc.perform(put("/api/v1/sessions/" + sessAId + "/assignments")
                        .header("Authorization", "Bearer " + resAJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reviewerSubject\":\"m3c_rev_a\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/sessions/" + sessAId)
                        .header("Authorization", "Bearer " + revAJwt))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/sessions")
                        .header("Authorization", "Bearer " + patAJwt))
                .andExpect(status().isForbidden());

        // Direct somnisense_app INSERT into session_tenant_map denied 42501
        try (Connection appConn = DriverManager.getConnection(postgres.getJdbcUrl(), "somnisense_app", "test_app_pwd");
             Statement st = appConn.createStatement()) {
            assertThatThrownBy(() -> st.executeUpdate(
                    "INSERT INTO session_tenant_map (session_id, tenant_id) VALUES ('" + sessAId + "', '" + tenantBId + "')"))
                    .isInstanceOf(SQLException.class)
                    .satisfies(ex -> assertThat(((SQLException) ex).getSQLState()).isEqualTo("42501"));
        }

        // AT-7: Pool >= 2 concurrent Tenant A & Tenant B queries + nested REQUIRES_NEW audit write preserving outer tid()
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Future<String> fa = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return mockMvc.perform(get("/api/v1/sessions/" + sessAId)
                                .header("Authorization", "Bearer " + resAJwt))
                        .andReturn().getResponse().getContentAsString();
            });
            Future<String> fb = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return mockMvc.perform(get("/api/v1/sessions/" + sessBId)
                                .header("Authorization", "Bearer " + resBJwt)
                                .header("X-Tenant-ID", tenantBId.toString()))
                        .andReturn().getResponse().getContentAsString();
            });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(objectMapper.readTree(fa.get(10, TimeUnit.SECONDS)).get("sessionId").asString()).isEqualTo(sessAId);
            assertThat(objectMapper.readTree(fb.get(10, TimeUnit.SECONDS)).get("sessionId").asString()).isEqualTo(sessBId);
        }

        DbContextHolder.runWithContextVoid(
                DbExecutionContext.authenticatedUser(
                        IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID, UUID.randomUUID(), "m3c_res_a",
                        List.of("ROLE_researcher_analyst"), null, null),
                () -> new TransactionTemplate(txManager).executeWithoutResult(status -> {
                    String beforeTid = jdbcTemplate.queryForObject("SELECT current_setting('somnisense.tenant_id', true)", String.class);
                    auditService.recordIndependent(null, "AT7_REQUIRES_NEW_TEST", "session:" + sessAId, DomainEnums.AuditOutcome.ALLOW);
                    String afterTid = jdbcTemplate.queryForObject("SELECT current_setting('somnisense.tenant_id', true)", String.class);
                    assertThat(afterTid).isEqualTo(beforeTid)
                            .isEqualTo(IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID.toString());
                    assertThat(sessionRepository.findWithPatientBySessionId(UUID.fromString(sessAId))).isPresent();
                })
        );
        DbContextHolder.clear();

        // AT-3: Inactive tenant membership denied on tenant B when suspended in DB
        DbContextHolder.runWithContextVoid(
                DbExecutionContext.authenticatedUser(null, UUID.randomUUID(), "m3c_admin", List.of("ROLE_system_admin"), null, null),
                () -> new TransactionTemplate(txManager).executeWithoutResult(status -> jdbcTemplate.update(
                        "UPDATE tenant_memberships SET membership_status = 'SUSPENDED' WHERE user_id = ? AND tenant_id = ?",
                        resBUserId, tenantBId))
        );
        mockMvc.perform(get("/api/v1/sessions/" + sessBId)
                        .header("Authorization", "Bearer " + resBJwt)
                        .header("X-Tenant-ID", tenantBId.toString()))
                .andExpect(status().isForbidden());

        // Registry & Audit controllers bind RLS TX cleanly: models visible to researcher, audit logs restricted to system_admin
        mockMvc.perform(get("/api/v1/models").header("Authorization", "Bearer " + resAJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.modelTag == 'P6B_Hardened6B_DualPath_PlattCal_PENDING')].activeForResearch",
                        org.hamcrest.Matchers.contains(false)));
        mockMvc.perform(get("/api/v1/audit-logs?limit=20").header("Authorization", "Bearer " + resAJwt))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/audit-logs?limit=20").header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].auditId").exists());
    }

    @Test
    void oidcReadOnlyRepeatLoginTargetedBffRevocationAndBackChannelLogoutWorkUnderRls() throws Exception {
        String adminJwt = mintLocalToken("m3c_bff_admin", "system_admin");

        // 1. Login User 1 and User 2 via real OIDC PKCE BFF flow
        Cookie sessionCookie1 = performOidcLogin("oidc-m3c-user-1", "sid-m3c-1", "Original Name One");
        Cookie sessionCookie2 = performOidcLogin("oidc-m3c-user-2", "sid-m3c-2", "Original Name Two");

        // Activate User 1 & User 2 and grant researcher_analyst
        UUID user1Id = findUserIdAsAdmin("oidc-m3c-user-1");
        UUID user2Id = findUserIdAsAdmin("oidc-m3c-user-2");
        activateAndGrantResearcher(adminJwt, user1Id);
        activateAndGrantResearcher(adminJwt, user2Id);

        // Repeat login for User 1 with altered IdP display_name -> MUST succeed read-only under V12 (no UPDATE users!)
        Cookie repeatCookie1 = performOidcLogin("oidc-m3c-user-1", "sid-m3c-1b", "Mutated IdP Name");
        String storedName = DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(null, UUID.randomUUID(), "m3c_bff_admin", List.of("ROLE_system_admin"), null, null),
                () -> new TransactionTemplate(txManager).execute(s -> jdbcTemplate.queryForObject(
                        "SELECT display_name FROM users WHERE user_id = ?", String.class, user1Id))
        );
        assertThat(storedName).isEqualTo("Original Name One");

        // Verify ROLE_system_admin cannot read BFF tables while ROLE_bff_session_store sees both users
        DbContextHolder.runWithContextVoid(
                DbExecutionContext.authenticatedUser(null, UUID.randomUUID(), "m3c_bff_admin", List.of("ROLE_system_admin"), null, null),
                () -> new TransactionTemplate(txManager).executeWithoutResult(s -> {
                    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM spring_session", Integer.class)).isZero();
                    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM oidc_provider_sessions", Integer.class)).isZero();
                    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM oauth2_authorized_client", Integer.class)).isZero();
                })
        );
        DbContextHolder.runWithContextVoid(
                DbExecutionContext.bffSessionStore(),
                () -> new TransactionTemplate(txManager).executeWithoutResult(s -> {
                    assertThat(jdbcTemplate.queryForObject(
                            "SELECT count(*) FROM oidc_provider_sessions WHERE principal_name = 'oidc-m3c-user-1'", Integer.class)).isGreaterThanOrEqualTo(1);
                    assertThat(jdbcTemplate.queryForObject(
                            "SELECT count(*) FROM oidc_provider_sessions WHERE principal_name = 'oidc-m3c-user-2'", Integer.class)).isEqualTo(1);
                })
        );

        // Suspend ONLY User 1 -> targeted revocation purges User 1 BFF rows while User 2 remains intact & logged in!
        mockMvc.perform(patch("/api/v1/admin/users/" + user1Id + "/status")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountStatus\":\"SUSPENDED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accountStatus").value("SUSPENDED"));

        mockMvc.perform(get("/api/v1/auth/me").cookie(repeatCookie1))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/sessions").cookie(sessionCookie2))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/auth/me").cookie(sessionCookie2))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.oidcSubject").value("oidc-m3c-user-2"));

        DbContextHolder.runWithContextVoid(
                DbExecutionContext.bffSessionStore(),
                () -> new TransactionTemplate(txManager).executeWithoutResult(s -> {
                    assertThat(jdbcTemplate.queryForObject(
                            "SELECT count(*) FROM spring_session WHERE principal_name = 'oidc-m3c-user-1'", Integer.class)).isZero();
                    assertThat(jdbcTemplate.queryForObject(
                            "SELECT count(*) FROM oidc_provider_sessions WHERE principal_name = 'oidc-m3c-user-1'", Integer.class)).isZero();
                    assertThat(jdbcTemplate.queryForObject(
                            "SELECT count(*) FROM oauth2_authorized_client WHERE principal_name = 'oidc-m3c-user-1'", Integer.class)).isZero();
                    assertThat(jdbcTemplate.queryForObject(
                            "SELECT count(*) FROM oidc_provider_sessions WHERE principal_name = 'oidc-m3c-user-2'", Integer.class)).isEqualTo(1);
                })
        );

        // Back-channel logout revokes User 2 cleanly under ROLE_bff_session_store
        JWTClaimsSet logoutClaims = new JWTClaimsSet.Builder()
                .issuer(issuerUri)
                .subject("oidc-m3c-user-2")
                .audience(List.of(CLIENT_ID))
                .issueTime(new Date())
                .jwtID(UUID.randomUUID().toString())
                .claim("events", Map.of("http://schemas.openid.net/event/backchannel-logout", Map.of()))
                .claim("sid", "sid-m3c-2")
                .build();
        SignedJWT logoutToken = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(rsaJwk.getKeyID()).build(), logoutClaims);
        logoutToken.sign(new RSASSASigner(rsaJwk));
        mockMvc.perform(post("/logout/connect/back-channel/keycloak")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("logout_token", logoutToken.serialize()))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/auth/me").cookie(sessionCookie2))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void asyncWorkerContextAndSingleShotPerTenantRecoveryWorkCleanlyUnderV12() throws Exception {
        String adminJwt = mintLocalToken("m3c_wrk_admin", "system_admin");
        String resAJwt = mintLocalToken("m3c_wrk_res_a", "researcher_analyst");
        String resBJwt = mintLocalToken("m3c_wrk_res_b", "researcher_analyst");

        MvcResult tRes = mockMvc.perform(post("/api/v1/admin/tenants")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tenantSlug\":\"m3c_worker_b\",\"displayName\":\"M3C Worker B\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        UUID tenantBId = UUID.fromString(objectMapper.readTree(tRes.getResponse().getContentAsString()).get("tenantId").asString());

        UUID resBId = findLocalUserId("m3c_wrk_res_b");
        mockMvc.perform(put("/api/v1/admin/tenants/" + tenantBId + "/memberships")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":\"" + resBId + "\",\"tenantRole\":\"researcher_analyst\"}"))
                .andExpect(status().isOk());

        // Upload + QC + run async inference on Tenant A session -> predicted_event_intervals saved BEFORE terminal state!
        String sessA = createSession(resAJwt, null, "ADV_SIM_8201", "SYNTHETIC_SIM");
        uploadStream(resAJwt, null, sessA, "RAW_AUDIO_WAV", "a.wav", buildValidPcm16Wav(4000, 1));
        uploadStream(resAJwt, null, sessA, "SPO2_1HZ_CSV", "s.csv", "t_rel_s,spo2_pct\n0,97.0\n1,96.5\n2,91.0\n".getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(post("/api/v1/sessions/" + sessA + "/finalize")
                        .header("Authorization", "Bearer " + resAJwt))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/sessions/" + sessA + "/quality-check")
                        .header("Authorization", "Bearer " + resAJwt))
                .andExpect(status().isCreated());
        MvcResult runRes = mockMvc.perform(post("/api/v1/sessions/" + sessA + "/runs")
                        .header("Authorization", "Bearer " + resAJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"operatingRegime\":\"MAXF1\",\"calibrationStatus\":\"CALIBRATED_TRAIN_ONLY\",\"applyQualitySafetyRules\":true}"))
                .andExpect(status().isAccepted())
                .andReturn();
        String completedRunId = objectMapper.readTree(runRes.getResponse().getContentAsString()).get("runId").asString();
        assertThat(pollRunUntilTerminal(resAJwt, null, sessA, completedRunId)).isEqualTo("COMPLETED");
        mockMvc.perform(get("/api/v1/sessions/" + sessA + "/runs/" + completedRunId + "/events")
                        .header("Authorization", "Bearer " + resAJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));

        // Live bean already ran ApplicationReadyEvent at startup -> 2nd invocation MUST be rejected!
        assertThatThrownBy(() -> liveOrchestrationService.recoverOrphanedRunsOnStartup())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already executed");

        // Seed orphaned INFERRING runs in BOTH Tenant A and Tenant B, then verify single-shot per-tenant recovery
        String sessB = createSession(resBJwt, tenantBId, "ADV_SIM_8202", "SYNTHETIC_SIM");
        UUID orphanA = seedOrphanRun(IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID, UUID.fromString(sessA), "m3c_wrk_res_a");
        UUID orphanB = seedOrphanRun(tenantBId, UUID.fromString(sessB), "m3c_wrk_res_b");

        InferenceOrchestrationService freshStartupInstance = new InferenceOrchestrationService(
                sessionRepository, streamAssetRepository, qcRepository, modelVersionRepository,
                runRepository, eventRepository, blobStorage, streamValidator, fastApiClient,
                auditService, appProperties, objectMapper, inferenceExecutor, txManager,
                tenantRepositoryProvider, sessionTenantMapRepositoryProvider
        );
        freshStartupInstance.recoverOrphanedRunsOnStartup();

        assertThat(readRunStatusInTenant(IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID, orphanA)).isEqualTo("FAILED:ORPHANED_BY_RESTART");
        assertThat(readRunStatusInTenant(tenantBId, orphanB)).isEqualTo("FAILED:ORPHANED_BY_RESTART");
        assertThat(readRunStatusInTenant(IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID, UUID.fromString(completedRunId)))
                .isEqualTo("COMPLETED:null");

        // Duplicate post-startup invocation on the fresh instance MUST also throw IllegalStateException
        assertThatThrownBy(freshStartupInstance::recoverOrphanedRunsOnStartup)
                .isInstanceOf(IllegalStateException.class);
    }

    private UUID seedOrphanRun(UUID tenantId, UUID sessionId, String actorSubject) {
        return DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(tenantId, UUID.randomUUID(), actorSubject, List.of("ROLE_researcher_analyst"), null, null),
                () -> new TransactionTemplate(txManager).execute(s -> {
                    RecordingSessionEntity sess = sessionRepository.findById(sessionId).orElseThrow();
                    ModelVersionEntity mv = modelVersionRepository.findByModelTag(TEST_MODEL_TAG).orElseThrow();
                    PredictionRunEntity run = new PredictionRunEntity(
                            sess, mv, DomainEnums.JobStatus.INFERRING, DomainEnums.CalibrationStatus.CALIBRATED_TRAIN_ONLY,
                            DomainEnums.SyncContract.CONTRACT_A_RETROSPECTIVE, DomainEnums.OperatingRegime.MAXF1,
                            "R6_Composite_Hardened6B", true, TEST_CAL_SHA, "{}");
                    return runRepository.saveAndFlush(run).getRunId();
                })
        );
    }

    private String readRunStatusInTenant(UUID tenantId, UUID runId) {
        return DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(tenantId, UUID.randomUUID(), "reader", List.of("ROLE_researcher_analyst"), null, null),
                () -> new TransactionTemplate(txManager).execute(s -> {
                    PredictionRunEntity r = runRepository.findById(runId).orElseThrow();
                    return r.getJobStatus().name() + ":" + r.getErrorCode();
                })
        );
    }

    private Cookie performOidcLogin(String sub, String sid, String displayName) throws Exception {
        NEXT_SUB.set(sub);
        NEXT_SID.set(sid);
        NEXT_NAME.set(displayName);
        MockHttpSession httpSession = new MockHttpSession();
        MvcResult authReq = mockMvc.perform(get("/oauth2/authorization/keycloak").session(httpSession))
                .andExpect(status().is3xxRedirection())
                .andReturn();
        String location = authReq.getResponse().getHeader("Location");
        Map<String, String> qs = parseForm(URI.create(location).getRawQuery());
        LAST_AUTH_NONCE.set(qs.get("nonce"));
        Cookie preAuthCookie = authReq.getResponse().getCookie("SOMNISENSE_SESSION");
        assertThat(preAuthCookie).isNotNull();
        MvcResult cbRes = mockMvc.perform(get("/login/oauth2/code/keycloak")
                        .session(httpSession)
                        .cookie(preAuthCookie)
                        .param("code", "auth-code-" + sub + "-" + sid)
                        .param("state", qs.get("state")))
                .andExpect(status().is3xxRedirection())
                .andReturn();
        Cookie cookie = cbRes.getResponse().getCookie("SOMNISENSE_SESSION");
        assertThat(cookie).isNotNull();
        return cookie;
    }

    private UUID findUserIdAsAdmin(String sub) {
        return DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(null, UUID.randomUUID(), "admin", List.of("ROLE_system_admin"), null, null),
                () -> new TransactionTemplate(txManager).execute(s -> jdbcTemplate.queryForObject(
                        "SELECT user_id FROM users WHERE oidc_issuer = ? AND oidc_subject = ?", UUID.class, issuerUri, sub))
        );
    }

    private UUID findLocalUserId(String sub) {
        return DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(null, UUID.randomUUID(), "admin", List.of("ROLE_system_admin"), null, null),
                () -> new TransactionTemplate(txManager).execute(s -> jdbcTemplate.queryForObject(
                        "SELECT user_id FROM users WHERE oidc_issuer = 'somnisense-local-dev' AND oidc_subject = ?", UUID.class, sub))
        );
    }

    private void activateAndGrantResearcher(String adminJwt, UUID userId) throws Exception {
        mockMvc.perform(patch("/api/v1/admin/users/" + userId + "/status")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountStatus\":\"ACTIVE\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(put("/api/v1/admin/tenants/" + IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID + "/memberships")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":\"" + userId + "\",\"tenantRole\":\"researcher_analyst\"}"))
                .andExpect(status().isOk());
    }

    private String mintLocalToken(String subject, String role) throws Exception {
        MvcResult res = mockMvc.perform(post("/dev-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\":\"" + subject + "\",\"roles\":[\"" + role + "\"]}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("accessToken").asString();
    }

    private String createSession(String jwt, UUID tenantId, String pseudonym, String cohort) throws Exception {
        var req = post("/api/v1/sessions")
                .header("Authorization", "Bearer " + jwt)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"patientPseudonym":"%s","cohortOrigin":"%s","syncContract":"CONTRACT_A_RETROSPECTIVE","syncSlope":1.0,"syncInterceptS":0.0,"durationSeconds":60.0}
                        """.formatted(pseudonym, cohort));
        if (tenantId != null) {
            req.header("X-Tenant-ID", tenantId.toString());
        }
        MvcResult res = mockMvc.perform(req).andExpect(status().isCreated()).andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("sessionId").asString();
    }

    private void uploadStream(String jwt, UUID tenantId, String sid, String kind, String filename, byte[] bytes) throws Exception {
        var req = multipartPut(sid, kind, filename, bytes).header("Authorization", "Bearer " + jwt);
        if (tenantId != null) {
            req.header("X-Tenant-ID", tenantId.toString());
        }
        mockMvc.perform(req).andExpect(status().isCreated());
    }

    private static org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder multipartPut(
            String sid, String kind, String filename, byte[] bytes) {
        return (org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder)
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .multipart("/api/v1/sessions/" + sid + "/streams/" + kind)
                        .file(new MockMultipartFile("file", filename, "application/octet-stream", bytes))
                        .with(r -> {
                            r.setMethod("PUT");
                            return r;
                        });
    }

    private String pollRunUntilTerminal(String jwt, UUID tenantId, String sid, String runId) throws Exception {
        for (int i = 0; i < 60; i++) {
            var req = get("/api/v1/sessions/" + sid + "/runs/" + runId).header("Authorization", "Bearer " + jwt);
            if (tenantId != null) {
                req.header("X-Tenant-ID", tenantId.toString());
            }
            MvcResult res = mockMvc.perform(req).andExpect(status().isOk()).andReturn();
            String st = objectMapper.readTree(res.getResponse().getContentAsString()).get("jobStatus").asString();
            if ("COMPLETED".equals(st) || "ABSTAINED_FULL".equals(st) || "FAILED".equals(st)) {
                return st;
            }
            TimeUnit.MILLISECONDS.sleep(100);
        }
        throw new AssertionError("Timed out polling run " + runId);
    }

    private static byte[] buildValidPcm16Wav(int sampleRate, int seconds) {
        int nSamples = sampleRate * seconds;
        int dataSize = nSamples * 2;
        ByteBuffer buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(36 + dataSize);
        buf.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        buf.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(16);
        buf.putShort((short) 1);
        buf.putShort((short) 1);
        buf.putInt(sampleRate);
        buf.putInt(sampleRate * 2);
        buf.putShort((short) 2);
        buf.putShort((short) 16);
        buf.put("data".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(dataSize);
        for (int i = 0; i < nSamples; i++) {
            buf.putShort((short) (Math.sin(2.0 * Math.PI * 220.0 * i / sampleRate) * 4000));
        }
        return buf.array();
    }

    private static Map<String, String> parseForm(String encoded) {
        Map<String, String> map = new LinkedHashMap<>();
        if (encoded == null || encoded.isBlank()) return map;
        for (String pair : encoded.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                map.put(
                        URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8)
                );
            }
        }
        return map;
    }

    private static String extractJsonString(String json, String field) {
        int idx = json.indexOf("\"" + field + "\"");
        if (idx < 0) return "";
        int colon = json.indexOf(':', idx);
        int q1 = json.indexOf('"', colon + 1);
        int q2 = json.indexOf('"', q1 + 1);
        return json.substring(q1 + 1, q2);
    }

    private static void sendJson(com.sun.net.httpserver.HttpExchange ex, int status, String json) throws java.io.IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (var os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
