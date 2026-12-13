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
@Table(name = "users")
public class UserEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "oidc_issuer", nullable = false, updatable = false)
    private String oidcIssuer;

    @Column(name = "oidc_subject", nullable = false, updatable = false)
    private String oidcSubject;

    @Column(name = "display_name")
    private String displayName;

    @Column(name = "email")
    private String email;

    @Enumerated(EnumType.STRING)
    @Column(name = "account_status", nullable = false)
    private DomainEnums.AccountStatus accountStatus = DomainEnums.AccountStatus.PENDING_ACTIVATION;

    @Column(name = "activated_at")
    private Instant activatedAt;

    @Column(name = "suspended_at")
    private Instant suspendedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    protected UserEntity() {
    }

    public UserEntity(String oidcIssuer, String oidcSubject, String displayName, DomainEnums.AccountStatus accountStatus) {
        Instant now = Instant.now();
        this.oidcIssuer = oidcIssuer;
        this.oidcSubject = oidcSubject;
        this.displayName = displayName;
        this.accountStatus = accountStatus;
        this.createdAt = now;
        this.updatedAt = now;
        if (accountStatus == DomainEnums.AccountStatus.ACTIVE) {
            this.activatedAt = now;
        } else if (accountStatus == DomainEnums.AccountStatus.SUSPENDED) {
            this.suspendedAt = now;
        }
    }

    public UUID getUserId() { return userId; }
    public String getOidcIssuer() { return oidcIssuer; }
    public String getOidcSubject() { return oidcSubject; }
    public String getDisplayName() { return displayName; }
    public String getEmail() { return email; }
    public DomainEnums.AccountStatus getAccountStatus() { return accountStatus; }
    public Instant getActivatedAt() { return activatedAt; }
    public Instant getSuspendedAt() { return suspendedAt; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }

    public void updateStatus(DomainEnums.AccountStatus nextStatus) {
        Instant now = Instant.now();
        this.accountStatus = nextStatus;
        this.updatedAt = now;
        if (nextStatus == DomainEnums.AccountStatus.ACTIVE) {
            this.activatedAt = now;
            this.suspendedAt = null;
        } else if (nextStatus == DomainEnums.AccountStatus.SUSPENDED) {
            this.suspendedAt = now;
        }
    }

    public void updateProfileFromOidc(String displayName, String email) {
        if (displayName != null && !displayName.isBlank()
                && (this.displayName == null || this.displayName.isBlank() || this.displayName.equals(this.oidcSubject))) {
            this.displayName = displayName.trim();
            this.updatedAt = Instant.now();
        }
        if (email != null && !email.isBlank() && (this.email == null || this.email.isBlank())) {
            this.email = email.trim();
            this.updatedAt = Instant.now();
        }
    }
}
