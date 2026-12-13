package com.somnisense.advanced.security;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.service.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.LinkedHashSet;
import java.util.Set;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.oidc.authentication.logout.OidcLogoutToken;
import org.springframework.security.oauth2.client.oidc.session.OidcSessionInformation;
import org.springframework.security.web.authentication.logout.LogoutHandler;

/**
 * Handles validated OIDC Back-Channel Logout tokens by removing correlated entries
 * from PostgreSQL-backed OidcSessionRegistry, invalidating backing Spring Sessions
 * (matching custom cookie session IDs), revoking authorized-client tokens, and auditing.
 */
public class JdbcBackedOidcBackChannelLogoutHandler implements LogoutHandler {

    private final JdbcOidcSessionRegistry oidcSessionRegistry;
    private final SessionRevocationService sessionRevocationService;
    private final AuditService auditService;

    public JdbcBackedOidcBackChannelLogoutHandler(
            JdbcOidcSessionRegistry oidcSessionRegistry,
            SessionRevocationService sessionRevocationService,
            AuditService auditService
    ) {
        this.oidcSessionRegistry = oidcSessionRegistry;
        this.sessionRevocationService = sessionRevocationService;
        this.auditService = auditService;
    }

    @Override
    public void logout(HttpServletRequest request, HttpServletResponse response, Authentication authentication) {
        if (authentication == null || !(authentication.getPrincipal() instanceof OidcLogoutToken logoutToken)) {
            return;
        }
        Iterable<OidcSessionInformation> invalidated = oidcSessionRegistry.removeSessionInformation(logoutToken);
        Set<String> principals = new LinkedHashSet<>();
        int count = 0;
        for (OidcSessionInformation info : invalidated) {
            count++;
            String principalName = info.getPrincipal() != null ? info.getPrincipal().getName() : null;
            if (principalName != null && !principalName.isBlank()) {
                principals.add(principalName);
            }
            sessionRevocationService.revokeSessionById(info.getSessionId(), principalName);
        }
        for (String principalName : principals) {
            sessionRevocationService.revokeSessionById(null, principalName);
        }
        String target = logoutToken.getSessionId() != null && !logoutToken.getSessionId().isBlank()
                ? "oidc:sid:" + logoutToken.getSessionId()
                : "oidc:sub:" + (logoutToken.getSubject() != null ? logoutToken.getSubject() : "unknown");
        final int invalidatedCount = count;
        DbContextHolder.runWithContextVoid(DbExecutionContext.bffSessionStore(), () ->
                auditService.recordIndependent(
                        authentication,
                        "OIDC_BACKCHANNEL_LOGOUT",
                        target + ":count=" + invalidatedCount,
                        DomainEnums.AuditOutcome.ALLOW
                )
        );
    }
}
