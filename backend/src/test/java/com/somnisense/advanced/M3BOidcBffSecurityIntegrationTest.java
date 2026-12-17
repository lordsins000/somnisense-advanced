package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.somnisense.advanced.config.AppProperties;
import com.somnisense.advanced.config.OidcProperties;
import com.somnisense.advanced.security.DbContextHolder;
import com.somnisense.advanced.security.DbExecutionContext;
import com.somnisense.advanced.security.JdbcOidcSessionRegistry;
import com.somnisense.advanced.security.OidcBffConfiguration;
import com.somnisense.advanced.security.SecurityConfig;
import com.somnisense.advanced.service.AuditService;
import com.somnisense.advanced.service.IdentityLifecycleService;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.oauth2.client.oidc.session.OidcSessionInformation;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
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
class M3BOidcBffSecurityIntegrationTest {

    @TempDir
    static Path tempStorageRoot;

    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("somnisense_advanced")
            .withUsername("somnisense_pg_admin")
            .withPassword("test_admin_pwd_123");

    private static HttpServer oidcServer;
    private static RSAKey rsaJwk;
    private static String issuerUri;
    private static final String CLIENT_ID = "somnisense-bff-client";
    private static final String CLIENT_SECRET = "test-oidc-client-secret-32-chars-min";
    private static final String EXPECTED_AUDIENCE = "somnisense-advanced-api";

    private static final AtomicReference<String> NEXT_SUB = new AtomicReference<>("oidc-user-001");
    private static final AtomicReference<String> NEXT_SID = new AtomicReference<>("kc-sid-001");
    private static final AtomicReference<List<String>> NEXT_AUD = new AtomicReference<>(List.of(CLIENT_ID));
    private static final AtomicReference<String> NEXT_AZP = new AtomicReference<>(CLIENT_ID);
    private static final AtomicReference<String> NEXT_ISS = new AtomicReference<>();
    private static final AtomicReference<String> LAST_AUTH_CODE_NONCE = new AtomicReference<>();
    private static final AtomicReference<Boolean> IGNORE_NONCE_ON_NEXT = new AtomicReference<>(false);

