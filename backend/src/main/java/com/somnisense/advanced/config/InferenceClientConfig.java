package com.somnisense.advanced.config;

import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.task.TaskExecutor;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.client.RestClient;

@Configuration
public class InferenceClientConfig {

    @Bean("inferenceExecutor")
    public TaskExecutor inferenceExecutor(AppProperties props) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(Math.max(1, props.async().corePoolSize()));
        executor.setMaxPoolSize(Math.max(1, props.async().maxPoolSize()));
        executor.setQueueCapacity(Math.max(1, props.async().queueCapacity()));
        executor.setThreadNamePrefix("somni-infer-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(10);
        executor.initialize();
        return executor;
    }

    @Bean
    public RestClient fastApiRestClient(AppProperties props, Environment environment) {
        String normalizedBaseUrl = InternalUrlValidator.validateAndNormalizeBaseUrl(
                "inference",
                props.inference().baseUrl(),
                props.inference().enabled(),
                environment
        );
        int connSec = Math.max(1, props.inference().connectTimeoutSeconds());
        int reqSec = Math.max(5, Math.min(props.inference().requestTimeoutSeconds(), props.async().runTimeoutSeconds()));
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(connSec))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(reqSec));
        return RestClient.builder()
                .baseUrl(normalizedBaseUrl)
                .requestFactory(factory)
                .build();
    }
}
