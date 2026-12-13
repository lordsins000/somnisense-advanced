package com.somnisense.advanced.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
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
@Table(name = "tenant_patient_links")
public class TenantPatientLinkEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "link_id", nullable = false, updatable = false)
    private UUID linkId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "tenant_id", nullable = false)
    private TenantEntity tenant;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "patient_id", nullable = false, unique = true)
    private PatientEntity patient;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    protected TenantPatientLinkEntity() {
    }

    public TenantPatientLinkEntity(TenantEntity tenant, PatientEntity patient) {
        this.tenant = tenant;
        this.patient = patient;
        this.createdAt = Instant.now();
    }

    public UUID getLinkId() { return linkId; }
    public TenantEntity getTenant() { return tenant; }
    public PatientEntity getPatient() { return patient; }
    public Instant getCreatedAt() { return createdAt; }
}
