package com.somnisense.advanced.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.PathContainer;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/**
 * Enforces session modification authorization on PUT stream uploads before Spring MVC
 * resolves multipart bodies, preventing un-authorized multi-gigabyte disk buffering.
 * Intentionally NOT a Spring @Bean so it runs strictly inside SecurityFilterChain.
 */
public final class StreamUploadAuthorizationFilter extends OncePerRequestFilter {

    private static final PathPattern STREAM_UPLOAD_PATTERN =
            PathPatternParser.defaultInstance.parse("/api/v1/sessions/{sessionId}/streams/{streamKind}");

    private final SessionAccessGuard sessionAccessGuard;

    public StreamUploadAuthorizationFilter(SessionAccessGuard sessionAccessGuard) {
        this.sessionAccessGuard = sessionAccessGuard;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        if (HttpMethod.PUT.matches(request.getMethod())) {
            String path = request.getRequestURI();
            String contextPath = request.getContextPath();
            if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
                path = path.substring(contextPath.length());
            }
            PathPattern.PathMatchInfo match = STREAM_UPLOAD_PATTERN.matchAndExtract(PathContainer.parsePath(path));
            if (match != null) {
                String rawSessionId = match.getUriVariables().get("sessionId");
                UUID sessionId;
                try {
                    sessionId = UUID.fromString(rawSessionId);
                } catch (IllegalArgumentException ex) {
                    filterChain.doFilter(request, response);
                    return;
                }
                Authentication auth = SecurityContextHolder.getContext().getAuthentication();
                if (!sessionAccessGuard.canModifySession(sessionId, auth)) {
                    throw new AccessDeniedException("Access denied");
                }
            }
        }
        filterChain.doFilter(request, response);
    }
}
