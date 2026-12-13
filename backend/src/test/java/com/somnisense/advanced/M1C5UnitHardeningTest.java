package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.somnisense.advanced.config.AppProperties;
import com.somnisense.advanced.config.InternalUrlValidator;
import com.somnisense.advanced.config.SimulatorProperties;
import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.service.FastApiInferenceClient;
import com.somnisense.advanced.service.FastApiSimulatorClient;
import com.somnisense.advanced.service.StreamValidator;
import com.somnisense.advanced.web.ApiExceptions;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

class M1C5UnitHardeningTest {

    private final StreamValidator validator = new StreamValidator(new ObjectMapper());

    @Test
    void wavParserEnforces64KiBHeaderWindow4096ChunkCapAndContainerParity(@TempDir Path dir) throws Exception {
        // 1. Valid ordinary mono 4kHz & stereo 44.1kHz + JUNK/LIST chunks inside 64 KiB
        byte[] pcmMono = new byte[4000 * 2];
        byte[] fmtMono = fmtChunk(1, 4000, 16);
        byte[] junkSmall = subChunk("JUNK", new byte[1024]);
        byte[] dataMono = subChunk("data", pcmMono);
        Path pMono = dir.resolve("valid_junk.wav");
        Files.write(pMono, riffWave(junkSmall, fmtMono, dataMono));
        var mMono = validator.inspectForFinalization(DomainEnums.StreamKind.RAW_AUDIO_WAV, pMono);
        assertThat(mMono.sampleRateHz()).isEqualTo(4000);
        assertThat(mMono.wavFrameCount()).isEqualTo(4000L);

        byte[] pcmStereo = new byte[44100 * 4];
        Path pStereo = dir.resolve("valid_stereo.wav");
        Files.write(pStereo, riffWave(fmtChunk(2, 44100, 16), subChunk("data", pcmStereo)));
        assertThat(validator.inspectForFinalization(DomainEnums.StreamKind.RAW_AUDIO_WAV, pStereo).sampleRateHz())
                .isEqualTo(44100);

        // Zero-length metadata chunk (e.g., JUNK length=0) must advance cleanly without premature break
        Path pZeroJunk = dir.resolve("zero_junk.wav");
        Files.write(pZeroJunk, riffWave(subChunk("JUNK", new byte[0]), fmtMono, dataMono));
        assertThat(validator.inspectForFinalization(DomainEnums.StreamKind.RAW_AUDIO_WAV, pZeroJunk).sampleRateHz())
                .isEqualTo(4000);

        // 2. Large >64 KiB metadata chunk pushing fmt/data past 65,536-byte header cap -> rejected
        Path pBigMeta = dir.resolve("big_meta.wav");
        Files.write(pBigMeta, riffWave(subChunk("JUNK", new byte[66_000]), fmtMono, dataMono));
        assertThatThrownBy(() -> validator.inspectForFinalization(DomainEnums.StreamKind.RAW_AUDIO_WAV, pBigMeta))
                .isInstanceOf(ApiExceptions.InvalidStreamException.class);

        // 3. Excessive tiny chunks (>4096 chunks within 64 KiB) -> rejected
        ByteArrayOutputStream tinyChunks = new ByteArrayOutputStream();
        for (int i = 0; i < 4098; i++) {
            tinyChunks.write(subChunk("PAD ", new byte[2]));
        }
        tinyChunks.write(fmtMono);
        tinyChunks.write(dataMono);
        Path pTiny = dir.resolve("many_tiny.wav");
        byte[] tinyBody = tinyChunks.toByteArray();
        ByteArrayOutputStream tinyRiff = new ByteArrayOutputStream();
        tinyRiff.write("RIFF".getBytes(StandardCharsets.US_ASCII));
        tinyRiff.write(leInt(4 + tinyBody.length));
        tinyRiff.write("WAVE".getBytes(StandardCharsets.US_ASCII));
        tinyRiff.write(tinyBody);
        Files.write(pTiny, tinyRiff.toByteArray());
        assertThatThrownBy(() -> validator.inspectForFinalization(DomainEnums.StreamKind.RAW_AUDIO_WAV, pTiny))
                .isInstanceOf(ApiExceptions.InvalidStreamException.class);

        // 4. data before fmt, missing fmt, duplicate fmt/data, and truncated chunk -> rejected
        Path pDataBeforeFmt = dir.resolve("order.wav");
        Files.write(pDataBeforeFmt, riffWave(dataMono, fmtMono));
        assertThatThrownBy(() -> validator.inspectForFinalization(DomainEnums.StreamKind.RAW_AUDIO_WAV, pDataBeforeFmt))
                .isInstanceOf(ApiExceptions.InvalidStreamException.class);

        Path pMissingFmt = dir.resolve("nofmt.wav");
        Files.write(pMissingFmt, riffWave(dataMono));
        assertThatThrownBy(() -> validator.inspectForFinalization(DomainEnums.StreamKind.RAW_AUDIO_WAV, pMissingFmt))
                .isInstanceOf(ApiExceptions.InvalidStreamException.class);

        Path pDupFmt = dir.resolve("dupfmt.wav");
        Files.write(pDupFmt, riffWave(fmtMono, fmtMono, dataMono));
        assertThatThrownBy(() -> validator.inspectForFinalization(DomainEnums.StreamKind.RAW_AUDIO_WAV, pDupFmt))
                .isInstanceOf(ApiExceptions.InvalidStreamException.class);

        Path pTrunc = dir.resolve("trunc.wav");
        byte[] valid = riffWave(fmtMono, dataMono);
        byte[] truncated = new byte[valid.length - 10];
        System.arraycopy(valid, 0, truncated, 0, truncated.length);
        Files.write(pTrunc, truncated);
        assertThatThrownBy(() -> validator.inspectForFinalization(DomainEnums.StreamKind.RAW_AUDIO_WAV, pTrunc))
                .isInstanceOf(ApiExceptions.InvalidStreamException.class);
    }

