package com.somnisense.advanced.security;

import com.somnisense.advanced.config.OidcProperties;
import com.somnisense.advanced.service.AuditService;
import com.somnisense.advanced.service.IdentityLifecycleService;
import jakarta.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.client.JdbcOAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.oidc.authentication.OidcIdTokenDecoderFactory;
import org.springframework.security.oauth2.client.oidc.authentication.OidcIdTokenValidator;
import org.springframework.security.oauth2.client.oidc.session.OidcSessionRegistry;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.ClientRegistrations;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.client.web.AuthenticatedPrincipalOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtDecoderFactory;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.authentication.logout.LogoutHandler;
import org.springframework.security.web.session.HttpSessionEventPublisher;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.Session;
import org.springframework.session.security.SpringSessionBackedSessionRegistry;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.session.web.http.DefaultCookieSerializer;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionOperations;
import tools.jackson.databind.ObjectMapper;

@Configuration
public class OidcBffConfiguration {

    private final OidcProperties oidcProperties;
    private final Environment environment;

    public OidcBffConfiguration(OidcProperties oidcProperties, Environment environment) {
        this.oidcProperties = oidcProperties;
        this.environment = environment;
    }

    @PostConstruct
    void validateFailClosedConfiguration() {
        boolean isLocal = environment.acceptsProfiles(Profiles.of("local"));
        boolean isProd = environment.acceptsProfiles(Profiles.of("prod"));
        if (isLocal && isProd) {
            throw new IllegalStateException(
                    "SECURITY VIOLATION: 'local' and 'prod' profiles cannot be active simultaneously.");
        }
        if (!oidcProperties.enabled()) {
            return;
        }
        String issuer = oidcProperties.issuerUri() == null ? "" : oidcProperties.issuerUri().trim();
        String clientId = oidcProperties.clientId() == null ? "" : oidcProperties.clientId().trim();
        String clientSecret = oidcProperties.clientSecret() == null ? "" : oidcProperties.clientSecret().trim();
        String expectedAudience = oidcProperties.expectedAudience() == null ? "" : oidcProperties.expectedAudience().trim();

        if (issuer.isEmpty() || clientId.isEmpty() || clientSecret.length() < 16 || expectedAudience.isEmpty()) {
            throw new IllegalStateException(
                    "FAIL-CLOSED: OIDC enabled requires non-blank OIDC_ISSUER_URI, SOMNISENSE_OIDC_CLIENT_ID, "
                            + "SOMNISENSE_OIDC_CLIENT_SECRET (>=16 chars), and SOMNISENSE_OIDC_EXPECTED_AUDIENCE.");
        }
        if (isProd && !issuer.startsWith("https://")) {
            throw new IllegalStateException(
                    "FAIL-CLOSED: Production OIDC issuer URI must use HTTPS scheme.");
        }
    }

    @Bean
    public CookieSerializer cookieSerializer() {
        boolean localProfile = environment.acceptsProfiles(Profiles.of("local"));
        DefaultCookieSerializer serializer = new DefaultCookieSerializer();
        serializer.setCookieName(oidcProperties.effectiveSessionCookieName(localProfile));
        serializer.setUseHttpOnlyCookie(true);
        serializer.setUseSecureCookie(!localProfile);
        serializer.setCookiePath("/");
        serializer.setSameSite("Lax");
        return serializer;
    }

    @Bean
    public JdbcOidcSessionRegistry oidcSessionRegistry(
            JdbcOperations jdbc,
            ObjectMapper objectMapper,
            @Value("${spring.session.timeout:30m}") java.time.Duration sessionTimeout,
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider
    ) {
        return new JdbcOidcSessionRegistry(jdbc, objectMapper, sessionTimeout, transactionManagerProvider.getIfAvailable());
    }

    @Bean
    public LogoutHandler oidcBackChannelLogoutHandler(
            JdbcOidcSessionRegistry oidcSessionRegistry,
            SessionRevocationService sessionRevocationService,
            AuditService auditService
    ) {
        return new JdbcBackedOidcBackChannelLogoutHandler(oidcSessionRegistry, sessionRevocationService, auditService);
    }

