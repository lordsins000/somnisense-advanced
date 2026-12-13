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
@Table(name = "tenants")
public class TenantEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "tenant_id", nullable = false, updatable = false)
    private UUID tenantId;

    @Column(name = "tenant_slug", nullable = false, unique = true)
    private String tenantSlug;

    @Column(name = "display_name", nullable = false)
    private String displayName;

    @Enumerated(EnumType.STRING)
    @Column(name = "tenant_status", nullable = false)
    private DomainEnums.TenantStatus tenantStatus = DomainEnums.TenantStatus.ACTIVE;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    protected TenantEntity() {
    }

    public TenantEntity(String tenantSlug, String displayName) {
        this.tenantSlug = tenantSlug;
        this.displayName = displayName;
        this.tenantStatus = DomainEnums.TenantStatus.ACTIVE;
        this.createdAt = Instant.now();
        this.updatedAt = this.createdAt;
    }

    public UUID getTenantId() { return tenantId; }
    public String getTenantSlug() { return tenantSlug; }
    public String getDisplayName() { return displayName; }
    public DomainEnums.TenantStatus getTenantStatus() { return tenantStatus; }
    public void setTenantStatus(DomainEnums.TenantStatus tenantStatus) {
        this.tenantStatus = tenantStatus;
        this.updatedAt = Instant.now();
    }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
