package com.somnisense.advanced.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@Entity
@Table(name = "recording_sessions")
public class RecordingSessionEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "session_id", nullable = false, updatable = false)
    private UUID sessionId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "patient_id", nullable = false)
    private PatientEntity patient;

    @Column(name = "owner_subject", nullable = false)
    private String ownerSubject;

    @Enumerated(EnumType.STRING)
    @Column(name = "lifecycle_status", nullable = false)
    private DomainEnums.SessionLifecycleStatus lifecycleStatus;

    @Enumerated(EnumType.STRING)
    @Column(name = "sync_contract", nullable = false)
    private DomainEnums.SyncContract syncContract;

    @Column(name = "sync_slope")
    private Double syncSlope;

    @Column(name = "sync_intercept_s")
    private Double syncInterceptS;

    @Column(name = "duration_seconds", nullable = false)
    private Double durationSeconds;

    @Column(name = "purge_due_at")
    private Instant purgeDueAt;

    @Column(name = "purged_at")
    private Instant purgedAt;

    @Column(name = "ingested_at", nullable = false, updatable = false)
    private Instant ingestedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);

    @Column(name = "finalized_at")
    private Instant finalizedAt;

    @Column(name = "tenant_id", updatable = false)
    private UUID tenantId;

    protected RecordingSessionEntity() {
    }

    public RecordingSessionEntity(
            PatientEntity patient,
            String ownerSubject,
            DomainEnums.SyncContract syncContract,
            Double syncSlope,
            Double syncInterceptS,
            Double durationSeconds
    ) {
        this(patient, ownerSubject, syncContract, syncSlope, syncInterceptS, durationSeconds, null);
    }

    public RecordingSessionEntity(
            PatientEntity patient,
            String ownerSubject,
            DomainEnums.SyncContract syncContract,
            Double syncSlope,
            Double syncInterceptS,
            Double durationSeconds,
            UUID tenantId
    ) {
        this.patient = patient;
        this.ownerSubject = ownerSubject;
        this.lifecycleStatus = DomainEnums.SessionLifecycleStatus.CREATED;
        this.syncContract = syncContract;
        this.syncSlope = syncSlope;
        this.syncInterceptS = syncInterceptS;
        this.durationSeconds = durationSeconds;
        this.tenantId = tenantId;
        this.ingestedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    public UUID getSessionId() { return sessionId; }
    public UUID getTenantId() { return tenantId; }
    public PatientEntity getPatient() { return patient; }
    public String getOwnerSubject() { return ownerSubject; }
    public DomainEnums.SessionLifecycleStatus getLifecycleStatus() { return lifecycleStatus; }
    public void setLifecycleStatus(DomainEnums.SessionLifecycleStatus lifecycleStatus) { this.lifecycleStatus = lifecycleStatus; }
    public DomainEnums.SyncContract getSyncContract() { return syncContract; }
    public Double getSyncSlope() { return syncSlope; }
    public Double getSyncInterceptS() { return syncInterceptS; }
    public Double getDurationSeconds() { return durationSeconds; }
    public Instant getPurgeDueAt() { return purgeDueAt; }
    public Instant getPurgedAt() { return purgedAt; }
    public Instant getIngestedAt() { return ingestedAt; }
    public Instant getFinalizedAt() { return finalizedAt; }
    public void setFinalizedAt(Instant finalizedAt) { this.finalizedAt = finalizedAt; }
    public boolean isFinalized() { return finalizedAt != null; }
}