    @Bean
    public SpringSessionBackedSessionRegistry<? extends Session> springSessionBackedSessionRegistry(
            FindByIndexNameSessionRepository<? extends Session> sessionRepository
    ) {
        return new SpringSessionBackedSessionRegistry<>(sessionRepository);
    }

    @Bean
    public HttpSessionEventPublisher httpSessionEventPublisher() {
        return new HttpSessionEventPublisher();
    }

    @Bean
    @ConditionalOnProperty(prefix = "somnisense.security.oidc", name = "enabled", havingValue = "true")
    public ClientRegistrationRepository clientRegistrationRepository() {
        String regId = oidcProperties.effectiveRegistrationId();
        String issuer = oidcProperties.issuerUri().trim();
        ClientRegistration.Builder builder;
        if (!isBlank(oidcProperties.authorizationUri())
                && !isBlank(oidcProperties.tokenUri())
                && !isBlank(oidcProperties.jwkSetUri())) {
            builder = ClientRegistration.withRegistrationId(regId)
                    .issuerUri(issuer)
                    .authorizationUri(oidcProperties.authorizationUri().trim())
                    .tokenUri(oidcProperties.tokenUri().trim())
                    .jwkSetUri(oidcProperties.jwkSetUri().trim());
            if (!isBlank(oidcProperties.userInfoUri())) {
                builder.userInfoUri(oidcProperties.userInfoUri().trim());
            }
            if (!isBlank(oidcProperties.endSessionUri())) {
                builder.providerConfigurationMetadata(Map.of("end_session_endpoint", oidcProperties.endSessionUri().trim()));
            }
        } else {
            builder = ClientRegistrations.fromOidcIssuerLocation(issuer)
                    .registrationId(regId);
        }
        ClientRegistration registration = builder
                .clientId(oidcProperties.clientId().trim())
                .clientSecret(oidcProperties.clientSecret().trim())
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
                .scope("openid", "profile", "email")
                .userNameAttributeName("sub")
                .build();
        return new InMemoryClientRegistrationRepository(registration);
    }

    @Bean
    @ConditionalOnProperty(prefix = "somnisense.security.oidc", name = "enabled", havingValue = "true")
    public OAuth2AuthorizationRequestResolver pkceAuthorizationRequestResolver(
            ClientRegistrationRepository clientRegistrationRepository
    ) {
        DefaultOAuth2AuthorizationRequestResolver resolver =
                new DefaultOAuth2AuthorizationRequestResolver(clientRegistrationRepository, "/oauth2/authorization");
        resolver.setAuthorizationRequestCustomizer(builder -> {
            OAuth2AuthorizationRequestCustomizers.withPkce().accept(builder);
            OAuth2AuthorizationRequest preview = builder.build();
            Object method = preview.getAdditionalParameters().get("code_challenge_method");
            if (!"S256".equals(method)) {
                throw new IllegalStateException("PKCE code_challenge_method must enforce S256.");
            }
        });
        return resolver;
    }

    @Bean
    @ConditionalOnProperty(prefix = "somnisense.security.oidc", name = "enabled", havingValue = "true")
    public OAuth2AuthorizedClientService oauth2AuthorizedClientService(
            JdbcOperations jdbc,
            ClientRegistrationRepository clientRegistrationRepository,
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider
    ) {
        JdbcOAuth2AuthorizedClientService delegate =
                new JdbcOAuth2AuthorizedClientService(jdbc, clientRegistrationRepository);
        PlatformTransactionManager txManager = transactionManagerProvider.getIfAvailable();
        TransactionOperations bffTx = txManager != null
                ? RlsTransactionConfiguration.createBffTransactionOperations(txManager)
                : TransactionOperations.withoutTransaction();
        return new OAuth2AuthorizedClientService() {
            @Override
            public <T extends OAuth2AuthorizedClient> T loadAuthorizedClient(String clientRegistrationId, String principalName) {
                return bffTx.execute(status -> delegate.loadAuthorizedClient(clientRegistrationId, principalName));
            }

            @Override
            public void saveAuthorizedClient(OAuth2AuthorizedClient authorizedClient, Authentication principal) {
                bffTx.execute(status -> {
                    delegate.saveAuthorizedClient(authorizedClient, principal);
                    return null;
                });
            }

            @Override
            public void removeAuthorizedClient(String clientRegistrationId, String principalName) {
                bffTx.execute(status -> {
                    delegate.removeAuthorizedClient(clientRegistrationId, principalName);
                    return null;
                });
            }
        };
    }

