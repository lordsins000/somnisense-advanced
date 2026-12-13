ALTER TABLE patients
    ADD CONSTRAINT chk_patients_cohort_origin
        CHECK (cohort_origin IN ('APSAA_V2','SCIENCEDB_19070','MESA','UCDDB','OSASUD','SYNTHETIC_SIM')),
    ADD CONSTRAINT chk_patients_synthetic_pseudonym_binding
        CHECK ((cohort_origin = 'SYNTHETIC_SIM') = (patient_pseudonym ~ '^ADV_SIM_[0-9]{4,}$'));

ALTER TABLE recording_sessions
    ADD CONSTRAINT chk_recording_sessions_purge_after_ingest
        CHECK (purged_at IS NULL OR purged_at >= ingested_at);

CREATE INDEX idx_recording_sessions_purge_due
    ON recording_sessions (purge_due_at)
    WHERE purged_at IS NULL;

-- Enforce strictly relative logical storage keys (zero OS paths, UNC shares, or URL schemes)
ALTER TABLE stream_assets
    ADD CONSTRAINT chk_stream_assets_logical_key_only
        CHECK (storage_uri !~ '^(/|[A-Za-z]:|\\\\|file:|https?:|s3:)' AND storage_uri !~ '\.\.');

ALTER TABLE model_versions
    ADD CONSTRAINT chk_model_versions_logical_manifest_key_only
        CHECK (manifest_uri !~ '^(/|[A-Za-z]:|\\\\|file:|https?:|s3:)' AND manifest_uri !~ '\.\.');

ALTER TABLE prediction_runs
    ADD CONSTRAINT chk_prediction_runs_logical_npz_key_only
        CHECK (output_npz_uri IS NULL OR (output_npz_uri !~ '^(/|[A-Za-z]:|\\\\|file:|https?:|s3:)' AND output_npz_uri !~ '\.\.'));
