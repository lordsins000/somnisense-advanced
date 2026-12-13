package com.somnisense.advanced.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "session_tenant_map")
public class SessionTenantMapEntity {

    @Id
    @Column(name = "session_id", nullable = false, updatable = false)
    private UUID sessionId;

    @Column(name = "tenant_id", nullable = false, updatable = false)
    private UUID tenantId;

    @Column(name = "mapped_at", nullable = false, updatable = false)
    private Instant mappedAt = Instant.now();

    protected SessionTenantMapEntity() {
    }

    public SessionTenantMapEntity(UUID sessionId, UUID tenantId) {
        this.sessionId = sessionId;
        this.tenantId = tenantId;
        this.mappedAt = Instant.now();
    }

    public UUID getSessionId() { return sessionId; }
    public UUID getTenantId() { return tenantId; }
    public Instant getMappedAt() { return mappedAt; }
}
