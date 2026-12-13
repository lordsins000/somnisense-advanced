-- M3-C-I2 Additive Flyway Migration: Transaction-Scoped GUC Helpers, Hardened Mapping Predicates,
-- Trusted Continuity/Worker Triggers, Privilege Revocations, and ENABLE/FORCE RLS Across All 21 Tables.
-- Preserves V1-V11 untouched, V1/V7/V9 immutability, D1-D3, LP-1-LP-3, FDR-1-FDR-3, and acyclic L0-L4 DAG.

-- =============================================================================
-- 1. Transaction-Context GUC Helper Functions (STABLE SECURITY INVOKER)
-- =============================================================================

CREATE OR REPLACE FUNCTION public.current_somnisense_tenant_id()
RETURNS UUID
LANGUAGE sql
STABLE
SECURITY INVOKER
SET search_path = pg_catalog, public
AS $$
    SELECT CASE
        WHEN pg_catalog.btrim(COALESCE(pg_catalog.current_setting('somnisense.tenant_id', true), ''))
             ~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
        THEN pg_catalog.btrim(pg_catalog.current_setting('somnisense.tenant_id', true))::uuid
        ELSE NULL::uuid
    END;
$$;

CREATE OR REPLACE FUNCTION public.current_somnisense_user_id()
RETURNS UUID
LANGUAGE sql
STABLE
SECURITY INVOKER
SET search_path = pg_catalog, public
AS $$
    SELECT CASE
        WHEN pg_catalog.btrim(COALESCE(pg_catalog.current_setting('somnisense.user_id', true), ''))
             ~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
        THEN pg_catalog.btrim(pg_catalog.current_setting('somnisense.user_id', true))::uuid
        ELSE NULL::uuid
    END;
$$;

CREATE OR REPLACE FUNCTION public.current_somnisense_actor_subject()
RETURNS TEXT
LANGUAGE sql
STABLE
SECURITY INVOKER
SET search_path = pg_catalog, public
AS $$
    SELECT NULLIF(pg_catalog.btrim(pg_catalog.current_setting('somnisense.actor_subject', true)), '');
$$;

CREATE OR REPLACE FUNCTION public.current_somnisense_auth_issuer()
RETURNS TEXT
LANGUAGE sql
STABLE
SECURITY INVOKER
SET search_path = pg_catalog, public
AS $$
    SELECT NULLIF(pg_catalog.btrim(pg_catalog.current_setting('somnisense.auth_issuer', true)), '');
$$;

CREATE OR REPLACE FUNCTION public.current_somnisense_auth_subject()
RETURNS TEXT
LANGUAGE sql
STABLE
SECURITY INVOKER
SET search_path = pg_catalog, public
AS $$
    SELECT NULLIF(pg_catalog.btrim(pg_catalog.current_setting('somnisense.auth_subject', true)), '');
$$;

CREATE OR REPLACE FUNCTION public.has_somnisense_role(target_role TEXT)
RETURNS BOOLEAN
LANGUAGE sql
STABLE
SECURITY INVOKER
SET search_path = pg_catalog, public
AS $$
    SELECT COALESCE(
        NULLIF(pg_catalog.btrim(target_role), '') IS NOT NULL
        AND EXISTS (
            SELECT 1
            FROM pg_catalog.unnest(
                pg_catalog.string_to_array(
                    COALESCE(pg_catalog.current_setting('somnisense.actor_roles', true), ''),
                    ','
                )
            ) AS r
            WHERE pg_catalog.btrim(r) = pg_catalog.btrim(target_role)
        ),
        false
    );
$$;

-- =============================================================================
-- 2. Hardened Boolean-Only Mapping Predicates (STABLE SECURITY DEFINER)
-- =============================================================================

CREATE OR REPLACE FUNCTION public.internal_session_in_active_tenant(p_session_id UUID)
RETURNS BOOLEAN
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
    SELECT COALESCE(
        p_session_id IS NOT NULL
        AND public.current_somnisense_tenant_id() IS NOT NULL
        AND EXISTS (
            SELECT 1
            FROM public.session_tenant_map stm
            WHERE stm.session_id = p_session_id
              AND stm.tenant_id = public.current_somnisense_tenant_id()
        ),
        false
    );
$$;

CREATE OR REPLACE FUNCTION public.internal_patient_in_active_tenant(p_patient_id UUID)
RETURNS BOOLEAN
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
    SELECT COALESCE(
        p_patient_id IS NOT NULL
        AND public.current_somnisense_tenant_id() IS NOT NULL
        AND EXISTS (
            SELECT 1
            FROM public.tenant_patient_links tpl
            WHERE tpl.patient_id = p_patient_id
              AND tpl.tenant_id = public.current_somnisense_tenant_id()
        ),
        false
    );
$$;

-- =============================================================================
-- 3. Clinical Session Readability Helper (STABLE SECURITY INVOKER, L2 Edge)
-- =============================================================================

