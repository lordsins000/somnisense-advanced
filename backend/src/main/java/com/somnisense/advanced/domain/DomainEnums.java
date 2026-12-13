package com.somnisense.advanced.domain;

public final class DomainEnums {

    private DomainEnums() {
    }

    public enum CohortOrigin {
        APSAA_V2, SCIENCEDB_19070, MESA, UCDDB, OSASUD, SYNTHETIC_SIM
    }

    public enum SyncContract {
        CONTRACT_A_RETROSPECTIVE, CONTRACT_B_STREAMING, UNSYNCHRONIZED
    }

    public enum SessionLifecycleStatus {
        CREATED, UPLOADING, STREAM_VALIDATED, SYNC_AUDITED, READY, FAILED, ARCHIVED
    }

    public enum StreamKind {
        RAW_AUDIO_WAV, SPO2_1HZ_CSV, HR_1HZ_CSV, ANNOTATIONS_JSON
    }

    public enum CalibrationKind {
        none, temperature_only, platt, isotonic, cubic_logit
    }

    public enum JobStatus {
        QUEUED, LOADING_CHECKPOINTS, EXTRACTING_FEATURES,
        INFERRING, CALIBRATING, POSTPROCESSING, COMPLETED, ABSTAINED_FULL, FAILED
    }

    public enum OperatingRegime {
        MAXF1, FA_LE_10, FA_LE_5, FA_LE_5_CONSERVATIVE
    }

    public enum CalibrationStatus {
        CALIBRATED_TRAIN_ONLY, UNCALIBRATED_RAW
    }

    public enum AuditOutcome {
        ALLOW, DENY, ERROR
    }

    public enum TenantStatus {
        ACTIVE, SUSPENDED
    }

    public enum AccountStatus {
        PENDING_ACTIVATION, ACTIVE, SUSPENDED
    }

    public enum MembershipStatus {
        ACTIVE, SUSPENDED
    }

    public enum LinkStatus {
        ACTIVE, REVOKED
    }

    public enum TenantRole {
        researcher_analyst, clinician_reviewer, ml_operator, patient
    }

    public enum PlatformRoleName {
        system_admin
    }

    public enum ConsentScope {
        PORTAL_SUMMARY_READ
    }

    public enum ConsentEventType {
        GRANTED, WITHDRAWN
    }
}
