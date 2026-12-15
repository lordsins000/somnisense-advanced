-- =============================================================================
-- SOMNISENSE ADVANCED - Flyway V14
-- Additive Durable Retry Scheduling (next_attempt_at) & Atomic Ownership Revocation
-- Preserves V1-V13 baselines, V9 immutability, V12 RLS, and V13 lease fencing
-- =============================================================================

ALTER TABLE public.prediction_runs
    ADD COLUMN next_attempt_at TIMESTAMPTZ;

ALTER TABLE public.prediction_runs
    ADD CONSTRAINT chk_prediction_runs_retry_eligibility
        CHECK (
            next_attempt_at IS NULL
            OR (job_status = 'QUEUED' AND worker_lease_token IS NULL)
        );

CREATE INDEX idx_prediction_runs_queued_retry_eligibility
    ON public.prediction_runs (COALESCE(next_attempt_at, created_at) ASC, created_at ASC, run_id ASC)
    WHERE job_status = 'QUEUED';

CREATE OR REPLACE FUNCTION public.enforce_prediction_run_worker_fencing()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY INVOKER
SET search_path = pg_catalog, public
AS $$
DECLARE
    v_ctx_lease_token  UUID;
    v_ctx_gen          BIGINT;
    v_is_recovery      BOOLEAN;
    v_is_admin         BOOLEAN;
    v_is_worker        BOOLEAN;
    v_is_researcher    BOOLEAN;
    v_is_reclaim       BOOLEAN;
    v_is_retry_requeue BOOLEAN;