CREATE OR REPLACE FUNCTION public.clinical_session_readable(p_session_id UUID)
RETURNS BOOLEAN
LANGUAGE sql
STABLE
SECURITY INVOKER
SET search_path = pg_catalog, public
AS $$
    SELECT COALESCE(
        p_session_id IS NOT NULL
        AND (
            public.has_somnisense_role('ROLE_researcher_analyst')
            OR public.has_somnisense_role('ROLE_clinician_reviewer')
            OR public.has_somnisense_role('ROLE_system_admin')
            OR public.has_somnisense_role('ROLE_system_worker')
        )
        AND EXISTS (
            SELECT 1
            FROM public.recording_sessions rs
            WHERE rs.session_id = p_session_id
        ),
        false
    );
$$;

-- =============================================================================
-- 4. Trusted New-Record Continuity Triggers (FDR-1) & Worker Column Guard (FDR-2)
-- =============================================================================

CREATE OR REPLACE FUNCTION public.sync_patient_tenant_link_after_insert()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
BEGIN
    IF NEW.tenant_id IS NOT NULL THEN
        INSERT INTO public.tenant_patient_links (tenant_id, patient_id)
        VALUES (NEW.tenant_id, NEW.patient_id)
        ON CONFLICT (patient_id) DO NOTHING;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_patients_sync_tenant_link
    AFTER INSERT ON public.patients
    FOR EACH ROW EXECUTE FUNCTION public.sync_patient_tenant_link_after_insert();

CREATE OR REPLACE FUNCTION public.sync_recording_session_tenant_map_after_insert()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
BEGIN
    IF NEW.tenant_id IS NOT NULL THEN
        INSERT INTO public.session_tenant_map (session_id, tenant_id)
        VALUES (NEW.session_id, NEW.tenant_id)
        ON CONFLICT (session_id) DO NOTHING;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_recording_sessions_sync_tenant_map
    AFTER INSERT ON public.recording_sessions
    FOR EACH ROW EXECUTE FUNCTION public.sync_recording_session_tenant_map_after_insert();

CREATE OR REPLACE FUNCTION public.enforce_recording_session_role_column_guards()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY INVOKER
SET search_path = pg_catalog, public
AS $$
BEGIN
    IF public.has_somnisense_role('ROLE_system_worker')
       AND NOT public.has_somnisense_role('ROLE_system_admin') THEN
        IF NEW.session_id IS DISTINCT FROM OLD.session_id
           OR NEW.patient_id IS DISTINCT FROM OLD.patient_id
           OR NEW.owner_subject IS DISTINCT FROM OLD.owner_subject
           OR NEW.sync_contract IS DISTINCT FROM OLD.sync_contract
           OR NEW.sync_slope IS DISTINCT FROM OLD.sync_slope
           OR NEW.sync_intercept_s IS DISTINCT FROM OLD.sync_intercept_s
           OR NEW.duration_seconds IS DISTINCT FROM OLD.duration_seconds
           OR NEW.ingested_at IS DISTINCT FROM OLD.ingested_at
           OR NEW.finalized_at IS DISTINCT FROM OLD.finalized_at
           OR NEW.purge_due_at IS DISTINCT FROM OLD.purge_due_at
           OR NEW.purged_at IS DISTINCT FROM OLD.purged_at
           OR NEW.tenant_id IS DISTINCT FROM OLD.tenant_id THEN
            RAISE EXCEPTION 'ROLE_system_worker is restricted to lifecycle_status updates on recording_sessions %', OLD.session_id
                USING ERRCODE = '42501';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_recording_sessions_worker_column_guards
    BEFORE UPDATE ON public.recording_sessions
    FOR EACH ROW EXECUTE FUNCTION public.enforce_recording_session_role_column_guards();

-- Backfill mapping rows for any direct-tenant rows created between V10 and V12 before FORCE RLS
INSERT INTO public.tenant_patient_links (tenant_id, patient_id)
SELECT p.tenant_id, p.patient_id
FROM public.patients p
WHERE p.tenant_id IS NOT NULL
ON CONFLICT (patient_id) DO NOTHING;

INSERT INTO public.session_tenant_map (session_id, tenant_id)
SELECT rs.session_id, rs.tenant_id
FROM public.recording_sessions rs
WHERE rs.tenant_id IS NOT NULL
ON CONFLICT (session_id) DO NOTHING;

-- =============================================================================
-- 5. Function Privileges & Mapping-Table INSERT Revocations
-- =============================================================================

REVOKE ALL ON FUNCTION public.current_somnisense_tenant_id() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.current_somnisense_user_id() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.current_somnisense_actor_subject() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.current_somnisense_auth_issuer() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.current_somnisense_auth_subject() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.has_somnisense_role(TEXT) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.internal_session_in_active_tenant(UUID) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.internal_patient_in_active_tenant(UUID) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.clinical_session_readable(UUID) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.sync_patient_tenant_link_after_insert() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.sync_recording_session_tenant_map_after_insert() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.enforce_recording_session_role_column_guards() FROM PUBLIC;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'somnisense_app') THEN
        GRANT EXECUTE ON FUNCTION public.current_somnisense_tenant_id() TO somnisense_app;
        GRANT EXECUTE ON FUNCTION public.current_somnisense_user_id() TO somnisense_app;
        GRANT EXECUTE ON FUNCTION public.current_somnisense_actor_subject() TO somnisense_app;
        GRANT EXECUTE ON FUNCTION public.current_somnisense_auth_issuer() TO somnisense_app;
        GRANT EXECUTE ON FUNCTION public.current_somnisense_auth_subject() TO somnisense_app;
        GRANT EXECUTE ON FUNCTION public.has_somnisense_role(TEXT) TO somnisense_app;
        GRANT EXECUTE ON FUNCTION public.internal_session_in_active_tenant(UUID) TO somnisense_app;
        GRANT EXECUTE ON FUNCTION public.internal_patient_in_active_tenant(UUID) TO somnisense_app;
        GRANT EXECUTE ON FUNCTION public.clinical_session_readable(UUID) TO somnisense_app;

        -- Finding 1: Revoke direct runtime INSERT on legacy mapping tables
        REVOKE INSERT ON public.session_tenant_map, public.tenant_patient_links FROM somnisense_app;
    END IF;
