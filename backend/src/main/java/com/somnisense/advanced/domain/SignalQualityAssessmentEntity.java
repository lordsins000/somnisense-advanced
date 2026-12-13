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
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "signal_quality_assessments")
public class SignalQualityAssessmentEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "qc_id", nullable = false, updatable = false)
    private UUID qcId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "session_id", nullable = false)
    private RecordingSessionEntity session;

    @Column(name = "qc_schema_version", nullable = false)
    private String qcSchemaVersion;

    @Column(name = "valid_audio_pct", nullable = false)
    private Float validAudioPct;

    @Column(name = "valid_spo2_pct", nullable = false)
    private Float validSpo2Pct;

    @Column(name = "clipped_masked_pct", nullable = false)
    private Float clippedMaskedPct;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "feature_quantiles", nullable = false, columnDefinition = "jsonb")
    private String featureQuantilesJson;

    @Column(name = "assessed_at", nullable = false, updatable = false)
    private Instant assessedAt = Instant.now();

    protected SignalQualityAssessmentEntity() {
    }

    public SignalQualityAssessmentEntity(
            RecordingSessionEntity session,
            String qcSchemaVersion,
            Float validAudioPct,
            Float validSpo2Pct,
            Float clippedMaskedPct,
            String featureQuantilesJson
    ) {
        this.session = session;
        this.qcSchemaVersion = qcSchemaVersion;
        this.validAudioPct = validAudioPct;
        this.validSpo2Pct = validSpo2Pct;
        this.clippedMaskedPct = clippedMaskedPct;
        this.featureQuantilesJson = featureQuantilesJson;
        this.assessedAt = Instant.now();
    }

    public UUID getQcId() { return qcId; }
    public RecordingSessionEntity getSession() { return session; }
    public String getQcSchemaVersion() { return qcSchemaVersion; }
    public Float getValidAudioPct() { return validAudioPct; }
    public Float getValidSpo2Pct() { return validSpo2Pct; }
    public Float getClippedMaskedPct() { return clippedMaskedPct; }
    public String getFeatureQuantilesJson() { return featureQuantilesJson; }
    public Instant getAssessedAt() { return assessedAt; }
}
