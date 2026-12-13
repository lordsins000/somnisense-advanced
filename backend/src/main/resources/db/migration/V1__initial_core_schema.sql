CREATE EXTENSION IF NOT EXISTS "pgcrypto";

CREATE TABLE patients (
    patient_id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    patient_pseudonym   TEXT NOT NULL UNIQUE CHECK (patient_pseudonym ~ '^ADV_[A-Z]+_[0-9]{4,}$'),
    cohort_origin       TEXT NOT NULL,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE recording_sessions (
    session_id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    patient_id          UUID NOT NULL REFERENCES patients(patient_id) ON DELETE RESTRICT,
    owner_subject       TEXT NOT NULL,
    lifecycle_status    TEXT NOT NULL CHECK (lifecycle_status IN (
                            'CREATED','UPLOADING','STREAM_VALIDATED','SYNC_AUDITED','READY','FAILED','ARCHIVED')),
    sync_contract       TEXT NOT NULL CHECK (sync_contract IN ('CONTRACT_A_RETROSPECTIVE','CONTRACT_B_STREAMING','UNSYNCHRONIZED')),
    sync_slope          DOUBLE PRECISION CHECK (sync_slope IS NULL OR sync_slope > 0.0),
    sync_intercept_s    DOUBLE PRECISION,
    duration_seconds    DOUBLE PRECISION NOT NULL CHECK (duration_seconds >= 0.0),
    purge_due_at        TIMESTAMPTZ,
    purged_at           TIMESTAMPTZ,
    ingested_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_recording_sessions_owner_status ON recording_sessions (owner_subject, lifecycle_status);
CREATE INDEX idx_recording_sessions_patient ON recording_sessions (patient_id);

CREATE TABLE session_reviewer_assignments (
    assignment_id       UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    session_id          UUID NOT NULL REFERENCES recording_sessions(session_id) ON DELETE CASCADE,
    reviewer_subject    TEXT NOT NULL,
    assigned_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (session_id, reviewer_subject)
);

CREATE INDEX idx_session_reviewer_subject ON session_reviewer_assignments (reviewer_subject);

CREATE TABLE stream_assets (
    asset_id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    session_id          UUID NOT NULL REFERENCES recording_sessions(session_id) ON DELETE CASCADE,
    stream_kind         TEXT NOT NULL CHECK (stream_kind IN ('RAW_AUDIO_WAV','SPO2_1HZ_CSV','HR_1HZ_CSV','ANNOTATIONS_JSON')),
    storage_uri         TEXT NOT NULL,
    sha256_hex          CHAR(64) NOT NULL CHECK (sha256_hex ~ '^[a-f0-9]{64}$'),
    byte_size           BIGINT NOT NULL CHECK (byte_size > 0),
    sample_rate_hz      INTEGER NOT NULL CHECK (sample_rate_hz > 0),
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (session_id, stream_kind)
);

CREATE TABLE signal_quality_assessments (
    qc_id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    session_id          UUID NOT NULL REFERENCES recording_sessions(session_id) ON DELETE CASCADE,
    qc_schema_version   TEXT NOT NULL,
    valid_audio_pct     REAL NOT NULL CHECK (valid_audio_pct BETWEEN 0.0 AND 100.0),
    valid_spo2_pct      REAL NOT NULL CHECK (valid_spo2_pct BETWEEN 0.0 AND 100.0),
    clipped_masked_pct  REAL NOT NULL CHECK (clipped_masked_pct BETWEEN 0.0 AND 100.0),
    feature_quantiles   JSONB NOT NULL,
    assessed_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_signal_qc_session_assessed ON signal_quality_assessments (session_id, assessed_at DESC);

CREATE TABLE model_versions (
    model_version_id    UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    model_tag           TEXT NOT NULL UNIQUE,
    architecture        TEXT NOT NULL,
    calibration_kind    TEXT NOT NULL CHECK (calibration_kind IN ('none','temperature_only','platt','isotonic','cubic_logit')),
    bundle_sha256       CHAR(64) NOT NULL CHECK (bundle_sha256 ~ '^[a-f0-9]{64}$'),
    calibrator_sha256   CHAR(64) CHECK (calibrator_sha256 IS NULL OR calibrator_sha256 ~ '^[a-f0-9]{64}$'),
    manifest_uri        TEXT NOT NULL,
    active_for_research BOOLEAN NOT NULL DEFAULT true,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE prediction_runs (
    run_id                      UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    session_id                  UUID NOT NULL REFERENCES recording_sessions(session_id) ON DELETE CASCADE,
    model_version_id            UUID NOT NULL REFERENCES model_versions(model_version_id),
    job_status                  TEXT NOT NULL CHECK (job_status IN (
                                    'QUEUED','LOADING_CHECKPOINTS','EXTRACTING_FEATURES',
                                    'INFERRING','CALIBRATING','POSTPROCESSING','COMPLETED','ABSTAINED_FULL','FAILED')),
    calibration_status          TEXT NOT NULL CHECK (calibration_status IN ('CALIBRATED_TRAIN_ONLY','UNCALIBRATED_RAW')),
    sync_contract_used          TEXT NOT NULL CHECK (sync_contract_used IN ('CONTRACT_A_RETROSPECTIVE','CONTRACT_B_STREAMING','UNSYNCHRONIZED')),
    operating_regime            TEXT NOT NULL CHECK (operating_regime IN ('MAXF1','FA_LE_10','FA_LE_5','FA_LE_5_CONSERVATIVE')),
    qc_rule_profile             TEXT NOT NULL DEFAULT 'R6_Composite_Hardened6B',
    apply_quality_safety_rules  BOOLEAN NOT NULL DEFAULT true,
    calibrator_sha256           CHAR(64) CHECK (calibrator_sha256 IS NULL OR calibrator_sha256 ~ '^[a-f0-9]{64}$'),
    hysteresis_config           JSONB NOT NULL,
    hard_quality_masked_reasons JSONB NOT NULL DEFAULT '[]'::jsonb,
    output_npz_uri              TEXT,
    output_npz_sha256           CHAR(64) CHECK (output_npz_sha256 IS NULL OR output_npz_sha256 ~ '^[a-f0-9]{64}$'),
    abstain_pct                 REAL CHECK (abstain_pct BETWEEN 0.0 AND 100.0),
    audio_active_pct            REAL CHECK (audio_active_pct BETWEEN 0.0 AND 100.0),
    spo2_active_pct             REAL CHECK (spo2_active_pct BETWEEN 0.0 AND 100.0),
    mean_gate_phys              REAL,
    mean_gate_audio             REAL,
    max_gate_audio_observed     REAL,
    event_rate_per_valid_hour   REAL CHECK (event_rate_per_valid_hour >= 0.0),
    error_code                  TEXT,
    created_at                  TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at                TIMESTAMPTZ
);

CREATE INDEX idx_prediction_runs_session_created ON prediction_runs (session_id, created_at DESC);

CREATE TABLE predicted_event_intervals (
    interval_id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    run_id              UUID NOT NULL REFERENCES prediction_runs(run_id) ON DELETE CASCADE,
    onset_rel_s         DOUBLE PRECISION NOT NULL CHECK (onset_rel_s >= 0.0),
    offset_rel_s        DOUBLE PRECISION NOT NULL CHECK (offset_rel_s > onset_rel_s),
    peak_prob           REAL NOT NULL CHECK (peak_prob BETWEEN 0.0 AND 1.0),
    mean_prob           REAL NOT NULL CHECK (mean_prob BETWEEN 0.0 AND 1.0),
    used_audio_branch   BOOLEAN NOT NULL
);

CREATE INDEX idx_predicted_events_run_onset ON predicted_event_intervals (run_id, onset_rel_s);

CREATE TABLE audit_logs (
    audit_id            BIGSERIAL PRIMARY KEY,
    actor_subject       TEXT NOT NULL,
    actor_role          TEXT NOT NULL,
    action_type         TEXT NOT NULL,
    target_resource     TEXT NOT NULL,
    request_id          UUID NOT NULL,
    outcome             TEXT NOT NULL CHECK (outcome IN ('ALLOW','DENY','ERROR')),
    occurred_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_audit_logs_occurred ON audit_logs (occurred_at DESC);
CREATE INDEX idx_audit_logs_actor_action ON audit_logs (actor_subject, action_type);

CREATE OR REPLACE FUNCTION reject_audit_mutation() RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'audit_logs is strictly append-only';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_audit_logs_immutable
    BEFORE UPDATE OR DELETE ON audit_logs
    FOR EACH ROW EXECUTE FUNCTION reject_audit_mutation();

CREATE TRIGGER trg_audit_logs_no_truncate
    BEFORE TRUNCATE ON audit_logs
    FOR EACH STATEMENT EXECUTE FUNCTION reject_audit_mutation();