END
$$;

-- =============================================================================
-- 6. Enable & Force Row-Level Security Across All 21 Application Tables
-- =============================================================================

ALTER TABLE public.session_tenant_map ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.session_tenant_map FORCE ROW LEVEL SECURITY;

ALTER TABLE public.tenant_patient_links ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.tenant_patient_links FORCE ROW LEVEL SECURITY;

ALTER TABLE public.tenant_memberships ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.tenant_memberships FORCE ROW LEVEL SECURITY;

ALTER TABLE public.tenants ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.tenants FORCE ROW LEVEL SECURITY;

ALTER TABLE public.recording_sessions ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.recording_sessions FORCE ROW LEVEL SECURITY;

ALTER TABLE public.patients ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.patients FORCE ROW LEVEL SECURITY;

ALTER TABLE public.session_reviewer_assignments ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.session_reviewer_assignments FORCE ROW LEVEL SECURITY;

ALTER TABLE public.session_owner_user_map ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.session_owner_user_map FORCE ROW LEVEL SECURITY;

ALTER TABLE public.patient_user_links ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.patient_user_links FORCE ROW LEVEL SECURITY;

ALTER TABLE public.stream_assets ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.stream_assets FORCE ROW LEVEL SECURITY;

ALTER TABLE public.signal_quality_assessments ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.signal_quality_assessments FORCE ROW LEVEL SECURITY;

ALTER TABLE public.prediction_runs ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.prediction_runs FORCE ROW LEVEL SECURITY;

ALTER TABLE public.predicted_event_intervals ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.predicted_event_intervals FORCE ROW LEVEL SECURITY;

ALTER TABLE public.model_versions ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.model_versions FORCE ROW LEVEL SECURITY;

ALTER TABLE public.users ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.users FORCE ROW LEVEL SECURITY;

ALTER TABLE public.platform_roles ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.platform_roles FORCE ROW LEVEL SECURITY;

ALTER TABLE public.audit_logs ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.audit_logs FORCE ROW LEVEL SECURITY;

ALTER TABLE public.spring_session ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.spring_session FORCE ROW LEVEL SECURITY;

ALTER TABLE public.spring_session_attributes ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.spring_session_attributes FORCE ROW LEVEL SECURITY;

ALTER TABLE public.oauth2_authorized_client ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.oauth2_authorized_client FORCE ROW LEVEL SECURITY;

ALTER TABLE public.oidc_provider_sessions ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.oidc_provider_sessions FORCE ROW LEVEL SECURITY;

-- =============================================================================
-- 7. Level 0 Policies (Pure GUCs — Zero Upward Table Dependencies)
-- =============================================================================

-- 7.1 session_tenant_map
CREATE POLICY session_tenant_map_select
    ON public.session_tenant_map AS PERMISSIVE FOR SELECT
    USING (
        current_user = 'somnisense_migrator'
        OR (
            tenant_id = public.current_somnisense_tenant_id()
            AND (
                public.has_somnisense_role('ROLE_researcher_analyst')
                OR public.has_somnisense_role('ROLE_system_admin')
            )
        )
    );

CREATE POLICY session_tenant_map_insert_trigger_only
    ON public.session_tenant_map AS PERMISSIVE FOR INSERT
    WITH CHECK (current_user = 'somnisense_migrator');

-- 7.2 tenant_patient_links
CREATE POLICY tenant_patient_links_select
    ON public.tenant_patient_links AS PERMISSIVE FOR SELECT
    USING (
        current_user = 'somnisense_migrator'
        OR (
            tenant_id = public.current_somnisense_tenant_id()
            AND (
                public.has_somnisense_role('ROLE_researcher_analyst')
                OR public.has_somnisense_role('ROLE_system_admin')
            )
        )
    );

CREATE POLICY tenant_patient_links_insert_trigger_only
    ON public.tenant_patient_links AS PERMISSIVE FOR INSERT
    WITH CHECK (current_user = 'somnisense_migrator');

-- 7.3 model_versions
CREATE POLICY model_versions_select
    ON public.model_versions AS PERMISSIVE FOR SELECT
    USING (
        public.has_somnisense_role('ROLE_researcher_analyst')
        OR public.has_somnisense_role('ROLE_clinician_reviewer')
        OR public.has_somnisense_role('ROLE_ml_operator')
        OR public.has_somnisense_role('ROLE_system_admin')
    );

