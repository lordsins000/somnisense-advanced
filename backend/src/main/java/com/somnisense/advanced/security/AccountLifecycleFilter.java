package com.somnisense.advanced.security;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.service.AuditService;
import com.somnisense.advanced.service.IdentityLifecycleService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

/**
 * Enforces user account lifecycle status (PENDING_ACTIVATION, ACTIVE, SUSPENDED)
 * after authentication and before AuthorizationFilter / StreamUploadAuthorizationFilter.
 * Intentionally NOT a Spring @Bean so it executes strictly inside SecurityFilterChain.
 */
public final class AccountLifecycleFilter extends OncePerRequestFilter {

    private final IdentityLifecycleService identityLifecycleService;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;

    public AccountLifecycleFilter(
            IdentityLifecycleService identityLifecycleService,
            AuditService auditService,
            ObjectMapper objectMapper
    ) {
        this.identityLifecycleService = identityLifecycleService;
        this.auditService = auditService;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken) {
            filterChain.doFilter(request, response);
            return;
        }

        String path = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            path = path.substring(contextPath.length());
        }
        if ("/actuator/health".equals(path)
                || path.startsWith("/actuator/health/")
                || "/dev-auth/token".equals(path)
                || "/api/v1/auth/csrf".equals(path)
                || path.startsWith("/oauth2/")
                || path.startsWith("/login/oauth2/")
                || path.startsWith("/logout/")) {
            filterChain.doFilter(request, response);
            return;
        }

        String requestedTenantHeader = request.getHeader("X-Tenant-ID");
        IdentityLifecycleService.LifecycleDecision decision =
                identityLifecycleService.evaluateRequestLifecycle(auth, path, request.getMethod(), requestedTenantHeader);
        if (!decision.allowed()) {
            Authentication effectiveAuth = auth;
            if (decision.authoritativeRoles() != null) {
                effectiveAuth = refreshAuthoritiesIfSupported(auth, decision.authoritativeRoles());
            }
            String action = decision.auditAction() != null ? decision.auditAction() : ("HTTP_" + request.getMethod());
            String resource = decision.auditResource() != null
                    ? decision.auditResource()
                    : (path.length() <= 160 ? path : "route:truncated");
            auditService.recordIndependent(effectiveAuth, action, resource, DomainEnums.AuditOutcome.DENY);
            HttpStatus status = decision.httpStatus() != null ? decision.httpStatus() : HttpStatus.FORBIDDEN;
            ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, decision.detail());
            pd.setTitle(decision.detail());
            pd.setProperty("errorCode", decision.errorCode());
            pd.setInstance(safeInstanceUri(request.getRequestURI()));
            response.setStatus(status.value());
            response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            response.getWriter().write(objectMapper.writeValueAsString(pd));
            return;
        }

        if (decision.authoritativeRoles() != null) {
            refreshAuthoritiesIfSupported(auth, decision.authoritativeRoles());
        }

        DbExecutionContext previousContext = DbContextHolder.get();
        if (decision.dbContext() != null) {
            DbContextHolder.set(decision.dbContext());
        }
        try {
            filterChain.doFilter(request, response);
        } finally {
            DbContextHolder.set(previousContext);
        }
    }

    private static Authentication refreshAuthoritiesIfSupported(
            Authentication auth,
            java.util.List<org.springframework.security.core.GrantedAuthority> roles
    ) {
        if (auth instanceof OAuth2AuthenticationToken oauth2) {
            OAuth2AuthenticationToken refreshed = new OAuth2AuthenticationToken(
                    oauth2.getPrincipal(),
                    roles,
                    oauth2.getAuthorizedClientRegistrationId()
            );
            refreshed.setDetails(oauth2.getDetails());
            SecurityContextHolder.getContext().setAuthentication(refreshed);
            return refreshed;
        } else if (auth instanceof JwtAuthenticationToken jwtAuth) {
            JwtAuthenticationToken refreshed = new JwtAuthenticationToken(
                    jwtAuth.getToken(),
                    roles,
                    jwtAuth.getName()
            );
            refreshed.setDetails(jwtAuth.getDetails());
            SecurityContextHolder.getContext().setAuthentication(refreshed);
            return refreshed;
        }
        return auth;
    }

    private static URI safeInstanceUri(String rawUri) {
        try {
            return URI.create(rawUri);
        } catch (IllegalArgumentException ex) {
            return URI.create("/invalid-uri");
        }
    }
}
