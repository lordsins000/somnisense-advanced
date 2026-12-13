-- M5 Stage 2 Additive Flyway Migration (Security-Hardened):
-- 1. patient_user_links 1:1 active partial unique indexes & pre-V13/runtime synthetic guards
-- 2. Append-only tenant-isolated patient_consent_events with unconditional synthetic exclusion & patient self-withdrawal
-- 3. Durable prediction_runs worker lease, attempt & fail-closed fencing (+ V9 compatibility, researcher guard & recovery limits)
-- 4. Global singleton inference_resource_leases with fail-closed token/expiry/monotonic fencing & FORCE RLS
-- Preserves V1-V12 immutable, V9 lineage/terminal triggers, M3-C L0-L4 acyclic DAG, and D1-D3 invariants.

-- =============================================================================
-- 1. patient_user_links Active 1:1 Partial Unique Indexes & Non-Synthetic Guard
-- =============================================================================

DO $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM public.patient_user_links pul
        JOIN public.patients p ON p.patient_id = pul.patient_id
        WHERE p.cohort_origin = 'SYNTHETIC_SIM' OR p.patient_pseudonym ~ '^ADV_SIM_'
    ) THEN
        RAISE EXCEPTION 'Pre-V13 patient_user_links contains synthetic patient bindings; aborting V13 migration'
            USING ERRCODE = '23514';
    END IF;
END
$$;

CREATE UNIQUE INDEX uq_patient_user_links_one_active_per_patient
    ON public.patient_user_links (patient_id)
    WHERE link_status = 'ACTIVE';

CREATE UNIQUE INDEX uq_patient_user_links_one_active_per_user
    ON public.patient_user_links (user_id)
    WHERE link_status = 'ACTIVE';

CREATE OR REPLACE FUNCTION public.enforce_patient_user_link_non_synthetic()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY INVOKER
SET search_path = pg_catalog, public
AS $$
DECLARE
    v_cohort_origin     TEXT;
    v_patient_pseudonym TEXT;
BEGIN
    SELECT p.cohort_origin, p.patient_pseudonym
    INTO v_cohort_origin, v_patient_pseudonym
    FROM public.patients p
    WHERE p.patient_id = NEW.patient_id;

    IF v_cohort_origin IS NULL THEN
        RAISE EXCEPTION 'Patient record % not accessible or missing in active tenant for patient_user_links', NEW.patient_id
            USING ERRCODE = '42501';
    END IF;

    IF v_cohort_origin = 'SYNTHETIC_SIM' OR v_patient_pseudonym ~ '^ADV_SIM_' THEN
        RAISE EXCEPTION 'Synthetic patient % is ineligible for patient portal linking', NEW.patient_id
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_patient_user_links_non_synthetic
    BEFORE INSERT OR UPDATE ON public.patient_user_links
    FOR EACH ROW EXECUTE FUNCTION public.enforce_patient_user_link_non_synthetic();

-- =============================================================================
-- 2. Append-Only Patient Consent Events (PORTAL_SUMMARY_READ)
-- =============================================================================

