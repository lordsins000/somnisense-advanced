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
import java.util.UUID;

@Entity
@Table(name = "patients")
public class PatientEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "patient_id", nullable = false, updatable = false)
    private UUID patientId;

    @Column(name = "patient_pseudonym", nullable = false, unique = true)
    private String patientPseudonym;

    @Enumerated(EnumType.STRING)
    @Column(name = "cohort_origin", nullable = false)
    private DomainEnums.CohortOrigin cohortOrigin;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "tenant_id", updatable = false)
    private UUID tenantId;

    protected PatientEntity() {
    }

    public PatientEntity(String patientPseudonym, DomainEnums.CohortOrigin cohortOrigin) {
        this(patientPseudonym, cohortOrigin, null);
    }

    public PatientEntity(String patientPseudonym, DomainEnums.CohortOrigin cohortOrigin, UUID tenantId) {
        this.patientPseudonym = patientPseudonym;
        this.cohortOrigin = cohortOrigin;
        this.tenantId = tenantId;
        this.createdAt = Instant.now();
    }

    public UUID getPatientId() { return patientId; }
    public String getPatientPseudonym() { return patientPseudonym; }
    public DomainEnums.CohortOrigin getCohortOrigin() { return cohortOrigin; }
    public Instant getCreatedAt() { return createdAt; }
    public UUID getTenantId() { return tenantId; }
}