    @Bean
    @ConditionalOnProperty(prefix = "somnisense.security.oidc", name = "enabled", havingValue = "true")
    public OAuth2AuthorizedClientRepository oauth2AuthorizedClientRepository(
            OAuth2AuthorizedClientService authorizedClientService
    ) {
        return new AuthenticatedPrincipalOAuth2AuthorizedClientRepository(authorizedClientService);
    }

    @Bean
    @ConditionalOnMissingBean(JwtDecoder.class)
    @ConditionalOnProperty(prefix = "somnisense.security.oidc", name = "enabled", havingValue = "true")
    @ConditionalOnProperty(prefix = "somnisense.security", name = "local-dev-auth-enabled", havingValue = "false", matchIfMissing = true)
    public JwtDecoder oidcResourceServerJwtDecoder(ClientRegistrationRepository clientRegistrationRepository) {
        ClientRegistration reg = clientRegistrationRepository.findByRegistrationId(oidcProperties.effectiveRegistrationId());
        String jwkSetUri = reg.getProviderDetails().getJwkSetUri();
        String issuer = reg.getProviderDetails().getIssuerUri();
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(jwkSetUri).build();
        decoder.setJwtValidator(buildStrictResourceServerValidator(issuer, oidcProperties.expectedAudience()));
        return decoder;
    }

    @Bean
    @ConditionalOnProperty(prefix = "somnisense.security.oidc", name = "enabled", havingValue = "true")
    public JwtDecoderFactory<ClientRegistration> idTokenDecoderFactory() {
        OidcIdTokenDecoderFactory factory = new OidcIdTokenDecoderFactory();
        factory.setJwtValidatorFactory(this::buildStrictIdTokenValidator);
        return factory;
    }

    @Bean
    @ConditionalOnProperty(prefix = "somnisense.security.oidc", name = "enabled", havingValue = "true")
    public OAuth2UserService<OidcUserRequest, OidcUser> somnisenseOidcUserService(
            IdentityLifecycleService identityLifecycleService
    ) {
        OidcUserService delegate = new OidcUserService();
        return userRequest -> {
            OidcUser oidcUser = delegate.loadUser(userRequest);
            String issuer = oidcUser.getIssuer() != null
                    ? oidcUser.getIssuer().toString()
                    : oidcUser.getClaimAsString("iss");
            String subject = oidcUser.getSubject();
            if (isBlank(issuer) || isBlank(subject)) {
                throw new IllegalStateException("OIDC principal missing required issuer or subject.");
            }
            String displayName = firstNonBlank(
                    oidcUser.getFullName(),
                    oidcUser.getPreferredUsername(),
                    oidcUser.getEmail(),
                    subject
            );
            String email = oidcUser.getEmail();

            String cleanIssuer = issuer.trim();
            String cleanSubject = subject.trim();
            return DbContextHolder.runWithContext(
                    DbExecutionContext.authResolver(cleanIssuer, cleanSubject),
                    () -> {
                        // Register first-time authenticated OIDC user as PENDING_ACTIVATION with ZERO privileges.
                        // Repeat logins are strictly read-only.
                        var user = identityLifecycleService.findOrRegisterOidcPendingUser(cleanIssuer, cleanSubject, displayName, email);
                        // Authorities ALWAYS come from PostgreSQL (never from IdP/JWT claims).
                        List<GrantedAuthority> dbAuthorities = identityLifecycleService.loadDbAuthoritiesForUser(user);
                        return new DefaultOidcUser(dbAuthorities, oidcUser.getIdToken(), oidcUser.getUserInfo(), "sub");
                    }
            );
        };
    }

