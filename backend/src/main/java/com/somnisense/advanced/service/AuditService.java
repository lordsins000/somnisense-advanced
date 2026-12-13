package com.somnisense.advanced.service;

import com.somnisense.advanced.domain.AuditLogEntity;
import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.repository.AuditLogRepository;
import com.somnisense.advanced.security.DbContextHolder;
import com.somnisense.advanced.security.DbExecutionContext;
import java.util.Collection;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class AuditService {

    private final AuditLogRepository auditLogRepository;
    private volatile TransactionTemplate requiresNewTx;

    public AuditService(AuditLogRepository auditLogRepository) {
        this.auditLogRepository = auditLogRepository;
    }

    @Autowired(required = false)
    public void setTransactionManager(PlatformTransactionManager transactionManager) {
        if (transactionManager != null) {
            TransactionTemplate template = new TransactionTemplate(transactionManager);
            template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            this.requiresNewTx = template;
        }
    }

    /**
     * Participates in caller's active transaction when present (prevents HikariCP self-deadlock
     * and keeps ALLOW records atomic with business writes).
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public void record(
            Authentication authentication,
            String actionType,
            String targetResource,
            DomainEnums.AuditOutcome outcome
    ) {
        writeEntry(authentication, actionType, targetResource, outcome);
    }

    /**
     * Commits in a dedicated new transaction strictly for non-transactional handlers (DENY/ERROR paths).
     * Binds anonymous gateway audit context if the caller thread holds no active PostgreSQL role context.
     */
    public void recordIndependent(
            Authentication authentication,
            String actionType,
            String targetResource,
            DomainEnums.AuditOutcome outcome
    ) {
        DbExecutionContext effective = resolveAuditContext(authentication);
        DbContextHolder.runWithContextVoid(effective, () -> {
            TransactionTemplate tx = this.requiresNewTx;
            if (tx != null) {
                tx.executeWithoutResult(status -> writeEntry(authentication, actionType, targetResource, outcome));
            } else {
                writeEntry(authentication, actionType, targetResource, outcome);
            }
        });
    }

    private static DbExecutionContext resolveAuditContext(Authentication authentication) {
        DbExecutionContext current = DbContextHolder.get();
        if (current != null && current.actorSubject() != null && current.actorRoles() != null) {
            return current;
        }
        String subject = (authentication != null && authentication.getName() != null && !authentication.getName().isBlank())
                ? authentication.getName().trim()
                : "anonymous";
        if (current != null) {
            return current.withActorRolesIfBlank("ROLE_gateway_anonymous");
        }
        return new DbExecutionContext(null, null, subject, "ROLE_gateway_anonymous", null, null);
    }

    private void writeEntry(
            Authentication authentication,
            String actionType,
            String targetResource,
            DomainEnums.AuditOutcome outcome
    ) {
        String subject = (authentication != null && authentication.getName() != null && !authentication.getName().isBlank())
                ? authentication.getName()
                : "anonymous";
        String role = extractPrimaryRole(authentication != null ? authentication.getAuthorities() : null);
        AuditLogEntity entry = new AuditLogEntity(
                subject,
                role != null ? role : "unauthenticated",
                actionType,
                targetResource,
                UUID.randomUUID(),
                outcome
        );
        auditLogRepository.save(entry);
    }

    private static String extractPrimaryRole(Collection<? extends GrantedAuthority> authorities) {
        if (authorities == null || authorities.isEmpty()) {
            return "none";
        }
        return authorities.stream()
                .map(GrantedAuthority::getAuthority)
                .filter(a -> a != null && a.startsWith("ROLE_"))
                .map(a -> a.substring("ROLE_".length()))
                .sorted()
                .findFirst()
                .orElse("authenticated");
    }
}
