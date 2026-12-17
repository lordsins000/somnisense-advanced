package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.somnisense.advanced.domain.RecordingSessionEntity;
import com.somnisense.advanced.repository.AuditLogRepository;
import com.somnisense.advanced.repository.RecordingSessionRepository;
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
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.domain.PageRequest;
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
class M1C3SimulatorIntegrationTest {

    private static final String TEST_SIM_TOKEN = "test-m1c3-simulator-secret-token-8091";

    @TempDir
    static Path tempStorageRoot;

    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("somnisense_advanced")
            .withUsername("somnisense_pg_admin")
            .withPassword("test_admin_pwd_123");

    static Process pythonSimProcess;
    static int simPort;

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
        pythonSimProcess = startPythonSimulatorProcess(simPort);
        waitForSimulatorHealth(simPort);
    }

    @AfterAll
    static void stopInfra() {
        if (pythonSimProcess != null && pythonSimProcess.isAlive()) {
            pythonSimProcess.destroyForcibly();
        }
        postgres.stop();
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket ss = new ServerSocket(0)) {
            return ss.getLocalPort();
        }
    }

    private static Path resolvePythonExecutable(Path repoRoot) {
        String envOverride = System.getenv("SOMNISENSE_PYTHON_EXE");
        if (envOverride != null && !envOverride.isBlank() && Files.isRegularFile(Path.of(envOverride.trim()))) {
            return Path.of(envOverride.trim());
        }
        boolean isWindows = System.getProperty("os.name", "").toLowerCase().contains("win");
        for (String relDir : new String[]{"simulator_service", "inference_service", ""}) {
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

    private static Process startPythonSimulatorProcess(int port) throws IOException {
        Path backendDir = Path.of("").toAbsolutePath();
        Path repoRoot = backendDir.getParent();
        Path pyExe = resolvePythonExecutable(repoRoot);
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
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(tempStorageRoot.resolve("sim-c3.log").toFile()));
        return pb.start();
    }

    private static void waitForSimulatorHealth(int port) throws Exception {
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        long deadline = System.currentTimeMillis() + 15_000L;
        while (System.currentTimeMillis() < deadline) {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create("http://127.0.0.1:" + port + "/internal/v1/health"))
                        .header("X-Internal-Service-Token", TEST_SIM_TOKEN)
                        .timeout(Duration.ofSeconds(1))
                        .GET()
                        .build();
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200) {
                    return;
                }
            } catch (Exception ignored) {
            }
            Thread.sleep(150);
        }
        throw new IllegalStateException("Internal Python simulator process failed to start on port " + port);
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
        reg.add("somnisense.security.local-jwt-secret", () -> "m1c3-test-only-hmac-key-0123456789abcdef");
        reg.add("somnisense.simulator.enabled", () -> "true");
        reg.add("somnisense.simulator.base-url", () -> "http://127.0.0.1:" + simPort);
        reg.add("somnisense.simulator.simulator-service-token", () -> TEST_SIM_TOKEN);
        reg.add("somnisense.simulator.connect-timeout-seconds", () -> "2");
        reg.add("somnisense.simulator.request-timeout-seconds", () -> "5");
    }

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    RecordingSessionRepository sessionRepository;

    @Autowired
    AuditLogRepository auditLogRepository;

    @Autowired
    org.springframework.transaction.PlatformTransactionManager txManager;

    @Test
    void endToEndFinalizationAndRealCrossServiceSimulatorPlaybackLifecycle() throws Exception {
        String tokenA = obtainToken("researcher_c3_a", "researcher_analyst");
        String tokenB = obtainToken("researcher_c3_b", "researcher_analyst");
        String tokenReviewer = obtainToken("reviewer_c3", "clinician_reviewer");

        String sessionId = createSession(tokenA, "ADV_SIM_7101", "SYNTHETIC_SIM", "CONTRACT_A_RETROSPECTIVE", 10.0);

        // Cannot start simulator playback before finalization
        mockMvc.perform(post("/api/v1/sessions/" + sessionId + "/simulator/playbacks")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("SESSION_NOT_FINALIZED"));

        // Cannot finalize with zero assets
        mockMvc.perform(post("/api/v1/sessions/" + sessionId + "/finalize")
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("NO_SENSOR_ASSETS"));

        byte[] wavBytes = buildWavPcm16(4000, 10);
        byte[] csvBytes = buildSpo2Csv(10);
        uploadStream(tokenA, sessionId, "RAW_AUDIO_WAV", "audio.wav", wavBytes);
        uploadStream(tokenA, sessionId, "SPO2_1HZ_CSV", "spo2.csv", csvBytes);

        // Cross-owner and non-researcher cannot finalize
        mockMvc.perform(post("/api/v1/sessions/" + sessionId + "/finalize")
                        .header("Authorization", "Bearer " + tokenB))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/sessions/" + sessionId + "/finalize")
                        .header("Authorization", "Bearer " + tokenReviewer))
                .andExpect(status().isForbidden());

        // Finalize atomically via Spring Boot -> real Python :8091 inspect -> Postgres V7
        MvcResult finRes = mockMvc.perform(post("/api/v1/sessions/" + sessionId + "/finalize")
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(false))
                .andExpect(jsonPath("$.finalizedAt").isNotEmpty())
                .andExpect(jsonPath("$.streams.length()").value(2))
                .andReturn();
        String firstFinalizedAt = objectMapper.readTree(finRes.getResponse().getContentAsString()).get("finalizedAt").asString();

        // Duplicate finalization returns idempotent replay with exact same finalizedAt
        mockMvc.perform(post("/api/v1/sessions/" + sessionId + "/finalize")
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(true))
                .andExpect(jsonPath("$.finalizedAt").value(firstFinalizedAt));

        // Upload / mutation after finalization rejected at application AND DB trigger levels
        mockMvc.perform(multipart("/api/v1/sessions/" + sessionId + "/streams/HR_1HZ_CSV")
                        .file(new MockMultipartFile("file", "hr.csv", "text/csv", "t_rel_s,hr\n0.0,70\n".getBytes(StandardCharsets.UTF_8)))
                        .with(req -> { req.setMethod("PUT"); return req; })
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("SESSION_ALREADY_FINALIZED"));

        assertDatabaseTriggersEnforceImmutability(UUID.fromString(sessionId));

        // Initialize playback over real HTTP to Python simulator :8091
        MvcResult initRes = mockMvc.perform(post("/api/v1/sessions/" + sessionId + "/simulator/playbacks")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"speed\":1.0}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.state").value("READY"))
                .andExpect(jsonPath("$.provenance").value("SYNTHETIC_FIXTURE"))
                .andExpect(jsonPath("$.syncContract").value("CONTRACT_A_RETROSPECTIVE"))
                .andExpect(jsonPath("$.hasAudio").value(true))
                .andExpect(jsonPath("$.hasSpo2").value(true))
                .andReturn();
        String playbackId = objectMapper.readTree(initRes.getResponse().getContentAsString()).get("playbackId").asString();

        // Cross-owner BOLA blocked on simulator endpoints
        mockMvc.perform(get("/api/v1/sessions/" + sessionId + "/simulator/playbacks/" + playbackId)
                        .header("Authorization", "Bearer " + tokenB))
                .andExpect(status().isForbidden());

        // Control transitions: play -> pause -> deterministic seek(3.0) -> exact window read
        mockMvc.perform(post("/api/v1/sessions/" + sessionId + "/simulator/playbacks/" + playbackId + "/control")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"play\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("PLAYING"));

        mockMvc.perform(post("/api/v1/sessions/" + sessionId + "/simulator/playbacks/" + playbackId + "/control")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"pause\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("PAUSED"));

        mockMvc.perform(post("/api/v1/sessions/" + sessionId + "/simulator/playbacks/" + playbackId + "/control")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"seek\",\"targetS\":3.0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("PAUSED"))
                .andExpect(jsonPath("$.positionS").value(3.0));

        MvcResult winRes = mockMvc.perform(post("/api/v1/sessions/" + sessionId + "/simulator/playbacks/" + playbackId + "/window")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"windowS\":2.0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.positionS").value(3.0))
                .andExpect(jsonPath("$.audio.startFrame").value(12000))
                .andExpect(jsonPath("$.audio.frameCount").value(8000))
                .andExpect(jsonPath("$.spo2.rows.length()").value(2))
                .andExpect(jsonPath("$.spo2.rows[1].spo2").doesNotExist())
                .andReturn();
        JsonNode winJson = objectMapper.readTree(winRes.getResponse().getContentAsString());
        byte[] decodedPcm = Base64.getDecoder().decode(winJson.get("audio").get("pcm16Base64").asString());
        assertThat(decodedPcm).hasSize(8000 * 2);

        mockMvc.perform(post("/api/v1/sessions/" + sessionId + "/simulator/playbacks/" + playbackId + "/control")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"finalize\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("FINALIZED"));

        mockMvc.perform(delete("/api/v1/sessions/" + sessionId + "/simulator/playbacks/" + playbackId)
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isNoContent());

        // Stale / deleted playback must return 404 PLAYBACK_INSTANCE_NOT_FOUND
        mockMvc.perform(get("/api/v1/sessions/" + sessionId + "/simulator/playbacks/" + playbackId)
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("PLAYBACK_INSTANCE_NOT_FOUND"));

        // Verify audit trail recorded finalization + playback events
        var audits = DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(
                        IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID,
                        null,
                        "m1c3-audit-verifier",
                        java.util.Set.of("ROLE_system_admin"),
                        null,
                        null
                ),
                () -> new org.springframework.transaction.support.TransactionTemplate(txManager)
                        .execute(s -> auditLogRepository.findAllByOrderByOccurredAtDesc(PageRequest.of(0, 100)))
        );
        assertThat(audits.stream().map(a -> a.getActionType()))
                .contains("SESSION_FINALIZE", "SESSION_FINALIZE_REPLAY", "SIMULATOR_PLAYBACK_INIT", "SIMULATOR_PLAYBACK_WINDOW", "SIMULATOR_PLAYBACK_DELETE");
    }

    @Test
    void concurrentFinalizationAndUploadRaceAndContractRejections() throws Exception {
        String token = obtainToken("researcher_c3_race", "researcher_analyst");

        // 1. Prohibited CONTRACT_B_STREAMING session cannot finalize even if audio uploaded
        String badContractId = createSession(token, "ADV_SIM_7102", "SYNTHETIC_SIM", "CONTRACT_B_STREAMING", 5.0);
        uploadStream(token, badContractId, "RAW_AUDIO_WAV", "audio.wav", buildWavPcm16(4000, 5));
        mockMvc.perform(post("/api/v1/sessions/" + badContractId + "/finalize")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("UNAPPROVED_SYNC_CONTRACT"));

        // 2. Concurrent finalization + upload serialization preserves consistency (DB trigger / lock)
        String raceSid = createSession(token, "ADV_SIM_7103", "SYNTHETIC_SIM", "CONTRACT_A_RETROSPECTIVE", 5.0);
        uploadStream(token, raceSid, "RAW_AUDIO_WAV", "audio.wav", buildWavPcm16(4000, 5));
        byte[] csv5 = buildSpo2Csv(5);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Integer> finalizeTask = () -> {
                ready.countDown();
                go.await();
                return mockMvc.perform(post("/api/v1/sessions/" + raceSid + "/finalize")
                                .header("Authorization", "Bearer " + token))
                        .andReturn().getResponse().getStatus();
            };
            Callable<Integer> uploadTask = () -> {
                ready.countDown();
                go.await();
                return mockMvc.perform(multipart("/api/v1/sessions/" + raceSid + "/streams/SPO2_1HZ_CSV")
                                .file(new MockMultipartFile("file", "spo2.csv", "text/csv", csv5))
                                .with(req -> { req.setMethod("PUT"); return req; })
                                .header("Authorization", "Bearer " + token))
                        .andReturn().getResponse().getStatus();
            };
            Future<Integer> f1 = pool.submit(finalizeTask);
            Future<Integer> f2 = pool.submit(uploadTask);
            assertThat(ready.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            go.countDown();

            int stFin = f1.get();
            int stUp = f2.get();
            // Either upload finishes first (201/409/200) or finalize finishes first (upload returns 409)
            assertThat(stFin).isIn(200, 409);
            assertThat(stUp).isIn(201, 409);
        } finally {
            pool.shutdownNow();
        }

        // Session must finish finalized cleanly if finalize didn't abort on concurrent upload
        mockMvc.perform(post("/api/v1/sessions/" + raceSid + "/finalize")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.finalizedAt").isNotEmpty());
    }

    @Test
    void simulatorRestartAndRollbackWhenUpstreamFails() throws Exception {
        String token = obtainToken("researcher_c3_rst", "researcher_analyst");
        String sid = createSession(token, "ADV_SIM_7104", "SYNTHETIC_SIM", "CONTRACT_A_RETROSPECTIVE", 5.0);
        uploadStream(token, sid, "RAW_AUDIO_WAV", "audio.wav", buildWavPcm16(4000, 5));
        mockMvc.perform(post("/api/v1/sessions/" + sid + "/finalize")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        MvcResult initRes = mockMvc.perform(post("/api/v1/sessions/" + sid + "/simulator/playbacks")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isCreated())
                .andReturn();
        String pid = objectMapper.readTree(initRes.getResponse().getContentAsString()).get("playbackId").asString();

        // Restart real Python simulator process -> volatile state cleared cleanly
        pythonSimProcess.destroyForcibly();
        pythonSimProcess.waitFor();
        pythonSimProcess = startPythonSimulatorProcess(simPort);
        waitForSimulatorHealth(simPort);

        mockMvc.perform(get("/api/v1/sessions/" + sid + "/simulator/playbacks/" + pid)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("PLAYBACK_INSTANCE_NOT_FOUND"));

        // Stop simulator temporarily to verify upstream unreachable/rollback on finalization
        String sidFail = createSession(token, "ADV_SIM_7105", "SYNTHETIC_SIM", "CONTRACT_A_RETROSPECTIVE", 5.0);
        uploadStream(token, sidFail, "RAW_AUDIO_WAV", "audio.wav", buildWavPcm16(4000, 5));
        pythonSimProcess.destroyForcibly();
        pythonSimProcess.waitFor();
        try {
            mockMvc.perform(post("/api/v1/sessions/" + sidFail + "/finalize")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isGatewayTimeout())
                    .andExpect(jsonPath("$.errorCode").value("SIMULATOR_SERVICE_UNREACHABLE_OR_TIMEOUT"));
            RecordingSessionEntity unfinalized = DbContextHolder.runWithContext(
                    DbExecutionContext.authenticatedUser(
                            IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID,
                            null,
                            "researcher_c3_rst",
                            java.util.Set.of("ROLE_researcher_analyst"),
                            null,
                            null
                    ),
                    () -> new org.springframework.transaction.support.TransactionTemplate(txManager)
                            .execute(s -> sessionRepository.findById(UUID.fromString(sidFail)).orElseThrow())
            );
            assertThat(unfinalized.getFinalizedAt()).isNull();
        } finally {
            pythonSimProcess = startPythonSimulatorProcess(simPort);
            waitForSimulatorHealth(simPort);
        }

        // Corrupted file on disk before finalize must fail checksum verification cleanly and NOT finalize
        String sidCorrupt = createSession(token, "ADV_SIM_7106", "SYNTHETIC_SIM", "CONTRACT_A_RETROSPECTIVE", 5.0);
        uploadStream(token, sidCorrupt, "RAW_AUDIO_WAV", "audio.wav", buildWavPcm16(4000, 5));
        Path corruptWav = Files.walk(tempStorageRoot.resolve("sessions").resolve(sidCorrupt))
                .filter(Files::isRegularFile)
                .findFirst()
                .orElseThrow();
        byte[] tampered = Files.readAllBytes(corruptWav);
        tampered[tampered.length - 1] ^= 0x55;
        Files.write(corruptWav, tampered);
        mockMvc.perform(post("/api/v1/sessions/" + sidCorrupt + "/finalize")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.errorCode").value("STORAGE_CHECKSUM_MISMATCH"));
        RecordingSessionEntity unfinalizedCorrupt = DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(
                        IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID,
                        null,
                        "researcher_c3_rst",
                        java.util.Set.of("ROLE_researcher_analyst"),
                        null,
                        null
                ),
                () -> new org.springframework.transaction.support.TransactionTemplate(txManager)
                        .execute(s -> sessionRepository.findById(UUID.fromString(sidCorrupt)).orElseThrow())
        );
        assertThat(unfinalizedCorrupt.getFinalizedAt()).isNull();
    }

    private void assertDatabaseTriggersEnforceImmutability(UUID sessionId) throws SQLException {
        try (Connection conn = DriverManager.getConnection(
                postgres.getJdbcUrl(), "somnisense_app", "test_app_pwd")) {
            conn.setAutoCommit(false);
            try (PreparedStatement ctx = conn.prepareStatement(
                    "SELECT set_config('somnisense.tenant_id', '00000000-0000-4000-8000-000000000001', true), "
                            + "set_config('somnisense.actor_roles', 'ROLE_researcher_analyst', true), "
                            + "set_config('somnisense.actor_subject', 'researcher_c3_a', true)")) {
                ctx.execute();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE recording_sessions SET duration_seconds = 99.0 WHERE session_id = ?")) {
                ps.setObject(1, sessionId);
                var sp = conn.setSavepoint();
                try {
                    ps.executeUpdate();
                    throw new AssertionError("Expected DB trigger to reject duration_seconds update on finalized session");
                } catch (SQLException expected) {
                    conn.rollback(sp);
                    assertThat(expected.getSQLState()).isEqualTo("23514");
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO stream_assets (session_id, stream_kind, storage_uri, sha256_hex, byte_size, sample_rate_hz) "
                            + "VALUES (?, 'HR_1HZ_CSV', 'sessions/test/hr.csv', ?, 10, 1)")) {
                ps.setObject(1, sessionId);
                ps.setString(2, "a".repeat(64));
                var sp = conn.setSavepoint();
                try {
                    ps.executeUpdate();
                    throw new AssertionError("Expected DB trigger to reject stream_assets insert on finalized session");
                } catch (SQLException expected) {
                    conn.rollback(sp);
                    assertThat(expected.getSQLState()).isEqualTo("23514");
                }
            }
            conn.rollback();
        }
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

    private static byte[] buildWavPcm16(int sampleRateHz, int durationSeconds) throws IOException {
        int nSamples = sampleRateHz * durationSeconds;
        int dataBytes = nSamples * 2;
        ByteBuffer hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        hdr.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        hdr.putInt(36 + dataBytes);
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
        hdr.putInt(dataBytes);
        ByteArrayOutputStream out = new ByteArrayOutputStream(44 + dataBytes);
        out.write(hdr.array());
        ByteBuffer pcm = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < nSamples; i++) {
            pcm.putShort((short) ((i % 200) - 100));
        }
        out.write(pcm.array());
        return out.toByteArray();
    }

    private static byte[] buildSpo2Csv(int durationSeconds) {
        StringBuilder sb = new StringBuilder("t_rel_s,spo2\n");
        for (int s = 0; s < durationSeconds; s++) {
            if (s == 4) {
                sb.append(s).append(".0,-\n");
            } else {
                sb.append(s).append(".0,").append(98.0 - 0.1 * s).append('\n');
            }
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }
}
