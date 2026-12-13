package com.somnisense.advanced.config;

import java.net.URI;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

public final class InternalUrlValidator {

    private InternalUrlValidator() {
    }

    public static String validateAndNormalizeBaseUrl(
            String serviceName,
            String rawUrl,
            boolean enabled,
            Environment environment
    ) {
        if (rawUrl == null || rawUrl.isBlank()) {
            if (enabled) {
                throw new IllegalStateException(
                        "SECURITY VIOLATION: " + serviceName + " baseUrl must be configured when service is enabled.");
            }
            return "http://127.0.0.1:0";
        }
        String trimmed = rawUrl.trim();
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(
                    "SECURITY VIOLATION: " + serviceName + " baseUrl is not a valid URI.", ex);
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (scheme == null || host == null || host.isBlank()) {
            throw new IllegalStateException(
                    "SECURITY VIOLATION: " + serviceName + " baseUrl must include scheme and host.");
        }
        String lowerScheme = scheme.toLowerCase(Locale.ROOT);
        if (!"http".equals(lowerScheme) && !"https".equals(lowerScheme)) {
            throw new IllegalStateException(
                    "SECURITY VIOLATION: " + serviceName + " baseUrl must use http or https scheme.");
        }
        if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalStateException(
                    "SECURITY VIOLATION: " + serviceName + " baseUrl must not include userinfo, query, or fragment.");
        }
        if (enabled && (environment == null || !environment.acceptsProfiles(Profiles.of("local")))) {
            boolean isHttps = "https".equals(lowerScheme);
            if (!isHttps && !isStrictlyLoopbackHost(host)) {
                throw new IllegalStateException(
                        "SECURITY VIOLATION: Non-loopback " + serviceName + " baseUrl outside 'local' profile must use https://.");
            }
        }
        return trimmed;
    }

    private static final Pattern IPV4_LOOPBACK =
            Pattern.compile("^127\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$");

    public static boolean isStrictlyLoopbackHost(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("[") && normalized.endsWith("]")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        return "localhost".equals(normalized)
                || "::1".equals(normalized)
                || "0:0:0:0:0:0:0:1".equals(normalized)
                || IPV4_LOOPBACK.matcher(normalized).matches();
    }

    public static void validateDistinctInternalTokens(String inferenceToken, String simulatorToken) {
        String inf = inferenceToken == null ? "" : inferenceToken.trim();
        String sim = simulatorToken == null ? "" : simulatorToken.trim();
        if (!inf.isEmpty() && !sim.isEmpty() && inf.equals(sim)) {
            throw new IllegalStateException(
                    "SECURITY VIOLATION: SOMNISENSE_INTERNAL_SERVICE_TOKEN and SOMNISENSE_SIMULATOR_SERVICE_TOKEN must be distinct.");
        }
    }
}