BEGIN
    v_is_worker     := public.has_somnisense_role('ROLE_system_worker');
    v_is_recovery   := public.has_somnisense_role('ROLE_system_recovery');
    v_is_admin      := public.has_somnisense_role('ROLE_system_admin');
    v_is_researcher := public.has_somnisense_role('ROLE_researcher_analyst');

    IF NOT v_is_admin AND NEW.max_attempts IS DISTINCT FROM OLD.max_attempts THEN
        RAISE EXCEPTION 'Only system_admin may alter max_attempts on prediction run %', OLD.run_id
            USING ERRCODE = '42501';
    END IF;

    IF v_is_worker AND v_is_recovery AND NOT v_is_admin THEN
        RAISE EXCEPTION 'Combined ROLE_system_worker and ROLE_system_recovery is forbidden on prediction_runs'
            USING ERRCODE = '42501';
    END IF;

    IF v_is_researcher AND v_is_recovery AND NOT v_is_admin THEN
        RAISE EXCEPTION 'Combined ROLE_researcher_analyst and ROLE_system_recovery is forbidden on prediction_runs'
            USING ERRCODE = '42501';
    END IF;

    IF v_is_worker AND NOT v_is_admin THEN
        IF OLD.worker_lease_token IS NULL
           AND NEW.worker_lease_token IS NOT NULL
           AND OLD.next_attempt_at IS NOT NULL
           AND OLD.next_attempt_at > pg_catalog.clock_timestamp() THEN
            RAISE EXCEPTION 'Cannot claim prediction run % before next_attempt_at eligibility', OLD.run_id
                USING ERRCODE = '42501';
        END IF;

        v_is_reclaim := (
            OLD.job_status = 'QUEUED'
            AND NEW.job_status = 'QUEUED'
            AND NEW.worker_lease_token IS NOT NULL
            AND NEW.worker_id IS NOT NULL
            AND NEW.next_attempt_at IS NULL
            AND (
                (
                    OLD.worker_lease_token IS NULL
                    AND (OLD.next_attempt_at IS NULL OR OLD.next_attempt_at <= pg_catalog.clock_timestamp())
                )
                OR (
                    OLD.worker_lease_token IS NOT NULL
                    AND OLD.lease_expires_at IS NOT NULL
                    AND OLD.lease_expires_at < pg_catalog.clock_timestamp()
                    AND NEW.worker_lease_token IS DISTINCT FROM OLD.worker_lease_token
                )
            )
        );

        v_is_retry_requeue := (
            OLD.worker_lease_token IS NOT NULL
            AND OLD.attempt_count < OLD.max_attempts
            AND OLD.job_status IN (
                'QUEUED',
                'LOADING_CHECKPOINTS',
                'EXTRACTING_FEATURES',
                'INFERRING',
                'CALIBRATING',
                'POSTPROCESSING'
            )
            AND NEW.job_status = 'QUEUED'
            AND NEW.worker_id IS NULL
            AND NEW.worker_lease_token IS NULL
            AND NEW.claimed_at IS NULL
            AND NEW.lease_expires_at IS NULL
            AND NEW.heartbeat_at IS NULL
            AND NEW.next_attempt_at IS NOT NULL
            AND NEW.next_attempt_at > pg_catalog.clock_timestamp()
            AND NEW.error_code IS NOT NULL
            AND pg_catalog.length(pg_catalog.btrim(NEW.error_code)) > 0
            AND pg_catalog.length(NEW.error_code) <= 128
            AND NEW.attempt_count = OLD.attempt_count
            AND NEW.fencing_generation IS NOT DISTINCT FROM OLD.fencing_generation
            AND NEW.completed_at IS NOT DISTINCT FROM OLD.completed_at
        );

        IF v_is_reclaim THEN
            IF NEW.attempt_count <> OLD.attempt_count + 1 OR NEW.attempt_count > OLD.max_attempts THEN
                RAISE EXCEPTION 'Claim/reclaim on prediction run % must increment attempt_count within max_attempts', OLD.run_id
                    USING ERRCODE = '42501';
            END IF;
            IF NEW.fencing_generation IS NULL
               OR NEW.fencing_generation <> COALESCE(OLD.fencing_generation, 0) + 1 THEN
                RAISE EXCEPTION 'Claim/reclaim on prediction run % must increment fencing_generation by +1', OLD.run_id
                    USING ERRCODE = '42501';
            END IF;
        ELSIF v_is_retry_requeue THEN
            IF OLD.lease_expires_at IS NOT NULL AND OLD.lease_expires_at < pg_catalog.clock_timestamp() THEN
                RAISE EXCEPTION 'Worker lease expired for prediction run %', OLD.run_id
                    USING ERRCODE = '42501';
            END IF;

            v_ctx_lease_token := public.current_somnisense_worker_lease_token();
            IF v_ctx_lease_token IS NULL OR OLD.worker_lease_token IS DISTINCT FROM v_ctx_lease_token THEN
                RAISE EXCEPTION 'Missing or stale worker_lease_token for prediction run %', OLD.run_id
                    USING ERRCODE = '42501';
            END IF;

            IF OLD.fencing_generation IS NOT NULL THEN
                v_ctx_gen := public.current_somnisense_fencing_generation();
                IF v_ctx_gen IS NULL OR OLD.fencing_generation IS DISTINCT FROM v_ctx_gen THEN
                    RAISE EXCEPTION 'Missing or stale fencing_generation for prediction run %', OLD.run_id
                        USING ERRCODE = '42501';
                END IF;
            END IF;

            IF NEW.calibrator_sha256 IS DISTINCT FROM OLD.calibrator_sha256
               OR NEW.hysteresis_config IS DISTINCT FROM OLD.hysteresis_config
               OR NEW.hard_quality_masked_reasons IS DISTINCT FROM OLD.hard_quality_masked_reasons
               OR NEW.output_npz_uri IS DISTINCT FROM OLD.output_npz_uri
               OR NEW.output_npz_sha256 IS DISTINCT FROM OLD.output_npz_sha256
               OR NEW.abstain_pct IS DISTINCT FROM OLD.abstain_pct
               OR NEW.audio_active_pct IS DISTINCT FROM OLD.audio_active_pct
               OR NEW.spo2_active_pct IS DISTINCT FROM OLD.spo2_active_pct
               OR NEW.mean_gate_phys IS DISTINCT FROM OLD.mean_gate_phys
               OR NEW.mean_gate_audio IS DISTINCT FROM OLD.mean_gate_audio
               OR NEW.max_gate_audio_observed IS DISTINCT FROM OLD.max_gate_audio_observed
               OR NEW.event_rate_per_valid_hour IS DISTINCT FROM OLD.event_rate_per_valid_hour THEN
                RAISE EXCEPTION 'Retry requeue cannot modify output or metric columns on prediction run %', OLD.run_id
                    USING ERRCODE = '42501';
            END IF;
        ELSE
            IF OLD.worker_lease_token IS NULL
               AND (OLD.next_attempt_at IS NOT NULL OR OLD.attempt_count > 0) THEN
                RAISE EXCEPTION 'Cannot mutate unleased or retry-scheduled prediction run % without valid claim', OLD.run_id
                    USING ERRCODE = '42501';
            END IF;

            IF NEW.next_attempt_at IS NOT NULL THEN
                RAISE EXCEPTION 'Worker cannot set next_attempt_at outside retry requeue on prediction run %', OLD.run_id
                    USING ERRCODE = '42501';
            END IF;

            IF NEW.attempt_count < OLD.attempt_count THEN
                RAISE EXCEPTION 'Worker cannot decrement attempt_count on prediction run %', OLD.run_id
                    USING ERRCODE = '42501';
            END IF;

            IF OLD.worker_lease_token IS NOT NULL THEN
                IF OLD.lease_expires_at IS NOT NULL AND OLD.lease_expires_at < pg_catalog.clock_timestamp() THEN
                    RAISE EXCEPTION 'Worker lease expired for prediction run %', OLD.run_id
                        USING ERRCODE = '42501';
                END IF;

                IF NEW.worker_lease_token IS DISTINCT FROM OLD.worker_lease_token
                   OR NEW.worker_id IS DISTINCT FROM OLD.worker_id THEN
                    RAISE EXCEPTION 'Worker cannot reassign active lease ownership on prediction run %', OLD.run_id
                        USING ERRCODE = '42501';
                END IF;

                v_ctx_lease_token := public.current_somnisense_worker_lease_token();
                IF v_ctx_lease_token IS NULL OR OLD.worker_lease_token IS DISTINCT FROM v_ctx_lease_token THEN
                    RAISE EXCEPTION 'Missing or stale worker_lease_token for prediction run %', OLD.run_id
                        USING ERRCODE = '42501';
                END IF;

                IF OLD.fencing_generation IS NOT NULL THEN
                    v_ctx_gen := public.current_somnisense_fencing_generation();
                    IF v_ctx_gen IS NULL OR OLD.fencing_generation IS DISTINCT FROM v_ctx_gen THEN
                        RAISE EXCEPTION 'Missing or stale fencing_generation for prediction run %', OLD.run_id
                            USING ERRCODE = '42501';
                    END IF;
                END IF;
            END IF;
        END IF;

        IF OLD.fencing_generation IS NOT NULL
           AND NEW.fencing_generation IS NOT NULL
           AND NEW.fencing_generation < OLD.fencing_generation THEN
            RAISE EXCEPTION 'Fencing generation cannot regress on prediction run %', OLD.run_id
                USING ERRCODE = '42501';
        END IF;
    ELSIF v_is_recovery AND NOT v_is_admin THEN
        IF OLD.worker_lease_token IS NOT NULL
           AND (OLD.lease_expires_at IS NULL OR OLD.lease_expires_at >= pg_catalog.clock_timestamp()) THEN
            RAISE EXCEPTION 'Recovery cannot touch an unexpired leased prediction run %', OLD.run_id
                USING ERRCODE = '42501';
        END IF;

        IF NEW.attempt_count IS DISTINCT FROM OLD.attempt_count
           OR NEW.fencing_generation IS DISTINCT FROM OLD.fencing_generation THEN
            RAISE EXCEPTION 'Recovery cannot alter attempt_count or fencing_generation on prediction run %', OLD.run_id
                USING ERRCODE = '42501';
        END IF;

        IF NEW.session_id IS DISTINCT FROM OLD.session_id
           OR NEW.model_version_id IS DISTINCT FROM OLD.model_version_id
           OR NEW.quality_assessment_id IS DISTINCT FROM OLD.quality_assessment_id
           OR NEW.sync_contract_used IS DISTINCT FROM OLD.sync_contract_used
           OR NEW.operating_regime IS DISTINCT FROM OLD.operating_regime
           OR NEW.qc_rule_profile IS DISTINCT FROM OLD.qc_rule_profile
           OR NEW.apply_quality_safety_rules IS DISTINCT FROM OLD.apply_quality_safety_rules
           OR NEW.calibration_status IS DISTINCT FROM OLD.calibration_status
           OR NEW.calibrator_sha256 IS DISTINCT FROM OLD.calibrator_sha256
           OR NEW.hysteresis_config IS DISTINCT FROM OLD.hysteresis_config
           OR NEW.hard_quality_masked_reasons IS DISTINCT FROM OLD.hard_quality_masked_reasons
           OR NEW.output_npz_uri IS DISTINCT FROM OLD.output_npz_uri
           OR NEW.output_npz_sha256 IS DISTINCT FROM OLD.output_npz_sha256
           OR NEW.abstain_pct IS DISTINCT FROM OLD.abstain_pct
           OR NEW.audio_active_pct IS DISTINCT FROM OLD.audio_active_pct
           OR NEW.spo2_active_pct IS DISTINCT FROM OLD.spo2_active_pct
           OR NEW.mean_gate_phys IS DISTINCT FROM OLD.mean_gate_phys
           OR NEW.mean_gate_audio IS DISTINCT FROM OLD.mean_gate_audio
           OR NEW.max_gate_audio_observed IS DISTINCT FROM OLD.max_gate_audio_observed
           OR NEW.event_rate_per_valid_hour IS DISTINCT FROM OLD.event_rate_per_valid_hour
           OR NEW.next_attempt_at IS DISTINCT FROM OLD.next_attempt_at
           OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
            RAISE EXCEPTION 'Recovery cannot modify lineage, execution, metric, retry, or artifact columns on prediction run %', OLD.run_id
                USING ERRCODE = '42501';
        END IF;

        IF NOT (
            (
                OLD.worker_lease_token IS NOT NULL
                AND OLD.job_status = 'QUEUED'
                AND NEW.job_status = 'QUEUED'
                AND NEW.worker_id IS NULL
                AND NEW.worker_lease_token IS NULL
                AND NEW.claimed_at IS NULL
                AND NEW.lease_expires_at IS NULL
                AND NEW.heartbeat_at IS NULL
                AND NEW.error_code IS NOT DISTINCT FROM OLD.error_code
                AND NEW.completed_at IS NOT DISTINCT FROM OLD.completed_at
            )
            OR (
                OLD.job_status IN ('QUEUED', 'LOADING_CHECKPOINTS', 'EXTRACTING_FEATURES', 'INFERRING', 'CALIBRATING', 'POSTPROCESSING')
                AND NEW.job_status = 'FAILED'
                AND (
                    (OLD.worker_lease_token IS NOT NULL AND NEW.error_code IN ('ORPHANED_BY_RESTART', 'WORKER_LEASE_EXPIRED'))
                    OR (OLD.worker_lease_token IS NULL AND NEW.error_code = 'ORPHANED_BY_RESTART')
                )
                AND NEW.completed_at IS NOT NULL
            )
        ) THEN
            RAISE EXCEPTION 'Recovery transition not permitted on prediction run %', OLD.run_id
                USING ERRCODE = '42501';
        END IF;
    ELSIF NOT v_is_admin THEN
        IF NEW.worker_id IS DISTINCT FROM OLD.worker_id
           OR NEW.worker_lease_token IS DISTINCT FROM OLD.worker_lease_token
           OR NEW.claimed_at IS DISTINCT FROM OLD.claimed_at
           OR NEW.lease_expires_at IS DISTINCT FROM OLD.lease_expires_at
           OR NEW.heartbeat_at IS DISTINCT FROM OLD.heartbeat_at
           OR NEW.attempt_count IS DISTINCT FROM OLD.attempt_count
           OR NEW.fencing_generation IS DISTINCT FROM OLD.fencing_generation
           OR NEW.next_attempt_at IS DISTINCT FROM OLD.next_attempt_at
           OR NEW.calibrator_sha256 IS DISTINCT FROM OLD.calibrator_sha256
           OR NEW.hysteresis_config IS DISTINCT FROM OLD.hysteresis_config
           OR NEW.hard_quality_masked_reasons IS DISTINCT FROM OLD.hard_quality_masked_reasons
           OR NEW.output_npz_uri IS DISTINCT FROM OLD.output_npz_uri
           OR NEW.output_npz_sha256 IS DISTINCT FROM OLD.output_npz_sha256
           OR NEW.abstain_pct IS DISTINCT FROM OLD.abstain_pct
           OR NEW.audio_active_pct IS DISTINCT FROM OLD.audio_active_pct
           OR NEW.spo2_active_pct IS DISTINCT FROM OLD.spo2_active_pct
           OR NEW.mean_gate_phys IS DISTINCT FROM OLD.mean_gate_phys
           OR NEW.mean_gate_audio IS DISTINCT FROM OLD.mean_gate_audio
           OR NEW.max_gate_audio_observed IS DISTINCT FROM OLD.max_gate_audio_observed
           OR NEW.event_rate_per_valid_hour IS DISTINCT FROM OLD.event_rate_per_valid_hour
           OR NEW.completed_at IS DISTINCT FROM OLD.completed_at THEN
            RAISE EXCEPTION 'Non-worker caller cannot modify worker lease, execution, or output fields on prediction run %', OLD.run_id
                USING ERRCODE = '42501';
        END IF;
        IF NEW.job_status IS DISTINCT FROM OLD.job_status
           AND NOT (
               OLD.job_status = 'QUEUED'
               AND OLD.worker_lease_token IS NULL
               AND NEW.job_status = 'FAILED'
               AND NEW.error_code = 'EXECUTOR_QUEUE_FULL'
           ) THEN
            RAISE EXCEPTION 'Non-worker caller cannot transition job_status on prediction run %', OLD.run_id
                USING ERRCODE = '42501';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

REVOKE ALL ON FUNCTION public.enforce_prediction_run_worker_fencing() FROM PUBLIC;
