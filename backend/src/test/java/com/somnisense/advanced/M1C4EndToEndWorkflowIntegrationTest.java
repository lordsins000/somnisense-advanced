package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.PredictionRunEntity;
import com.somnisense.advanced.repository.AuditLogRepository;
import com.somnisense.advanced.repository.PredictionRunRepository;
import com.somnisense.advanced.repository.RecordingSessionRepository;
import com.somnisense.advanced.repository.SignalQualityAssessmentRepository;
import com.somnisense.advanced.security.DbContextHolder;
import com.somnisense.advanced.security.DbExecutionContext;
import com.somnisense.advanced.service.IdentityLifecycleService;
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
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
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
@Tag("real-runtime")
class M1C4EndToEndWorkflowIntegrationTest {

    private static final String TEST_SIM_TOKEN = "test-m1c4-simulator-secret-token-8091";
    private static final String TEST_INF_TOKEN = "test-m1c4-inference-secret-token-8090";
    private static final String QUALIFIED_BUNDLE_SHA = "8c4b01697e95153748f55a6fc8c93f3fb1b5f14b391fb24a76343fa11eda7358";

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
    static void startFullStack() throws Exception {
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
    static void stopFullStack() {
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
                pyExe.toString(),
                "-m", "uvicorn",
                "somnisense_sim_service.main:create_app",
                "--factory",
                "--host", "127.0.0.1",
                "--port", String.valueOf(port),
                "--workers", "1",
                "--no-access-log"
        );
        pb.directory(repoRoot.toFile());
        pb.environment().put("PYTHONPATH", pythonPath);
        pb.environment().put("SOMNISENSE_STORAGE_ROOT", tempStorageRoot.toAbsolutePath().toString());
        pb.environment().put("SOMNISENSE_SIMULATOR_HOST", "127.0.0.1");
        pb.environment().put("SOMNISENSE_SIMULATOR_PORT", String.valueOf(port));
        pb.environment().put("SOMNISENSE_SIMULATOR_SERVICE_TOKEN", TEST_SIM_TOKEN);
        pb.environment().put("SOMNISENSE_ALLOW_SYMLINKS", "false");
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(tempStorageRoot.resolve("sim-service.log").toFile()));
        return pb.start();
    }

    private static Process startInferenceProcess(int port) throws IOException {
        Path repoRoot = Path.of("").toAbsolutePath().getParent();
        Path pyExe = resolvePythonExecutable(repoRoot, "inference_service");
        String pythonPath = repoRoot.resolve("inference_service") + System.getProperty("path.separator") + repoRoot.resolve("src");
        String bundlesRoot = resolveRuntimeBundlesRoot();
        ProcessBuilder pb = new ProcessBuilder(
                pyExe.toString(),
                "-m", "uvicorn",
                "somnisense_inference.main:create_app",
                "--factory",
                "--host", "127.0.0.1",
                "--port", String.valueOf(port),
                "--workers", "1"
        );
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
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(tempStorageRoot.resolve("inf-service.log").toFile()));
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
        reg.add("somnisense.security.local-jwt-secret", () -> "m1c4-test-only-hmac-key-0123456789abcdef");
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
    @Autowired PredictionRunRepository runRepository;
    @Autowired SignalQualityAssessmentRepository qcRepository;
    @Autowired RecordingSessionRepository sessionRepository;
    @Autowired AuditLogRepository auditLogRepository;
    @Autowired DataSource dataSource;
    @Autowired org.springframework.transaction.PlatformTransactionManager txManager;

    @Test
    void fullRealCrossServiceWorkflowCleanAbstainedPartialModalityAndTamperGates() throws Exception {
        String tokenA = obtainToken("researcher_c4_a", "researcher_analyst");
        String tokenB = obtainToken("researcher_c4_b", "researcher_analyst");
        String reviewer = obtainToken("reviewer_c4", "clinician_reviewer");

        // --- 1. Clean Synthetic Multimodal Session (40s) ---
        String sidClean = createSession(tokenA, "ADV_SIM_8401", "SYNTHETIC_SIM", "CONTRACT_A_RETROSPECTIVE", 40.0);
        uploadStream(tokenA, sidClean, "RAW_AUDIO_WAV", "clean.wav", buildHarmonicWavPcm16(4000, 40));
        uploadStream(tokenA, sidClean, "SPO2_1HZ_CSV", "clean.csv", buildSpo2Csv(40, false, false));

        // Readiness gate: unfinalized session rejects both quality-check and inference
        mockMvc.perform(post("/api/v1/sessions/" + sidClean + "/quality-check")
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("SESSION_NOT_FINALIZED"));
        mockMvc.perform(post("/api/v1/sessions/" + sidClean + "/runs")
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("SESSION_NOT_FINALIZED"));

        // Finalize atomically via V7 + :8091 inspect
        mockMvc.perform(post("/api/v1/sessions/" + sidClean + "/finalize")
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.provenance").value("SYNTHETIC_FIXTURE"));

        // Explicit playback lifecycle on :8091 must NEVER launch inference
        String pid = objectMapper.readTree(
                mockMvc.perform(post("/api/v1/sessions/" + sidClean + "/simulator/playbacks")
                                .header("Authorization", "Bearer " + tokenA)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{}"))
                        .andExpect(status().isCreated())
                        .andReturn().getResponse().getContentAsString()
        ).get("playbackId").asString();
        mockMvc.perform(post("/api/v1/sessions/" + sidClean + "/simulator/playbacks/" + pid + "/control")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"play\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/sessions/" + sidClean + "/simulator/playbacks/" + pid + "/control")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"pause\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/sessions/" + sidClean + "/simulator/playbacks/" + pid + "/control")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"seek\",\"targetS\":5.0}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/sessions/" + sidClean + "/simulator/playbacks/" + pid + "/window")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"windowS\":2.0}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/sessions/" + sidClean + "/simulator/playbacks/" + pid + "/control")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"stop\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/sessions/" + sidClean + "/simulator/playbacks/" + pid + "/control")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"finalize\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(delete("/api/v1/sessions/" + sidClean + "/simulator/playbacks/" + pid)
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isNoContent());

        // Still 0 quality assessments and 0 inference runs after playback!
        assertThat(qcRepository.findAllBySession_SessionIdOrderByAssessedAtDescQcIdDesc(UUID.fromString(sidClean))).isEmpty();
        assertThat(runRepository.findAllBySession_SessionIdOrderByCreatedAtDesc(UUID.fromString(sidClean))).isEmpty();

        // Explicit inference before quality-check is rejected cleanly
        mockMvc.perform(post("/api/v1/sessions/" + sidClean + "/runs")
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("QUALITY_ASSESSMENT_REQUIRED"));

        // Access control: cross-owner and clinician_reviewer denied on QC & inference
        mockMvc.perform(post("/api/v1/sessions/" + sidClean + "/quality-check").header("Authorization", "Bearer " + tokenB))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/sessions/" + sidClean + "/quality-check").header("Authorization", "Bearer " + reviewer))
                .andExpect(status().isForbidden());

        // Real quality assessment via FastAPI :8090
        MvcResult qcRes = mockMvc.perform(post("/api/v1/sessions/" + sidClean + "/quality-check")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"qcRuleProfile\":\"R6_Composite_Hardened6B\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.provenance").value("SYNTHETIC_FIXTURE"))
                .andExpect(jsonPath("$.syncContract").value("CONTRACT_A_RETROSPECTIVE"))
                .andExpect(jsonPath("$.validAudioPct").value(100.0))
                .andExpect(jsonPath("$.validSpo2Pct").value(100.0))
                .andReturn();
        String qcId = objectMapper.readTree(qcRes.getResponse().getContentAsString()).get("qcId").asString();

        // Real explicit P6B inference via FastAPI :8090
        MvcResult runEnq = mockMvc.perform(post("/api/v1/sessions/" + sidClean + "/runs")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"operatingRegime\":\"MAXF1\",\"calibrationMode\":\"CALIBRATED_TRAIN_ONLY\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.jobStatus").value("QUEUED"))
                .andExpect(jsonPath("$.provenance").value("SYNTHETIC_FIXTURE"))
                .andExpect(jsonPath("$.bundleSha256").value(QUALIFIED_BUNDLE_SHA))
                .andExpect(jsonPath("$.qualityAssessmentId").value(qcId))
                .andReturn();
        String runId = objectMapper.readTree(runEnq.getResponse().getContentAsString()).get("runId").asString();

        JsonNode runTerminal = pollRunUntilTerminal(tokenA, sidClean, runId);
        assertThat(runTerminal.get("jobStatus").asString()).isEqualTo("COMPLETED");
        assertThat(runTerminal.get("provenance").asString()).isEqualTo("SYNTHETIC_FIXTURE");
        assertThat(runTerminal.get("provenanceLabel").asString()).contains("SYNTHETIC FIXTURE");
        assertThat(runTerminal.get("bundleSha256").asString()).isEqualTo(QUALIFIED_BUNDLE_SHA);
        assertThat(runTerminal.get("qualityAssessmentId").asString()).isEqualTo(qcId);
        assertThat(runTerminal.get("outputNpzSha256").asString()).hasSize(64);
        assertThat(runTerminal.get("abstainPct").asDouble()).isEqualTo(0.0);

        mockMvc.perform(get("/api/v1/sessions/" + sidClean + "/runs/" + runId + "/events")
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/sessions/" + sidClean + "/runs/" + runId + "/timeline?startS=0&endS=20")
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessionId").value(sidClean))
                .andExpect(jsonPath("$.provenance").value("SYNTHETIC_FIXTURE"))
                .andExpect(jsonPath("$.bundleSha256").value(QUALIFIED_BUNDLE_SHA))
                .andExpect(jsonPath("$.qualityAssessmentId").value(qcId))
                .andExpect(jsonPath("$.nPoints").value(20));

        // Corrupt output .npz artifact -> timeline endpoint MUST fail closed with STORAGE_CHECKSUM_MISMATCH
        String outputNpzKey = DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(
                        IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID,
                        null,
                        "researcher_c4_a",
                        Set.of("ROLE_researcher_analyst"),
                        null,
                        null
                ),
                () -> new org.springframework.transaction.support.TransactionTemplate(txManager)
                        .execute(s -> runRepository.findById(UUID.fromString(runId))
                                .orElseThrow()
                                .getOutputNpzKey())
        );
        assertThat(outputNpzKey).isNotBlank();
        Path npzPath = tempStorageRoot.resolve(outputNpzKey);
        byte[] npzBytes = Files.readAllBytes(npzPath);
        npzBytes[npzBytes.length - 1] ^= 0x33;
        Files.write(npzPath, npzBytes);
        mockMvc.perform(get("/api/v1/sessions/" + sidClean + "/runs/" + runId + "/timeline")
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.errorCode").value("STORAGE_CHECKSUM_MISMATCH"));

        // --- 2. Poor Signal Quality / Full Abstention (White noise WAV + All-NaN CSV) ---
        String sidAbs = createSession(tokenA, "ADV_SIM_8402", "SYNTHETIC_SIM", "CONTRACT_A_RETROSPECTIVE", 35.0);
        uploadStream(tokenA, sidAbs, "RAW_AUDIO_WAV", "noise.wav", buildWhiteNoiseWavPcm16(4000, 35));
        uploadStream(tokenA, sidAbs, "SPO2_1HZ_CSV", "nan.csv", buildSpo2Csv(35, true, false));
        mockMvc.perform(post("/api/v1/sessions/" + sidAbs + "/finalize").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/sessions/" + sidAbs + "/quality-check").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.validSpo2Pct").value(0.0));

        String absRunId = objectMapper.readTree(
                mockMvc.perform(post("/api/v1/sessions/" + sidAbs + "/runs").header("Authorization", "Bearer " + tokenA))
                        .andExpect(status().isAccepted())
                        .andReturn().getResponse().getContentAsString()
        ).get("runId").asString();
        JsonNode absDone = pollRunUntilTerminal(tokenA, sidAbs, absRunId);
        assertThat(absDone.get("jobStatus").asString()).isEqualTo("ABSTAINED_FULL");
        assertThat(absDone.get("abstainPct").asDouble()).isEqualTo(100.0);
        mockMvc.perform(get("/api/v1/sessions/" + sidAbs + "/runs/" + absRunId + "/events").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        MvcResult absTl = mockMvc.perform(get("/api/v1/sessions/" + sidAbs + "/runs/" + absRunId + "/timeline?startS=0&endS=5")
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode absProbs = objectMapper.readTree(absTl.getResponse().getContentAsString()).get("prob1hz");
        for (int i = 0; i < absProbs.size(); i++) {
            assertThat(absProbs.get(i).isNull()).isTrue();
        }

        // --- 3. Missing Audio Modality + Partial SpO2 Abstention ---
        String sidPartial = createSession(tokenA, "ADV_SIM_8403", "SYNTHETIC_SIM", "CONTRACT_A_RETROSPECTIVE", 30.0);
        uploadStream(tokenA, sidPartial, "SPO2_1HZ_CSV", "partial.csv", buildSpo2Csv(30, false, true));
        mockMvc.perform(post("/api/v1/sessions/" + sidPartial + "/finalize").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/sessions/" + sidPartial + "/quality-check").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.validAudioPct").value(0.0));
        String partialRunId = objectMapper.readTree(
                mockMvc.perform(post("/api/v1/sessions/" + sidPartial + "/runs").header("Authorization", "Bearer " + tokenA))
                        .andExpect(status().isAccepted())
                        .andReturn().getResponse().getContentAsString()
        ).get("runId").asString();
        JsonNode partialDone = pollRunUntilTerminal(tokenA, sidPartial, partialRunId);
        assertThat(partialDone.get("jobStatus").asString()).isEqualTo("COMPLETED");
        assertThat(partialDone.get("abstainPct").asDouble()).isGreaterThan(0.0).isLessThan(100.0);
        assertThat(partialDone.get("meanGateAudio").asDouble()).isEqualTo(0.0);
        MvcResult partialTl = mockMvc.perform(get("/api/v1/sessions/" + sidPartial + "/runs/" + partialRunId + "/timeline?startS=0&endS=12")
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode pJson = objectMapper.readTree(partialTl.getResponse().getContentAsString());
        assertThat(pJson.get("abstainMask").get(5).asBoolean()).isTrue();
        assertThat(pJson.get("prob1hz").get(5).isNull()).isTrue();
        assertThat(pJson.get("abstainMask").get(0).asBoolean()).isFalse();
        assertThat(pJson.get("prob1hz").get(0).isNumber()).isTrue();

        // --- 4. Post-Finalization Source Tamper Rejected on QC and Inference ---
        String sidTamper = createSession(tokenA, "ADV_SIM_8404", "SYNTHETIC_SIM", "CONTRACT_A_RETROSPECTIVE", 10.0);
        uploadStream(tokenA, sidTamper, "RAW_AUDIO_WAV", "t.wav", buildHarmonicWavPcm16(4000, 10));
        uploadStream(tokenA, sidTamper, "SPO2_1HZ_CSV", "t.csv", buildSpo2Csv(10, false, false));
        mockMvc.perform(post("/api/v1/sessions/" + sidTamper + "/finalize").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk());
        Path storedWav = Files.walk(tempStorageRoot.resolve("sessions").resolve(sidTamper))
                .filter(p -> p.getFileName().toString().endsWith("_RAW_AUDIO_WAV"))
                .findFirst().orElseThrow();
        byte[] tampered = Files.readAllBytes(storedWav);
        tampered[tampered.length - 1] ^= 0x7F;
        Files.write(storedWav, tampered);
        mockMvc.perform(post("/api/v1/sessions/" + sidTamper + "/quality-check").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.errorCode").value("STORAGE_CHECKSUM_MISMATCH"));
    }

    @Test
    void qualityAndInferenceServiceUnavailableFailsCleanlyWithoutFabricatedResults() throws Exception {
        String token = obtainToken("researcher_c4_down", "researcher_analyst");
        String sid = createSession(token, "ADV_SIM_8405", "SYNTHETIC_SIM", "CONTRACT_A_RETROSPECTIVE", 20.0);
        uploadStream(token, sid, "RAW_AUDIO_WAV", "w.wav", buildHarmonicWavPcm16(4000, 20));
        uploadStream(token, sid, "SPO2_1HZ_CSV", "s.csv", buildSpo2Csv(20, false, false));
        mockMvc.perform(post("/api/v1/sessions/" + sid + "/finalize").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/sessions/" + sid + "/quality-check").header("Authorization", "Bearer " + token))
                .andExpect(status().isCreated());

        // Shut down real :8090 inference process -> /quality-check returns 504 & /runs transitions FAILED cleanly
        inferenceProcess.destroyForcibly();
        inferenceProcess.waitFor();
        try {
            mockMvc.perform(post("/api/v1/sessions/" + sid + "/quality-check").header("Authorization", "Bearer " + token))
                    .andExpect(status().isGatewayTimeout())
                    .andExpect(jsonPath("$.errorCode").value("INFERENCE_SERVICE_UNREACHABLE_OR_TIMEOUT"));

            String runId = objectMapper.readTree(
                    mockMvc.perform(post("/api/v1/sessions/" + sid + "/runs").header("Authorization", "Bearer " + token))
                            .andExpect(status().isAccepted())
                            .andReturn().getResponse().getContentAsString()
            ).get("runId").asString();
            JsonNode failedRun = pollRunUntilTerminal(token, sid, runId);
            assertThat(failedRun.get("jobStatus").asString()).isEqualTo("FAILED");
            assertThat(failedRun.get("errorCode").asString()).isEqualTo("INFERENCE_SERVICE_UNREACHABLE_OR_TIMEOUT");

            PredictionRunEntity entity = DbContextHolder.runWithContext(
                    DbExecutionContext.authenticatedUser(
                            IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID,
                            null,
                            "researcher_c4_down",
                            Set.of("ROLE_researcher_analyst"),
                            null,
                            null
                    ),
                    () -> new org.springframework.transaction.support.TransactionTemplate(txManager)
                            .execute(s -> runRepository.findById(UUID.fromString(runId)).orElseThrow())
            );
            assertThat(entity.getOutputNpzKey()).isNull();
        } finally {
            inferenceProcess = startInferenceProcess(infPort);
            waitForHealth(infPort, "/internal/v1/readiness", TEST_INF_TOKEN);
        }

        // Terminal run failure transitions the sole-run session to FAILED cleanly; verify same-session retry rejects 409 SESSION_NOT_ELIGIBLE
        // while a fresh session succeeds cleanly after :8090 recovery
        mockMvc.perform(post("/api/v1/sessions/" + sid + "/runs").header("Authorization", "Bearer " + token))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("SESSION_NOT_ELIGIBLE"));

        String sidRecovered = createSession(token, "ADV_SIM_8406", "SYNTHETIC_SIM", "CONTRACT_A_RETROSPECTIVE", 20.0);
        uploadStream(token, sidRecovered, "RAW_AUDIO_WAV", "w.wav", buildHarmonicWavPcm16(4000, 20));
        uploadStream(token, sidRecovered, "SPO2_1HZ_CSV", "s.csv", buildSpo2Csv(20, false, false));
        mockMvc.perform(post("/api/v1/sessions/" + sidRecovered + "/finalize").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/sessions/" + sidRecovered + "/quality-check").header("Authorization", "Bearer " + token))
                .andExpect(status().isCreated());
        String retryRunId = objectMapper.readTree(
                mockMvc.perform(post("/api/v1/sessions/" + sidRecovered + "/runs").header("Authorization", "Bearer " + token))
                        .andExpect(status().isAccepted())
                        .andReturn().getResponse().getContentAsString()
        ).get("runId").asString();
        JsonNode retryRun = pollRunUntilTerminal(token, sidRecovered, retryRunId);
        assertThat(retryRun.get("jobStatus").asString()).isEqualTo("COMPLETED");
        assertThat(retryRun.get("errorCode").isNull()).isTrue();
    }

    @Test
    void robustnessSecurityMatrixAudioOnlyRealProvenanceBolaAndV8Constraints() throws Exception {
        String tokenA = obtainToken("researcher_c4_sec_a", "researcher_analyst");
        String tokenB = obtainToken("researcher_c4_sec_b", "researcher_analyst");
        String assignedReviewer = obtainToken("reviewer_c4_assigned", "clinician_reviewer");
        String unassignedReviewer = obtainToken("reviewer_c4_other", "clinician_reviewer");
        String admin = obtainToken("admin_c4_audit", "system_admin");

        // 1. REAL_RECORDING provenance + audio-only modality through finalize -> QC -> inference -> timeline
        String sidRealAudio = createSession(tokenA, "ADV_APSAA_8401", "APSAA_V2", "CONTRACT_A_RETROSPECTIVE", 20.0);
        uploadStream(tokenA, sidRealAudio, "RAW_AUDIO_WAV", "real_audio.wav", buildHarmonicWavPcm16(4000, 20));
        mockMvc.perform(post("/api/v1/sessions/" + sidRealAudio + "/finalize").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.provenance").value("REAL_RECORDING"))
                .andExpect(jsonPath("$.provenanceLabel").value("REAL RECORDING - NON-CLINICAL RESEARCH PROTOTYPE"));

        MvcResult qcAudioOnly = mockMvc.perform(post("/api/v1/sessions/" + sidRealAudio + "/quality-check")
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.provenance").value("REAL_RECORDING"))
                .andExpect(jsonPath("$.provenanceLabel").value("REAL RECORDING - NON-CLINICAL RESEARCH PROTOTYPE"))
                .andExpect(jsonPath("$.validAudioPct").value(100.0))
                .andExpect(jsonPath("$.validSpo2Pct").value(0.0))
                .andReturn();
        String audioOnlyQcId = objectMapper.readTree(qcAudioOnly.getResponse().getContentAsString()).get("qcId").asString();

        String audioOnlyRunId = objectMapper.readTree(
                mockMvc.perform(post("/api/v1/sessions/" + sidRealAudio + "/runs").header("Authorization", "Bearer " + tokenA))
                        .andExpect(status().isAccepted())
                        .andReturn().getResponse().getContentAsString()
        ).get("runId").asString();
        JsonNode audioOnlyRun = pollRunUntilTerminal(tokenA, sidRealAudio, audioOnlyRunId);
        assertThat(audioOnlyRun.get("provenance").asString()).isEqualTo("REAL_RECORDING");
        assertThat(audioOnlyRun.get("provenanceLabel").asString()).isEqualTo("REAL RECORDING - NON-CLINICAL RESEARCH PROTOTYPE");
        assertThat(audioOnlyRun.get("qualityAssessmentId").asString()).isEqualTo(audioOnlyQcId);
        assertThat(audioOnlyRun.get("jobStatus").asString()).isEqualTo("COMPLETED");
        assertThat(audioOnlyRun.get("meanGatePhys").asDouble()).isEqualTo(0.0);

        mockMvc.perform(get("/api/v1/sessions/" + sidRealAudio + "/runs/" + audioOnlyRunId + "/timeline")
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.provenance").value("REAL_RECORDING"))
                .andExpect(jsonPath("$.qualityAssessmentId").value(audioOnlyQcId));

        // 2. Assign reviewer + verify BOLA matrix & cross-session runId isolation
        mockMvc.perform(put("/api/v1/sessions/" + sidRealAudio + "/assignments")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reviewerSubject\":\"reviewer_c4_assigned\"}"))
                .andExpect(status().isOk());

        for (String readPath : new String[]{
                "/api/v1/sessions/" + sidRealAudio + "/quality",
                "/api/v1/sessions/" + sidRealAudio + "/runs",
                "/api/v1/sessions/" + sidRealAudio + "/runs/" + audioOnlyRunId,
                "/api/v1/sessions/" + sidRealAudio + "/runs/" + audioOnlyRunId + "/events",
                "/api/v1/sessions/" + sidRealAudio + "/runs/" + audioOnlyRunId + "/timeline"
        }) {
            mockMvc.perform(get(readPath).header("Authorization", "Bearer " + assignedReviewer)).andExpect(status().isOk());
            // D2: system_admin without active X-Tenant-ID receives 404 under FORCE RLS; explicit X-Tenant-ID grants tenant-scoped read
            mockMvc.perform(get(readPath).header("Authorization", "Bearer " + admin)).andExpect(status().isNotFound());
            mockMvc.perform(get(readPath)
                            .header("Authorization", "Bearer " + admin)
                            .header("X-Tenant-ID", IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID.toString()))
                    .andExpect(status().isOk());
            mockMvc.perform(get(readPath).header("Authorization", "Bearer " + unassignedReviewer)).andExpect(status().isForbidden());
            mockMvc.perform(get(readPath).header("Authorization", "Bearer " + tokenB)).andExpect(status().isForbidden());
        }
        mockMvc.perform(post("/api/v1/sessions/" + sidRealAudio + "/runs").header("Authorization", "Bearer " + assignedReviewer))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/sessions/" + sidRealAudio + "/simulator/playbacks")
                        .header("Authorization", "Bearer " + assignedReviewer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden());

        String sidB = createSession(tokenB, "ADV_SIM_8410", "SYNTHETIC_SIM", "CONTRACT_A_RETROSPECTIVE", 20.0);
        mockMvc.perform(get("/api/v1/sessions/" + sidB + "/runs/" + audioOnlyRunId).header("Authorization", "Bearer " + tokenB))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("RUN_NOT_FOUND"));

        // 3. Invalid sync parameters (1e308 overflow) and CONTRACT_B / UNSYNCHRONIZED rejections
        mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientPseudonym":"ADV_SIM_8411","cohortOrigin":"SYNTHETIC_SIM","syncContract":"CONTRACT_A_RETROSPECTIVE","syncSlope":1e308,"syncInterceptS":0.0,"durationSeconds":20.0}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("INVALID_SYNC_SLOPE"));

        String sidUnsync = createSession(tokenA, "ADV_SIM_8412", "SYNTHETIC_SIM", "UNSYNCHRONIZED", 20.0);
        mockMvc.perform(post("/api/v1/sessions/" + sidUnsync + "/finalize").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("UNAPPROVED_SYNC_CONTRACT"));
        mockMvc.perform(post("/api/v1/sessions/" + sidUnsync + "/quality-check").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("UNAPPROVED_SYNC_CONTRACT"));

        // 4. Post-QC pre-inference source WAV tampering -> 500 STORAGE_CHECKSUM_MISMATCH + audit log recorded
        String sidPostQcTamper = createSession(tokenA, "ADV_SIM_8413", "SYNTHETIC_SIM", "CONTRACT_A_RETROSPECTIVE", 20.0);
        uploadStream(tokenA, sidPostQcTamper, "RAW_AUDIO_WAV", "wav.wav", buildHarmonicWavPcm16(4000, 20));
        uploadStream(tokenA, sidPostQcTamper, "SPO2_1HZ_CSV", "csv.csv", buildSpo2Csv(20, false, false));
        mockMvc.perform(post("/api/v1/sessions/" + sidPostQcTamper + "/finalize").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/sessions/" + sidPostQcTamper + "/quality-check").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isCreated());
        Path wavPath = Files.walk(tempStorageRoot.resolve("sessions").resolve(sidPostQcTamper))
                .filter(p -> p.getFileName().toString().endsWith("_RAW_AUDIO_WAV"))
                .findFirst().orElseThrow();
        byte[] tampered = Files.readAllBytes(wavPath);
        tampered[tampered.length - 1] ^= 0x55;
        Files.write(wavPath, tampered);
        mockMvc.perform(post("/api/v1/sessions/" + sidPostQcTamper + "/runs").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.errorCode").value("STORAGE_CHECKSUM_MISMATCH"));
        var adminRlsCtx = DbExecutionContext.authenticatedUser(
                IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID,
                null,
                "admin_c4_audit",
                Set.of("ROLE_system_admin"),
                null,
                null
        );
        var auditRows = DbContextHolder.runWithContext(adminRlsCtx, () ->
                new org.springframework.transaction.support.TransactionTemplate(txManager)
                        .execute(s -> auditLogRepository.findAll()));
        assertThat(auditRows).anyMatch(a ->
                "RUN_ENQUEUE_CHECKSUM_FAIL".equals(a.getActionType())
                        && a.getOutcome() == DomainEnums.AuditOutcome.ERROR
                        && ("session:" + sidPostQcTamper).equals(a.getTargetResource()));

        // 5. Purged / ARCHIVED session rejects QC and inference with 409 SESSION_NOT_ELIGIBLE
        DbContextHolder.runWithContextVoid(adminRlsCtx, () ->
                new org.springframework.transaction.support.TransactionTemplate(txManager).executeWithoutResult(s -> {
                    Connection conn = org.springframework.jdbc.datasource.DataSourceUtils.getConnection(dataSource);
                    try (Statement st = conn.createStatement()) {
                        int updated = st.executeUpdate("UPDATE recording_sessions SET lifecycle_status = 'ARCHIVED', purged_at = NOW() WHERE session_id = '" + sidPostQcTamper + "'");
                        assertThat(updated).isEqualTo(1);
                    } catch (java.sql.SQLException ex) {
                        throw new RuntimeException(ex);
                    }
                }));
        mockMvc.perform(post("/api/v1/sessions/" + sidPostQcTamper + "/quality-check").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("SESSION_NOT_ELIGIBLE"));
        mockMvc.perform(post("/api/v1/sessions/" + sidPostQcTamper + "/runs").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("SESSION_NOT_ELIGIBLE"));

        // 6. V8 DB composite FK forbids linking session B's QC to session A's prediction run, and trigger forbids mutating terminal runs
        String sidCrossQc = createSession(tokenB, "ADV_SIM_8414", "SYNTHETIC_SIM", "CONTRACT_A_RETROSPECTIVE", 20.0);
        uploadStream(tokenB, sidCrossQc, "RAW_AUDIO_WAV", "w.wav", buildHarmonicWavPcm16(4000, 20));
        mockMvc.perform(post("/api/v1/sessions/" + sidCrossQc + "/finalize").header("Authorization", "Bearer " + tokenB))
                .andExpect(status().isOk());
        String crossQcId = objectMapper.readTree(
                mockMvc.perform(post("/api/v1/sessions/" + sidCrossQc + "/quality-check").header("Authorization", "Bearer " + tokenB))
                        .andExpect(status().isCreated())
                        .andReturn().getResponse().getContentAsString()
        ).get("qcId").asString();

        var runModelId = DbContextHolder.runWithContext(adminRlsCtx, () ->
                new org.springframework.transaction.support.TransactionTemplate(txManager).execute(s ->
                        runRepository.findByRunIdAndSession_SessionId(
                                        UUID.fromString(audioOnlyRunId), UUID.fromString(sidRealAudio))
                                .orElseThrow().getModelVersion().getModelVersionId()));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> DbContextHolder.runWithContextVoid(adminRlsCtx, () ->
                new org.springframework.transaction.support.TransactionTemplate(txManager).executeWithoutResult(s -> {
                    Connection conn = org.springframework.jdbc.datasource.DataSourceUtils.getConnection(dataSource);
                    try (Statement st = conn.createStatement()) {
                        st.executeUpdate(
                                "INSERT INTO prediction_runs (run_id, session_id, model_version_id, job_status, calibration_status, " +
                                        "sync_contract_used, operating_regime, qc_rule_profile, apply_quality_safety_rules, hysteresis_config, quality_assessment_id) " +
                                        "VALUES ('" + UUID.randomUUID() + "', '" + sidRealAudio + "', '" + runModelId + "', 'QUEUED', " +
                                        "'CALIBRATED_TRAIN_ONLY', 'CONTRACT_A_RETROSPECTIVE', 'MAXF1', 'R6_Composite_Hardened6B', true, '{}'::jsonb, '" + crossQcId + "')"
                        );
                    } catch (java.sql.SQLException ex) {
                        throw new RuntimeException(ex);
                    }
                }))).hasMessageContaining("fk_prediction_runs_session_quality");

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> DbContextHolder.runWithContextVoid(adminRlsCtx, () ->
                new org.springframework.transaction.support.TransactionTemplate(txManager).executeWithoutResult(s -> {
                    Connection conn = org.springframework.jdbc.datasource.DataSourceUtils.getConnection(dataSource);
                    try (Statement st = conn.createStatement()) {
                        st.executeUpdate(
                                "UPDATE prediction_runs SET output_npz_sha256 = '" + "f".repeat(64) + "' WHERE run_id = '" + audioOnlyRunId + "'"
                        );
                    } catch (java.sql.SQLException ex) {
                        throw new RuntimeException(ex);
                    }
                }))).hasMessageContaining("Cannot update terminal prediction run");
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
            Thread.sleep(100);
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
            String token, String pseudonym, String cohort, String syncContract, double durationS) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientPseudonym": "%s",
                                  "cohortOrigin": "%s",
                                  "syncContract": "%s",
                                  "syncSlope": 1.0,
                                  "syncInterceptS": 0.0,
                                  "durationSeconds": %s
                                }
                                """.formatted(pseudonym, cohort, syncContract, durationS)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("sessionId").asString();
    }

    private void uploadStream(String token, String sessionId, String kind, String filename, byte[] bytes) throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", filename, "application/octet-stream", bytes);
        mockMvc.perform(multipart("/api/v1/sessions/" + sessionId + "/streams/" + kind)
                        .file(file)
                        .with(req -> { req.setMethod("PUT"); return req; })
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isCreated());
    }

    private static byte[] buildHarmonicWavPcm16(int sampleRateHz, int durationSeconds) throws IOException {
        int n = sampleRateHz * durationSeconds;
        byte[] pcm = new byte[n * 2];
        ByteBuffer bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < n; i++) {
            double v = 3000.0 * Math.sin(2.0 * Math.PI * 220.0 * i / sampleRateHz);
            bb.putShort((short) v);
        }
        return wrapWavHeader(sampleRateHz, pcm);
    }

    private static byte[] buildWhiteNoiseWavPcm16(int sampleRateHz, int durationSeconds) throws IOException {
        int n = sampleRateHz * durationSeconds;
        byte[] pcm = new byte[n * 2];
        ByteBuffer bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);
        Random rng = new Random(42L);
        for (int i = 0; i < n; i++) {
            // Saturating clipped broadband white noise -> triggers R6 flatness & rail clipping safety mask
            short val = (short) Math.max(-32768, Math.min(32767, (int) (rng.nextGaussian() * 28000)));
            bb.putShort(val);
        }
        return wrapWavHeader(sampleRateHz, pcm);
    }

    private static byte[] wrapWavHeader(int sampleRateHz, byte[] pcm) throws IOException {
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

    private static byte[] buildSpo2Csv(int durationSeconds, boolean allMissing, boolean partialGaps) {
        StringBuilder sb = new StringBuilder("t_rel_s,spo2\n");
        for (int s = 0; s < durationSeconds; s++) {
            if (allMissing || (partialGaps && s >= 5 && s < 11)) {
                sb.append(s).append(".0,-\n");
            } else {
                sb.append(s).append(".0,").append(97.5 - 0.05 * s).append('\n');
            }
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }
}
