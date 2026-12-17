package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.somnisense.advanced.config.AppProperties;
import com.somnisense.advanced.config.SimulatorProperties;
import com.somnisense.advanced.security.LocalJwtService;
import com.somnisense.advanced.security.SecurityConfig;
import com.somnisense.advanced.service.AuditService;
import com.somnisense.advanced.service.FastApiInferenceClient;
import com.somnisense.advanced.service.FastApiSimulatorClient;
import com.somnisense.advanced.storage.LocalFilesystemBlobStorageAdapter;
import com.somnisense.advanced.web.ApiExceptions;
import com.somnisense.advanced.web.LocalDevAuthController;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

class SecurityConfigFailClosedTest {

    @Test
    void resourceServerIssuerMustMatchConfiguredIssuerAndCannotBeOmitted() {
        var correctIssuer = java.net.URI.create("https://issuer.example.test/realm");
        var expectedAudience = "somnisense-advanced-api";
        var correct = Jwt.withTokenValue("token")
                .header("alg", "RS256")
                .issuer(correctIssuer)
                .subject("subject")
                .audience(java.util.List.of(expectedAudience))
                .issuedAt(java.time.Instant.now())
                .expiresAt(java.time.Instant.now().plusSeconds(60))
                .build();
        var wrong = Jwt.withTokenValue("token")
                .header("alg", "RS256")
                .issuer(java.net.URI.create("https://attacker.example.test/realm"))
                .subject("subject")
                .audience(java.util.List.of(expectedAudience))
                .issuedAt(java.time.Instant.now())
                .expiresAt(java.time.Instant.now().plusSeconds(60))
                .build();
        var missing = Jwt.withTokenValue("token")
                .header("alg", "RS256")
                .subject("subject")
                .audience(java.util.List.of(expectedAudience))
                .issuedAt(java.time.Instant.now())
                .expiresAt(java.time.Instant.now().plusSeconds(60))
                .build();

        assertThat(com.somnisense.advanced.security.OidcBffConfiguration
                .buildStrictResourceServerValidator(correctIssuer.toString(), expectedAudience)
                .validate(correct).hasErrors()).isFalse();
        assertThat(com.somnisense.advanced.security.OidcBffConfiguration
                .buildStrictResourceServerValidator(correctIssuer.toString(), expectedAudience)
                .validate(wrong).hasErrors()).isTrue();
        assertThat(com.somnisense.advanced.security.OidcBffConfiguration
                .buildStrictResourceServerValidator(correctIssuer.toString(), expectedAudience)
                .validate(missing).hasErrors()).isTrue();
        assertThat(com.somnisense.advanced.security.OidcBffConfiguration
                .buildStrictResourceServerValidator("", expectedAudience)
                .validate(correct).hasErrors()).isTrue();
    }

