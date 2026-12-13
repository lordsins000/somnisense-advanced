package com.somnisense.advanced.config;

import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration
public class SimulatorClientConfig {

    @Bean("simulatorRestClient")
    public RestClient simulatorRestClient(SimulatorProperties props, AppProperties appProperties, Environment environment) {
        InternalUrlValidator.validateDistinctInternalTokens(
                appProperties.inference().internalServiceToken(),
                props.simulatorServiceToken()
        );
        String rawBaseUrl = (props.baseUrl() == null || props.baseUrl().isBlank())
                ? (props.enabled() ? null : "http://127.0.0.1:8091")
                : props.baseUrl();
        String baseUrl = InternalUrlValidator.validateAndNormalizeBaseUrl(
                "simulator",
                rawBaseUrl,
                props.enabled(),
                environment
        );
        int connSec = Math.max(1, props.connectTimeoutSeconds());
        int reqSec = Math.max(2, props.requestTimeoutSeconds());
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(connSec))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(reqSec));
        return RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(factory)
                .build();
    }
}