-- 7.4 users (Non-recursive; zero UPDATE for ROLE_auth_resolver)
CREATE POLICY users_select
    ON public.users AS PERMISSIVE FOR SELECT
    USING (
        public.has_somnisense_role('ROLE_system_admin')
        OR user_id = public.current_somnisense_user_id()
        OR (
            (
                public.has_somnisense_role('ROLE_auth_resolver')
                OR public.has_somnisense_role('ROLE_local_dev_provisioner')
            )
            AND oidc_issuer = public.current_somnisense_auth_issuer()
            AND oidc_subject = public.current_somnisense_auth_subject()
        )
    );

CREATE POLICY users_insert
    ON public.users AS PERMISSIVE FOR INSERT
    WITH CHECK (
        (
            public.has_somnisense_role('ROLE_auth_resolver')
            AND oidc_issuer = public.current_somnisense_auth_issuer()
            AND oidc_subject = public.current_somnisense_auth_subject()
            AND account_status = 'PENDING_ACTIVATION'
            AND activated_at IS NULL
            AND suspended_at IS NULL
        )
        OR (
            public.has_somnisense_role('ROLE_local_dev_provisioner')
            AND oidc_issuer = 'somnisense-local-dev'
            AND oidc_subject = public.current_somnisense_auth_subject()
        )
        OR public.has_somnisense_role('ROLE_system_admin')
    );

CREATE POLICY users_update
    ON public.users AS PERMISSIVE FOR UPDATE
    USING (public.has_somnisense_role('ROLE_system_admin'))
    WITH CHECK (public.has_somnisense_role('ROLE_system_admin'));

-- 7.5 audit_logs
CREATE POLICY audit_logs_select
    ON public.audit_logs AS PERMISSIVE FOR SELECT
    USING (public.has_somnisense_role('ROLE_system_admin'));

CREATE POLICY audit_logs_insert
    ON public.audit_logs AS PERMISSIVE FOR INSERT
    WITH CHECK (
        public.current_somnisense_actor_subject() IS NOT NULL
        AND (
            public.has_somnisense_role('ROLE_gateway_anonymous')
            OR public.has_somnisense_role('ROLE_auth_resolver')
            OR public.has_somnisense_role('ROLE_local_dev_provisioner')
            OR public.has_somnisense_role('ROLE_system_worker')
            OR public.has_somnisense_role('ROLE_system_recovery')
            OR public.has_somnisense_role('ROLE_bff_session_store')
            OR public.has_somnisense_role('ROLE_system_admin')
            OR public.has_somnisense_role('ROLE_researcher_analyst')
            OR public.has_somnisense_role('ROLE_clinician_reviewer')
            OR public.has_somnisense_role('ROLE_ml_operator')
            OR public.has_somnisense_role('ROLE_patient')
        )
    );

-- 7.6 BFF Infrastructure Tables (D1 Option A — ROLE_bff_session_store ONLY; zero system_admin)
CREATE POLICY spring_session_select
    ON public.spring_session AS PERMISSIVE FOR SELECT
    USING (public.has_somnisense_role('ROLE_bff_session_store'));
CREATE POLICY spring_session_insert
    ON public.spring_session AS PERMISSIVE FOR INSERT
    WITH CHECK (public.has_somnisense_role('ROLE_bff_session_store'));
CREATE POLICY spring_session_update
    ON public.spring_session AS PERMISSIVE FOR UPDATE
    USING (public.has_somnisense_role('ROLE_bff_session_store'))
    WITH CHECK (public.has_somnisense_role('ROLE_bff_session_store'));
CREATE POLICY spring_session_delete
    ON public.spring_session AS PERMISSIVE FOR DELETE
    USING (public.has_somnisense_role('ROLE_bff_session_store'));

CREATE POLICY spring_session_attributes_select
    ON public.spring_session_attributes AS PERMISSIVE FOR SELECT
    USING (public.has_somnisense_role('ROLE_bff_session_store'));
CREATE POLICY spring_session_attributes_insert
    ON public.spring_session_attributes AS PERMISSIVE FOR INSERT
    WITH CHECK (public.has_somnisense_role('ROLE_bff_session_store'));
CREATE POLICY spring_session_attributes_update
    ON public.spring_session_attributes AS PERMISSIVE FOR UPDATE
    USING (public.has_somnisense_role('ROLE_bff_session_store'))
    WITH CHECK (public.has_somnisense_role('ROLE_bff_session_store'));
CREATE POLICY spring_session_attributes_delete
    ON public.spring_session_attributes AS PERMISSIVE FOR DELETE
    USING (public.has_somnisense_role('ROLE_bff_session_store'));

CREATE POLICY oauth2_authorized_client_select
    ON public.oauth2_authorized_client AS PERMISSIVE FOR SELECT
    USING (public.has_somnisense_role('ROLE_bff_session_store'));
CREATE POLICY oauth2_authorized_client_insert
    ON public.oauth2_authorized_client AS PERMISSIVE FOR INSERT
    WITH CHECK (public.has_somnisense_role('ROLE_bff_session_store'));