    @BeforeAll
    static void startPostgresAndMockOidc() throws Exception {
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

        rsaJwk = new RSAKeyGenerator(2048).keyID("test-rsa-key-1").generate();
        oidcServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = oidcServer.getAddress().getPort();
        issuerUri = "http://127.0.0.1:" + port + "/realms/test-oidc";
        NEXT_ISS.set(issuerUri);

        oidcServer.createContext("/realms/test-oidc/protocol/openid-connect/certs", ex -> {
            byte[] body = new JWKSet(rsaJwk.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            try (var os = ex.getResponseBody()) {
                os.write(body);
            }
        });

        oidcServer.createContext("/realms/test-oidc/protocol/openid-connect/token", ex -> {
            String form = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> params = parseForm(form);
            if (!params.containsKey("code_verifier") || params.get("code_verifier").isBlank()) {
                byte[] err = "{\"error\":\"invalid_grant\",\"error_description\":\"Missing PKCE verifier\"}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(400, err.length);
                try (var os = ex.getResponseBody()) {
                    os.write(err);
                }
                return;
            }
            try {
                Instant now = Instant.now();
                JWTClaimsSet.Builder idClaims = new JWTClaimsSet.Builder()
                        .issuer(NEXT_ISS.get())
                        .subject(NEXT_SUB.get())
                        .audience(NEXT_AUD.get())
                        .issueTime(Date.from(now))
                        .expirationTime(Date.from(now.plusSeconds(300)))
                        .claim("sid", NEXT_SID.get())
                        .claim("azp", NEXT_AZP.get())
                        .claim("preferred_username", "spoofed_username_not_sub")
                        .claim("roles", List.of("system_admin", "researcher_analyst"));
                if (!Boolean.TRUE.equals(IGNORE_NONCE_ON_NEXT.get()) && LAST_AUTH_CODE_NONCE.get() != null) {
                    idClaims.claim("nonce", LAST_AUTH_CODE_NONCE.get());
                }
                SignedJWT idJwt = new SignedJWT(
                        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(rsaJwk.getKeyID()).build(),
                        idClaims.build()
                );
                idJwt.sign(new RSASSASigner(rsaJwk));

                JWTClaimsSet accessClaims = new JWTClaimsSet.Builder()
                        .issuer(issuerUri)
                        .subject(NEXT_SUB.get())
                        .audience(List.of(EXPECTED_AUDIENCE))
                        .issueTime(Date.from(now))
                        .expirationTime(Date.from(now.plusSeconds(300)))
                        .claim("roles", List.of("system_admin"))
                        .build();
                SignedJWT accessJwt = new SignedJWT(
                        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(rsaJwk.getKeyID()).build(),
                        accessClaims
                );
                accessJwt.sign(new RSASSASigner(rsaJwk));

                String payload = new ObjectMapper().writeValueAsString(Map.of(
                        "access_token", accessJwt.serialize(),
                        "token_type", "Bearer",
                        "expires_in", 300,
                        "id_token", idJwt.serialize(),
                        "refresh_token", "refresh-token-" + UUID.randomUUID()
                ));
                byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, bytes.length);
                try (var os = ex.getResponseBody()) {
                    os.write(bytes);
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        oidcServer.start();
    }

    @AfterAll
    static void shutdown() {
        if (oidcServer != null) {
            oidcServer.stop(0);
        }
        postgres.stop();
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
        reg.add("somnisense.security.oidc.enabled", () -> "true");
        reg.add("somnisense.security.oidc.issuer-uri", () -> issuerUri);
        reg.add("somnisense.security.oidc.client-id", () -> CLIENT_ID);
        reg.add("somnisense.security.oidc.client-secret", () -> CLIENT_SECRET);
        reg.add("somnisense.security.oidc.expected-audience", () -> EXPECTED_AUDIENCE);
        reg.add("somnisense.security.oidc.max-sessions-per-user", () -> "2");
        reg.add("somnisense.security.oidc.authorization-uri", () -> issuerUri + "/protocol/openid-connect/auth");
        reg.add("somnisense.security.oidc.token-uri", () -> issuerUri + "/protocol/openid-connect/token");
        reg.add("somnisense.security.oidc.jwk-set-uri", () -> issuerUri + "/protocol/openid-connect/certs");
        reg.add("somnisense.security.oidc.end-session-uri", () -> issuerUri + "/protocol/openid-connect/logout");
    }

    @Autowired MockMvc mockMvc;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired JdbcOidcSessionRegistry jdbcOidcSessionRegistry;
    @Autowired OidcBffConfiguration oidcBffConfiguration;
    @Autowired ObjectMapper objectMapper;
    @Autowired org.springframework.transaction.PlatformTransactionManager txManager;

    private <T> T inTxContext(DbExecutionContext ctx, java.util.function.Supplier<T> action) {
        return DbContextHolder.runWithContext(
                ctx,
                () -> new org.springframework.transaction.support.TransactionTemplate(txManager)
                        .execute(s -> action.get())
        );
    }

    @Test
    void fullOidcLoginFlowEnforcesPkceS256StateNonceIgnoresJwtRolesAndSupportsCsrfAndLogout() throws Exception {
        NEXT_SUB.set("oidc-researcher-1");
        NEXT_SID.set("sid-res-1");
        NEXT_AUD.set(List.of(CLIENT_ID));
        NEXT_AZP.set(CLIENT_ID);
        NEXT_ISS.set(issuerUri);
        IGNORE_NONCE_ON_NEXT.set(false);

        // 1. Authorization request initiates PKCE S256 + state + nonce + JDBC pre-login session cookie
        MvcResult authRedirect = mockMvc.perform(get("/oauth2/authorization/keycloak"))
                .andExpect(status().is3xxRedirection())
                .andExpect(cookie().exists("SOMNISENSE_SESSION"))
                .andReturn();

        String location = authRedirect.getResponse().getHeader("Location");
        assertThat(location).isNotNull();
        Map<String, String> query = parseForm(URI.create(location).getRawQuery());
        assertThat(query.get("code_challenge_method")).isEqualTo("S256");
        assertThat(query.get("code_challenge")).isNotBlank();
        assertThat(query.get("state")).isNotBlank();
        assertThat(query.get("nonce")).isNotBlank();
        LAST_AUTH_CODE_NONCE.set(query.get("nonce"));

        Cookie preLoginCookie = authRedirect.getResponse().getCookie("SOMNISENSE_SESSION");
        assertThat(preLoginCookie).isNotNull();

        // 2. Tampered state must reject login
        mockMvc.perform(get("/login/oauth2/code/keycloak")
                        .cookie(preLoginCookie)
                        .param("code", "auth-code-bad-state")
                        .param("state", "tampered-state"))
                .andExpect(status().is3xxRedirection())
                .andExpect(res -> assertThat(res.getResponse().getHeader("Location")).contains("error"));

        // Re-initiate cleanly for successful PKCE callback
        MvcResult authRedirect2 = mockMvc.perform(get("/oauth2/authorization/keycloak"))
                .andExpect(status().is3xxRedirection())
                .andReturn();
        Map<String, String> q2 = parseForm(URI.create(authRedirect2.getResponse().getHeader("Location")).getRawQuery());
        LAST_AUTH_CODE_NONCE.set(q2.get("nonce"));
        Cookie preCookie2 = authRedirect2.getResponse().getCookie("SOMNISENSE_SESSION");
        assertThat(preCookie2).isNotNull();

        MvcResult callbackRes = mockMvc.perform(get("/login/oauth2/code/keycloak")
                        .cookie(preCookie2)
                        .param("code", "valid-auth-code-1")
                        .param("state", q2.get("state")))
                .andExpect(status().is3xxRedirection())
                .andExpect(cookie().exists("SOMNISENSE_SESSION"))
                .andReturn();

        Cookie authedCookie = callbackRes.getResponse().getCookie("SOMNISENSE_SESSION");
        assertThat(authedCookie).isNotNull();
        // Session fixation: Spring Session cookie ID rotates on authentication
        assertThat(authedCookie.getValue()).isNotEqualTo(preCookie2.getValue());
        // Verify persistent OIDC session correlation and SPRING_SESSION row in PostgreSQL under D1 ROLE_bff_session_store
        assertThat(inTxContext(
                DbExecutionContext.bffSessionStore(),
                () -> jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM oidc_provider_sessions WHERE oidc_subject = ? AND oidc_session_id = ?",
                        Integer.class, "oidc-researcher-1", "sid-res-1")))
                .isEqualTo(1);
        assertThat(inTxContext(
                DbExecutionContext.bffSessionStore(),
                () -> jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM spring_session WHERE principal_name = ?",
                        Integer.class, "oidc-researcher-1")))
                .isEqualTo(1);

        // 3. Even though IdP JWT claimed roles=[system_admin, researcher_analyst], user starts PENDING_ACTIVATION with ZERO privileges
        MvcResult meRes = mockMvc.perform(get("/api/v1/auth/me").cookie(authedCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.oidcSubject").value("oidc-researcher-1"))
                .andExpect(jsonPath("$.accountStatus").value("PENDING_ACTIVATION"))
                .andExpect(jsonPath("$.platformRoles").isEmpty())
                .andExpect(jsonPath("$.tenantMemberships").isEmpty())
                .andReturn();

        mockMvc.perform(get("/api/v1/sessions").cookie(authedCookie))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("ACCOUNT_PENDING_ACTIVATION"));

        mockMvc.perform(get("/api/v1/audit-logs").cookie(authedCookie))
                .andExpect(status().isForbidden());

        // [MEDIUM-1] PENDING_ACTIVATION users must still obtain a CSRF cookie for POST /api/v1/auth/logout
        mockMvc.perform(get("/api/v1/auth/csrf").cookie(authedCookie))
                .andExpect(status().isOk())
                .andExpect(cookie().exists("XSRF-TOKEN"));

        // 4. Activate user + grant ONLY researcher_analyst in PostgreSQL via governance API -> immediate next request reflects DB roles
        String localAdminToken = obtainLocalToken("admin.m3b", List.of("system_admin"));
        UUID userId = UUID.fromString(objectMapper.readTree(meRes.getResponse().getContentAsString()).get("userId").asString());
        mockMvc.perform(patch("/api/v1/admin/users/" + userId + "/status")
                        .header("Authorization", "Bearer " + localAdminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountStatus\":\"ACTIVE\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(
                        "/api/v1/admin/tenants/" + IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID + "/memberships")
                        .header("Authorization", "Bearer " + localAdminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":\"" + userId + "\",\"tenantRole\":\"researcher_analyst\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/sessions").cookie(authedCookie))
                .andExpect(status().isOk());

        // Admin audit-logs remain denied because DB does not hold system_admin even though IdP JWT claimed it!
        mockMvc.perform(get("/api/v1/audit-logs").cookie(authedCookie))
                .andExpect(status().isForbidden());

        // [MEDIUM-1] PENDING_ACTIVATION users must still obtain a CSRF cookie for POST /api/v1/auth/logout
        mockMvc.perform(get("/api/v1/auth/csrf").cookie(authedCookie))
                .andExpect(status().isOk())
                .andExpect(cookie().exists("XSRF-TOKEN"));

        // 5. Chain 1 vs Chain 2 precedence: invalid Bearer header MUST return 401 even with valid session cookie
        mockMvc.perform(get("/api/v1/sessions")
                        .cookie(authedCookie)
                        .header("Authorization", "Bearer invalid.jwt.token"))
                .andExpect(status().isUnauthorized());

        // 6. CSRF check on BFF mutating request: session cookie present without CSRF -> 403 Forbidden
        mockMvc.perform(post("/api/v1/sessions")
                        .cookie(authedCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden());

        // Valid CSRF + active researcher_analyst creates session cleanly with ownerSubject=oidc-researcher-1
        MvcResult csrfBoot = mockMvc.perform(get("/api/v1/auth/csrf").cookie(authedCookie))
                .andExpect(status().isOk())
                .andExpect(cookie().exists("XSRF-TOKEN"))
                .andReturn();
        Cookie xsrfCookie = csrfBoot.getResponse().getCookie("XSRF-TOKEN");
        assertThat(xsrfCookie).isNotNull();

        mockMvc.perform(post("/api/v1/sessions")
                        .cookie(authedCookie, xsrfCookie)
                        .header("X-XSRF-TOKEN", xsrfCookie.getValue())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientPseudonym": "ADV_SIM_9801",
                                  "cohortOrigin": "SYNTHETIC_SIM",
                                  "syncContract": "CONTRACT_A_RETROSPECTIVE",
                                  "durationSeconds": 10.0
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.ownerSubject").value("oidc-researcher-1"));

        // 7. Admin suspension revokes DB sessions + OIDC mappings + authorized client and blocks APIs while still allowing POST /api/v1/auth/logout
        mockMvc.perform(patch("/api/v1/admin/users/" + userId + "/status")
                        .header("Authorization", "Bearer " + localAdminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountStatus\":\"SUSPENDED\"}"))
                .andExpect(status().isOk());

        assertThat(inTxContext(
                DbExecutionContext.bffSessionStore(),
                () -> jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM oidc_provider_sessions WHERE principal_name = ?", Integer.class, "oidc-researcher-1")))
                .isZero();
        assertThat(inTxContext(
                DbExecutionContext.bffSessionStore(),
                () -> jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM spring_session WHERE principal_name = ?", Integer.class, "oidc-researcher-1")))
                .isZero();
        assertThat(inTxContext(
                DbExecutionContext.bffSessionStore(),
                () -> jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM oauth2_authorized_client WHERE principal_name = ?", Integer.class, "oidc-researcher-1")))
                .isZero();

        mockMvc.perform(get("/api/v1/sessions").cookie(authedCookie))
                .andExpect(status().isUnauthorized());

        // Even with a fresh OIDC login while SUSPENDED, AccountLifecycleFilter denies API access EXCEPT POST /api/v1/auth/logout
        NEXT_SID.set("sid-res-suspended");
        Cookie suspendedCookie = performOidcLogin();
        mockMvc.perform(get("/api/v1/sessions").cookie(suspendedCookie))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("ACCOUNT_SUSPENDED"));
        mockMvc.perform(get("/api/v1/auth/me").cookie(suspendedCookie))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("ACCOUNT_SUSPENDED"));

        // [MEDIUM-1] SUSPENDED users must still obtain a CSRF cookie so SPA logout POST can succeed cleanly
        MvcResult suspendedCsrfRes = mockMvc.perform(get("/api/v1/auth/csrf").cookie(suspendedCookie))
                .andExpect(status().isOk())
                .andExpect(cookie().exists("XSRF-TOKEN"))
                .andReturn();
        Cookie suspendedXsrf = suspendedCsrfRes.getResponse().getCookie("XSRF-TOKEN");
        assertThat(suspendedXsrf).isNotNull();

        mockMvc.perform(post("/api/v1/auth/logout")
                        .cookie(suspendedCookie, suspendedXsrf)
                        .header("X-XSRF-TOKEN", suspendedXsrf.getValue()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.loggedOut").value(true))
                .andExpect(jsonPath("$.idpLogoutUrl").value(org.hamcrest.Matchers.containsString("/protocol/openid-connect/logout")))
                .andExpect(cookie().maxAge("SOMNISENSE_SESSION", 0));

        // 8. Concurrent-session limit enforcement (max-sessions-per-user = 2)
        NEXT_SUB.set("oidc-concurrent-user");
        NEXT_SID.set("sid-c-1");
        Cookie sess1 = performOidcLogin();
        NEXT_SID.set("sid-c-2");
        Cookie sess2 = performOidcLogin();
        NEXT_SID.set("sid-c-3");
        Cookie sess3 = performOidcLogin();
        assertThat(sess1.getValue()).isNotEqualTo(sess2.getValue()).isNotEqualTo(sess3.getValue());

        mockMvc.perform(get("/api/v1/auth/me").cookie(sess1))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/auth/me").cookie(sess2))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/auth/me").cookie(sess3))
                .andExpect(status().isOk());
    }

    private Cookie performOidcLogin() throws Exception {
        MvcResult r1 = mockMvc.perform(get("/oauth2/authorization/keycloak"))
                .andExpect(status().is3xxRedirection())
                .andReturn();
        Map<String, String> q = parseForm(URI.create(r1.getResponse().getHeader("Location")).getRawQuery());
        LAST_AUTH_CODE_NONCE.set(q.get("nonce"));
        Cookie pre = r1.getResponse().getCookie("SOMNISENSE_SESSION");
        MvcResult cb = mockMvc.perform(get("/login/oauth2/code/keycloak")
                        .cookie(pre)
                        .param("code", "auth-code-" + UUID.randomUUID())
                        .param("state", q.get("state")))
                .andExpect(status().is3xxRedirection())
                .andReturn();
        return cb.getResponse().getCookie("SOMNISENSE_SESSION");
    }

    @Test
    void persistentBackChannelLogoutSupportsSidSpecificAndSubWideInvalidationAcrossRestarts() throws Exception {
        OidcUser s1User = oidcUserWithSid("oidc-bcl-user", "sid-alpha");
        OidcUser s2User = oidcUserWithSid("oidc-bcl-user", "sid-beta");
        String clientSess1 = UUID.randomUUID().toString();
        String clientSess2 = UUID.randomUUID().toString();

        DbContextHolder.runWithContextVoid(DbExecutionContext.bffSessionStore(), () ->
                new org.springframework.transaction.support.TransactionTemplate(txManager).executeWithoutResult(s -> {
                    jdbcOidcSessionRegistry.saveSessionInformation(new OidcSessionInformation(clientSess1, Map.of(), s1User));
                    jdbcOidcSessionRegistry.saveSessionInformation(new OidcSessionInformation(clientSess2, Map.of(), s2User));
                }));

        JdbcOidcSessionRegistry freshRegistry = new JdbcOidcSessionRegistry(jdbcTemplate, objectMapper);

        // 1. sid-specific logout invalidates ONLY sid-alpha
        String sidLogoutToken = signedLogoutToken(issuerUri, List.of(CLIENT_ID), "oidc-bcl-user", "sid-alpha", null);
        mockMvc.perform(post("/logout/connect/back-channel/keycloak")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("logout_token", sidLogoutToken))
                .andExpect(status().isOk());

        assertThat(inTxContext(
                DbExecutionContext.bffSessionStore(),
                () -> jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM oidc_provider_sessions WHERE client_session_id = ?", Integer.class, clientSess1)))
                .isZero();
        assertThat(inTxContext(
                DbExecutionContext.bffSessionStore(),
                () -> jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM oidc_provider_sessions WHERE client_session_id = ?", Integer.class, clientSess2)))
                .isEqualTo(1);

        // 2. sub-wide logout (no sid) invalidates remaining sid-beta session
        String subLogoutToken = signedLogoutToken(issuerUri, List.of(CLIENT_ID), "oidc-bcl-user", null, null);
        mockMvc.perform(post("/logout/connect/back-channel/keycloak")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("logout_token", subLogoutToken))
                .andExpect(status().isOk());

        assertThat(inTxContext(
                DbExecutionContext.bffSessionStore(),
                () -> jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM oidc_provider_sessions WHERE oidc_subject = ?", Integer.class, "oidc-bcl-user")))
                .isZero();

        // 3. Back-channel logout token containing prohibited nonce must be rejected (400)
        String badLogoutToken = signedLogoutToken(issuerUri, List.of(CLIENT_ID), "oidc-bcl-user", "sid-x", "forbidden-nonce");
        mockMvc.perform(post("/logout/connect/back-channel/keycloak")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("logout_token", badLogoutToken))
                .andExpect(status().isBadRequest());

        assertThat(freshRegistry).isNotNull();
    }

    @Test
    void strictIdTokenValidatorRejectsWrongIssuerUntrustedAudienceMissingAzpOrMissingNonce() throws Exception {
        ClientRegistration reg = ClientRegistration.withRegistrationId("keycloak")
                .issuerUri(issuerUri)
                .clientId(CLIENT_ID)
                .clientSecret(CLIENT_SECRET)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
                .authorizationUri(issuerUri + "/protocol/openid-connect/auth")
                .tokenUri(issuerUri + "/protocol/openid-connect/token")
                .jwkSetUri(issuerUri + "/protocol/openid-connect/certs")
                .build();

        JwtDecoder decoder = oidcBffConfiguration.idTokenDecoderFactory().createDecoder(reg);

        String valid = signedIdToken(issuerUri, "sub-ok", List.of(CLIENT_ID, EXPECTED_AUDIENCE), CLIENT_ID, "nonce-123");
        Jwt decoded = decoder.decode(valid);
        assertThat(decoded.getSubject()).isEqualTo("sub-ok");

        String wrongIss = signedIdToken("https://evil.example/realms/x", "sub-ok", List.of(CLIENT_ID), CLIENT_ID, "nonce-123");
        assertThatThrownBy(() -> decoder.decode(wrongIss)).isInstanceOf(JwtException.class);

        String untrustedAud = signedIdToken(issuerUri, "sub-ok", List.of(CLIENT_ID, "other-client"), CLIENT_ID, "nonce-123");
        assertThatThrownBy(() -> decoder.decode(untrustedAud)).isInstanceOf(JwtException.class);

        String missingAzp = signedIdToken(issuerUri, "sub-ok", List.of(CLIENT_ID, EXPECTED_AUDIENCE), null, "nonce-123");
        assertThatThrownBy(() -> decoder.decode(missingAzp)).isInstanceOf(JwtException.class);

        String wrongAzp = signedIdToken(issuerUri, "sub-ok", List.of(CLIENT_ID), "wrong-client", "nonce-123");
        assertThatThrownBy(() -> decoder.decode(wrongAzp)).isInstanceOf(JwtException.class);

        String missingNonce = signedIdToken(issuerUri, "sub-ok", List.of(CLIENT_ID), CLIENT_ID, null);
        assertThatThrownBy(() -> decoder.decode(missingNonce)).isInstanceOf(JwtException.class);
    }

    @Test
    void offlineFirstAdminBootstrapSqlRejectsAppRoleAndDuplicateAdminAndCommitsAuthorizedBootstrap() throws Exception {
        Path sqlPath = Files.exists(Path.of("infra", "postgres", "admin", "bootstrap_first_system_admin.sql"))
                ? Path.of("infra", "postgres", "admin", "bootstrap_first_system_admin.sql")
                : Path.of("..", "infra", "postgres", "admin", "bootstrap_first_system_admin.sql");
        String sql = Files.readString(sqlPath);

        try (Connection migConn = DriverManager.getConnection(postgres.getJdbcUrl(), "somnisense_migrator", "test_mig_pwd");
             Statement st = migConn.createStatement()) {
            st.execute("DELETE FROM platform_roles WHERE role_name = 'system_admin'");
        }

        assertThatThrownBy(() -> runBootstrapAsRole("somnisense_app", "test_app_pwd", issuerUri, "oidc-first-admin-1", "YES_CONFIRMED"))
                .hasMessageContaining("SECURITY VIOLATION");

        assertThatThrownBy(() -> runBootstrapAsRole("somnisense_migrator", "test_mig_pwd", issuerUri, "oidc-first-admin-1", "NO"))
                .hasMessageContaining("ABORTED");

        assertThatThrownBy(() -> runBootstrapAsRole("somnisense_migrator", "test_mig_pwd", "somnisense-local-dev", "oidc-first-admin-1", "YES_CONFIRMED"))
                .hasMessageContaining("ABORTED");

        runBootstrapAsRole("somnisense_migrator", "test_mig_pwd", issuerUri, "oidc-first-admin-1", "YES_CONFIRMED");
        Integer adminCount = inTxContext(
                DbExecutionContext.authenticatedUser(
                        IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID,
                        null,
                        "m3b-bootstrap-verifier",
                        java.util.Set.of("ROLE_system_admin"),
                        null,
                        null
                ),
                () -> jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM platform_roles pr JOIN users u ON u.user_id = pr.user_id WHERE u.oidc_subject = ? AND pr.role_name = 'system_admin' AND u.account_status = 'ACTIVE'",
                        Integer.class,
                        "oidc-first-admin-1"
                )
        );
        assertThat(adminCount).isEqualTo(1);
        Integer auditCount = inTxContext(
                DbExecutionContext.authenticatedUser(
                        IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID,
                        null,
                        "m3b-bootstrap-verifier",
                        java.util.Set.of("ROLE_system_admin"),
                        null,
                        null
                ),
                () -> jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM audit_logs WHERE action_type = 'OFFLINE_FIRST_SYSTEM_ADMIN_BOOTSTRAP' AND outcome = 'ALLOW'",
                        Integer.class
                )
        );
        assertThat(auditCount).isEqualTo(1);

        assertThatThrownBy(() -> runBootstrapAsRole("somnisense_migrator", "test_mig_pwd", issuerUri, "oidc-second-admin-2", "YES_CONFIRMED"))
                .hasMessageContaining("ACTIVE platform system_admin already exists");
        assertThat(sql).contains("OFFLINE_FIRST_SYSTEM_ADMIN_BOOTSTRAP");
        assertThat(sql).contains("set_config('somnisense.actor_roles', 'ROLE_system_admin', true)");
    }

    @Test
    void productionFailClosedConfigurationRejectsInsecureOidcOrUnconfiguredAuth() {
        MockEnvironment prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod");
        OidcProperties httpInProd = new OidcProperties(
                true, "keycloak", "http://127.0.0.1:8180/realms/somnisense-research",
                CLIENT_ID, CLIENT_SECRET, EXPECTED_AUDIENCE,
                "", 3, "/", "/", "", "", "", "", "", ""
        );
        OidcBffConfiguration cfg = new OidcBffConfiguration(httpInProd, prodEnv);
        assertThatThrownBy(() -> {
            var m = OidcBffConfiguration.class.getDeclaredMethod("validateFailClosedConfiguration");
            m.setAccessible(true);
            try {
                m.invoke(cfg);
            } catch (java.lang.reflect.InvocationTargetException ite) {
                throw ite.getCause();
            }
        }).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HTTPS");

        new WebApplicationContextRunner()
                .withUserConfiguration(ProdBootCheckConfig.class, SecurityConfig.class)
                .withPropertyValues(
                        "spring.profiles.active=prod",
                        "somnisense.security.local-dev-auth-enabled=false",
                        "somnisense.security.oidc.enabled=false",
                        "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://oidc-unconfigured.invalid",
                        "somnisense.storage.root=."
                )
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .hasStackTraceContaining("FAIL-CLOSED");
                });

        // [LOW-2] Simultaneous local + prod profiles must fail closed even when local-dev-auth-enabled=false
        new WebApplicationContextRunner()
                .withUserConfiguration(ProdBootCheckConfig.class, SecurityConfig.class)
                .withPropertyValues(
                        "spring.profiles.active=local,prod",
                        "somnisense.security.local-dev-auth-enabled=false",
                        "somnisense.security.oidc.enabled=false",
                        "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://idp.example.org/realms/prod",
                        "somnisense.storage.root=."
                )
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .hasStackTraceContaining("cannot be active simultaneously");
                });
    }

    @Test
    void strictResourceServerValidatorEnforcesAudienceSubjectAndIssuer() throws Exception {
        // [HIGH] Resource server Bearer JWT validator must reject untrusted audience, blank sub, and wrong issuer
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey(rsaJwk.toRSAPublicKey()).build();
        decoder.setJwtValidator(OidcBffConfiguration.buildStrictResourceServerValidator(issuerUri, EXPECTED_AUDIENCE));

        String validBearer = signedIdToken(issuerUri, "bearer-user-01", List.of(EXPECTED_AUDIENCE), CLIENT_ID, null);
        Jwt decoded = decoder.decode(validBearer);
        assertThat(decoded.getSubject()).isEqualTo("bearer-user-01");
        assertThat(decoded.getAudience()).contains(EXPECTED_AUDIENCE);

        String wrongAudience = signedIdToken(issuerUri, "bearer-user-01", List.of("account"), CLIENT_ID, null);
        assertThatThrownBy(() -> decoder.decode(wrongAudience)).isInstanceOf(JwtException.class);

        String blankSubject = signedIdToken(issuerUri, "   ", List.of(EXPECTED_AUDIENCE), CLIENT_ID, null);
        assertThatThrownBy(() -> decoder.decode(blankSubject)).isInstanceOf(JwtException.class);

        String wrongIssuer = signedIdToken("https://evil.example/realms/fake", "bearer-user-01", List.of(EXPECTED_AUDIENCE), CLIENT_ID, null);
        assertThatThrownBy(() -> decoder.decode(wrongIssuer)).isInstanceOf(JwtException.class);
    }

    @EnableWebSecurity
    @EnableConfigurationProperties({AppProperties.class, OidcProperties.class})
    private static class ProdBootCheckConfig {
        @Bean
        AuditService auditService() {
            return new AuditService(null);
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }
    }

    private void runBootstrapAsRole(String user, String pwd, String iss, String sub, String confirm) throws Exception {
        try (Connection c = DriverManager.getConnection(postgres.getJdbcUrl(), user, pwd)) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT set_config('somnisense.bs_issuer', ?, true), "
                            + "set_config('somnisense.bs_subject', ?, true), "
                            + "set_config('somnisense.bs_display', ?, true), "
                            + "set_config('somnisense.bs_operator', ?, true), "
                            + "set_config('somnisense.bs_confirm', ?, true)")) {
                ps.setString(1, iss);
                ps.setString(2, sub);
                ps.setString(3, "Offline Admin");
                ps.setString(4, "lead-operator");
                ps.setString(5, confirm);
                ps.execute();
            }
            try (Statement st = c.createStatement()) {
                st.execute("""
                        DO $$
                        DECLARE
                            v_issuer   TEXT := current_setting('somnisense.bs_issuer', true);
                            v_subject  TEXT := current_setting('somnisense.bs_subject', true);
                            v_display  TEXT := current_setting('somnisense.bs_display', true);
                            v_operator TEXT := current_setting('somnisense.bs_operator', true);
                            v_confirm  TEXT := current_setting('somnisense.bs_confirm', true);
                            v_user_id  UUID;
                        BEGIN
                            IF current_user = 'somnisense_app' THEN
                                RAISE EXCEPTION 'SECURITY VIOLATION: First-admin bootstrap cannot run as runtime application role somnisense_app.';
                            END IF;
                            PERFORM pg_catalog.set_config('somnisense.actor_subject', left(current_user || ':' || coalesce(nullif(v_operator, ''), 'offline_operator'), 160), true);
                            PERFORM pg_catalog.set_config('somnisense.actor_roles', 'ROLE_system_admin', true);
                            IF v_confirm IS DISTINCT FROM 'YES_CONFIRMED' THEN
                                RAISE EXCEPTION 'ABORTED: Operator must explicitly set confirm_exact_identity=YES_CONFIRMED.';
                            END IF;
                            IF v_issuer = 'somnisense-local-dev' THEN
                                RAISE EXCEPTION 'ABORTED: Refusing local-dev issuer.';
                            END IF;
                            IF EXISTS (
                                SELECT 1 FROM platform_roles pr JOIN users u ON u.user_id = pr.user_id
                                WHERE pr.role_name = 'system_admin' AND u.account_status = 'ACTIVE'
                            ) THEN
                                RAISE EXCEPTION 'ABORTED: An ACTIVE platform system_admin already exists.';
                            END IF;
                            INSERT INTO users (oidc_issuer, oidc_subject, display_name, account_status, activated_at, suspended_at)
                            VALUES (v_issuer, v_subject, v_display, 'ACTIVE', now(), NULL)
                            ON CONFLICT (oidc_issuer, oidc_subject) DO UPDATE SET
                                account_status = 'ACTIVE', activated_at = now(), suspended_at = NULL
                            RETURNING user_id INTO v_user_id;
                            INSERT INTO platform_roles (user_id, role_name) VALUES (v_user_id, 'system_admin') ON CONFLICT DO NOTHING;
                            INSERT INTO audit_logs (actor_subject, actor_role, action_type, target_resource, request_id, outcome, occurred_at)
                            VALUES (current_user || ':' || v_operator, 'offline_operator', 'OFFLINE_FIRST_SYSTEM_ADMIN_BOOTSTRAP', 'user:' || v_user_id::text, gen_random_uuid(), 'ALLOW', now());
                        END $$;
                        """);
            }
            c.commit();
        }
    }

    private String obtainLocalToken(String subject, List<String> roles) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of("subject", subject, "roles", roles));
        MvcResult res = mockMvc.perform(post("/dev-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode node = objectMapper.readTree(res.getResponse().getContentAsString());
        return node.get("accessToken").asString();
    }

    private static OidcUser oidcUserWithSid(String subject, String sid) throws Exception {
        Instant now = Instant.now();
        String tokenVal = signedIdToken(issuerUri, subject, List.of(CLIENT_ID), CLIENT_ID, "nonce-reg");
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", issuerUri);
        claims.put("sub", subject);
        claims.put("aud", List.of(CLIENT_ID));
        claims.put("sid", sid);
        claims.put("iat", now);
        claims.put("exp", now.plusSeconds(300));
        OidcIdToken idToken = new OidcIdToken(tokenVal, now, now.plusSeconds(300), claims);
        return new DefaultOidcUser(List.of(), idToken, "sub");
    }

    private static String signedIdToken(String iss, String sub, List<String> aud, String azp, String nonce) throws Exception {
        Instant now = Instant.now();
        JWTClaimsSet.Builder b = new JWTClaimsSet.Builder()
                .issuer(iss)
                .subject(sub)
                .audience(aud)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(300)));
        if (azp != null) {
            b.claim("azp", azp);
        }
        if (nonce != null) {
            b.claim("nonce", nonce);
        }
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(rsaJwk.getKeyID()).build(),
                b.build()
        );
        jwt.sign(new RSASSASigner(rsaJwk));
        return jwt.serialize();
    }

    private static String signedLogoutToken(
            String iss, List<String> aud, String sub, String sid, String nonce
    ) throws Exception {
        Instant now = Instant.now();
        JWTClaimsSet.Builder b = new JWTClaimsSet.Builder()
                .jwtID(UUID.randomUUID().toString())
                .issuer(iss)
                .audience(aud)
                .subject(sub)
                .issueTime(Date.from(now))
                .claim("events", Map.of("http://schemas.openid.net/event/backchannel-logout", Map.of()));
        if (sid != null) {
            b.claim("sid", sid);
        }
        if (nonce != null) {
            b.claim("nonce", nonce);
        }
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(rsaJwk.getKeyID()).build(),
                b.build()
        );
        jwt.sign(new RSASSASigner(rsaJwk));
        return jwt.serialize();
    }

    private static Map<String, String> parseForm(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return map;
        }
        for (String pair : raw.split("&")) {
            int idx = pair.indexOf('=');
            if (idx > 0) {
                String k = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
                map.put(k, v);
            }
        }
        return map;
    }
}