    @Test
    void uploadFilterDeniesMalformedAndEncodedSessionPathsBeforeTheChain() throws Exception {
        var guard = org.mockito.Mockito.mock(com.somnisense.advanced.security.SessionAccessGuard.class);
        org.mockito.Mockito.when(guard.canModifySession(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(false);
        var filter = new com.somnisense.advanced.security.StreamUploadAuthorizationFilter(guard);
        var authentication = new UsernamePasswordAuthenticationToken("subject", "n/a", java.util.List.of());
        try {
            SecurityContextHolder.getContext().setAuthentication(authentication);
            for (String path : java.util.List.of(
                    "/api/v1/sessions/not-a-uuid/streams/audio",
                    "/api/v1/sessions/123e4567-e89b-12d3-a456-42661417400%31/streams/audio")) {
                var request = new MockHttpServletRequest("PUT", path);
                request.setRequestURI(path);
                request.setContentType("multipart/form-data; boundary=unused");
                var response = new MockHttpServletResponse();
                var invoked = new java.util.concurrent.atomic.AtomicBoolean();
                org.junit.jupiter.api.Assertions.assertThrows(AccessDeniedException.class,
                        () -> filter.doFilter(request, response, (req, res) -> invoked.set(true)));
                assertThat(invoked).isFalse();
            }
        } finally {
            SecurityContextHolder.clearContext();
        }
        org.mockito.Mockito.verify(guard, org.mockito.Mockito.times(1))
                .canModifySession(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(authentication));
    }

    @Test
    void localJwtServiceAbortsIfLocalAndProdProfilesAreCoActive() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("local", "prod");
        AppProperties props = new AppProperties(
                new AppProperties.StorageProperties(".", 1024, 1024),
                new AppProperties.SecurityProperties(true, ""),
                new AppProperties.AsyncProperties(2, 2, 8, 60),
                new AppProperties.InferenceProperties(false, "http://127.0.0.1:8090", "", 5, 120)
        );
        LocalJwtService svc = new LocalJwtService(props, env);
        // Package-private method check via reflection cleanly avoids changing access modifier solely for tests
        assertThatThrownBy(() -> {
            var m = LocalJwtService.class.getDeclaredMethod("verifyProfileIsolation");
            m.setAccessible(true);
            try {
                m.invoke(svc);
            } catch (java.lang.reflect.InvocationTargetException ite) {
                throw ite.getCause();
            }
        }).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SECURITY VIOLATION");
    }

    @Test
    void storageAdapterRejectsPathTraversalAndDrivePrefixedKeys(@TempDir Path root) {
        AppProperties props = new AppProperties(
                new AppProperties.StorageProperties(root.toString(), 1024, 1024),
                new AppProperties.SecurityProperties(false, ""),
                new AppProperties.AsyncProperties(2, 2, 8, 60),
                new AppProperties.InferenceProperties(false, "http://127.0.0.1:8090", "", 5, 120)
        );
        LocalFilesystemBlobStorageAdapter adapter = new LocalFilesystemBlobStorageAdapter(props);
        for (String badKey : new String[]{
                "../secret.txt",
                "sessions/../../etc/passwd",
                "/abs/path/file.wav",
                "I:\\SOMNISENSE_ADVANCED_DATA\\file.wav",
                "F:\\forbidden\\file.wav",
                ".staging/ingest.tmp",
                ""
        }) {
            assertThatThrownBy(() -> adapter.resolveSafeContainedPath(badKey))
                    .isInstanceOf(ApiExceptions.InvalidStreamException.class);
        }
        assertThat(adapter.verifySha256("sessions/nonexistent/streams/a", null)).isFalse();
        assertThat(Files.exists(root.resolve(".staging"))).isTrue();
    }

    @Configuration
    @EnableWebSecurity
    @EnableConfigurationProperties(AppProperties.class)
    static class SecurityBootCheckConfig {
        @Bean
        AuditService auditService() {
            return new AuditService(null);
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }
    }

    @Test
    void securityConfigRefusesLocalDevAuthOutsideLocalProfileAndHonorsDisableFlag() {
        WebApplicationContextRunner failRunner = new WebApplicationContextRunner()
                .withUserConfiguration(SecurityBootCheckConfig.class, SecurityConfig.class, LocalJwtService.class, LocalDevAuthController.class)
                .withPropertyValues(
                        "spring.profiles.active=prod",
                        "somnisense.security.local-dev-auth-enabled=true",
                        "somnisense.storage.root=."
                );
        failRunner.run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure())
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasStackTraceContaining("local-dev-auth-enabled");
        });

        WebApplicationContextRunner disabledLocalRunner = new WebApplicationContextRunner()
                .withUserConfiguration(SecurityBootCheckConfig.class, LocalJwtService.class, LocalDevAuthController.class)
                .withPropertyValues(
                        "spring.profiles.active=local",
                        "somnisense.security.local-dev-auth-enabled=false",
                        "somnisense.storage.root=."
                );
        disabledLocalRunner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).doesNotHaveBean(LocalJwtService.class);
            assertThat(ctx).doesNotHaveBean(LocalDevAuthController.class);
        });
    }

    @Test
    void simulatorClientFailsClosedWhenDisabledOrTokenMissing() {
        var disabledProps = new SimulatorProperties(false, "http://127.0.0.1:8091", "valid-token-123456", 2, 5);
        var disabledClient = new FastApiSimulatorClient(RestClient.create(), disabledProps, new ObjectMapper());
        assertThatThrownBy(() -> disabledClient.getPlaybackState(java.util.UUID.randomUUID(), java.util.UUID.randomUUID(), "u"))
                .isInstanceOf(ApiExceptions.ApiProblemException.class)
                .extracting(e -> ((ApiExceptions.ApiProblemException) e).getErrorCode())
                .isEqualTo("SIMULATOR_SERVICE_DISABLED");

        var noTokenProps = new SimulatorProperties(true, "http://127.0.0.1:8091", "", 2, 5);
        var noTokenClient = new FastApiSimulatorClient(RestClient.create(), noTokenProps, new ObjectMapper());
        assertThatThrownBy(() -> noTokenClient.getPlaybackState(java.util.UUID.randomUUID(), java.util.UUID.randomUUID(), "u"))
                .isInstanceOf(ApiExceptions.UpstreamInferenceException.class)
                .extracting(e -> ((ApiExceptions.UpstreamInferenceException) e).getErrorCode())
                .isEqualTo("SIMULATOR_TOKEN_UNCONFIGURED");

        // Inference client fail-closed checks
        var disabledInfProps = new AppProperties(
                new AppProperties.StorageProperties(".", 1024, 1024),
                new AppProperties.SecurityProperties(false, ""),
                new AppProperties.AsyncProperties(2, 2, 8, 60),
                new AppProperties.InferenceProperties(false, "http://127.0.0.1:8090", "valid-token-123456", 2, 5)
        );
        var disabledInfClient = new FastApiInferenceClient(RestClient.create(), disabledInfProps, new ObjectMapper());
        assertThatThrownBy(() -> disabledInfClient.qualityAudit(new FastApiInferenceClient.FastApiQualityAuditRequest(
                java.util.UUID.randomUUID(), "a.wav", "0".repeat(64), null, null, 1.0, 0.0, "R6_Composite_Hardened6B")))
                .isInstanceOf(ApiExceptions.InferenceNotReadyException.class)
                .extracting(e -> ((ApiExceptions.InferenceNotReadyException) e).getErrorCode())
                .isEqualTo("INFERENCE_SERVICE_M1B_PENDING");

        var noInfTokenProps = new AppProperties(
                new AppProperties.StorageProperties(".", 1024, 1024),
                new AppProperties.SecurityProperties(false, ""),
                new AppProperties.AsyncProperties(2, 2, 8, 60),
                new AppProperties.InferenceProperties(true, "http://127.0.0.1:8090", "", 2, 5)
        );
        var shortInfTokenProps = new AppProperties(
                new AppProperties.StorageProperties(".", 1024, 1024),
                new AppProperties.SecurityProperties(false, ""),
                new AppProperties.AsyncProperties(2, 2, 8, 60),
                new AppProperties.InferenceProperties(true, "http://127.0.0.1:8090", "short-token", 2, 5)
        );
        var shortInfTokenClient = new FastApiInferenceClient(RestClient.create(), shortInfTokenProps, new ObjectMapper());
        assertThatThrownBy(() -> shortInfTokenClient.qualityAudit(new FastApiInferenceClient.FastApiQualityAuditRequest(
                java.util.UUID.randomUUID(), "a.wav", "0".repeat(64), null, null, 1.0, 0.0, "R6_Composite_Hardened6B")))
                .isInstanceOf(ApiExceptions.UpstreamInferenceException.class)
                .extracting(e -> ((ApiExceptions.UpstreamInferenceException) e).getErrorCode())
                .isEqualTo("INFERENCE_TOKEN_UNCONFIGURED");
    }

    @Test
    void inferenceClientMaps401To502And409To409AndTimeoutTo504() throws Exception {
        var httpServer = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = httpServer.getAddress().getPort();
        var mode = new java.util.concurrent.atomic.AtomicInteger(401);
        httpServer.createContext("/internal/v1/quality-audit", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int cur = mode.get();
            byte[] payload = (cur == 401
                    ? "{\"error_code\":\"INVALID_INTERNAL_TOKEN\",\"detail\":\"Unauthorized\"}"
                    : "{\"error_code\":\"BUNDLE_SHA256_MISMATCH\",\"detail\":\"Mismatch\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(cur, payload.length);
            try (var os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });
        httpServer.start();
        try {
            var props = new AppProperties(
                    new AppProperties.StorageProperties(".", 1024, 1024),
                    new AppProperties.SecurityProperties(false, ""),
                    new AppProperties.AsyncProperties(2, 2, 8, 60),
                    new AppProperties.InferenceProperties(true, "http://127.0.0.1:" + port, "valid-token-1234567890", 2, 1)
            );
            var client = new FastApiInferenceClient(
                    RestClient.builder().baseUrl("http://127.0.0.1:" + port).build(),
                    props,
                    new ObjectMapper()
            );
            var req = new FastApiInferenceClient.FastApiQualityAuditRequest(
                    java.util.UUID.randomUUID(), "a.wav", "0".repeat(64), null, null, 1.0, 0.0, "R6_Composite_Hardened6B");

            mode.set(401);
            assertThatThrownBy(() -> client.qualityAudit(req))
                    .isInstanceOf(ApiExceptions.UpstreamInferenceException.class)
                    .satisfies(ex -> {
                        var u = (ApiExceptions.UpstreamInferenceException) ex;
                        assertThat(u.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
                        assertThat(u.getErrorCode()).isEqualTo("INFERENCE_AUTH_FAILED");
                        assertThat(u.getMessage()).doesNotContain("INVALID_INTERNAL_TOKEN");
                    });

            mode.set(409);
            assertThatThrownBy(() -> client.qualityAudit(req))
                    .isInstanceOf(ApiExceptions.UpstreamInferenceException.class)
                    .satisfies(ex -> {
                        var u = (ApiExceptions.UpstreamInferenceException) ex;
                        assertThat(u.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(u.getErrorCode()).isEqualTo("BUNDLE_SHA256_MISMATCH");
                    });
        } finally {
            httpServer.stop(0);
        }

        // Real read timeout -> 504 INFERENCE_SERVICE_UNREACHABLE_OR_TIMEOUT
        try (ServerSocket hangingServer = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            CountDownLatch accepted = new CountDownLatch(1);
            Thread acceptor = new Thread(() -> {
                try (var sock = hangingServer.accept()) {
                    accepted.countDown();
                    Thread.sleep(2500);
                } catch (Exception ignored) {
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();

            var httpClient = java.net.http.HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(1))
                    .build();
            var rf = new JdkClientHttpRequestFactory(httpClient);
            rf.setReadTimeout(Duration.ofMillis(300));
            RestClient timeoutRestClient = RestClient.builder()
                    .baseUrl("http://127.0.0.1:" + hangingServer.getLocalPort())
                    .requestFactory(rf)
                    .build();
            var timeoutProps = new AppProperties(
                    new AppProperties.StorageProperties(".", 1024, 1024),
                    new AppProperties.SecurityProperties(false, ""),
                    new AppProperties.AsyncProperties(2, 2, 8, 60),
                    new AppProperties.InferenceProperties(true, "http://127.0.0.1:" + hangingServer.getLocalPort(), "valid-token-1234567890", 1, 1)
            );
            var timeoutClient = new FastApiInferenceClient(timeoutRestClient, timeoutProps, new ObjectMapper());
            assertThatThrownBy(() -> timeoutClient.qualityAudit(new FastApiInferenceClient.FastApiQualityAuditRequest(
                    java.util.UUID.randomUUID(), "a.wav", "0".repeat(64), null, null, 1.0, 0.0, "R6_Composite_Hardened6B")))
                    .isInstanceOf(ApiExceptions.UpstreamInferenceException.class)
                    .satisfies(ex -> {
                        var u = (ApiExceptions.UpstreamInferenceException) ex;
                        assertThat(u.getStatus()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
                        assertThat(u.getErrorCode()).isEqualTo("INFERENCE_SERVICE_UNREACHABLE_OR_TIMEOUT");
                    });
            assertThat(accepted.await(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void storageAdapterRejectsBlankRootAndResolvesPortableForwardSlashTempDir(@TempDir Path tempDir) {
        AppProperties blankProps = new AppProperties(
                new AppProperties.StorageProperties("   ", 1024, 1024),
                new AppProperties.SecurityProperties(false, ""),
                new AppProperties.AsyncProperties(2, 2, 8, 60),
                new AppProperties.InferenceProperties(false, "http://127.0.0.1:8090", "", 5, 120)
        );
        assertThatThrownBy(() -> new LocalFilesystemBlobStorageAdapter(blankProps))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SOMNISENSE_STORAGE_ROOT");

        String forwardSlashStorage = tempDir.resolve("portable_app_storage").toString().replace('\\', '/');
        AppProperties portableProps = new AppProperties(
                new AppProperties.StorageProperties(forwardSlashStorage, 1024, 1024),
                new AppProperties.SecurityProperties(false, ""),
                new AppProperties.AsyncProperties(2, 2, 8, 60),
                new AppProperties.InferenceProperties(false, "http://127.0.0.1:8090", "", 5, 120)
        );
        assertThat(portableProps.inference().effectiveRuntimeBundlesRoot()).isEqualTo("./data/runtime_bundles");
        Path cwd = Path.of("").toAbsolutePath().normalize();
        Path expectedRepoRoot = (cwd.getFileName() != null && "backend".equals(cwd.getFileName().toString()))
                ? cwd.getParent().normalize() : cwd;
        assertThat(AppProperties.resolvePortablePath("./data/app_storage"))
                .isEqualTo(expectedRepoRoot.resolve("data/app_storage").normalize());
        assertThat(portableProps.inference().resolvedRuntimeBundlesRoot())
                .isEqualTo(expectedRepoRoot.resolve("data/runtime_bundles").normalize());
        LocalFilesystemBlobStorageAdapter adapter = new LocalFilesystemBlobStorageAdapter(portableProps);
        assertThat(Files.isDirectory(tempDir.resolve("portable_app_storage").resolve(".staging"))).isTrue();
        assertThatThrownBy(() -> adapter.resolveSafeContainedPath("../escape"))
                .isInstanceOf(ApiExceptions.InvalidStreamException.class);
    }
}
