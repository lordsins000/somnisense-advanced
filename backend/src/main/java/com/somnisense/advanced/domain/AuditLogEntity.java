package com.somnisense.advanced.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.SequenceGenerator;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "audit_logs")
public class AuditLogEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "audit_logs_seq")
    @SequenceGenerator(name = "audit_logs_seq", sequenceName = "audit_logs_audit_id_seq", allocationSize = 1)
    @Column(name = "audit_id", nullable = false, updatable = false)
    private Long auditId;

    @Column(name = "actor_subject", nullable = false, updatable = false)
    private String actorSubject;

    @Column(name = "actor_role", nullable = false, updatable = false)
    private String actorRole;

    @Column(name = "action_type", nullable = false, updatable = false)
    private String actionType;

    @Column(name = "target_resource", nullable = false, updatable = false)
    private String targetResource;

    @Column(name = "request_id", nullable = false, updatable = false)
    private UUID requestId;

    @Enumerated(EnumType.STRING)
    @Column(name = "outcome", nullable = false, updatable = false)
    private DomainEnums.AuditOutcome outcome;

    @Column(name = "occurred_at", nullable = false, updatable = false)
    private Instant occurredAt = Instant.now();

    protected AuditLogEntity() {
    }

    public AuditLogEntity(
            String actorSubject,
            String actorRole,
            String actionType,
            String targetResource,
            UUID requestId,
            DomainEnums.AuditOutcome outcome
    ) {
        this.actorSubject = actorSubject;
        this.actorRole = actorRole;
        this.actionType = actionType;
        this.targetResource = targetResource;
        this.requestId = requestId;
        this.outcome = outcome;
        this.occurredAt = Instant.now();
    }

    public Long getAuditId() { return auditId; }
    public String getActorSubject() { return actorSubject; }
    public String getActorRole() { return actorRole; }
    public String getActionType() { return actionType; }
    public String getTargetResource() { return targetResource; }
    public UUID getRequestId() { return requestId; }
    public DomainEnums.AuditOutcome getOutcome() { return outcome; }
    public Instant getOccurredAt() { return occurredAt; }
}
