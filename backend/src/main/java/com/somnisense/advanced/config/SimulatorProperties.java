package com.somnisense.advanced.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "somnisense.simulator")
public record SimulatorProperties(
        boolean enabled,
        String baseUrl,
        String simulatorServiceToken,
        int connectTimeoutSeconds,
        int requestTimeoutSeconds
) {
}