CREATE POLICY oauth2_authorized_client_update
    ON public.oauth2_authorized_client AS PERMISSIVE FOR UPDATE
    USING (public.has_somnisense_role('ROLE_bff_session_store'))
    WITH CHECK (public.has_somnisense_role('ROLE_bff_session_store'));
CREATE POLICY oauth2_authorized_client_delete
    ON public.oauth2_authorized_client AS PERMISSIVE FOR DELETE
    USING (public.has_somnisense_role('ROLE_bff_session_store'));

CREATE POLICY oidc_provider_sessions_select
    ON public.oidc_provider_sessions AS PERMISSIVE FOR SELECT
    USING (public.has_somnisense_role('ROLE_bff_session_store'));
CREATE POLICY oidc_provider_sessions_insert
    ON public.oidc_provider_sessions AS PERMISSIVE FOR INSERT
    WITH CHECK (public.has_somnisense_role('ROLE_bff_session_store'));
CREATE POLICY oidc_provider_sessions_update
    ON public.oidc_provider_sessions AS PERMISSIVE FOR UPDATE
    USING (public.has_somnisense_role('ROLE_bff_session_store'))
    WITH CHECK (public.has_somnisense_role('ROLE_bff_session_store'));
CREATE POLICY oidc_provider_sessions_delete
    ON public.oidc_provider_sessions AS PERMISSIVE FOR DELETE
    USING (public.has_somnisense_role('ROLE_bff_session_store'));

-- =============================================================================
-- 8. Level 1 Policies (Query Level 0 Only)
-- =============================================================================

-- 8.1 platform_roles
CREATE POLICY platform_roles_select
    ON public.platform_roles AS PERMISSIVE FOR SELECT
    USING (
        public.has_somnisense_role('ROLE_system_admin')
        OR user_id = public.current_somnisense_user_id()
        OR (
            public.has_somnisense_role('ROLE_auth_resolver')
            AND EXISTS (
                SELECT 1 FROM public.users u
                WHERE u.user_id = platform_roles.user_id
                  AND u.oidc_issuer = public.current_somnisense_auth_issuer()
                  AND u.oidc_subject = public.current_somnisense_auth_subject()
            )
        )
    );

CREATE POLICY platform_roles_insert
    ON public.platform_roles AS PERMISSIVE FOR INSERT
    WITH CHECK (
        public.has_somnisense_role('ROLE_system_admin')
        OR public.has_somnisense_role('ROLE_local_dev_provisioner')
    );

CREATE POLICY platform_roles_update
    ON public.platform_roles AS PERMISSIVE FOR UPDATE
    USING (public.has_somnisense_role('ROLE_system_admin'))
    WITH CHECK (public.has_somnisense_role('ROLE_system_admin'));

CREATE POLICY platform_roles_delete
    ON public.platform_roles AS PERMISSIVE FOR DELETE
    USING (public.has_somnisense_role('ROLE_system_admin'));

-- 8.2 tenant_memberships
CREATE POLICY tenant_memberships_select
    ON public.tenant_memberships AS PERMISSIVE FOR SELECT
    USING (
        public.has_somnisense_role('ROLE_system_admin')
        OR user_id = public.current_somnisense_user_id()
        OR (
            public.has_somnisense_role('ROLE_auth_resolver')
            AND EXISTS (
                SELECT 1 FROM public.users u
                WHERE u.user_id = tenant_memberships.user_id
                  AND u.oidc_issuer = public.current_somnisense_auth_issuer()
                  AND u.oidc_subject = public.current_somnisense_auth_subject()
            )
        )
        OR (
            public.has_somnisense_role('ROLE_local_dev_provisioner')
            AND tenant_id = public.current_somnisense_tenant_id()
        )
    );

CREATE POLICY tenant_memberships_insert
    ON public.tenant_memberships AS PERMISSIVE FOR INSERT
    WITH CHECK (
        public.has_somnisense_role('ROLE_system_admin')
        OR (
            public.has_somnisense_role('ROLE_local_dev_provisioner')
            AND tenant_id = public.current_somnisense_tenant_id()
        )
    );

CREATE POLICY tenant_memberships_update
    ON public.tenant_memberships AS PERMISSIVE FOR UPDATE
    USING (public.has_somnisense_role('ROLE_system_admin'))
    WITH CHECK (public.has_somnisense_role('ROLE_system_admin'));

CREATE POLICY tenant_memberships_delete
    ON public.tenant_memberships AS PERMISSIVE FOR DELETE
    USING (public.has_somnisense_role('ROLE_system_admin'));

-- 8.3 session_reviewer_assignments (Uses L0 internal predicate — never queries recording_sessions)
CREATE POLICY session_reviewer_assignments_select
    ON public.session_reviewer_assignments AS PERMISSIVE FOR SELECT
    USING (
        public.internal_session_in_active_tenant(session_id)
        AND (
            public.has_somnisense_role('ROLE_researcher_analyst')
            OR public.has_somnisense_role('ROLE_system_admin')
            OR (
                public.has_somnisense_role('ROLE_clinician_reviewer')
                AND reviewer_subject = public.current_somnisense_actor_subject()
            )
        )
    );

