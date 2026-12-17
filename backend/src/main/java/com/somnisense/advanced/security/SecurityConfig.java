package com.somnisense.advanced.security;

import com.somnisense.advanced.config.AppProperties;
import com.somnisense.advanced.config.OidcProperties;
import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.service.AuditService;
import com.somnisense.advanced.service.IdentityLifecycleService;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.core.convert.converter.Converter;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.oauth2.client.oidc.session.OidcSessionRegistry;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.authentication.logout.LogoutHandler;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import tools.jackson.databind.ObjectMapper;

@Configuration
@EnableMethodSecurity
public class SecurityConfig {

    private final AuditService auditService;
    private final ObjectMapper objectMapper;
    private final Environment environment;
    private final AppProperties appProperties;
    private final ObjectProvider<OidcProperties> oidcPropertiesProvider;

    public SecurityConfig(
            AuditService auditService,
            ObjectMapper objectMapper,
            Environment environment,
            AppProperties appProperties,
            ObjectProvider<OidcProperties> oidcPropertiesProvider
    ) {
        this.auditService = auditService;
        this.objectMapper = objectMapper;
        this.environment = environment;
        this.appProperties = appProperties;
        this.oidcPropertiesProvider = oidcPropertiesProvider;
    }

    /**
     * Chain 1 (@Order(1)): Stateless Bearer API tokens and (local-only) /dev-auth/token.
     * Matches Bearer Authorization headers explicitly so invalid Bearer tokens NEVER fall back to session cookies.
     */
    @Bean
    @Order(1)
    public SecurityFilterChain bearerApiFilterChain(
            HttpSecurity http,
            ObjectProvider<JwtDecoder> jwtDecoderProvider,
            ObjectProvider<SessionAccessGuard> sessionAccessGuardProvider,
            ObjectProvider<IdentityLifecycleService> identityLifecycleServiceProvider
    ) throws Exception {
        validateProfileAndFailClosedConfiguration();

        boolean localProfile = environment.acceptsProfiles(Profiles.of("local"));
        boolean allowLocalDevAuth = localProfile && appProperties.security().localDevAuthEnabled();
        IdentityLifecycleService lifecycleService = identityLifecycleServiceProvider.getIfAvailable();

        http
                .securityMatcher(request -> isBearerChainRequest(request, allowLocalDevAuth))
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> {
                    if (allowLocalDevAuth) {
                        auth.requestMatchers("/dev-auth/token").permitAll();
                    }
                    auth.requestMatchers("/api/v1/**").authenticated();
                    auth.requestMatchers("/actuator/metrics", "/actuator/metrics/**").hasAuthority("ROLE_system_admin");
                    auth.anyRequest().denyAll();
                })
                .exceptionHandling(eh -> eh
                        .authenticationEntryPoint((req, res, ex) -> {
                            auditService.recordIndependent(null, "HTTP_" + req.getMethod(), safeResourceLabel(req), DomainEnums.AuditOutcome.DENY);
                            writeProblem(res, HttpStatus.UNAUTHORIZED, "Authentication required", req.getRequestURI());
                        })
                        .accessDeniedHandler((req, res, ex) -> {
                            Authentication current = SecurityContextHolder.getContext().getAuthentication();
                            auditService.recordIndependent(current, "HTTP_" + req.getMethod(), safeResourceLabel(req), DomainEnums.AuditOutcome.DENY);
                            writeProblem(res, HttpStatus.FORBIDDEN, "Access denied", req.getRequestURI());
                        })
                )
                .oauth2ResourceServer(oauth2 -> {
                    JwtDecoder decoder = jwtDecoderProvider.getIfAvailable();
                    if (decoder != null) {
                        JwtDecoder enforced = wrapResourceServerDecoder(decoder, oidcPropertiesProvider.getIfAvailable());
                        oauth2.jwt(jwt -> jwt.decoder(enforced).jwtAuthenticationConverter(jwtAuthConverter(lifecycleService)));
                    } else {
                        oauth2.jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthConverter(lifecycleService)));
                    }
                });
        if (lifecycleService != null) {
            http.addFilterBefore(
                    new AccountLifecycleFilter(lifecycleService, auditService, objectMapper),
                    AuthorizationFilter.class
            );
        }
        SessionAccessGuard accessGuard = sessionAccessGuardProvider.getIfAvailable();
        if (accessGuard != null) {
            http.addFilterAfter(new StreamUploadAuthorizationFilter(accessGuard), AuthorizationFilter.class);
        }
        return http.build();
    }

    /**
     * Chain 2 (@Order(2)): Session-backed BFF for browser SPA clients, OIDC Authorization Code + PKCE login,
     * persistent OIDC back-channel logout, SPA CSRF protection, and terminal denyAll fallback.
     */
    @Bean
    @Order(2)
    public SecurityFilterChain bffWebFilterChain(
            HttpSecurity http,
            ObjectProvider<SessionAccessGuard> sessionAccessGuardProvider,
            ObjectProvider<IdentityLifecycleService> identityLifecycleServiceProvider,
            ObjectProvider<ClientRegistrationRepository> clientRegistrationRepositoryProvider,
            ObjectProvider<OAuth2AuthorizationRequestResolver> authorizationRequestResolverProvider,
            ObjectProvider<OAuth2UserService<OidcUserRequest, OidcUser>> oidcUserServiceProvider,
            ObjectProvider<OidcSessionRegistry> oidcSessionRegistryProvider,
            ObjectProvider<LogoutHandler> backChannelLogoutHandlerProvider,
            ObjectProvider<SessionRegistry> sessionRegistryProvider
    ) throws Exception {
        boolean localProfile = environment.acceptsProfiles(Profiles.of("local"));
        OidcProperties oidcProperties = oidcPropertiesProvider.getIfAvailable();

        CookieCsrfTokenRepository csrfRepo = CookieCsrfTokenRepository.withHttpOnlyFalse();
        csrfRepo.setCookiePath("/");
        csrfRepo.setCookieCustomizer(cookie -> cookie
                .path("/")
                .sameSite("Lax")
                .secure(!localProfile));

        String effectiveCookieName = oidcProperties != null
                ? oidcProperties.effectiveSessionCookieName(localProfile)
                : (localProfile ? "SOMNISENSE_SESSION" : "__Host-SOMNISENSE_SESSION");

        http
                .csrf(csrf -> csrf
                        .csrfTokenRepository(csrfRepo)
                        .spa()
                        .requireCsrfProtectionMatcher(request -> requiresBffCsrfProtection(request, effectiveCookieName))
                        .ignoringRequestMatchers("/logout/connect/back-channel/**"))
                .sessionManagement(sm -> {
                    sm.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED);
                    sm.sessionFixation(sf -> sf.changeSessionId());
                    SessionRegistry sessionRegistry = sessionRegistryProvider.getIfAvailable();
                    if (sessionRegistry != null && oidcProperties != null) {
                        sm.maximumSessions(oidcProperties.effectiveMaxSessionsPerUser())
                                .sessionRegistry(sessionRegistry)
                                .expiredSessionStrategy(event -> writeProblem(
                                        event.getResponse(),
                                        HttpStatus.UNAUTHORIZED,
                                        "Session expired or superseded",
                                        event.getRequest().getRequestURI()
                                ));
                    }
                })
                .authorizeHttpRequests(auth -> {
                    auth.requestMatchers("/actuator/health", "/actuator/health/**").permitAll();
                    auth.requestMatchers("/actuator/metrics", "/actuator/metrics/**").hasAuthority("ROLE_system_admin");
                    auth.requestMatchers("/api/v1/auth/csrf").permitAll();
                    if (localProfile) {
                        auth.requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll();
                    }
                    if (oidcProperties != null && oidcProperties.enabled()
                            && clientRegistrationRepositoryProvider.getIfAvailable() != null) {
                        auth.requestMatchers("/oauth2/authorization/**", "/login/oauth2/code/**", "/logout/connect/back-channel/**")
                                .permitAll();
                    }
                    auth.requestMatchers("/api/v1/**").authenticated();
                    auth.anyRequest().denyAll();
                })
                .exceptionHandling(eh -> eh
                        .authenticationEntryPoint((req, res, ex) -> {
                            auditService.recordIndependent(null, "HTTP_" + req.getMethod(), safeResourceLabel(req), DomainEnums.AuditOutcome.DENY);
                            writeProblem(res, HttpStatus.UNAUTHORIZED, "Authentication required", req.getRequestURI());
                        })
                        .accessDeniedHandler((req, res, ex) -> {
                            Authentication current = SecurityContextHolder.getContext().getAuthentication();
                            auditService.recordIndependent(current, "HTTP_" + req.getMethod(), safeResourceLabel(req), DomainEnums.AuditOutcome.DENY);
                            writeProblem(res, HttpStatus.FORBIDDEN, "Access denied", req.getRequestURI());
                        })
                );

        ClientRegistrationRepository clientRegistrationRepository = clientRegistrationRepositoryProvider.getIfAvailable();
        if (oidcProperties != null && oidcProperties.enabled() && clientRegistrationRepository != null) {
            OAuth2AuthorizationRequestResolver authReqResolver = authorizationRequestResolverProvider.getIfAvailable();
            OAuth2UserService<OidcUserRequest, OidcUser> oidcUserService = oidcUserServiceProvider.getIfAvailable();
            OidcSessionRegistry oidcSessionRegistry = oidcSessionRegistryProvider.getIfAvailable();
            LogoutHandler backChannelHandler = backChannelLogoutHandlerProvider.getIfAvailable();

            http.oauth2Login(oauth2 -> {
                oauth2.clientRegistrationRepository(clientRegistrationRepository);
                if (authReqResolver != null) {
                    oauth2.authorizationEndpoint(ae -> ae.authorizationRequestResolver(authReqResolver));
                }
                if (oidcUserService != null) {
                    oauth2.userInfoEndpoint(ui -> ui.oidcUserService(oidcUserService));
                }
                if (oidcSessionRegistry != null) {
                    oauth2.oidcSessionRegistry(oidcSessionRegistry);
                }
                String successTarget = oidcProperties.postLoginRedirectUri();
                if (successTarget != null && !successTarget.isBlank()) {
                    oauth2.defaultSuccessUrl(successTarget, true);
                }
            });

            if (oidcSessionRegistry != null || backChannelHandler != null) {
                http.oidcLogout(oidc -> {
                    oidc.clientRegistrationRepository(clientRegistrationRepository);
                    if (oidcSessionRegistry != null) {
                        oidc.oidcSessionRegistry(oidcSessionRegistry);
                    }
                    if (backChannelHandler != null) {
                        oidc.backChannel(bc -> bc.logoutHandler(backChannelHandler));
                    }
                });
            }
        }

        IdentityLifecycleService lifecycleService = identityLifecycleServiceProvider.getIfAvailable();
        if (lifecycleService != null) {
            http.addFilterBefore(
                    new AccountLifecycleFilter(lifecycleService, auditService, objectMapper),
                    AuthorizationFilter.class
            );
        }
        SessionAccessGuard accessGuard = sessionAccessGuardProvider.getIfAvailable();
        if (accessGuard != null) {
            http.addFilterAfter(new StreamUploadAuthorizationFilter(accessGuard), AuthorizationFilter.class);
        }
        return http.build();
    }

    private JwtDecoder wrapResourceServerDecoder(JwtDecoder delegate, OidcProperties oidcProperties) {
        boolean localProfile = environment.acceptsProfiles(Profiles.of("local"));
        boolean allowLocalClaims = localProfile && appProperties.security().localDevAuthEnabled();
        String expectedAudience = oidcProperties != null && oidcProperties.expectedAudience() != null
                ? oidcProperties.expectedAudience().trim()
                : environment.getProperty("somnisense.security.oidc.expected-audience", "somnisense-advanced-api").trim();
        String configuredIssuer = oidcProperties != null && oidcProperties.issuerUri() != null
                && !oidcProperties.issuerUri().isBlank()
                ? oidcProperties.issuerUri().trim()
                : environment.getProperty("spring.security.oauth2.resourceserver.jwt.issuer-uri", "").trim();
        return token -> {
            Jwt jwt = delegate.decode(token);
            String iss = jwt.getClaimAsString("iss");
            if (allowLocalClaims && IdentityLifecycleService.LOCAL_DEV_ISSUER.equals(iss)) {
                return jwt;
            }
            OAuth2TokenValidatorResult res = OidcBffConfiguration.buildStrictResourceServerValidator(configuredIssuer, expectedAudience)
                    .validate(jwt);
            if (res.hasErrors()) {
                var first = res.getErrors().iterator().next();
                throw new OAuth2AuthenticationException(first, first.getDescription());
            }
            return jwt;
        };
    }

    private void validateProfileAndFailClosedConfiguration() {
        boolean localProfile = environment.acceptsProfiles(Profiles.of("local"));
        boolean isProd = environment.acceptsProfiles(Profiles.of("prod"));
        if (appProperties.security().localDevAuthEnabled() && !localProfile) {
            throw new IllegalStateException("local-dev-auth-enabled may ONLY be enabled under active 'local' profile.");
        }
        if (localProfile && isProd) {
            throw new IllegalStateException("SECURITY VIOLATION: 'local' and 'prod' profiles cannot be active simultaneously.");
        }
        if (isProd) {
            OidcProperties oidcProperties = oidcPropertiesProvider.getIfAvailable();
            boolean oidcEnabled = oidcProperties != null && oidcProperties.enabled();
            String rsIssuer = environment.getProperty("spring.security.oauth2.resourceserver.jwt.issuer-uri", "");
            boolean validResourceServerIssuer = !rsIssuer.isBlank()
                    && rsIssuer.startsWith("https://")
                    && !rsIssuer.contains("oidc-unconfigured.invalid");
            if (!oidcEnabled && !validResourceServerIssuer) {
                throw new IllegalStateException(
                        "FAIL-CLOSED: Production profile requires enabled OIDC BFF or valid HTTPS JWT issuer-uri.");
            }
        }
    }

    private static boolean isBearerChainRequest(HttpServletRequest request, boolean allowLocalDevAuth) {
        String path = request.getRequestURI();
        String ctx = request.getContextPath();
        if (ctx != null && !ctx.isEmpty() && path.startsWith(ctx)) {
            path = path.substring(ctx.length());
        }
        if (allowLocalDevAuth && "/dev-auth/token".equals(path)) {
            return true;
        }
        if (path != null && (path.startsWith("/api/v1/")
                || "/actuator/metrics".equals(path)
                || path.startsWith("/actuator/metrics/"))) {
            String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
            return authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7);
        }
        return false;
    }

    @Bean
    @Profile("local")
    @ConditionalOnProperty(prefix = "somnisense.security", name = "local-dev-auth-enabled", havingValue = "true")
    public JwtDecoder localJwtDecoder(LocalJwtService localJwtService) {
        return localJwtService.buildLocalJwtDecoder();
    }

    @Bean
    public Converter<Jwt, AbstractAuthenticationToken> jwtAuthConverter(
            ObjectProvider<IdentityLifecycleService> identityLifecycleServiceProvider
    ) {
        return jwtAuthConverter(identityLifecycleServiceProvider.getIfAvailable());
    }

    private Converter<Jwt, AbstractAuthenticationToken> jwtAuthConverter(IdentityLifecycleService lifecycleService) {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(jwt -> {
            boolean localProfile = environment.acceptsProfiles(Profiles.of("local"));
            boolean allowLocalClaims = localProfile
                    && appProperties.security().localDevAuthEnabled()
                    && IdentityLifecycleService.LOCAL_DEV_ISSUER.equals(jwt.getClaimAsString("iss"));

            if (allowLocalClaims) {
                List<GrantedAuthority> authorities = new ArrayList<>();
                Object rolesClaim = jwt.getClaim("roles");
                if (rolesClaim instanceof Collection<?> col) {
                    for (Object item : col) {
                        if (item != null && !item.toString().isBlank()) {
                            authorities.add(new SimpleGrantedAuthority("ROLE_" + item.toString().trim()));
                        }
                    }
                }
                return authorities;
            }
            // Outside local dev tokens, IGNORE JWT role claims completely and resolve strictly from PostgreSQL.
            if (lifecycleService != null) {
                String iss = jwt.getClaimAsString("iss");
                String sub = jwt.getSubject();
                return lifecycleService.loadDbAuthoritiesForSubject(iss, sub);
            }
            return List.of();
        });
        return converter;
    }

    private static boolean requiresBffCsrfProtection(HttpServletRequest request, String sessionCookieName) {
        if (!CsrfFilter.DEFAULT_CSRF_MATCHER.matches(request)) {
            return false;
        }
        String path = request.getRequestURI();
        String ctx = request.getContextPath();
        if (ctx != null && !ctx.isEmpty() && path.startsWith(ctx)) {
            path = path.substring(ctx.length());
        }
        if (path != null && path.startsWith("/logout/connect/back-channel/")) {
            return false;
        }
        if (path != null && path.startsWith("/api/v1/")) {
            if (request.getSession(false) != null) {
                return true;
            }
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.isAuthenticated()) {
                return true;
            }
            Cookie[] cookies = request.getCookies();
            if (cookies != null) {
                for (Cookie c : cookies) {
                    if (sessionCookieName.equals(c.getName()) || "JSESSIONID".equals(c.getName())) {
                        return true;
                    }
                }
            }
            return false;
        }
        return true;
    }

    private static String safeResourceLabel(HttpServletRequest req) {
        String uri = req.getRequestURI();
        return uri != null && uri.length() <= 160 ? uri : "route:truncated";
    }

    private void writeProblem(HttpServletResponse res, HttpStatus status, String title, String instancePath) throws IOException {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, title);
        pd.setTitle(title);
        if (instancePath != null) {
            pd.setInstance(safeInstanceUri(instancePath));
        }
        res.setStatus(status.value());
        res.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        res.getWriter().write(objectMapper.writeValueAsString(pd));
    }

    private static URI safeInstanceUri(String rawUri) {
        try {
            return URI.create(rawUri);
        } catch (IllegalArgumentException ex) {
            return URI.create("/invalid-uri");
        }
    }
}
