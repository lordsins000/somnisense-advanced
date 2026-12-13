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
@Table(name = "platform_roles")
public class PlatformRoleEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "platform_role_id", nullable = false, updatable = false)
    private UUID platformRoleId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private UserEntity user;

    @Enumerated(EnumType.STRING)
    @Column(name = "role_name", nullable = false)
    private DomainEnums.PlatformRoleName roleName;

    @Column(name = "granted_at", nullable = false, updatable = false)
    private Instant grantedAt = Instant.now();

    protected PlatformRoleEntity() {
    }

    public PlatformRoleEntity(UserEntity user, DomainEnums.PlatformRoleName roleName) {
        this.user = user;
        this.roleName = roleName;
        this.grantedAt = Instant.now();
    }

    public UUID getPlatformRoleId() { return platformRoleId; }
    public UserEntity getUser() { return user; }
    public DomainEnums.PlatformRoleName getRoleName() { return roleName; }
    public Instant getGrantedAt() { return grantedAt; }
}