CREATE POLICY session_reviewer_assignments_insert
    ON public.session_reviewer_assignments AS PERMISSIVE FOR INSERT
    WITH CHECK (
        public.internal_session_in_active_tenant(session_id)
        AND (
            public.has_somnisense_role('ROLE_researcher_analyst')
            OR public.has_somnisense_role('ROLE_system_admin')
        )
    );

CREATE POLICY session_reviewer_assignments_update
    ON public.session_reviewer_assignments AS PERMISSIVE FOR UPDATE
    USING (
        public.internal_session_in_active_tenant(session_id)
        AND (
            public.has_somnisense_role('ROLE_researcher_analyst')
            OR public.has_somnisense_role('ROLE_system_admin')
        )
    )
    WITH CHECK (
        public.internal_session_in_active_tenant(session_id)
        AND (
            public.has_somnisense_role('ROLE_researcher_analyst')
            OR public.has_somnisense_role('ROLE_system_admin')
        )
    );

CREATE POLICY session_reviewer_assignments_delete
    ON public.session_reviewer_assignments AS PERMISSIVE FOR DELETE
    USING (
        public.internal_session_in_active_tenant(session_id)
        AND (
            public.has_somnisense_role('ROLE_researcher_analyst')
            OR public.has_somnisense_role('ROLE_system_admin')
        )
    );

-- 8.4 session_owner_user_map (Excludes ROLE_clinician_reviewer)
CREATE POLICY session_owner_user_map_select
    ON public.session_owner_user_map AS PERMISSIVE FOR SELECT
    USING (
        public.internal_session_in_active_tenant(session_id)
        AND (
            public.has_somnisense_role('ROLE_researcher_analyst')
            OR public.has_somnisense_role('ROLE_system_admin')
        )
    );

CREATE POLICY session_owner_user_map_insert
    ON public.session_owner_user_map AS PERMISSIVE FOR INSERT
    WITH CHECK (
        public.internal_session_in_active_tenant(session_id)
        AND (
            public.has_somnisense_role('ROLE_researcher_analyst')
            OR public.has_somnisense_role('ROLE_system_admin')
        )
    );

-- 8.5 patient_user_links
CREATE POLICY patient_user_links_select
    ON public.patient_user_links AS PERMISSIVE FOR SELECT
    USING (
        (
            public.has_somnisense_role('ROLE_patient')
            AND user_id = public.current_somnisense_user_id()
            AND link_status = 'ACTIVE'
            AND public.internal_patient_in_active_tenant(patient_id)
        )
        OR (
            public.internal_patient_in_active_tenant(patient_id)
            AND (
                public.has_somnisense_role('ROLE_system_admin')
                OR public.has_somnisense_role('ROLE_researcher_analyst')
            )
        )
    );

CREATE POLICY patient_user_links_insert
    ON public.patient_user_links AS PERMISSIVE FOR INSERT
    WITH CHECK (
        public.has_somnisense_role('ROLE_system_admin')
        AND public.internal_patient_in_active_tenant(patient_id)
    );

CREATE POLICY patient_user_links_update
    ON public.patient_user_links AS PERMISSIVE FOR UPDATE
    USING (
        public.has_somnisense_role('ROLE_system_admin')
        AND public.internal_patient_in_active_tenant(patient_id)
    )
    WITH CHECK (
        public.has_somnisense_role('ROLE_system_admin')
        AND public.internal_patient_in_active_tenant(patient_id)
    );

-- =============================================================================
-- 9. Level 2 Policies (Query Level 0 & Level 1 Only)
-- =============================================================================

-- 9.1 tenants
CREATE POLICY tenants_select
    ON public.tenants AS PERMISSIVE FOR SELECT
    USING (
        public.has_somnisense_role('ROLE_system_admin')
        OR tenant_id = public.current_somnisense_tenant_id()
        OR (
            public.has_somnisense_role('ROLE_system_recovery')
            AND tenant_status = 'ACTIVE'
        )
        OR (
            public.has_somnisense_role('ROLE_auth_resolver')
            AND EXISTS (
                SELECT 1
                FROM public.tenant_memberships tm
                JOIN public.users u ON u.user_id = tm.user_id
                WHERE tm.tenant_id = tenants.tenant_id
                  AND u.oidc_issuer = public.current_somnisense_auth_issuer()
                  AND u.oidc_subject = public.current_somnisense_auth_subject()
            )
        )
    );

CREATE POLICY tenants_insert
    ON public.tenants AS PERMISSIVE FOR INSERT
    WITH CHECK (public.has_somnisense_role('ROLE_system_admin'));

CREATE POLICY tenants_update
    ON public.tenants AS PERMISSIVE FOR UPDATE
    USING (public.has_somnisense_role('ROLE_system_admin'))
    WITH CHECK (public.has_somnisense_role('ROLE_system_admin'));

-- 9.2 recording_sessions (RESTRICTIVE tenant boundary + PERMISSIVE role policies; SELECT/UPDATE L2, INSERT L4)
CREATE POLICY recording_sessions_restrictive_tenant_select
    ON public.recording_sessions AS RESTRICTIVE FOR SELECT
    USING (
        tenant_id = public.current_somnisense_tenant_id()
        OR (
            tenant_id IS NULL
            AND public.internal_session_in_active_tenant(session_id)
        )
    );

