package com.somnisense.advanced.web;

import org.slf4j.Logger;

/** Emits only the fixed M6-C telemetry fields; values are bounded enums or generated IDs. */
public final class TelemetryLog {
    private TelemetryLog() {}

    public static void info(Logger logger, String event, String outcome, String errorCode, long durationMs) {
        emit(logger, false, event, outcome, errorCode, durationMs);
    }

    public static void warn(Logger logger, String event, String outcome, String errorCode) {
        emit(logger, true, event, outcome, errorCode, 0L);
    }

    private static void emit(Logger logger, boolean warning, String event, String outcome, String errorCode, long durationMs) {
        String id = RequestCorrelation.currentOrCreate();
        String safeEvent = event.matches("[A-Z0-9_]{1,48}") ? event : "UNCLASSIFIED";
        String safeOutcome = outcome.matches("[A-Za-z_]{1,16}") ? outcome : "error";
        String safeCode = errorCode != null && errorCode.matches("[A-Z0-9_]{1,48}") ? errorCode : "";
        var builder = warning ? logger.atWarn() : logger.atInfo();
        builder.addKeyValue("service", "backend")
                .addKeyValue("event", safeEvent)
                .addKeyValue("correlation_id", id)
                .addKeyValue("outcome", safeOutcome)
                .addKeyValue("error_code", safeCode)
                .addKeyValue("error_type", "")
                .addKeyValue("duration_ms", Math.max(0L, Math.min(durationMs, 86_400_000L)))
                .log("telemetry");
    }
}
