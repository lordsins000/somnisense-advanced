package com.somnisense.advanced.security;

import java.util.Collection;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Immutable snapshot of transaction-local PostgreSQL RLS GUC values bound by
 * {@link TenantContextJpaTransactionManager#doBegin}.
 */
public record DbExecutionContext(
        String tenantId,
        String userId,
        String actorSubject,
        String actorRoles,
        String authIssuer,
        String authSubject
) {

    private static final DbExecutionContext EMPTY = new DbExecutionContext(null, null, null, null, null, null);
    private static final DbExecutionContext ANONYMOUS =
            new DbExecutionContext(null, null, "anonymous", "ROLE_gateway_anonymous", null, null);
    private static final DbExecutionContext BFF_SESSION_STORE =
            new DbExecutionContext(null, null, "bff_session_store", "ROLE_bff_session_store", null, null);

    public DbExecutionContext {
        tenantId = trimToNull(tenantId);
        userId = trimToNull(userId);
        actorSubject = trimToNull(actorSubject);
        actorRoles = trimToNull(actorRoles);
        authIssuer = trimToNull(authIssuer);
        authSubject = trimToNull(authSubject);
    }

    public static DbExecutionContext empty() {
        return EMPTY;
    }

    public static DbExecutionContext anonymous() {
        return ANONYMOUS;
    }

    public static DbExecutionContext authResolver(String issuer, String subject) {
        return new DbExecutionContext(null, null, "auth_resolver", "ROLE_auth_resolver", issuer, subject);
    }

    public static DbExecutionContext localDevProvisioner(UUID tenantId, UUID userId, String subject) {
        return new DbExecutionContext(
                tenantId != null ? tenantId.toString() : null,
                userId != null ? userId.toString() : null,
                subject,
                "ROLE_local_dev_provisioner",
                "somnisense-local-dev",
                subject
        );
    }

    public static DbExecutionContext bffSessionStore() {
        return BFF_SESSION_STORE;
    }

    public static DbExecutionContext systemWorker(UUID tenantId) {
        Objects.requireNonNull(tenantId, "ROLE_system_worker requires a non-null tenantId.");
        return new DbExecutionContext(tenantId.toString(), null, "system_worker", "ROLE_system_worker", null, null);
    }

    public static DbExecutionContext systemRecovery(UUID tenantId) {
        return new DbExecutionContext(
                tenantId != null ? tenantId.toString() : null,
                null,
                "system_recovery",
                "ROLE_system_recovery",
                null,
                null
        );
    }

    public static DbExecutionContext authenticatedUser(
            UUID tenantId,
            UUID userId,
            String actorSubject,
            Collection<String> roleTokens,
            String authIssuer,
            String authSubject
    ) {
        TreeSet<String> normalized = new TreeSet<>();
        if (roleTokens != null) {
            for (String role : roleTokens) {
                String clean = trimToNull(role);
                if (clean != null) {
                    normalized.add(clean.startsWith("ROLE_") ? clean : "ROLE_" + clean);
                }
            }
        }
        return new DbExecutionContext(
                tenantId != null ? tenantId.toString() : null,
                userId != null ? userId.toString() : null,
                actorSubject,
                normalized.isEmpty() ? null : String.join(",", normalized),
                authIssuer,
                authSubject
        );
    }

    public boolean hasRole(String roleToken) {
        String target = trimToNull(roleToken);
        if (target == null || actorRoles == null) {
            return false;
        }
        for (String token : actorRoles.split(",")) {
            if (target.equals(token.trim())) {
                return true;
            }
        }
        return false;
    }

    public DbExecutionContext withActorRolesIfBlank(String fallbackRole) {
        if (actorRoles != null) {
            return this;
        }
        String subject = actorSubject != null ? actorSubject : "anonymous";
        return new DbExecutionContext(tenantId, userId, subject, fallbackRole, authIssuer, authSubject);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
