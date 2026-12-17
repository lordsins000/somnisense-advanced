package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.PredictionRunEntity;
import com.somnisense.advanced.repository.AuditLogRepository;
import com.somnisense.advanced.repository.ModelVersionRepository;
import com.somnisense.advanced.repository.PredictionRunRepository;
import com.somnisense.advanced.repository.RecordingSessionRepository;
import com.somnisense.advanced.security.DbContextHolder;
import com.somnisense.advanced.security.DbExecutionContext;
import com.somnisense.advanced.service.IdentityLifecycleService;
import com.somnisense.advanced.service.InferenceOrchestrationService;
import jakarta.servlet.Filter;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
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
@Tag("real-runtime")
class M1C5HardeningIntegrationTest {

    private static final String TEST_SIM_TOKEN = "test-m1c5-simulator-secret-token-8091";
    private static final String TEST_INF_TOKEN = "test-m1c5-inference-secret-token-8090";

    @TempDir
    static Path tempStorageRoot;

    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("somnisense_advanced")
            .withUsername("somnisense_pg_admin")
            .withPassword("test_admin_pwd_123");

    static Process simulatorProcess;
    static Process inferenceProcess;
    static int simPort;
    static int infPort;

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
        simPort = findFreePort();
        infPort = findFreePort();
        simulatorProcess = startSimulatorProcess(simPort);
        inferenceProcess = startInferenceProcess(infPort);
        waitForHealth(simPort, "/internal/v1/health", TEST_SIM_TOKEN);
        waitForHealth(infPort, "/internal/v1/readiness", TEST_INF_TOKEN);
    }

    @AfterAll
    static void stopInfra() {
        for (Process p : new Process[]{simulatorProcess, inferenceProcess}) {
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
            }
        }
        postgres.stop();
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket ss = new ServerSocket(0)) {
            return ss.getLocalPort();
        }
    }

    private static Path resolvePythonExecutable(Path repoRoot, String serviceDir) {
        String envOverride = System.getenv("SOMNISENSE_PYTHON_EXE");
        if (envOverride != null && !envOverride.isBlank() && Files.isRegularFile(Path.of(envOverride.trim()))) {
            return Path.of(envOverride.trim());
        }
        boolean isWindows = System.getProperty("os.name", "").toLowerCase().contains("win");
        for (String relDir : new String[]{serviceDir, "inference_service", "simulator_service", ""}) {
            Path base = relDir.isEmpty() ? repoRoot.resolve(".venv") : repoRoot.resolve(relDir).resolve(".venv");
            Path candidate = isWindows
                    ? base.resolve("Scripts").resolve("python.exe")
                    : base.resolve("bin").resolve("python");
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return Path.of(isWindows ? "python" : "python3");
    }

    private static String resolveRuntimeBundlesRoot() {
        String prop = System.getProperty("somnisense.runtime.bundles.root");
        String configured = (prop != null && !prop.isBlank())
                ? prop.trim()
                : System.getenv("SOMNISENSE_RUNTIME_BUNDLES_ROOT");
        if (configured == null || configured.isBlank()) {
            throw new IllegalStateException(
                    "Explicit frozen M1 runtime bundles directory is required for @Tag(\"real-runtime\") tests: "
                            + "set -Dsomnisense.runtime.bundles.root=<path> or SOMNISENSE_RUNTIME_BUNDLES_ROOT=<path>.");
        }
        Path root = Path.of(configured.trim());
        Path manifest = root.resolve("P6B_Hardened6B_DualPath_PlattCal_v1").resolve("bundle_manifest.json");
        if (!Files.isDirectory(root) || !Files.isRegularFile(manifest)) {
            throw new IllegalStateException(
                    "Configured runtime bundles directory is missing P6B_Hardened6B_DualPath_PlattCal_v1/bundle_manifest.json: "
                            + root);
        }
        return root.toString();
    }

    private static Process startSimulatorProcess(int port) throws IOException {
        Path repoRoot = Path.of("").toAbsolutePath().getParent();
        Path pyExe = resolvePythonExecutable(repoRoot, "simulator_service");
        String pythonPath = repoRoot.resolve("simulator_service") + System.getProperty("path.separator") + repoRoot.resolve("simulator");
        ProcessBuilder pb = new ProcessBuilder(
                pyExe.toString(), "-m", "uvicorn", "somnisense_sim_service.main:create_app",
                "--factory", "--host", "127.0.0.1", "--port", String.valueOf(port), "--workers", "1", "--no-access-log");
        pb.directory(repoRoot.toFile());
        pb.environment().put("PYTHONPATH", pythonPath);
        pb.environment().put("SOMNISENSE_STORAGE_ROOT", tempStorageRoot.toAbsolutePath().toString());
        pb.environment().put("SOMNISENSE_SIMULATOR_HOST", "127.0.0.1");
        pb.environment().put("SOMNISENSE_SIMULATOR_PORT", String.valueOf(port));
        pb.environment().put("SOMNISENSE_SIMULATOR_SERVICE_TOKEN", TEST_SIM_TOKEN);
        pb.environment().put("SOMNISENSE_ALLOW_SYMLINKS", "false");
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(tempStorageRoot.resolve("sim-c5.log").toFile()));
        return pb.start();
    }

    private static Process startInferenceProcess(int port) throws IOException {
        Path repoRoot = Path.of("").toAbsolutePath().getParent();
        Path pyExe = resolvePythonExecutable(repoRoot, "inference_service");
        String pythonPath = repoRoot.resolve("inference_service") + System.getProperty("path.separator") + repoRoot.resolve("src");
        String bundlesRoot = resolveRuntimeBundlesRoot();
        ProcessBuilder pb = new ProcessBuilder(
                pyExe.toString(), "-m", "uvicorn", "somnisense_inference.main:create_app",
                "--factory", "--host", "127.0.0.1", "--port", String.valueOf(port), "--workers", "1");
        pb.directory(repoRoot.toFile());
        pb.environment().put("PYTHONPATH", pythonPath);
        pb.environment().put("SOMNISENSE_STORAGE_ROOT", tempStorageRoot.toAbsolutePath().toString());
        pb.environment().put("SOMNISENSE_RUNTIME_BUNDLES_ROOT", bundlesRoot);
        pb.environment().put("SOMNISENSE_ACTIVE_BUNDLE_ID", "P6B_Hardened6B_DualPath_PlattCal_v1");
        pb.environment().put("SOMNISENSE_HOST", "127.0.0.1");
        pb.environment().put("SOMNISENSE_PORT", String.valueOf(port));
        pb.environment().put("SOMNISENSE_INTERNAL_SERVICE_TOKEN", TEST_INF_TOKEN);
        pb.environment().put("SOMNISENSE_ALLOW_SYMLINKS", "false");
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(tempStorageRoot.resolve("inf-c5.log").toFile()));
        return pb.start();
    }

    private static void waitForHealth(int port, String path, String token) throws Exception {
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        long deadline = System.currentTimeMillis() + 30_000L;
        while (System.currentTimeMillis() < deadline) {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create("http://127.0.0.1:" + port + path))
                        .header("X-Internal-Service-Token", token)
                        .timeout(Duration.ofSeconds(2))
                        .GET()
                        .build();
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200) {
                    return;
                }
            } catch (Exception ignored) {
            }
            Thread.sleep(200);
        }
        throw new IllegalStateException("Service failed health check on port " + port + path);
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
        reg.add("somnisense.security.local-jwt-secret", () -> "m1c5-test-only-hmac-key-0123456789abcdef");
        reg.add("somnisense.simulator.enabled", () -> "true");
        reg.add("somnisense.simulator.base-url", () -> "http://127.0.0.1:" + simPort);
        reg.add("somnisense.simulator.simulator-service-token", () -> TEST_SIM_TOKEN);
        reg.add("somnisense.simulator.connect-timeout-seconds", () -> "2");
        reg.add("somnisense.simulator.request-timeout-seconds", () -> "10");
        reg.add("somnisense.inference.enabled", () -> "true");
        reg.add("somnisense.inference.base-url", () -> "http://127.0.0.1:" + infPort);
        reg.add("somnisense.inference.internal-service-token", () -> TEST_INF_TOKEN);
        reg.add("somnisense.inference.connect-timeout-seconds", () -> "2");
        reg.add("somnisense.inference.request-timeout-seconds", () -> "30");
    }

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired @Qualifier("springSecurityFilterChain") Filter springSecurityFilterChain;
    @Autowired AuditLogRepository auditLogRepository;
    @Autowired RecordingSessionRepository sessionRepository;
    @Autowired PredictionRunRepository runRepository;
    @Autowired ModelVersionRepository modelVersionRepository;
    @Autowired InferenceOrchestrationService orchestrationService;
    @Autowired DataSource dataSource;
    @Autowired org.springframework.transaction.PlatformTransactionManager txManager;

    @Test
    void uploadAuthorizationEnforcedBeforeStreamReadAcrossMultipartAndOctet() throws Exception {
        String ownerToken = obtainToken("owner_c5_up", "researcher_analyst");
        String otherToken = obtainToken("other_c5_up", "researcher_analyst");
        String reviewerToken = obtainToken("reviewer_c5_up", "clinician_reviewer");
        String sid = createSession(ownerToken, "ADV_SIM_9501", "CONTRACT_A_RETROSPECTIVE", 1.0, 0.0, 20.0);

        byte[] wav = buildHarmonicWavPcm16(4000, 10);

        // Unauthenticated -> 401
        mockMvc.perform(multipart("/api/v1/sessions/" + sid + "/streams/RAW_AUDIO_WAV")
                        .file(new MockMultipartFile("file", "a.wav", "audio/wav", wav))
                        .with(r -> { r.setMethod("PUT"); return r; }))
                .andExpect(status().isUnauthorized());

        // Non-owner and clinician_reviewer -> 403 via MockMvc
        mockMvc.perform(multipart("/api/v1/sessions/" + sid + "/streams/RAW_AUDIO_WAV")
                        .file(new MockMultipartFile("file", "a.wav", "audio/wav", wav))
                        .with(r -> { r.setMethod("PUT"); return r; })
                        .header("Authorization", "Bearer " + otherToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(multipart("/api/v1/sessions/" + sid + "/streams/RAW_AUDIO_WAV")
                        .file(new MockMultipartFile("file", "a.wav", "audio/wav", wav))
                        .with(r -> { r.setMethod("PUT"); return r; })
                        .header("Authorization", "Bearer " + reviewerToken))
                .andExpect(status().isForbidden());

        // Filter-chain proof: unauthorized multipart PUT is rejected (403) WITHOUT invoking servlet or reading stream
        for (String unauthorizedJwt : new String[]{otherToken, reviewerToken}) {
            MockHttpServletRequest req = new MockHttpServletRequest("PUT", "/api/v1/sessions/" + sid + "/streams/RAW_AUDIO_WAV") {
                @Override
                public ServletInputStream getInputStream() {
                    return new ServletInputStream() {
                        @Override public boolean isFinished() { return true; }
                        @Override public boolean isReady() { return false; }
                        @Override public void setReadListener(ReadListener readListener) {}
                        @Override public int read() {
                            throw new AssertionError("Multipart body stream must never be read for unauthorized PUT upload.");
                        }
                    };
                }
            };
            req.setContentType("multipart/form-data; boundary=----m1c5");
            req.addHeader("Authorization", "Bearer " + unauthorizedJwt);
            MockHttpServletResponse res = new MockHttpServletResponse();
            AtomicBoolean servletReached = new AtomicBoolean(false);
            springSecurityFilterChain.doFilter(req, res, (rq, rs) -> servletReached.set(true));
            assertThat(res.getStatus()).isEqualTo(403);
            assertThat(servletReached.get()).isFalse();
        }

        // Authorized owner multipart WAV and octet-stream CSV both succeed cleanly (201)
        mockMvc.perform(multipart("/api/v1/sessions/" + sid + "/streams/RAW_AUDIO_WAV")
                        .file(new MockMultipartFile("file", "a.wav", "audio/wav", wav))
                        .with(r -> { r.setMethod("PUT"); return r; })
                        .header("Authorization", "Bearer " + ownerToken))
                .andExpect(status().isCreated());
        mockMvc.perform(put("/api/v1/sessions/" + sid + "/streams/SPO2_1HZ_CSV")
                        .header("Authorization", "Bearer " + ownerToken)
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content(buildSpo2Csv(20)))
                .andExpect(status().isCreated());
    }

    @Test
    void preAllocationAudioSafetyGuardsV9LineageImmutabilityAndAuditSymmetry() throws Exception {
        String token = obtainToken("researcher_c5_main", "researcher_analyst");

        // 1. Sparse 48-hour SpO2 CSV + short 2s WAV: finalizes at 48h, rejected pre-allocation at QC (413)
        String sid48h = createSession(token, "ADV_SIM_9502", "CONTRACT_A_RETROSPECTIVE", 1.0005, 0.25, 172800.0);
        mockMvc.perform(multipart("/api/v1/sessions/" + sid48h + "/streams/RAW_AUDIO_WAV")
                        .file(new MockMultipartFile("file", "short.wav", "audio/wav", buildHarmonicWavPcm16(4000, 2)))
                        .with(r -> { r.setMethod("PUT"); return r; })
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isCreated());
        mockMvc.perform(put("/api/v1/sessions/" + sid48h + "/streams/SPO2_1HZ_CSV")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content("t_rel_s,spo2\n0.0,98.0\n172799.0,97.0\n".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/api/v1/sessions/" + sid48h + "/finalize").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/sessions/" + sid48h + "/quality-check").header("Authorization", "Bearer " + token))
                .andExpect(status().isContentTooLarge())
                .andExpect(jsonPath("$.errorCode").value("AUDIO_WORKLOAD_EXCEEDS_BUDGET"));

        // 2. Sparse 2-hour CSV + short 2s WAV (inside 144M cap): rejected 422 AUDIO_TIMELINE_SPARSE_OR_DISJOINT
        String sidSparse2h = createSession(token, "ADV_SIM_9503", "CONTRACT_A_RETROSPECTIVE", 1.001, 0.0, 7200.0);
        mockMvc.perform(put("/api/v1/sessions/" + sidSparse2h + "/streams/RAW_AUDIO_WAV")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content(buildHarmonicWavPcm16(4000, 2)))
                .andExpect(status().isCreated());
        mockMvc.perform(put("/api/v1/sessions/" + sidSparse2h + "/streams/SPO2_1HZ_CSV")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content("t_rel_s,spo2\n0.0,98.0\n7199.0,97.0\n".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/api/v1/sessions/" + sidSparse2h + "/finalize").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/sessions/" + sidSparse2h + "/quality-check").header("Authorization", "Bearer " + token))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errorCode").value("AUDIO_TIMELINE_SPARSE_OR_DISJOINT"));

        // 3. Finalization invalid duration/sync audit symmetry
        String sidBadDur = createSession(token, "ADV_SIM_9504", "CONTRACT_A_RETROSPECTIVE", 1.0, 0.0, 0.0);
        mockMvc.perform(post("/api/v1/sessions/" + sidBadDur + "/finalize").header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("INVALID_DURATION"));
        java.util.List<com.somnisense.advanced.domain.AuditLogEntity> audits = DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(
                        IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID,
                        null,
                        "m1c5-audit-verifier",
                        Set.of("ROLE_system_admin"),
                        null,
                        null
                ),
                () -> new org.springframework.transaction.support.TransactionTemplate(txManager)
                        .execute(s -> auditLogRepository.findAll())
        );
        assertThat(audits).anyMatch(a ->
                "SESSION_FINALIZE_INVALID_DURATION".equals(a.getActionType())
                        && a.getOutcome() == DomainEnums.AuditOutcome.DENY
                        && ("session:" + sidBadDur).equals(a.getTargetResource()));

        // 4. Normal supported affine workflow + deterministic QC secondary ordering + V9 lineage/terminal freeze + orphan recovery
        String sidOk = createSession(token, "ADV_SIM_9505", "CONTRACT_A_RETROSPECTIVE", 1.005, 0.25, 25.0);
        mockMvc.perform(put("/api/v1/sessions/" + sidOk + "/streams/RAW_AUDIO_WAV")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content(buildHarmonicWavPcm16(4000, 25)))
                .andExpect(status().isCreated());
        mockMvc.perform(put("/api/v1/sessions/" + sidOk + "/streams/SPO2_1HZ_CSV")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content(buildSpo2Csv(25)))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/api/v1/sessions/" + sidOk + "/finalize").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        String qc1 = objectMapper.readTree(
                mockMvc.perform(post("/api/v1/sessions/" + sidOk + "/quality-check").header("Authorization", "Bearer " + token))
                        .andExpect(status().isCreated())
                        .andReturn().getResponse().getContentAsString()
        ).get("qcId").asString();
        String qc2 = objectMapper.readTree(
                mockMvc.perform(post("/api/v1/sessions/" + sidOk + "/quality-check").header("Authorization", "Bearer " + token))
                        .andExpect(status().isCreated())
                        .andReturn().getResponse().getContentAsString()
        ).get("qcId").asString();
        JsonNode qcList = objectMapper.readTree(
                mockMvc.perform(get("/api/v1/sessions/" + sidOk + "/quality").header("Authorization", "Bearer " + token))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString()
        );
        assertThat(qcList.size()).isEqualTo(2);
        assertThat(qcList.get(0).get("qcId").asString()).isEqualTo(qc2);

        String runId = objectMapper.readTree(
                mockMvc.perform(post("/api/v1/sessions/" + sidOk + "/runs").header("Authorization", "Bearer " + token))
                        .andExpect(status().isAccepted())
                        .andReturn().getResponse().getContentAsString()
        ).get("runId").asString();
        JsonNode doneRun = pollRunUntilTerminal(token, sidOk, runId);
        assertThat(doneRun.get("jobStatus").asString()).isEqualTo("COMPLETED");
        assertThat(doneRun.get("qualityAssessmentId").asString()).isEqualTo(qc2);

        // V9 blocks updating terminal runs (even error_code) and configuration columns; orphan recovery still works cleanly
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try (var ctxPs = conn.prepareStatement(
                    "SELECT set_config('somnisense.tenant_id', '00000000-0000-4000-8000-000000000001', true), "
                            + "set_config('somnisense.actor_roles', 'ROLE_system_admin', true)")) {
                ctxPs.execute();
            }
            try (Statement st = conn.createStatement()) {
                var sp1 = conn.setSavepoint();
                assertThatThrownBy(() -> st.executeUpdate(
                        "UPDATE prediction_runs SET error_code = 'TAMPERED' WHERE run_id = '" + runId + "'"))
                        .hasMessageContaining("Cannot update terminal prediction run");
                conn.rollback(sp1);

                var sp2 = conn.setSavepoint();
                assertThatThrownBy(() -> st.executeUpdate(
                        "UPDATE prediction_runs SET quality_assessment_id = '" + qc1 + "' WHERE run_id = '" + runId + "'"))
                        .hasMessageContaining("Cannot modify immutable configuration or quality lineage");
                conn.rollback(sp2);
            }
            conn.rollback();
        }

        PredictionRunEntity orphanNullQc = DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(
                        IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID,
                        null,
                        "m1c5-seed",
                        Set.of("ROLE_system_admin"),
                        null,
                        null
                ),
                () -> new org.springframework.transaction.support.TransactionTemplate(txManager)
                        .execute(s -> runRepository.save(new PredictionRunEntity(
                                sessionRepository.findById(UUID.fromString(sidOk)).orElseThrow(),
                                modelVersionRepository.findByModelTag("P6B_Hardened6B_DualPath_PlattCal_v1").orElseThrow(),
                                DomainEnums.JobStatus.INFERRING,
                                DomainEnums.CalibrationStatus.CALIBRATED_TRAIN_ONLY,
                                DomainEnums.SyncContract.CONTRACT_A_RETROSPECTIVE,
                                DomainEnums.OperatingRegime.MAXF1,
                                "R6_Composite_Hardened6B",
                                true,
                                "c".repeat(64),
                                "{}"
                        )))
        );
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try (var ctxPs = conn.prepareStatement(
                    "SELECT set_config('somnisense.tenant_id', '00000000-0000-4000-8000-000000000001', true), "
                            + "set_config('somnisense.actor_roles', 'ROLE_system_admin', true)")) {
                ctxPs.execute();
            }
            try (Statement st = conn.createStatement()) {
                var sp3 = conn.setSavepoint();
                assertThatThrownBy(() -> st.executeUpdate(
                        "UPDATE prediction_runs SET quality_assessment_id = '" + qc2 + "' WHERE run_id = '" + orphanNullQc.getRunId() + "'"))
                        .hasMessageContaining("Cannot modify immutable configuration or quality lineage");
                conn.rollback(sp3);
            }
            conn.rollback();
        }
        orchestrationService.executeIdempotentRecoveryPass();
        PredictionRunEntity recovered = DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(
                        IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID,
                        null,
                        "researcher_c5_main",
                        Set.of("ROLE_researcher_analyst"),
                        null,
                        null
                ),
                () -> new org.springframework.transaction.support.TransactionTemplate(txManager)
                        .execute(s -> runRepository.findById(orphanNullQc.getRunId()).orElseThrow())
        );
        assertThat(recovered.getJobStatus()).isEqualTo(DomainEnums.JobStatus.FAILED);
        assertThat(recovered.getErrorCode()).isEqualTo("ORPHANED_BY_RESTART");
    }

    private JsonNode pollRunUntilTerminal(String jwt, String sid, String runId) throws Exception {
        for (int i = 0; i < 120; i++) {
            MvcResult res = mockMvc.perform(get("/api/v1/sessions/" + sid + "/runs/" + runId)
                            .header("Authorization", "Bearer " + jwt))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode node = objectMapper.readTree(res.getResponse().getContentAsString());
            String st = node.get("jobStatus").asString();
            if ("COMPLETED".equals(st) || "ABSTAINED_FULL".equals(st) || "FAILED".equals(st)) {
                return node;
            }
            TimeUnit.MILLISECONDS.sleep(100);
        }
        throw new AssertionError("Timed out polling run " + runId);
    }

    private String obtainToken(String subject, String role) throws Exception {
        MvcResult res = mockMvc.perform(post("/dev-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\":\"" + subject + "\",\"roles\":[\"" + role + "\"]}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("accessToken").asString();
    }

    private String createSession(
            String token, String pseudonym, String syncContract, double slope, double interceptS, double durationS
    ) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientPseudonym": "%s",
                                  "cohortOrigin": "SYNTHETIC_SIM",
                                  "syncContract": "%s",
                                  "syncSlope": %s,
                                  "syncInterceptS": %s,
                                  "durationSeconds": %s
                                }
                                """.formatted(pseudonym, syncContract, slope, interceptS, durationS)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("sessionId").asString();
    }

    private static byte[] buildHarmonicWavPcm16(int sampleRateHz, int durationSeconds) throws IOException {
        int n = sampleRateHz * durationSeconds;
        byte[] pcm = new byte[n * 2];
        ByteBuffer bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < n; i++) {
            bb.putShort((short) (3000.0 * Math.sin(2.0 * Math.PI * 220.0 * i / sampleRateHz)));
        }
        ByteBuffer hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        hdr.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        hdr.putInt(36 + pcm.length);
        hdr.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        hdr.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        hdr.putInt(16);
        hdr.putShort((short) 1);
        hdr.putShort((short) 1);
        hdr.putInt(sampleRateHz);
        hdr.putInt(sampleRateHz * 2);
        hdr.putShort((short) 2);
        hdr.putShort((short) 16);
        hdr.put("data".getBytes(StandardCharsets.US_ASCII));
        hdr.putInt(pcm.length);
        ByteArrayOutputStream out = new ByteArrayOutputStream(44 + pcm.length);
        out.write(hdr.array());
        out.write(pcm);
        return out.toByteArray();
    }

    private static byte[] buildSpo2Csv(int durationSeconds) {
        StringBuilder sb = new StringBuilder("t_rel_s,spo2\n");
        for (int s = 0; s < durationSeconds; s++) {
            sb.append(s).append(".0,").append(97.5 - 0.05 * s).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }
}
