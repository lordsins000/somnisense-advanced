-- M3-B I4: Offline First system_admin Bootstrap Procedure
-- Must be executed offline by an operator holding restricted migrator DB credentials (NEVER somnisense_app).
-- No public or unauthenticated HTTP admin-bootstrap endpoint exists in SOMNISENSE ADVANCED.
--
-- Required psql variables:
--   -v oidc_issuer='https://idp.example/realms/somnisense-research'
--   -v oidc_subject='<exact-oidc-sub-uuid-from-keycloak>'
--   -v display_name='Initial System Administrator'
--   -v operator_actor='<operator-identifier>'
--   -v confirm_exact_identity='YES_CONFIRMED'

BEGIN;

SELECT set_config('somnisense.bs_issuer', btrim(:'oidc_issuer'), true);
SELECT set_config('somnisense.bs_subject', btrim(:'oidc_subject'), true);
SELECT set_config('somnisense.bs_display', btrim(:'display_name'), true);
SELECT set_config('somnisense.bs_operator', btrim(:'operator_actor'), true);
SELECT set_config('somnisense.bs_confirm', btrim(:'confirm_exact_identity'), true);

DO $$
DECLARE
    v_issuer   TEXT := current_setting('somnisense.bs_issuer', true);
    v_subject  TEXT := current_setting('somnisense.bs_subject', true);
    v_display  TEXT := current_setting('somnisense.bs_display', true);
    v_operator TEXT := current_setting('somnisense.bs_operator', true);
    v_confirm  TEXT := current_setting('somnisense.bs_confirm', true);
    v_user_id  UUID;
BEGIN
    IF current_user <> 'somnisense_migrator' THEN
        RAISE EXCEPTION 'SECURITY VIOLATION: First-admin bootstrap must run strictly as restricted role somnisense_migrator (current_user=%).', current_user;
    END IF;

    -- M3-C V12 FORCE RLS compatibility for restricted offline migrator/DBA credentials:
    -- bind transaction-local actor identity/role strictly inside this guarded offline block.
    PERFORM pg_catalog.set_config('somnisense.actor_subject', left(current_user || ':' || coalesce(nullif(v_operator, ''), 'offline_operator'), 160), true);
    PERFORM pg_catalog.set_config('somnisense.actor_roles', 'ROLE_system_admin', true);

    IF v_confirm IS DISTINCT FROM 'YES_CONFIRMED' THEN
        RAISE EXCEPTION 'ABORTED: Operator must explicitly set confirm_exact_identity=YES_CONFIRMED after verifying exact OIDC issuer and subject.';
    END IF;

    IF coalesce(v_issuer, '') = '' OR coalesce(v_subject, '') = '' OR coalesce(v_operator, '') = '' THEN
        RAISE EXCEPTION 'ABORTED: oidc_issuer, oidc_subject, and operator_actor must all be non-blank.';
    END IF;

    IF lower(v_issuer) = 'somnisense-local-dev' THEN
        RAISE EXCEPTION 'ABORTED: Refusing to bootstrap local-dev issuer as production system_admin.';
    END IF;

    -- Serialize concurrent bootstrap checks and ensure zero existing active system_admins exist.
    PERFORM pg_advisory_xact_lock(hashtext('somnisense_first_system_admin_bootstrap'));

    IF EXISTS (
        SELECT 1
        FROM platform_roles pr
        JOIN users u ON u.user_id = pr.user_id
        WHERE pr.role_name = 'system_admin'
          AND u.account_status = 'ACTIVE'
    ) THEN
        RAISE EXCEPTION 'ABORTED: An ACTIVE platform system_admin already exists. Use authenticated Governance API to promote additional admins.';
    END IF;

    INSERT INTO users (oidc_issuer, oidc_subject, display_name, account_status, activated_at, suspended_at)
    VALUES (
        v_issuer,
        v_subject,
        coalesce(nullif(v_display, ''), v_subject),
        'ACTIVE',
        now(),
        NULL
    )
    ON CONFLICT (oidc_issuer, oidc_subject) DO UPDATE SET
        display_name = coalesce(nullif(EXCLUDED.display_name, ''), users.display_name),
        account_status = 'ACTIVE',
        activated_at = coalesce(users.activated_at, now()),
        suspended_at = NULL,
        updated_at = now()
    RETURNING user_id INTO v_user_id;

    INSERT INTO platform_roles (user_id, role_name)
    VALUES (v_user_id, 'system_admin')
    ON CONFLICT (user_id, role_name) DO NOTHING;

    INSERT INTO audit_logs (
        actor_subject,
        actor_role,
        action_type,
        target_resource,
        request_id,
        outcome,
        occurred_at
    )
    VALUES (
        left(current_user || ':' || v_operator, 160),
        'offline_operator',
        'OFFLINE_FIRST_SYSTEM_ADMIN_BOOTSTRAP',
        'user:' || v_user_id::text,
        gen_random_uuid(),
        'ALLOW',
        now()
    );

    RAISE NOTICE 'BOOTSTRAPPED_FIRST_SYSTEM_ADMIN user_id=% issuer=% subject=%', v_user_id, v_issuer, v_subject;
END
$$;

COMMIT;
