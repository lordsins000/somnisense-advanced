-- Strengthen prediction_runs write-once lineage and complete terminal immutability while
-- preserving legitimate orphan-recovery status transitions on non-terminal runs.
CREATE OR REPLACE FUNCTION enforce_prediction_run_lineage_immutability() RETURNS TRIGGER AS $$
BEGIN
    IF NEW.run_id IS DISTINCT FROM OLD.run_id
        OR NEW.session_id IS DISTINCT FROM OLD.session_id
        OR NEW.model_version_id IS DISTINCT FROM OLD.model_version_id
        OR NEW.sync_contract_used IS DISTINCT FROM OLD.sync_contract_used
        OR NEW.operating_regime IS DISTINCT FROM OLD.operating_regime
        OR NEW.qc_rule_profile IS DISTINCT FROM OLD.qc_rule_profile
        OR NEW.calibration_status IS DISTINCT FROM OLD.calibration_status
        OR NEW.apply_quality_safety_rules IS DISTINCT FROM OLD.apply_quality_safety_rules
        OR NEW.created_at IS DISTINCT FROM OLD.created_at
        OR NEW.quality_assessment_id IS DISTINCT FROM OLD.quality_assessment_id THEN
        RAISE EXCEPTION 'Cannot modify immutable configuration or quality lineage on prediction run %', OLD.run_id
            USING ERRCODE = '23514';
    END IF;

    IF OLD.job_status IN ('COMPLETED', 'ABSTAINED_FULL', 'FAILED') THEN
        RAISE EXCEPTION 'Cannot update terminal prediction run % (status=%)', OLD.run_id, OLD.job_status
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
