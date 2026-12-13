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
import java.util.UUID;

@Entity
@Table(name = "patient_user_links")
public class PatientUserLinkEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "link_id", nullable = false, updatable = false)
    private UUID linkId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "patient_id", nullable = false)
    private PatientEntity patient;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private UserEntity user;

    @Enumerated(EnumType.STRING)
    @Column(name = "link_status", nullable = false)
    private DomainEnums.LinkStatus linkStatus = DomainEnums.LinkStatus.ACTIVE;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    protected PatientUserLinkEntity() {
    }

    public PatientUserLinkEntity(PatientEntity patient, UserEntity user) {
        Instant now = Instant.now();
        this.patient = patient;
        this.user = user;
        this.linkStatus = DomainEnums.LinkStatus.ACTIVE;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public UUID getLinkId() { return linkId; }
    public PatientEntity getPatient() { return patient; }
    public UserEntity getUser() { return user; }
    public DomainEnums.LinkStatus getLinkStatus() { return linkStatus; }
    public void setLinkStatus(DomainEnums.LinkStatus linkStatus) {
        this.linkStatus = linkStatus;
        this.updatedAt = Instant.now();
    }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
