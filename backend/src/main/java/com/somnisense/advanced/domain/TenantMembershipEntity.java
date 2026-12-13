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
@Table(name = "tenant_memberships")
public class TenantMembershipEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "membership_id", nullable = false, updatable = false)
    private UUID membershipId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "tenant_id", nullable = false)
    private TenantEntity tenant;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private UserEntity user;

    @Enumerated(EnumType.STRING)
    @Column(name = "tenant_role", nullable = false)
    private DomainEnums.TenantRole tenantRole;

    @Enumerated(EnumType.STRING)
    @Column(name = "membership_status", nullable = false)
    private DomainEnums.MembershipStatus membershipStatus = DomainEnums.MembershipStatus.ACTIVE;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    protected TenantMembershipEntity() {
    }

    public TenantMembershipEntity(TenantEntity tenant, UserEntity user, DomainEnums.TenantRole tenantRole) {
        Instant now = Instant.now();
        this.tenant = tenant;
        this.user = user;
        this.tenantRole = tenantRole;
        this.membershipStatus = DomainEnums.MembershipStatus.ACTIVE;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public UUID getMembershipId() { return membershipId; }
    public TenantEntity getTenant() { return tenant; }
    public UserEntity getUser() { return user; }
    public DomainEnums.TenantRole getTenantRole() { return tenantRole; }
    public DomainEnums.MembershipStatus getMembershipStatus() { return membershipStatus; }
    public void setMembershipStatus(DomainEnums.MembershipStatus membershipStatus) {
        this.membershipStatus = membershipStatus;
        this.updatedAt = Instant.now();
    }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
