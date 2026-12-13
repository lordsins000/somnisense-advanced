package com.somnisense.advanced.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@Entity
@Table(name = "patient_consent_events")
public class PatientConsentEventEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "consent_event_id", nullable = false, updatable = false)
    private UUID consentEventId;

    @Column(name = "tenant_id", nullable = false, updatable = false)
    private UUID tenantId;

    @Column(name = "patient_id", nullable = false, updatable = false)
    private UUID patientId;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Enumerated(EnumType.STRING)
    @Column(name = "consent_scope", nullable = false, updatable = false)
    private DomainEnums.ConsentScope consentScope;

    @Enumerated(EnumType.STRING)
    @Column(name = "event_type", nullable = false, updatable = false)
    private DomainEnums.ConsentEventType eventType;

    @Column(name = "policy_version", nullable = false, updatable = false)
    private String policyVersion;

    @Column(name = "actor_subject", nullable = false, updatable = false)
    private String actorSubject;

    @Column(name = "request_id", updatable = false)
    private UUID requestId;

    @Column(name = "occurred_at", nullable = false, updatable = false)
    private Instant occurredAt = Instant.now().truncatedTo(ChronoUnit.MICROS);

    protected PatientConsentEventEntity() {
    }

    public PatientConsentEventEntity(
            UUID tenantId,
            UUID patientId,
            UUID userId,
            DomainEnums.ConsentScope consentScope,
            DomainEnums.ConsentEventType eventType,
            String policyVersion,
            String actorSubject,
            UUID requestId
    ) {
        this(tenantId, patientId, userId, consentScope, eventType, policyVersion, actorSubject, requestId,
                Instant.now().truncatedTo(ChronoUnit.MICROS));
    }

    public PatientConsentEventEntity(
            UUID tenantId,
            UUID patientId,
            UUID userId,
            DomainEnums.ConsentScope consentScope,
            DomainEnums.ConsentEventType eventType,
            String policyVersion,
            String actorSubject,
            UUID requestId,
            Instant occurredAt
    ) {
        this.tenantId = tenantId;
        this.patientId = patientId;
        this.userId = userId;
        this.consentScope = consentScope;
        this.eventType = eventType;
        this.policyVersion = policyVersion;
        this.actorSubject = actorSubject;
        this.requestId = requestId;
        this.occurredAt = (occurredAt != null ? occurredAt : Instant.now()).truncatedTo(ChronoUnit.MICROS);
    }

    public UUID getConsentEventId() { return consentEventId; }
    public UUID getTenantId() { return tenantId; }
    public UUID getPatientId() { return patientId; }
    public UUID getUserId() { return userId; }
    public DomainEnums.ConsentScope getConsentScope() { return consentScope; }
    public DomainEnums.ConsentEventType getEventType() { return eventType; }
    public String getPolicyVersion() { return policyVersion; }
    public String getActorSubject() { return actorSubject; }
    public UUID getRequestId() { return requestId; }
    public Instant getOccurredAt() { return occurredAt; }
}