CREATE TABLE public.patient_consent_events (
    consent_event_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id        UUID NOT NULL REFERENCES public.tenants(tenant_id) ON DELETE RESTRICT,
    patient_id       UUID NOT NULL REFERENCES public.patients(patient_id) ON DELETE RESTRICT,
    user_id          UUID NOT NULL REFERENCES public.users(user_id) ON DELETE RESTRICT,
    consent_scope    TEXT NOT NULL CHECK (consent_scope IN ('PORTAL_SUMMARY_READ')),
    event_type       TEXT NOT NULL CHECK (event_type IN ('GRANTED', 'WITHDRAWN')),
    policy_version   TEXT NOT NULL CHECK (pg_catalog.length(pg_catalog.btrim(policy_version)) > 0),
    actor_subject    TEXT NOT NULL CHECK (pg_catalog.length(pg_catalog.btrim(actor_subject)) > 0),
    request_id       UUID,
    occurred_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_patient_consent_events_lookup
    ON public.patient_consent_events (tenant_id, patient_id, user_id, consent_scope, occurred_at DESC, consent_event_id DESC);

CREATE INDEX idx_patient_consent_events_user
    ON public.patient_consent_events (user_id, occurred_at DESC);

CREATE OR REPLACE FUNCTION public.reject_patient_consent_mutation()
RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = pg_catalog, public
AS $$
BEGIN
    RAISE EXCEPTION 'patient_consent_events is strictly append-only'
        USING ERRCODE = '42501';
END;
$$;

CREATE TRIGGER trg_patient_consent_events_immutable
    BEFORE UPDATE OR DELETE ON public.patient_consent_events
    FOR EACH ROW EXECUTE FUNCTION public.reject_patient_consent_mutation();

CREATE TRIGGER trg_patient_consent_events_no_truncate
    BEFORE TRUNCATE ON public.patient_consent_events
    FOR EACH STATEMENT EXECUTE FUNCTION public.reject_patient_consent_mutation();

CREATE OR REPLACE FUNCTION public.enforce_patient_consent_event_invariants()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
DECLARE
    v_active_tenant_id    UUID;
    v_cohort_origin       TEXT;
    v_patient_pseudonym   TEXT;
    v_link_exists         BOOLEAN;
    v_membership_active   BOOLEAN;
    v_actor_subj          TEXT;
BEGIN
    v_active_tenant_id := public.current_somnisense_tenant_id();
    IF v_active_tenant_id IS NULL OR NEW.tenant_id IS DISTINCT FROM v_active_tenant_id THEN
        RAISE EXCEPTION 'Consent tenant % does not match active tenant context', NEW.tenant_id
            USING ERRCODE = '42501';
    END IF;

    v_actor_subj := public.current_somnisense_actor_subject();
    IF v_actor_subj IS NULL OR NEW.actor_subject IS DISTINCT FROM v_actor_subj THEN
        RAISE EXCEPTION 'Consent event actor_subject must match authenticated actor subject'
            USING ERRCODE = '42501';
    END IF;

    IF NOT public.internal_patient_in_active_tenant(NEW.patient_id) THEN
        RAISE EXCEPTION 'Consent tenant % does not match patient % active tenant binding', NEW.tenant_id, NEW.patient_id
            USING ERRCODE = '42501';
    END IF;

    -- Unconditional synthetic-patient exclusion across all roles (using trigger-scoped migrator SELECT)
    SELECT p.cohort_origin, p.patient_pseudonym
    INTO v_cohort_origin, v_patient_pseudonym
    FROM public.patients p
    WHERE p.patient_id = NEW.patient_id;

    IF v_cohort_origin IS NULL THEN
        RAISE EXCEPTION 'Patient record % not found in active tenant for consent event', NEW.patient_id
            USING ERRCODE = '23503';
    END IF;

    IF v_cohort_origin = 'SYNTHETIC_SIM' OR v_patient_pseudonym ~ '^ADV_SIM_' THEN
        RAISE EXCEPTION 'Synthetic patient % is ineligible for patient portal linking or consent', NEW.patient_id
            USING ERRCODE = '23514';
    END IF;

    SELECT EXISTS (
        SELECT 1
        FROM public.patient_user_links pul
        WHERE pul.patient_id = NEW.patient_id
          AND pul.user_id = NEW.user_id
          AND pul.link_status = 'ACTIVE'
    )
    INTO v_link_exists;

    IF NOT v_link_exists THEN
        RAISE EXCEPTION 'Consent event requires an ACTIVE patient_user_links binding for patient % and user %',
            NEW.patient_id, NEW.user_id
            USING ERRCODE = '23514';
    END IF;

    SELECT EXISTS (
        SELECT 1
        FROM public.tenant_memberships tm
        JOIN public.tenants t ON t.tenant_id = tm.tenant_id
        JOIN public.users u ON u.user_id = tm.user_id
        WHERE tm.tenant_id = NEW.tenant_id
          AND tm.user_id = NEW.user_id
          AND tm.tenant_role = 'patient'
          AND tm.membership_status = 'ACTIVE'
          AND t.tenant_status = 'ACTIVE'
          AND u.account_status = 'ACTIVE'
    )
    INTO v_membership_active;

    IF NOT v_membership_active THEN
        RAISE EXCEPTION 'Consent event requires an ACTIVE patient user and tenant membership in tenant %', NEW.tenant_id
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_patient_consent_events_invariants
    BEFORE INSERT ON public.patient_consent_events
    FOR EACH ROW EXECUTE FUNCTION public.enforce_patient_consent_event_invariants();

ALTER TABLE public.patient_consent_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.patient_consent_events FORCE ROW LEVEL SECURITY;

CREATE POLICY patient_consent_events_restrictive_tenant_select
    ON public.patient_consent_events AS RESTRICTIVE FOR SELECT
    USING (tenant_id = public.current_somnisense_tenant_id());

CREATE POLICY patient_consent_events_restrictive_tenant_insert
    ON public.patient_consent_events AS RESTRICTIVE FOR INSERT
    WITH CHECK (
        tenant_id IS NOT NULL
        AND tenant_id = public.current_somnisense_tenant_id()
    );

-- Narrow trigger-depth-only migrator SELECT policies for SECURITY DEFINER trigger invariant checks
CREATE POLICY users_migrator_definer_select
    ON public.users AS PERMISSIVE FOR SELECT
    USING (CURRENT_USER = 'somnisense_migrator' AND pg_catalog.pg_trigger_depth() > 0);

CREATE POLICY tenant_memberships_migrator_definer_select
    ON public.tenant_memberships AS PERMISSIVE FOR SELECT
    USING (CURRENT_USER = 'somnisense_migrator' AND pg_catalog.pg_trigger_depth() > 0);

CREATE POLICY patients_migrator_definer_select
    ON public.patients AS PERMISSIVE FOR SELECT
    USING (CURRENT_USER = 'somnisense_migrator' AND pg_catalog.pg_trigger_depth() > 0);

CREATE POLICY patient_consent_events_select
    ON public.patient_consent_events AS PERMISSIVE FOR SELECT
    USING (
        public.has_somnisense_role('ROLE_researcher_analyst')
        OR public.has_somnisense_role('ROLE_system_admin')
        OR (
            public.has_somnisense_role('ROLE_patient')
            AND user_id = public.current_somnisense_user_id()
            AND EXISTS (
                SELECT 1
                FROM public.patient_user_links pul
                WHERE pul.patient_id = patient_consent_events.patient_id
                  AND pul.user_id = public.current_somnisense_user_id()
                  AND pul.link_status = 'ACTIVE'
                  AND public.internal_patient_in_active_tenant(pul.patient_id)
            )
        )
    );

CREATE POLICY patient_consent_events_insert
    ON public.patient_consent_events AS PERMISSIVE FOR INSERT
    WITH CHECK (
        (
            (
                public.has_somnisense_role('ROLE_system_admin')
                OR public.has_somnisense_role('ROLE_researcher_analyst')
            )
            AND public.internal_patient_in_active_tenant(patient_id)
            AND actor_subject = public.current_somnisense_actor_subject()
        )
        OR (
            public.has_somnisense_role('ROLE_patient')
            AND event_type = 'WITHDRAWN'
            AND user_id = public.current_somnisense_user_id()
            AND actor_subject = public.current_somnisense_actor_subject()
            AND EXISTS (
                SELECT 1
                FROM public.patient_user_links pul
                WHERE pul.patient_id = patient_consent_events.patient_id
                  AND pul.user_id = public.current_somnisense_user_id()
                  AND pul.link_status = 'ACTIVE'
                  AND public.internal_patient_in_active_tenant(pul.patient_id)
            )
        )
    );

-- =============================================================================
-- 3. Durable Queue, Worker Lease & Fail-Closed Fencing Extensions on prediction_runs
-- =============================================================================

ALTER TABLE public.prediction_runs
    ADD COLUMN worker_id          TEXT,
    ADD COLUMN worker_lease_token UUID,
    ADD COLUMN claimed_at         TIMESTAMPTZ,
    ADD COLUMN lease_expires_at   TIMESTAMPTZ,
    ADD COLUMN heartbeat_at       TIMESTAMPTZ,
    ADD COLUMN attempt_count      INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN max_attempts       INTEGER NOT NULL DEFAULT 1,
    ADD COLUMN fencing_generation BIGINT;

ALTER TABLE public.prediction_runs
    ADD CONSTRAINT chk_prediction_runs_attempt_counts
        CHECK (attempt_count >= 0 AND max_attempts >= 1 AND attempt_count <= max_attempts),
    ADD CONSTRAINT chk_prediction_runs_fencing_generation
        CHECK (fencing_generation IS NULL OR fencing_generation >= 0),
    ADD CONSTRAINT chk_prediction_runs_lease_window
        CHECK (
            (
                worker_id IS NULL
                AND worker_lease_token IS NULL
                AND claimed_at IS NULL
                AND lease_expires_at IS NULL
                AND heartbeat_at IS NULL
            )
            OR (
                worker_id IS NOT NULL
                AND pg_catalog.length(pg_catalog.btrim(worker_id)) > 0
                AND worker_lease_token IS NOT NULL
                AND claimed_at IS NOT NULL
                AND lease_expires_at IS NOT NULL
                AND lease_expires_at >= claimed_at
                AND (heartbeat_at IS NULL OR heartbeat_at >= claimed_at)
            )
        );

CREATE INDEX idx_prediction_runs_queued_created
    ON public.prediction_runs (created_at ASC, run_id ASC)
    WHERE job_status = 'QUEUED';

CREATE INDEX idx_prediction_runs_active_lease_expiry
    ON public.prediction_runs (lease_expires_at ASC)
    WHERE job_status IN (
        'QUEUED',
        'LOADING_CHECKPOINTS',
        'EXTRACTING_FEATURES',
        'INFERRING',
        'CALIBRATING',
        'POSTPROCESSING'
    ) AND lease_expires_at IS NOT NULL;

CREATE INDEX idx_prediction_runs_worker_ownership
    ON public.prediction_runs (worker_id, worker_lease_token, fencing_generation)
    WHERE worker_lease_token IS NOT NULL;

CREATE OR REPLACE FUNCTION public.current_somnisense_worker_lease_token()
RETURNS UUID
LANGUAGE sql
STABLE
SECURITY INVOKER
SET search_path = pg_catalog, public
AS $$
    SELECT CASE
        WHEN pg_catalog.btrim(COALESCE(pg_catalog.current_setting('somnisense.worker_lease_token', true), ''))
             ~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
        THEN pg_catalog.btrim(pg_catalog.current_setting('somnisense.worker_lease_token', true))::uuid
        ELSE NULL::uuid
    END;
$$;

CREATE OR REPLACE FUNCTION public.current_somnisense_fencing_generation()
RETURNS BIGINT
LANGUAGE sql
STABLE
SECURITY INVOKER
SET search_path = pg_catalog, public
AS $$
    SELECT CASE
        WHEN pg_catalog.btrim(COALESCE(pg_catalog.current_setting('somnisense.fencing_generation', true), ''))
             ~ '^[0-9]{1,18}$'
        THEN pg_catalog.btrim(pg_catalog.current_setting('somnisense.fencing_generation', true))::bigint
        ELSE NULL::bigint
    END;
$$;

CREATE OR REPLACE FUNCTION public.enforce_prediction_run_worker_fencing()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY INVOKER
SET search_path = pg_catalog, public
AS $$
DECLARE
    v_ctx_lease_token UUID;
    v_ctx_gen         BIGINT;
    v_is_recovery     BOOLEAN;
    v_is_admin        BOOLEAN;
    v_is_worker       BOOLEAN;
    v_is_researcher   BOOLEAN;
    v_is_reclaim      BOOLEAN;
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
        v_is_reclaim := (
            OLD.job_status = 'QUEUED'
            AND NEW.job_status = 'QUEUED'
            AND NEW.worker_lease_token IS NOT NULL
            AND NEW.worker_id IS NOT NULL
            AND (
                OLD.worker_lease_token IS NULL
                OR (
                    OLD.lease_expires_at IS NOT NULL
                    AND OLD.lease_expires_at < pg_catalog.clock_timestamp()
                    AND NEW.worker_lease_token IS DISTINCT FROM OLD.worker_lease_token
                )
            )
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
        ELSE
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
           OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
            RAISE EXCEPTION 'Recovery cannot modify lineage, execution, metric, or artifact columns on prediction run %', OLD.run_id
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
        -- Restrict non-worker/non-recovery/non-admin callers (e.g. ROLE_researcher_analyst) from mutating execution, lease, or output columns
        IF NEW.worker_id IS DISTINCT FROM OLD.worker_id
           OR NEW.worker_lease_token IS DISTINCT FROM OLD.worker_lease_token
           OR NEW.claimed_at IS DISTINCT FROM OLD.claimed_at
           OR NEW.lease_expires_at IS DISTINCT FROM OLD.lease_expires_at
           OR NEW.heartbeat_at IS DISTINCT FROM OLD.heartbeat_at
           OR NEW.attempt_count IS DISTINCT FROM OLD.attempt_count
           OR NEW.fencing_generation IS DISTINCT FROM OLD.fencing_generation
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

CREATE TRIGGER trg_prediction_runs_worker_fencing
    BEFORE UPDATE ON public.prediction_runs
    FOR EACH ROW EXECUTE FUNCTION public.enforce_prediction_run_worker_fencing();

CREATE OR REPLACE FUNCTION public.enforce_predicted_event_interval_fencing()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
DECLARE
    v_job_status  TEXT;
    v_lease_token UUID;
    v_expires_at  TIMESTAMPTZ;
    v_gen         BIGINT;
    v_ctx_token   UUID;
    v_ctx_gen     BIGINT;
BEGIN
    SELECT pr.job_status, pr.worker_lease_token, pr.lease_expires_at, pr.fencing_generation
    INTO v_job_status, v_lease_token, v_expires_at, v_gen
    FROM public.prediction_runs pr
    WHERE pr.run_id = NEW.run_id;

    IF v_job_status = 'QUEUED' AND v_lease_token IS NULL THEN
        RAISE EXCEPTION 'Cannot persist predicted events for unclaimed QUEUED prediction run %', NEW.run_id
            USING ERRCODE = '42501';
    END IF;

    IF v_lease_token IS NOT NULL THEN
        IF v_expires_at IS NOT NULL AND v_expires_at < pg_catalog.clock_timestamp() THEN
            RAISE EXCEPTION 'Cannot persist predicted events for expired lease on prediction run %', NEW.run_id
                USING ERRCODE = '42501';
        END IF;

        v_ctx_token := public.current_somnisense_worker_lease_token();
        IF v_ctx_token IS NULL OR v_lease_token IS DISTINCT FROM v_ctx_token THEN
            RAISE EXCEPTION 'Missing or stale worker_lease_token on predicted_event_intervals insert for run %', NEW.run_id
                USING ERRCODE = '42501';
        END IF;

        IF v_gen IS NOT NULL THEN
            v_ctx_gen := public.current_somnisense_fencing_generation();
            IF v_ctx_gen IS NULL OR v_gen IS DISTINCT FROM v_ctx_gen THEN
                RAISE EXCEPTION 'Missing or stale fencing_generation on predicted_event_intervals insert for run %', NEW.run_id
                    USING ERRCODE = '42501';
            END IF;
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_predicted_event_intervals_worker_fencing
    BEFORE INSERT ON public.predicted_event_intervals
    FOR EACH ROW EXECUTE FUNCTION public.enforce_predicted_event_interval_fencing();

-- Additive PERMISSIVE recovery policies allowing expired QUEUED claims to return cleanly to unclaimed QUEUED,
-- and expired mid-inference runs to fail safely with ORPHANED_BY_RESTART or WORKER_LEASE_EXPIRED.
CREATE POLICY prediction_runs_recovery_lease_select
    ON public.prediction_runs AS PERMISSIVE FOR SELECT
    USING (
        public.has_somnisense_role('ROLE_system_recovery')
        AND public.internal_session_in_active_tenant(session_id)
        AND job_status = 'FAILED'
        AND error_code = 'WORKER_LEASE_EXPIRED'
    );

CREATE POLICY prediction_runs_recovery_lease_reconcile
    ON public.prediction_runs AS PERMISSIVE FOR UPDATE
    USING (
        public.has_somnisense_role('ROLE_system_recovery')
        AND public.internal_session_in_active_tenant(session_id)
        AND lease_expires_at IS NOT NULL
        AND lease_expires_at < pg_catalog.clock_timestamp()
        AND job_status IN (
            'QUEUED',
            'LOADING_CHECKPOINTS',
            'EXTRACTING_FEATURES',
            'INFERRING',
            'CALIBRATING',
            'POSTPROCESSING'
        )
    )
    WITH CHECK (
        public.has_somnisense_role('ROLE_system_recovery')
        AND public.internal_session_in_active_tenant(session_id)
        AND (
            (
                job_status = 'QUEUED'
                AND worker_id IS NULL
                AND worker_lease_token IS NULL
                AND claimed_at IS NULL
                AND lease_expires_at IS NULL
                AND heartbeat_at IS NULL
            )
            OR (
                job_status = 'FAILED'
                AND error_code IN ('ORPHANED_BY_RESTART', 'WORKER_LEASE_EXPIRED')
            )
        )
    );

-- =============================================================================
-- 4. Singleton GPU Resource Lease (inference_resource_leases)
-- =============================================================================

CREATE TABLE public.inference_resource_leases (
    resource_key       TEXT PRIMARY KEY CHECK (resource_key IN ('primary_cuda_gpu')),
    owner_id           TEXT,
    lease_token        UUID,
    fencing_generation BIGINT NOT NULL DEFAULT 0 CHECK (fencing_generation >= 0),
    acquired_at        TIMESTAMPTZ,
    heartbeat_at       TIMESTAMPTZ,
    expires_at         TIMESTAMPTZ,
    CONSTRAINT chk_inference_resource_lease_state CHECK (
        (
            owner_id IS NULL
            AND lease_token IS NULL
            AND acquired_at IS NULL
            AND heartbeat_at IS NULL
            AND expires_at IS NULL
        )
        OR (
            owner_id IS NOT NULL
            AND pg_catalog.length(pg_catalog.btrim(owner_id)) > 0
            AND lease_token IS NOT NULL
            AND acquired_at IS NOT NULL
            AND heartbeat_at IS NOT NULL
            AND expires_at IS NOT NULL
            AND expires_at >= acquired_at
            AND heartbeat_at >= acquired_at
        )
    )
);

INSERT INTO public.inference_resource_leases (resource_key, fencing_generation)
VALUES ('primary_cuda_gpu', 0)
ON CONFLICT (resource_key) DO NOTHING;

CREATE OR REPLACE FUNCTION public.current_somnisense_gpu_lease_token()
RETURNS UUID
LANGUAGE sql
STABLE
SECURITY INVOKER
SET search_path = pg_catalog, public
AS $$
    SELECT CASE
        WHEN pg_catalog.btrim(COALESCE(pg_catalog.current_setting('somnisense.gpu_lease_token', true), ''))
             ~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
        THEN pg_catalog.btrim(pg_catalog.current_setting('somnisense.gpu_lease_token', true))::uuid
        ELSE NULL::uuid
    END;
$$;

CREATE OR REPLACE FUNCTION public.enforce_inference_lease_monotonicity()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY INVOKER
SET search_path = pg_catalog, public
AS $$
DECLARE
    v_ctx_gpu_token UUID;
    v_is_worker     BOOLEAN;
    v_is_recovery   BOOLEAN;
BEGIN
    v_ctx_gpu_token := public.current_somnisense_gpu_lease_token();
    v_is_worker := public.has_somnisense_role('ROLE_system_worker');
    v_is_recovery := public.has_somnisense_role('ROLE_system_recovery');

    IF v_is_worker AND v_is_recovery THEN
        RAISE EXCEPTION 'Combined ROLE_system_worker and ROLE_system_recovery is forbidden on inference_resource_leases'
            USING ERRCODE = '42501';
    END IF;

    IF NEW.resource_key IS DISTINCT FROM OLD.resource_key THEN
        RAISE EXCEPTION 'Cannot change inference resource_key'
            USING ERRCODE = '42501';
    END IF;

    IF NEW.fencing_generation < OLD.fencing_generation THEN
        RAISE EXCEPTION 'fencing_generation cannot decrease (% -> %)', OLD.fencing_generation, NEW.fencing_generation
            USING ERRCODE = '42501';
    END IF;

    IF NEW.lease_token IS NOT NULL AND NEW.lease_token IS DISTINCT FROM OLD.lease_token THEN
        IF OLD.lease_token IS NOT NULL
           AND OLD.expires_at IS NOT NULL
           AND OLD.expires_at >= pg_catalog.clock_timestamp() THEN
            RAISE EXCEPTION 'Active GPU lease for % held until %; preemption forbidden', OLD.owner_id, OLD.expires_at
                USING ERRCODE = '42501';
        END IF;

        IF NEW.fencing_generation <> OLD.fencing_generation + 1 THEN
            RAISE EXCEPTION 'New GPU lease acquisition must increment fencing_generation strictly by +1'
                USING ERRCODE = '42501';
        END IF;
    ELSIF NEW.lease_token IS NOT NULL AND NEW.lease_token = OLD.lease_token THEN
        -- Heartbeat / renewal by current holder only (unconditional expiry & fail-closed token verification)
        IF OLD.expires_at IS NOT NULL AND OLD.expires_at < pg_catalog.clock_timestamp() THEN
            RAISE EXCEPTION 'Cannot renew expired GPU lease without re-acquiring'
                USING ERRCODE = '42501';
        END IF;
        IF NEW.owner_id IS DISTINCT FROM OLD.owner_id
           OR NEW.fencing_generation IS DISTINCT FROM OLD.fencing_generation
           OR NEW.acquired_at IS DISTINCT FROM OLD.acquired_at THEN
            RAISE EXCEPTION 'Cannot mutate owner, generation, or acquired_at on GPU lease renewal'
                USING ERRCODE = '42501';
        END IF;
        IF v_ctx_gpu_token IS NULL OR OLD.lease_token IS DISTINCT FROM v_ctx_gpu_token THEN
            RAISE EXCEPTION 'Missing or stale gpu_lease_token on GPU lease renewal'
                USING ERRCODE = '42501';
        END IF;
    ELSIF NEW.lease_token IS NULL AND OLD.lease_token IS NOT NULL THEN
        IF v_is_recovery AND NOT v_is_worker THEN
            -- Recovery may clean up strictly EXPIRED GPU leases only, preserving monotonic fencing_generation
            IF OLD.expires_at IS NULL OR OLD.expires_at >= pg_catalog.clock_timestamp() THEN
                RAISE EXCEPTION 'Recovery cannot release an active unexpired GPU lease'
                    USING ERRCODE = '42501';
            END IF;
            IF NEW.fencing_generation <> OLD.fencing_generation THEN
                RAISE EXCEPTION 'Recovery GPU cleanup must preserve fencing_generation'
                    USING ERRCODE = '42501';
            END IF;
        ELSE
            IF OLD.expires_at IS NOT NULL AND OLD.expires_at < pg_catalog.clock_timestamp() THEN
                RAISE EXCEPTION 'Expired GPU lease must be cleaned up by recovery or re-acquired with bumped generation'
                    USING ERRCODE = '42501';
            END IF;
            IF v_ctx_gpu_token IS NULL OR OLD.lease_token IS DISTINCT FROM v_ctx_gpu_token THEN
                RAISE EXCEPTION 'Missing or stale gpu_lease_token on GPU lease release'
                    USING ERRCODE = '42501';
            END IF;
            IF NEW.fencing_generation <> OLD.fencing_generation THEN
                RAISE EXCEPTION 'GPU lease release must preserve fencing_generation'
                    USING ERRCODE = '42501';
            END IF;
        END IF;
    ELSIF NEW.lease_token IS NULL AND OLD.lease_token IS NULL THEN
        IF NEW.fencing_generation IS DISTINCT FROM OLD.fencing_generation THEN
            RAISE EXCEPTION 'Cannot mutate fencing_generation while GPU lease is unheld'
                USING ERRCODE = '42501';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_inference_resource_leases_monotonicity
    BEFORE UPDATE ON public.inference_resource_leases
    FOR EACH ROW EXECUTE FUNCTION public.enforce_inference_lease_monotonicity();

ALTER TABLE public.inference_resource_leases ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.inference_resource_leases FORCE ROW LEVEL SECURITY;

CREATE POLICY inference_resource_leases_select
    ON public.inference_resource_leases AS PERMISSIVE FOR SELECT
    USING (
        public.has_somnisense_role('ROLE_system_worker')
        OR public.has_somnisense_role('ROLE_system_recovery')
        OR public.has_somnisense_role('ROLE_system_admin')
    );

CREATE POLICY inference_resource_leases_update
    ON public.inference_resource_leases AS PERMISSIVE FOR UPDATE
    USING (
        public.has_somnisense_role('ROLE_system_worker')
        OR public.has_somnisense_role('ROLE_system_recovery')
    )
    WITH CHECK (
        public.has_somnisense_role('ROLE_system_worker')
        OR public.has_somnisense_role('ROLE_system_recovery')
    );

-- =============================================================================
-- 5. Least-Privilege Function & Table Grants
-- =============================================================================

REVOKE ALL ON FUNCTION public.enforce_patient_user_link_non_synthetic() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.reject_patient_consent_mutation() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.enforce_patient_consent_event_invariants() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.current_somnisense_worker_lease_token() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.current_somnisense_fencing_generation() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.enforce_prediction_run_worker_fencing() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.enforce_predicted_event_interval_fencing() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.current_somnisense_gpu_lease_token() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.enforce_inference_lease_monotonicity() FROM PUBLIC;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'somnisense_app') THEN
        REVOKE ALL ON public.patient_consent_events FROM somnisense_app;
        GRANT SELECT, INSERT ON public.patient_consent_events TO somnisense_app;

        REVOKE ALL ON public.inference_resource_leases FROM somnisense_app;
        GRANT SELECT, UPDATE ON public.inference_resource_leases TO somnisense_app;

        GRANT EXECUTE ON FUNCTION public.current_somnisense_worker_lease_token() TO somnisense_app;
        GRANT EXECUTE ON FUNCTION public.current_somnisense_fencing_generation() TO somnisense_app;
        GRANT EXECUTE ON FUNCTION public.current_somnisense_gpu_lease_token() TO somnisense_app;
    END IF;
END
$$;