CREATE POLICY recording_sessions_restrictive_tenant_insert
    ON public.recording_sessions AS RESTRICTIVE FOR INSERT
    WITH CHECK (
        tenant_id IS NOT NULL
        AND tenant_id = public.current_somnisense_tenant_id()
    );

CREATE POLICY recording_sessions_restrictive_tenant_update
    ON public.recording_sessions AS RESTRICTIVE FOR UPDATE
    USING (
        tenant_id = public.current_somnisense_tenant_id()
        OR (
            tenant_id IS NULL
            AND public.internal_session_in_active_tenant(session_id)
        )
    )
    WITH CHECK (
        tenant_id = public.current_somnisense_tenant_id()
        OR (
            tenant_id IS NULL
            AND public.internal_session_in_active_tenant(session_id)
        )
    );

CREATE POLICY recording_sessions_select
    ON public.recording_sessions AS PERMISSIVE FOR SELECT
    USING (
        public.has_somnisense_role('ROLE_researcher_analyst')
        OR public.has_somnisense_role('ROLE_system_admin')
        OR public.has_somnisense_role('ROLE_system_worker')
        OR (
            public.has_somnisense_role('ROLE_clinician_reviewer')
            AND EXISTS (
                SELECT 1
                FROM public.session_reviewer_assignments sra
                WHERE sra.session_id = recording_sessions.session_id
                  AND sra.reviewer_subject = public.current_somnisense_actor_subject()
            )
        )
    );

CREATE POLICY recording_sessions_insert
    ON public.recording_sessions AS PERMISSIVE FOR INSERT
    WITH CHECK (
        (
            (
                public.has_somnisense_role('ROLE_researcher_analyst')
                AND owner_subject = public.current_somnisense_actor_subject()
            )
            OR public.has_somnisense_role('ROLE_system_admin')
        )
        AND public.internal_patient_in_active_tenant(recording_sessions.patient_id)
    );

CREATE POLICY recording_sessions_update
    ON public.recording_sessions AS PERMISSIVE FOR UPDATE
    USING (
        (
            public.has_somnisense_role('ROLE_researcher_analyst')
            AND owner_subject = public.current_somnisense_actor_subject()
        )
        OR public.has_somnisense_role('ROLE_system_admin')
        OR public.has_somnisense_role('ROLE_system_worker')
    )
    WITH CHECK (
        (
            (
                public.has_somnisense_role('ROLE_researcher_analyst')
                AND owner_subject = public.current_somnisense_actor_subject()
            )
            OR public.has_somnisense_role('ROLE_system_admin')
            OR public.has_somnisense_role('ROLE_system_worker')
        )
        AND public.internal_patient_in_active_tenant(recording_sessions.patient_id)
    );

-- =============================================================================
-- 10. Level 3 Policies (Query Levels 0-2 Only)
-- =============================================================================

-- 10.1 patients (RESTRICTIVE tenant boundary + PERMISSIVE role policies)
CREATE POLICY patients_restrictive_tenant_select
    ON public.patients AS RESTRICTIVE FOR SELECT
    USING (
        tenant_id = public.current_somnisense_tenant_id()
        OR (
            tenant_id IS NULL
            AND public.internal_patient_in_active_tenant(patient_id)
        )
    );

CREATE POLICY patients_restrictive_tenant_insert
    ON public.patients AS RESTRICTIVE FOR INSERT
    WITH CHECK (
        tenant_id IS NOT NULL
        AND tenant_id = public.current_somnisense_tenant_id()
    );

CREATE POLICY patients_restrictive_tenant_update
    ON public.patients AS RESTRICTIVE FOR UPDATE
    USING (
        tenant_id = public.current_somnisense_tenant_id()
        OR (
            tenant_id IS NULL
            AND public.internal_patient_in_active_tenant(patient_id)
        )
    )
    WITH CHECK (
        tenant_id = public.current_somnisense_tenant_id()
        OR (
            tenant_id IS NULL
            AND public.internal_patient_in_active_tenant(patient_id)
        )
    );

CREATE POLICY patients_select
    ON public.patients AS PERMISSIVE FOR SELECT
    USING (
        public.has_somnisense_role('ROLE_researcher_analyst')
        OR public.has_somnisense_role('ROLE_system_admin')
        OR (
            public.has_somnisense_role('ROLE_clinician_reviewer')
            AND EXISTS (
                SELECT 1
                FROM public.recording_sessions rs
                WHERE rs.patient_id = patients.patient_id
            )
        )
    );

CREATE POLICY patients_insert
    ON public.patients AS PERMISSIVE FOR INSERT
    WITH CHECK (
        public.has_somnisense_role('ROLE_researcher_analyst')
        OR public.has_somnisense_role('ROLE_system_admin')
    );

CREATE POLICY patients_update
    ON public.patients AS PERMISSIVE FOR UPDATE
    USING (
        public.has_somnisense_role('ROLE_researcher_analyst')
        OR public.has_somnisense_role('ROLE_system_admin')
    )
    WITH CHECK (
        public.has_somnisense_role('ROLE_researcher_analyst')
        OR public.has_somnisense_role('ROLE_system_admin')
    );