    @Test
    void internalUrlValidatorEnforcesProdLoopbackOrHttpsAndRejectsMalformedUrls() {
        MockEnvironment prod = new MockEnvironment();
        prod.setActiveProfiles("prod");
        MockEnvironment local = new MockEnvironment();
        local.setActiveProfiles("local");

        assertThat(InternalUrlValidator.validateAndNormalizeBaseUrl("inference", " http://127.0.0.1:8090 ", true, prod))
                .isEqualTo("http://127.0.0.1:8090");
        assertThat(InternalUrlValidator.validateAndNormalizeBaseUrl("inference", "http://localhost:8090", true, prod))
                .isEqualTo("http://localhost:8090");
        assertThat(InternalUrlValidator.validateAndNormalizeBaseUrl("inference", "http://[::1]:8090", true, prod))
                .isEqualTo("http://[::1]:8090");
        assertThat(InternalUrlValidator.validateAndNormalizeBaseUrl("inference", "https://ai.internal:8443", true, prod))
                .isEqualTo("https://ai.internal:8443");

        // Non-loopback http:// rejected under prod or any non-local profile (e.g. staging), permitted under local dev
        MockEnvironment staging = new MockEnvironment();
        staging.setActiveProfiles("staging");
        assertThatThrownBy(() -> InternalUrlValidator.validateAndNormalizeBaseUrl("inference", "http://ai.internal:8090", true, prod))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("https://");
        assertThatThrownBy(() -> InternalUrlValidator.validateAndNormalizeBaseUrl("inference", "http://ai.internal:8090", true, staging))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("https://");
        assertThat(InternalUrlValidator.validateAndNormalizeBaseUrl("inference", "http://192.168.1.50:8090", true, local))
                .isEqualTo("http://192.168.1.50:8090");

        for (String bad : new String[]{"", "ftp://127.0.0.1:8090", "http://user:pass@127.0.0.1:8090", "http://127.0.0.1:8090?x=1"}) {
            assertThatThrownBy(() -> InternalUrlValidator.validateAndNormalizeBaseUrl("simulator", bad, true, prod))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void internalClientsTrimTokensAndPropagate413And422() throws Exception {
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = srv.getAddress().getPort();
        AtomicReference<String> seenInfToken = new AtomicReference<>();
        AtomicReference<String> seenSimToken = new AtomicReference<>();
        srv.createContext("/internal/v1/quality-audit", ex -> {
            seenInfToken.set(ex.getRequestHeaders().getFirst("X-Internal-Service-Token"));
            byte[] body = "{\"error_code\":\"AUDIO_WORKLOAD_EXCEEDS_BUDGET\",\"detail\":\"Over budget\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(413, body.length);
            try (var os = ex.getResponseBody()) { os.write(body); }
        });
        srv.createContext("/internal/v1/infer", ex -> {
            byte[] body = "{\"error_code\":\"AUDIO_TIMELINE_SPARSE_OR_DISJOINT\",\"detail\":\"Sparse\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(422, body.length);
            try (var os = ex.getResponseBody()) { os.write(body); }
        });
        srv.createContext("/internal/v1/playbacks", ex -> {
            seenSimToken.set(ex.getRequestHeaders().getFirst("X-Internal-Service-Token"));
            byte[] body = "{\"error_code\":\"BAD_STATE\",\"detail\":\"Nope\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(409, body.length);
            try (var os = ex.getResponseBody()) { os.write(body); }
        });
        srv.start();
        try {
            RestClient rc = RestClient.builder().baseUrl("http://127.0.0.1:" + port).build();
            var infProps = new AppProperties(
                    new AppProperties.StorageProperties(".", 1024, 1024),
                    new AppProperties.SecurityProperties(false, ""),
                    new AppProperties.AsyncProperties(2, 2, 8, 60),
                    new AppProperties.InferenceProperties(true, "http://127.0.0.1:" + port, "  inf-padded-secret-123456  ", 2, 5)
            );
            var infClient = new FastApiInferenceClient(rc, infProps, new ObjectMapper());
            assertThatThrownBy(() -> infClient.qualityAudit(new FastApiInferenceClient.FastApiQualityAuditRequest(
                    UUID.randomUUID(), "a.wav", "0".repeat(64), null, null, 1.0, 0.0, "R6_Composite_Hardened6B")))
                    .isInstanceOf(ApiExceptions.UpstreamInferenceException.class)
                    .satisfies(e -> {
                        var ex = (ApiExceptions.UpstreamInferenceException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE);
                        assertThat(ex.getErrorCode()).isEqualTo("AUDIO_WORKLOAD_EXCEEDS_BUDGET");
                    });
            assertThat(seenInfToken.get()).isEqualTo("inf-padded-secret-123456");

            assertThatThrownBy(() -> infClient.infer(new FastApiInferenceClient.FastApiInferRequest(
                    UUID.randomUUID(), UUID.randomUUID(), "ADV_SIM_0001", "SYNTHETIC_SIM",
                    new FastApiInferenceClient.FastApiInferAssets("a.wav", "0".repeat(64), null, null),
                    "CONTRACT_A_RETROSPECTIVE", 1.0, 0.0, "P6B_Hardened6B_DualPath_PlattCal_v1",
                    "b".repeat(64), null, "R6_Composite_Hardened6B", true, "MAXF1", "CALIBRATED_TRAIN_ONLY", "out.npz")))
                    .isInstanceOf(ApiExceptions.UpstreamInferenceException.class)
                    .satisfies(e -> {
                        var ex = (ApiExceptions.UpstreamInferenceException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
                        assertThat(ex.getErrorCode()).isEqualTo("AUDIO_TIMELINE_SPARSE_OR_DISJOINT");
                    });

            var simProps = new SimulatorProperties(true, "http://127.0.0.1:" + port, "  sim-padded-secret-123456  ", 2, 5);
            var simClient = new FastApiSimulatorClient(rc, simProps, new ObjectMapper());
            assertThatThrownBy(() -> simClient.getPlaybackState(UUID.randomUUID(), UUID.randomUUID(), "u"))
                    .isInstanceOf(ApiExceptions.UpstreamInferenceException.class);
            assertThat(seenSimToken.get()).isEqualTo("sim-padded-secret-123456");
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void distinctInternalTokensValidatedWithoutLeakingValues() {
        String sharedSecret = "shared-secret-value-123456";
        assertThatThrownBy(() -> InternalUrlValidator.validateDistinctInternalTokens(sharedSecret, "  " + sharedSecret + "  "))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("must be distinct")
                .satisfies(ex -> assertThat(ex.getMessage()).doesNotContain(sharedSecret));

        InternalUrlValidator.validateDistinctInternalTokens("inf-secret-value-123456", "sim-secret-value-123456");
        InternalUrlValidator.validateDistinctInternalTokens(null, null);
        InternalUrlValidator.validateDistinctInternalTokens("   ", "   ");
    }

    @Test
    void simulatorClientMasksUpstream401And403AsSimulatorAuthFailed() throws Exception {
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            int port = srv.getAddress().getPort();
            srv.createContext("/internal/v1/playbacks/", exchange -> {
                byte[] body = "{\"error_code\":\"INVALID_INTERNAL_TOKEN\",\"detail\":\"bad token\"}"
                        .getBytes(StandardCharsets.UTF_8);
                int status = exchange.getRequestURI().getQuery().contains("forbidden") ? 403 : 401;
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            srv.start();

            RestClient rc = RestClient.builder().baseUrl("http://127.0.0.1:" + port).build();
            var simProps = new SimulatorProperties(true, "http://127.0.0.1:" + port, "sim-padded-secret-123456", 2, 5);
            var simClient = new FastApiSimulatorClient(rc, simProps, new ObjectMapper());

            assertThatThrownBy(() -> simClient.getPlaybackState(UUID.randomUUID(), UUID.randomUUID(), "unauth"))
                    .isInstanceOf(ApiExceptions.UpstreamInferenceException.class)
                    .satisfies(ex -> {
                        var uex = (ApiExceptions.UpstreamInferenceException) ex;
                        assertThat(uex.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
                        assertThat(uex.getErrorCode()).isEqualTo("SIMULATOR_AUTH_FAILED");
                        assertThat(uex.getMessage()).doesNotContain("sim-padded-secret-123456");
                        assertThat(uex.getMessage()).doesNotContain("INVALID_INTERNAL_TOKEN");
                    });

            assertThatThrownBy(() -> simClient.getPlaybackState(UUID.randomUUID(), UUID.randomUUID(), "forbidden"))
                    .isInstanceOf(ApiExceptions.UpstreamInferenceException.class)
                    .satisfies(ex -> {
                        var uex = (ApiExceptions.UpstreamInferenceException) ex;
                        assertThat(uex.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
                        assertThat(uex.getErrorCode()).isEqualTo("SIMULATOR_AUTH_FAILED");
                    });
        } finally {
            srv.stop(0);
        }
    }

    private static byte[] fmtChunk(int channels, int sampleRateHz, int bitsPerSample) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        int blockAlign = channels * (bitsPerSample / 8);
        b.putShort((short) 1);
        b.putShort((short) channels);
        b.putInt(sampleRateHz);
        b.putInt(sampleRateHz * blockAlign);
        b.putShort((short) blockAlign);
        b.putShort((short) bitsPerSample);
        return subChunk("fmt ", b.array());
    }

    private static byte[] subChunk(String id, byte[] payload) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8 + payload.length + (payload.length & 1));
        out.write(id.getBytes(StandardCharsets.US_ASCII));
        out.write(leInt(payload.length));
        out.write(payload);
        if ((payload.length & 1) == 1) {
            out.write(0);
        }
        return out.toByteArray();
    }

    private static byte[] riffWave(byte[]... chunks) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write("WAVE".getBytes(StandardCharsets.US_ASCII));
        for (byte[] c : chunks) {
            body.write(c);
        }
        byte[] b = body.toByteArray();
        ByteArrayOutputStream all = new ByteArrayOutputStream(8 + b.length);
        all.write("RIFF".getBytes(StandardCharsets.US_ASCII));
        all.write(leInt(b.length));
        all.write(b);
        return all.toByteArray();
    }

    private static byte[] leInt(int v) {
        return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array();
    }
}
