package com.somnisense.advanced.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "session_owner_user_map")
public class SessionOwnerUserMapEntity {

    @Id
    @Column(name = "session_id", nullable = false, updatable = false)
    private UUID sessionId;

    @Column(name = "owner_user_id", nullable = false, updatable = false)
    private UUID ownerUserId;

    @Column(name = "mapped_at", nullable = false, updatable = false)
    private Instant mappedAt = Instant.now();

    protected SessionOwnerUserMapEntity() {
    }

    public SessionOwnerUserMapEntity(UUID sessionId, UUID ownerUserId) {
        this.sessionId = sessionId;
        this.ownerUserId = ownerUserId;
        this.mappedAt = Instant.now();
    }

    public UUID getSessionId() { return sessionId; }
    public UUID getOwnerUserId() { return ownerUserId; }
    public Instant getMappedAt() { return mappedAt; }
}
