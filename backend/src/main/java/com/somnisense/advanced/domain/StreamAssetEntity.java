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
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "stream_assets")
public class StreamAssetEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "asset_id", nullable = false, updatable = false)
    private UUID assetId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "session_id", nullable = false)
    private RecordingSessionEntity session;

    @Enumerated(EnumType.STRING)
    @Column(name = "stream_kind", nullable = false)
    private DomainEnums.StreamKind streamKind;

    @Column(name = "storage_uri", nullable = false)
    private String storageKey;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "sha256_hex", nullable = false, length = 64, columnDefinition = "char(64)")
    private String sha256Hex;

    @Column(name = "byte_size", nullable = false)
    private Long byteSize;

    @Column(name = "sample_rate_hz", nullable = false)
    private Integer sampleRateHz;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    protected StreamAssetEntity() {
    }

    public StreamAssetEntity(
            RecordingSessionEntity session,
            DomainEnums.StreamKind streamKind,
            String storageKey,
            String sha256Hex,
            Long byteSize,
            Integer sampleRateHz
    ) {
        this.session = session;
        this.streamKind = streamKind;
        this.storageKey = storageKey;
        this.sha256Hex = sha256Hex;
        this.byteSize = byteSize;
        this.sampleRateHz = sampleRateHz;
        this.createdAt = Instant.now();
    }

    public UUID getAssetId() { return assetId; }
    public RecordingSessionEntity getSession() { return session; }
    public DomainEnums.StreamKind getStreamKind() { return streamKind; }
    public String getStorageKey() { return storageKey; }
    public String getSha256Hex() { return sha256Hex; }
    public Long getByteSize() { return byteSize; }
    public Integer getSampleRateHz() { return sampleRateHz; }
    public Instant getCreatedAt() { return createdAt; }
}
