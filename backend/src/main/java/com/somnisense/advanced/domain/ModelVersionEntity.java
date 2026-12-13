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
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "model_versions")
public class ModelVersionEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "model_version_id", nullable = false, updatable = false)
    private UUID modelVersionId;

    @Column(name = "model_tag", nullable = false, unique = true)
    private String modelTag;

    @Column(name = "architecture", nullable = false)
    private String architecture;

    @Enumerated(EnumType.STRING)
    @Column(name = "calibration_kind", nullable = false)
    private DomainEnums.CalibrationKind calibrationKind;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "bundle_sha256", nullable = false, length = 64, columnDefinition = "char(64)")
    private String bundleSha256;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "calibrator_sha256", length = 64, columnDefinition = "char(64)")
    private String calibratorSha256;

    @Column(name = "manifest_uri", nullable = false)
    private String manifestKey;

    @Column(name = "active_for_research", nullable = false)
    private boolean activeForResearch;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    protected ModelVersionEntity() {
    }

    public ModelVersionEntity(
            String modelTag,
            String architecture,
            DomainEnums.CalibrationKind calibrationKind,
            String bundleSha256,
            String calibratorSha256,
            String manifestKey,
            boolean activeForResearch
    ) {
        this.modelTag = modelTag;
        this.architecture = architecture;
        this.calibrationKind = calibrationKind;
        this.bundleSha256 = bundleSha256;
        this.calibratorSha256 = calibratorSha256;
        this.manifestKey = manifestKey;
        this.activeForResearch = activeForResearch;
        this.createdAt = Instant.now();
    }

    public UUID getModelVersionId() { return modelVersionId; }
    public String getModelTag() { return modelTag; }
    public String getArchitecture() { return architecture; }
    public DomainEnums.CalibrationKind getCalibrationKind() { return calibrationKind; }
    public String getBundleSha256() { return bundleSha256; }
    public String getCalibratorSha256() { return calibratorSha256; }
    public String getManifestKey() { return manifestKey; }
    public boolean isActiveForResearch() { return activeForResearch; }
    public Instant getCreatedAt() { return createdAt; }
}
