package com.somnisense.advanced.web;

import com.somnisense.advanced.config.OidcProperties;
import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.security.SessionRevocationService;
import com.somnisense.advanced.service.AuditService;
import com.somnisense.advanced.service.IdentityLifecycleService;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.net.URI;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;
import org.springframework.web.util.UriComponentsBuilder;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final ObjectProvider<ClientRegistrationRepository> clientRegistrationRepositoryProvider;
    private final SessionRevocationService sessionRevocationService;
    private final AuditService auditService;
    private final OidcProperties oidcProperties;
    private final Environment environment;

    public AuthController(
            ObjectProvider<ClientRegistrationRepository> clientRegistrationRepositoryProvider,
            SessionRevocationService sessionRevocationService,
            AuditService auditService,
            OidcProperties oidcProperties,
            Environment environment
    ) {
        this.clientRegistrationRepositoryProvider = clientRegistrationRepositoryProvider;
        this.sessionRevocationService = sessionRevocationService;
        this.auditService = auditService;
        this.oidcProperties = oidcProperties;
        this.environment = environment;
    }

    public record CsrfBootstrapResponse(String headerName, String parameterName, String token) {
    }

    public record LogoutResponse(boolean loggedOut, String idpLogoutUrl) {
    }

    /**
     * Eagerly materializes deferred CsrfToken so the SPA receives XSRF-TOKEN cookie before mutating requests.
     */
    @GetMapping("/csrf")
    public CsrfBootstrapResponse bootstrapCsrf(HttpServletRequest request) {
        CsrfToken token = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
        if (token == null) {
            return new CsrfBootstrapResponse("X-XSRF-TOKEN", "_csrf", "");
        }
        return new CsrfBootstrapResponse(token.getHeaderName(), token.getParameterName(), token.getToken());
    }

    /**
     * Terminates the BFF HTTP session, removes OIDC correlation/authorized-client records, clears cookies,
     * and returns an optional IdP end_session_endpoint URL for top-level browser logout (accessible even to SUSPENDED users).
     */
    @PostMapping("/logout")
    public ResponseEntity<LogoutResponse> logout(
            HttpServletRequest request,
            HttpServletResponse response,
            Authentication authentication
    ) {
        String idpLogoutUrl = buildIdpLogoutUrl(request, authentication);
        String principalName = resolvePrincipalName(authentication);
        HttpSession session = request.getSession(false);
        String sessionId = session != null ? session.getId() : null;

        if (authentication != null) {
            auditService.recordIndependent(authentication, "AUTH_LOGOUT", "session:bff", DomainEnums.AuditOutcome.ALLOW);
        }

        new SecurityContextLogoutHandler().logout(request, response, authentication);
        sessionRevocationService.revokeSessionById(sessionId, principalName);

        boolean localProfile = environment.acceptsProfiles(Profiles.of("local"));
        String sessionCookieName = oidcProperties.effectiveSessionCookieName(localProfile);
        expireCookie(response, sessionCookieName, !localProfile, true);
        if (!"JSESSIONID".equals(sessionCookieName)) {
            expireCookie(response, "JSESSIONID", !localProfile, true);
        }

        return ResponseEntity.ok(new LogoutResponse(true, idpLogoutUrl));
    }

    private String resolvePrincipalName(Authentication authentication) {
        if (authentication == null) {
            return null;
        }
        if (authentication.getPrincipal() instanceof OidcUser oidcUser && oidcUser.getSubject() != null) {
            return oidcUser.getSubject();
        }
        return authentication.getName();
    }

    private String buildIdpLogoutUrl(HttpServletRequest request, Authentication authentication) {
        if (authentication == null || !(authentication.getPrincipal() instanceof OidcUser oidcUser)) {
            return null;
        }
        ClientRegistrationRepository repo = clientRegistrationRepositoryProvider.getIfAvailable();
        if (repo == null) {
            return null;
        }
        ClientRegistration registration = repo.findByRegistrationId(oidcProperties.effectiveRegistrationId());
        if (registration == null) {
            return null;
        }
        Map<String, Object> metadata = registration.getProviderDetails().getConfigurationMetadata();
        Object endpointObj = metadata != null ? metadata.get("end_session_endpoint") : null;
        String endSessionEndpoint = endpointObj != null ? String.valueOf(endpointObj) : oidcProperties.endSessionUri();
        if (endSessionEndpoint == null || endSessionEndpoint.isBlank()) {
            return null;
        }
        String postLogoutTarget = oidcProperties.postLogoutRedirectUri();
        String resolvedPostLogout;
        if (postLogoutTarget != null && postLogoutTarget.startsWith("http")) {
            resolvedPostLogout = postLogoutTarget;
        } else {
            String baseUrl = ServletUriComponentsBuilder.fromContextPath(request).build().toUriString();
            String suffix = (postLogoutTarget == null || postLogoutTarget.isBlank()) ? "/" : postLogoutTarget;
            if (!suffix.startsWith("/")) {
                suffix = "/" + suffix;
            }
            resolvedPostLogout = baseUrl + suffix;
        }
        UriComponentsBuilder uri = UriComponentsBuilder.fromUri(URI.create(endSessionEndpoint.trim()))
                .queryParam("client_id", registration.getClientId())
                .queryParam("post_logout_redirect_uri", resolvedPostLogout);
        if (oidcUser.getIdToken() != null && oidcUser.getIdToken().getTokenValue() != null) {
            uri.queryParam("id_token_hint", oidcUser.getIdToken().getTokenValue());
        }
        return uri.build().toUriString();
    }

    private static void expireCookie(HttpServletResponse response, String cookieName, boolean secure, boolean httpOnly) {
        ResponseCookie cleared = ResponseCookie.from(cookieName, "")
                .path("/")
                .maxAge(0)
                .httpOnly(httpOnly)
                .secure(secure)
                .sameSite("Lax")
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cleared.toString());
    }
}
