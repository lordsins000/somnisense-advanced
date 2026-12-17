package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.OutputStreamAppender;
import com.somnisense.advanced.web.RequestCorrelation;
import com.somnisense.advanced.web.TelemetryLog;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.logging.logback.StructuredLogEncoder;
import org.springframework.core.env.Environment;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class TelemetryLogObservabilityTest {

    private static final Pattern CORRELATION_FIELD_PATTERN = Pattern.compile("\"correlation_id\"\\s*:");
    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void cleanupMdc() {
        MDC.clear();
    }

    @Test
    void logstashStructuredEncoderEmitsValidJsonWithSingleCorrelationIdOnRequestAndBackgroundThreads() throws Exception {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        boolean hadEnv = context.getObject(Environment.class.getName()) != null;
        if (!hadEnv) {
            context.putObject(Environment.class.getName(), new MockEnvironment());
        }
        StructuredLogEncoder encoder = new StructuredLogEncoder();
        encoder.setContext(context);
        encoder.setFormat("logstash");
        encoder.start();

        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        OutputStreamAppender<ILoggingEvent> appender = new OutputStreamAppender<>();
        appender.setContext(context);
        appender.setEncoder(encoder);
        appender.setOutputStream(captured);
        appender.setImmediateFlush(true);
        appender.start();

        Logger logger = context.getLogger("com.somnisense.advanced.TelemetryTest");
        logger.setLevel(ch.qos.logback.classic.Level.INFO);
        logger.setAdditive(false);
        logger.addAppender(appender);

        String requestId = UUID.randomUUID().toString();
        String workerId = UUID.randomUUID().toString();

        try {
            // 1. Simulate HTTP request thread with MDC populated by RequestCorrelationFilter
            MDC.put(RequestCorrelation.MDC_KEY, requestId);
            TelemetryLog.info(logger, "QUEUE_DEFERRED", "deferred", "GPU_LEASE_BUSY", 12L);
            MDC.remove(RequestCorrelation.MDC_KEY);

            // 2. Simulate background worker thread with MDC populated by InferenceOrchestrationService
            CompletableFuture<Void> bg = CompletableFuture.runAsync(() -> {
                MDC.put(RequestCorrelation.MDC_KEY, workerId);
                try {
                    TelemetryLog.warn(logger, "WORKER_HEARTBEAT_UNCERTAIN", "degraded", "TRANSIENT_DB_OUTAGE");
                } finally {
                    MDC.remove(RequestCorrelation.MDC_KEY);
                }
            });
            bg.join();

            // 3. Simulate logging without pre-existing MDC correlation_id
            TelemetryLog.info(logger, "QUEUE_DISPATCH_COALESCED", "coalesced", "", 0L);

            // 4. Simulate pre-existing unnormalized MDC value; must sanitize in log and restore caller MDC
            MDC.put(RequestCorrelation.MDC_KEY, "invalid-raw-header");
            try {
                TelemetryLog.warn(logger, "QUEUE_STARTUP_RECOVERY", "success", "");
                assertThat(MDC.get(RequestCorrelation.MDC_KEY)).isEqualTo("invalid-raw-header");
            } finally {
                MDC.remove(RequestCorrelation.MDC_KEY);
            }
        } finally {
            logger.detachAppender(appender);
            appender.stop();
            encoder.stop();
            if (!hadEnv) {
                context.removeObject(Environment.class.getName());
            }
        }

        String rawOutput = captured.toString(StandardCharsets.UTF_8);
        assertThat(rawOutput).isNotBlank();
        String[] lines = rawOutput.strip().split("\\R");
        assertThat(lines).as("Output:\n%s", rawOutput).hasSize(4);

        for (String line : lines) {
            Matcher matcher = CORRELATION_FIELD_PATTERN.matcher(line);
            int keyCount = 0;
            while (matcher.find()) {
                keyCount++;
            }
            assertThat(keyCount)
                    .as("Line must contain exactly one correlation_id JSON member: %s", line)
                    .isEqualTo(1);
            JsonNode parsed = objectMapper.readTree(line);
            assertThat(parsed.get("correlation_id").asText()).matches("[0-9a-f-]{36}");
        }
        assertThat(objectMapper.readTree(lines[0]).get("correlation_id").asText()).isEqualTo(requestId);
        assertThat(objectMapper.readTree(lines[1]).get("correlation_id").asText()).isEqualTo(workerId);
        assertThat(objectMapper.readTree(lines[3]).get("correlation_id").asText()).isNotEqualTo("invalid-raw-header");
    }
}
