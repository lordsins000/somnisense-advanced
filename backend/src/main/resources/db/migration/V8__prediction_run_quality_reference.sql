-- Bind prediction_runs.quality_assessment_id to the same session's authorizing QC assessment
ALTER TABLE signal_quality_assessments
    ADD CONSTRAINT uq_signal_quality_assessments_session_qc UNIQUE (session_id, qc_id);

ALTER TABLE prediction_runs
    ADD COLUMN quality_assessment_id UUID,
    ADD CONSTRAINT fk_prediction_runs_session_quality
        FOREIGN KEY (session_id, quality_assessment_id)
        REFERENCES signal_quality_assessments (session_id, qc_id)
        ON DELETE CASCADE;

CREATE INDEX idx_prediction_runs_qc_id
    ON prediction_runs (quality_assessment_id)
    WHERE quality_assessment_id IS NOT NULL;

CREATE OR REPLACE FUNCTION enforce_prediction_run_lineage_immutability() RETURNS TRIGGER AS $$
BEGIN
    IF OLD.quality_assessment_id IS NOT NULL
        AND NEW.quality_assessment_id IS DISTINCT FROM OLD.quality_assessment_id THEN
        RAISE EXCEPTION 'Cannot mutate quality_assessment_id on prediction run %', OLD.run_id
            USING ERRCODE = '23514';
    END IF;
    IF OLD.job_status IN ('COMPLETED', 'ABSTAINED_FULL', 'FAILED') THEN
        IF NEW.job_status IS DISTINCT FROM OLD.job_status
            OR NEW.calibrator_sha256 IS DISTINCT FROM OLD.calibrator_sha256
            OR NEW.output_npz_uri IS DISTINCT FROM OLD.output_npz_uri
            OR NEW.output_npz_sha256 IS DISTINCT FROM OLD.output_npz_sha256
            OR NEW.abstain_pct IS DISTINCT FROM OLD.abstain_pct
            OR NEW.event_rate_per_valid_hour IS DISTINCT FROM OLD.event_rate_per_valid_hour THEN
            RAISE EXCEPTION 'Cannot modify terminal fields on prediction run %', OLD.run_id
                USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_prediction_runs_lineage_immutability
    BEFORE UPDATE ON prediction_runs
    FOR EACH ROW EXECUTE FUNCTION enforce_prediction_run_lineage_immutability();
