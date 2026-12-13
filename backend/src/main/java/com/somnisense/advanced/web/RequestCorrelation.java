package com.somnisense.advanced.web;

import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;

/** Opaque, bounded correlation identifiers shared by synchronous service calls. */
public final class RequestCorrelation {
    public static final String HEADER = "X-Request-ID";
    public static final String MDC_KEY = "correlation_id";
    private static final Pattern SAFE = Pattern.compile("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    private RequestCorrelation() {}

    public static String normalize(String supplied) {
        String value = supplied == null ? "" : supplied.trim();
        return SAFE.matcher(value).matches() ? UUID.fromString(value).toString() : UUID.randomUUID().toString();
    }

    public static String currentOrCreate() {
        String current = MDC.get(MDC_KEY);
        return current != null && SAFE.matcher(current).matches() ? UUID.fromString(current).toString() : UUID.randomUUID().toString();
    }
}