    public static OAuth2TokenValidator<Jwt> buildStrictResourceServerValidator(String issuer, String expectedAudience) {
        String cleanExpectedAud = expectedAudience == null ? "" : expectedAudience.trim();
        OAuth2TokenValidator<Jwt> strictResourceValidator = jwt -> {
            List<OAuth2Error> errors = new ArrayList<>();
            if (isBlank(jwt.getSubject())) {
                errors.add(new OAuth2Error("invalid_token", "Bearer JWT subject (sub) must not be blank.", null));
            }
            List<String> audiences = jwt.getAudience();
            if (cleanExpectedAud.isEmpty() || audiences == null || !audiences.contains(cleanExpectedAud)) {
                errors.add(new OAuth2Error("invalid_audience", "Bearer JWT aud must include configured expected audience.", null));
            }
            return errors.isEmpty()
                    ? OAuth2TokenValidatorResult.success()
                    : OAuth2TokenValidatorResult.failure(errors);
        };
        OAuth2TokenValidator<Jwt> defaultWithIssuer = !isBlank(issuer)
                ? JwtValidators.createDefaultWithIssuer(issuer.trim())
                : jwt -> OAuth2TokenValidatorResult.failure(
                        new OAuth2Error("invalid_token", "A configured OIDC issuer is required.", null));
        return new DelegatingOAuth2TokenValidator<>(defaultWithIssuer, strictResourceValidator);
    }

    OAuth2TokenValidator<Jwt> buildStrictIdTokenValidator(ClientRegistration clientRegistration) {
        String issuer = clientRegistration.getProviderDetails().getIssuerUri();
        String clientId = clientRegistration.getClientId();
        String expectedAudience = oidcProperties.expectedAudience() == null ? "" : oidcProperties.expectedAudience().trim();

        OAuth2TokenValidator<Jwt> strictClaimsValidator = jwt -> {
            List<OAuth2Error> errors = new ArrayList<>();
            if (isBlank(jwt.getSubject())) {
                errors.add(new OAuth2Error("invalid_id_token", "ID token subject (sub) must not be blank.", null));
            }
            if (isBlank(jwt.getClaimAsString("nonce"))) {
                errors.add(new OAuth2Error("invalid_id_token", "ID token nonce claim is required.", null));
            }
            List<String> audiences = jwt.getAudience();
            if (audiences == null || audiences.isEmpty() || !audiences.contains(clientId)) {
                errors.add(new OAuth2Error("invalid_audience", "ID token aud must include configured client_id.", null));
            } else {
                for (String aud : audiences) {
                    boolean trusted = clientId.equals(aud)
                            || (!expectedAudience.isEmpty() && expectedAudience.equals(aud));
                    if (!trusted) {
                        errors.add(new OAuth2Error("invalid_audience", "ID token contains untrusted audience.", null));
                        break;
                    }
                }
            }
            String azp = jwt.getClaimAsString("azp");
            if (audiences != null && audiences.size() > 1 && isBlank(azp)) {
                errors.add(new OAuth2Error("invalid_azp", "ID token azp is required when multiple audiences exist.", null));
            }
            if (!isBlank(azp) && !clientId.equals(azp.trim())) {
                errors.add(new OAuth2Error("invalid_azp", "ID token azp must match configured client_id.", null));
            }
            return errors.isEmpty()
                    ? OAuth2TokenValidatorResult.success()
                    : OAuth2TokenValidatorResult.failure(errors);
        };

        return new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(issuer),
                new OidcIdTokenValidator(clientRegistration),
                strictClaimsValidator
        );
    }

    private static boolean isBlank(String val) {
        return val == null || val.isBlank();
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (!isBlank(c)) {
                return c.trim();
            }
        }
        return "";
    }
}