-- 10.2 stream_assets
CREATE POLICY stream_assets_select
    ON public.stream_assets AS PERMISSIVE FOR SELECT
    USING (
        public.clinical_session_readable(session_id)
        AND (
            public.has_somnisense_role('ROLE_researcher_analyst')
            OR public.has_somnisense_role('ROLE_clinician_reviewer')
            OR public.has_somnisense_role('ROLE_system_admin')
        )
    );

CREATE POLICY stream_assets_insert
    ON public.stream_assets AS PERMISSIVE FOR INSERT
    WITH CHECK (
        public.clinical_session_readable(session_id)
        AND (
            public.has_somnisense_role('ROLE_researcher_analyst')
            OR public.has_somnisense_role('ROLE_system_admin')
        )
    );

-- 10.3 signal_quality_assessments
CREATE POLICY signal_quality_assessments_select
    ON public.signal_quality_assessments AS PERMISSIVE FOR SELECT
    USING (
        public.clinical_session_readable(session_id)
        AND (
            public.has_somnisense_role('ROLE_researcher_analyst')
            OR public.has_somnisense_role('ROLE_clinician_reviewer')
            OR public.has_somnisense_role('ROLE_system_admin')
        )
    );

CREATE POLICY signal_quality_assessments_insert
    ON public.signal_quality_assessments AS PERMISSIVE FOR INSERT
    WITH CHECK (
        public.clinical_session_readable(session_id)
        AND (
            public.has_somnisense_role('ROLE_researcher_analyst')
            OR public.has_somnisense_role('ROLE_system_admin')
        )
    );

-- 10.4 prediction_runs
CREATE POLICY prediction_runs_select
    ON public.prediction_runs AS PERMISSIVE FOR SELECT
    USING (
        public.clinical_session_readable(session_id)
        OR (
            public.has_somnisense_role('ROLE_system_recovery')
            AND public.internal_session_in_active_tenant(session_id)
            AND (
                job_status IN (
                    'QUEUED',
                    'LOADING_CHECKPOINTS',
                    'EXTRACTING_FEATURES',
                    'INFERRING',
                    'CALIBRATING',
                    'POSTPROCESSING'
                )
                OR (
                    job_status = 'FAILED'
                    AND error_code = 'ORPHANED_BY_RESTART'
                )
            )
        )
    );

CREATE POLICY prediction_runs_insert
    ON public.prediction_runs AS PERMISSIVE FOR INSERT
    WITH CHECK (
        public.clinical_session_readable(session_id)
        AND (
            public.has_somnisense_role('ROLE_researcher_analyst')
            OR public.has_somnisense_role('ROLE_system_admin')
        )
    );

CREATE POLICY prediction_runs_update
    ON public.prediction_runs AS PERMISSIVE FOR UPDATE
    USING (
        (
            public.clinical_session_readable(session_id)
            AND (
                public.has_somnisense_role('ROLE_researcher_analyst')
                OR public.has_somnisense_role('ROLE_system_admin')
                OR public.has_somnisense_role('ROLE_system_worker')
            )
        )
        OR (
            public.has_somnisense_role('ROLE_system_recovery')
            AND public.internal_session_in_active_tenant(session_id)
            AND job_status IN (
                'QUEUED',
                'LOADING_CHECKPOINTS',
                'EXTRACTING_FEATURES',
                'INFERRING',
                'CALIBRATING',
                'POSTPROCESSING'
            )
        )
    )
    WITH CHECK (
        (
            public.clinical_session_readable(session_id)
            AND (
                public.has_somnisense_role('ROLE_researcher_analyst')
                OR public.has_somnisense_role('ROLE_system_admin')
                OR public.has_somnisense_role('ROLE_system_worker')
            )
        )
        OR (
            public.has_somnisense_role('ROLE_system_recovery')
            AND public.internal_session_in_active_tenant(session_id)
            AND job_status = 'FAILED'
            AND error_code = 'ORPHANED_BY_RESTART'
        )
    );

-- =============================================================================
-- 11. Level 4 Policies (Queries Level 3 Only — Explicit Role Allow-List)
-- =============================================================================

CREATE POLICY predicted_event_intervals_select
    ON public.predicted_event_intervals AS PERMISSIVE FOR SELECT
    USING (
        (
            public.has_somnisense_role('ROLE_researcher_analyst')
            OR public.has_somnisense_role('ROLE_clinician_reviewer')
            OR public.has_somnisense_role('ROLE_system_admin')
        )
        AND EXISTS (
            SELECT 1
            FROM public.prediction_runs pr
            WHERE pr.run_id = predicted_event_intervals.run_id
        )
    );

CREATE POLICY predicted_event_intervals_insert
    ON public.predicted_event_intervals AS PERMISSIVE FOR INSERT
    WITH CHECK (
        public.has_somnisense_role('ROLE_system_worker')
        AND EXISTS (
            SELECT 1
            FROM public.prediction_runs pr
            WHERE pr.run_id = predicted_event_intervals.run_id
              AND pr.job_status IN (
                  'QUEUED',
                  'LOADING_CHECKPOINTS',
                  'EXTRACTING_FEATURES',
                  'INFERRING',
                  'CALIBRATING',
                  'POSTPROCESSING'
              )
        )
    );
