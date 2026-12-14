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
@Table(name = "prediction_runs")
public class PredictionRunEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "run_id", nullable = false, updatable = false)
    private UUID runId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "session_id", nullable = false)
    private RecordingSessionEntity session;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "model_version_id", nullable = false)
    private ModelVersionEntity modelVersion;

    @Enumerated(EnumType.STRING)
    @Column(name = "job_status", nullable = false)
    private DomainEnums.JobStatus jobStatus;

    @Enumerated(EnumType.STRING)
    @Column(name = "calibration_status", nullable = false)
    private DomainEnums.CalibrationStatus calibrationStatus;

    @Enumerated(EnumType.STRING)
    @Column(name = "sync_contract_used", nullable = false)
    private DomainEnums.SyncContract syncContractUsed;

    @Enumerated(EnumType.STRING)
    @Column(name = "operating_regime", nullable = false)
    private DomainEnums.OperatingRegime operatingRegime;

    @Column(name = "qc_rule_profile", nullable = false)
    private String qcRuleProfile = "R6_Composite_Hardened6B";

    @Column(name = "apply_quality_safety_rules", nullable = false)
    private boolean applyQualitySafetyRules = true;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "calibrator_sha256", length = 64, columnDefinition = "char(64)")
    private String calibratorSha256;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "hysteresis_config", nullable = false, columnDefinition = "jsonb")
    private String hysteresisConfigJson;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "hard_quality_masked_reasons", nullable = false, columnDefinition = "jsonb")
    private String hardQualityMaskedReasonsJson = "[]";

    @Column(name = "output_npz_uri")
    private String outputNpzKey;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "output_npz_sha256", length = 64, columnDefinition = "char(64)")
    private String outputNpzSha256;

    @Column(name = "abstain_pct")
    private Float abstainPct;

    @Column(name = "audio_active_pct")
    private Float audioActivePct;

    @Column(name = "spo2_active_pct")
    private Float spo2ActivePct;

    @Column(name = "mean_gate_phys")
    private Float meanGatePhys;

    @Column(name = "mean_gate_audio")
    private Float meanGateAudio;

    @Column(name = "max_gate_audio_observed")
    private Float maxGateAudioObserved;

    @Column(name = "event_rate_per_valid_hour")
    private Float eventRatePerValidHour;

    @Column(name = "error_code")
    private String errorCode;

    @Column(name = "quality_assessment_id")
    private UUID qualityAssessmentId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "completed_at")
    private Instant completedAt;

    @Column(name = "worker_id")
    private String workerId;

    @Column(name = "worker_lease_token")
    private UUID workerLeaseToken;

    @Column(name = "claimed_at")
    private Instant claimedAt;

    @Column(name = "lease_expires_at")
    private Instant leaseExpiresAt;

    @Column(name = "heartbeat_at")
    private Instant heartbeatAt;

    @Column(name = "attempt_count", nullable = false)
    private int attemptCount = 0;

    @Column(name = "max_attempts", nullable = false)
    private int maxAttempts = 1;

    @Column(name = "fencing_generation")
    private Long fencingGeneration;

    @Column(name = "next_attempt_at")
    private Instant nextAttemptAt;

    protected PredictionRunEntity() {
    }

    public PredictionRunEntity(
            RecordingSessionEntity session,
            ModelVersionEntity modelVersion,
            DomainEnums.JobStatus jobStatus,
            DomainEnums.CalibrationStatus calibrationStatus,
            DomainEnums.SyncContract syncContractUsed,
            DomainEnums.OperatingRegime operatingRegime,
            String qcRuleProfile,
            boolean applyQualitySafetyRules,
            String calibratorSha256,
            String hysteresisConfigJson
    ) {
        this.session = session;
        this.modelVersion = modelVersion;
        this.jobStatus = jobStatus;
        this.calibrationStatus = calibrationStatus;
        this.syncContractUsed = syncContractUsed;
        this.operatingRegime = operatingRegime;
        this.qcRuleProfile = qcRuleProfile;
        this.applyQualitySafetyRules = applyQualitySafetyRules;
        this.calibratorSha256 = calibratorSha256;
        this.hysteresisConfigJson = hysteresisConfigJson;
        this.createdAt = Instant.now();
    }

    public void setJobStatus(DomainEnums.JobStatus jobStatus) {
        this.jobStatus = jobStatus;
    }

    public void setQualityAssessmentId(UUID qualityAssessmentId) {
        this.qualityAssessmentId = qualityAssessmentId;
    }

    public void markSucceeded(
            DomainEnums.JobStatus terminalStatus,
            String calibratorSha256,
            String hysteresisConfigJson,
            String hardQualityMaskedReasonsJson,
            String outputNpzKey,
            String outputNpzSha256,
            Float abstainPct,
            Float audioActivePct,
            Float spo2ActivePct,
            Float meanGatePhys,
            Float meanGateAudio,
            Float maxGateAudioObserved,
            Float eventRatePerValidHour
    ) {
        this.jobStatus = terminalStatus;
        this.calibratorSha256 = calibratorSha256;
        this.hysteresisConfigJson = hysteresisConfigJson;
        this.hardQualityMaskedReasonsJson = hardQualityMaskedReasonsJson;
        this.outputNpzKey = outputNpzKey;
        this.outputNpzSha256 = outputNpzSha256;
        this.abstainPct = abstainPct;
        this.audioActivePct = audioActivePct;
        this.spo2ActivePct = spo2ActivePct;
        this.meanGatePhys = meanGatePhys;
        this.meanGateAudio = meanGateAudio;
        this.maxGateAudioObserved = maxGateAudioObserved;
        this.eventRatePerValidHour = eventRatePerValidHour;
        this.errorCode = null;
        this.completedAt = Instant.now();
    }

    public void markFailed(String errorCode) {
        this.jobStatus = DomainEnums.JobStatus.FAILED;
        this.errorCode = errorCode;
        this.completedAt = Instant.now();
    }

    public UUID getRunId() { return runId; }
    public RecordingSessionEntity getSession() { return session; }
    public ModelVersionEntity getModelVersion() { return modelVersion; }
    public DomainEnums.JobStatus getJobStatus() { return jobStatus; }
    public DomainEnums.CalibrationStatus getCalibrationStatus() { return calibrationStatus; }
    public DomainEnums.SyncContract getSyncContractUsed() { return syncContractUsed; }
    public DomainEnums.OperatingRegime getOperatingRegime() { return operatingRegime; }
    public String getQcRuleProfile() { return qcRuleProfile; }
    public boolean isApplyQualitySafetyRules() { return applyQualitySafetyRules; }
    public String getCalibratorSha256() { return calibratorSha256; }
    public String getHysteresisConfigJson() { return hysteresisConfigJson; }
    public String getHardQualityMaskedReasonsJson() { return hardQualityMaskedReasonsJson; }
    public String getOutputNpzKey() { return outputNpzKey; }
    public String getOutputNpzSha256() { return outputNpzSha256; }
    public Float getAbstainPct() { return abstainPct; }
    public Float getAudioActivePct() { return audioActivePct; }
    public Float getSpo2ActivePct() { return spo2ActivePct; }
    public Float getMeanGatePhys() { return meanGatePhys; }
    public Float getMeanGateAudio() { return meanGateAudio; }
    public Float getMaxGateAudioObserved() { return maxGateAudioObserved; }
    public Float getEventRatePerValidHour() { return eventRatePerValidHour; }
    public String getErrorCode() { return errorCode; }
    public UUID getQualityAssessmentId() { return qualityAssessmentId; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getCompletedAt() { return completedAt; }
    public Instant getNextAttemptAt() { return nextAttemptAt; }
    public void setNextAttemptAt(Instant nextAttemptAt) { this.nextAttemptAt = nextAttemptAt; }
    public String getWorkerId() { return workerId; }
    public UUID getWorkerLeaseToken() { return workerLeaseToken; }
    public Instant getClaimedAt() { return claimedAt; }
    public Instant getLeaseExpiresAt() { return leaseExpiresAt; }
    public Instant getHeartbeatAt() { return heartbeatAt; }
    public int getAttemptCount() { return attemptCount; }
    public int getMaxAttempts() { return maxAttempts; }
    public Long getFencingGeneration() { return fencingGeneration; }
}
