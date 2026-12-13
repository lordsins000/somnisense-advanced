-- M3-A: Additive identity, tenant, account lifecycle, legacy backfill, and least-privilege permissions.
-- Strictly preserves V1-V9, finalized recording_sessions (V7), terminal prediction_runs (V9), and audit_logs (V1).

CREATE TABLE tenants (
    tenant_id       UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_slug     TEXT NOT NULL UNIQUE CHECK (tenant_slug ~ '^[a-z0-9][a-z0-9_-]{1,63}$'),
    display_name    TEXT NOT NULL,
    tenant_status   TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (tenant_status IN ('ACTIVE', 'SUSPENDED')),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE users (
    user_id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    oidc_issuer     TEXT NOT NULL CHECK (length(btrim(oidc_issuer)) > 0),
    oidc_subject    TEXT NOT NULL CHECK (length(btrim(oidc_subject)) > 0),
    display_name    TEXT,
    email           TEXT,
    account_status  TEXT NOT NULL CHECK (account_status IN ('PENDING_ACTIVATION', 'ACTIVE', 'SUSPENDED')),
    activated_at    TIMESTAMPTZ,
    suspended_at    TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (oidc_issuer, oidc_subject)
);

CREATE INDEX idx_users_account_status ON users (account_status);

CREATE TABLE platform_roles (
    platform_role_id    UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id             UUID NOT NULL REFERENCES users(user_id) ON DELETE CASCADE,
    role_name           TEXT NOT NULL CHECK (role_name IN ('system_admin')),
    granted_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (user_id, role_name)
);

CREATE TABLE tenant_memberships (
    membership_id       UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id           UUID NOT NULL REFERENCES tenants(tenant_id) ON DELETE RESTRICT,
    user_id             UUID NOT NULL REFERENCES users(user_id) ON DELETE CASCADE,
    tenant_role         TEXT NOT NULL CHECK (tenant_role IN ('researcher_analyst', 'clinician_reviewer', 'ml_operator', 'patient')),
    membership_status   TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (membership_status IN ('ACTIVE', 'SUSPENDED')),
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, user_id, tenant_role)
);

CREATE INDEX idx_tenant_memberships_user_status ON tenant_memberships (user_id, membership_status);
CREATE INDEX idx_tenant_memberships_tenant_role ON tenant_memberships (tenant_id, tenant_role, membership_status);

CREATE TABLE tenant_patient_links (
    link_id     UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id   UUID NOT NULL REFERENCES tenants(tenant_id) ON DELETE RESTRICT,
    patient_id  UUID NOT NULL UNIQUE REFERENCES patients(patient_id) ON DELETE RESTRICT,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_tenant_patient_links_tenant ON tenant_patient_links (tenant_id);

CREATE TABLE patient_user_links (
    link_id     UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    patient_id  UUID NOT NULL REFERENCES patients(patient_id) ON DELETE RESTRICT,
    user_id     UUID NOT NULL REFERENCES users(user_id) ON DELETE CASCADE,
    link_status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (link_status IN ('ACTIVE', 'REVOKED')),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (patient_id, user_id)
);

CREATE INDEX idx_patient_user_links_user ON patient_user_links (user_id, link_status);

CREATE TABLE session_tenant_map (
    session_id  UUID PRIMARY KEY REFERENCES recording_sessions(session_id) ON DELETE CASCADE,
    tenant_id   UUID NOT NULL REFERENCES tenants(tenant_id) ON DELETE RESTRICT,
    mapped_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_session_tenant_map_tenant ON session_tenant_map (tenant_id);

CREATE TABLE session_owner_user_map (
    session_id      UUID PRIMARY KEY REFERENCES recording_sessions(session_id) ON DELETE CASCADE,
    owner_user_id   UUID NOT NULL REFERENCES users(user_id) ON DELETE RESTRICT,
    mapped_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_session_owner_user_map_owner ON session_owner_user_map (owner_user_id);

-- Additive nullable tenant_id columns for NEW inserts only (never backfill existing V7-finalized rows via UPDATE).
ALTER TABLE patients
    ADD COLUMN tenant_id UUID REFERENCES tenants(tenant_id) ON DELETE RESTRICT;

ALTER TABLE recording_sessions
    ADD COLUMN tenant_id UUID REFERENCES tenants(tenant_id) ON DELETE RESTRICT;

CREATE INDEX idx_patients_tenant ON patients (tenant_id);
CREATE INDEX idx_recording_sessions_tenant ON recording_sessions (tenant_id);

-- Seed deterministic default research tenant.
INSERT INTO tenants (tenant_id, tenant_slug, display_name, tenant_status)
VALUES (
    '00000000-0000-4000-8000-000000000001',
    'default_research_tenant',
    'Default Research Tenant',
    'ACTIVE'
)
ON CONFLICT (tenant_slug) DO NOTHING;

-- Deterministic, idempotent legacy identity backfill (somnisense-local-dev).
INSERT INTO users (oidc_issuer, oidc_subject, display_name, account_status, activated_at)
SELECT
    'somnisense-local-dev',
    s.subj,
    s.subj,
    'ACTIVE',
    now()
FROM (
    SELECT DISTINCT owner_subject AS subj FROM recording_sessions
    UNION
    SELECT DISTINCT reviewer_subject AS subj FROM session_reviewer_assignments
) s
WHERE length(btrim(s.subj)) > 0
ON CONFLICT (oidc_issuer, oidc_subject) DO NOTHING;

INSERT INTO tenant_memberships (tenant_id, user_id, tenant_role, membership_status)
SELECT
    t.tenant_id,
    u.user_id,
    'researcher_analyst',
    'ACTIVE'
FROM (SELECT DISTINCT owner_subject AS subj FROM recording_sessions) o
JOIN users u ON u.oidc_issuer = 'somnisense-local-dev' AND u.oidc_subject = o.subj
JOIN tenants t ON t.tenant_slug = 'default_research_tenant'
ON CONFLICT (tenant_id, user_id, tenant_role) DO NOTHING;

INSERT INTO tenant_memberships (tenant_id, user_id, tenant_role, membership_status)
SELECT
    t.tenant_id,
    u.user_id,
    'clinician_reviewer',
    'ACTIVE'
FROM (SELECT DISTINCT reviewer_subject AS subj FROM session_reviewer_assignments) r
JOIN users u ON u.oidc_issuer = 'somnisense-local-dev' AND u.oidc_subject = r.subj
JOIN tenants t ON t.tenant_slug = 'default_research_tenant'
ON CONFLICT (tenant_id, user_id, tenant_role) DO NOTHING;

INSERT INTO session_owner_user_map (session_id, owner_user_id)
SELECT
    rs.session_id,
    u.user_id
FROM recording_sessions rs
JOIN users u ON u.oidc_issuer = 'somnisense-local-dev' AND u.oidc_subject = rs.owner_subject
ON CONFLICT (session_id) DO NOTHING;

INSERT INTO session_tenant_map (session_id, tenant_id)
SELECT
    rs.session_id,
    t.tenant_id
FROM recording_sessions rs
CROSS JOIN tenants t
WHERE t.tenant_slug = 'default_research_tenant'
ON CONFLICT (session_id) DO NOTHING;

INSERT INTO tenant_patient_links (tenant_id, patient_id)
SELECT
    t.tenant_id,
    p.patient_id
FROM patients p
CROSS JOIN tenants t
WHERE t.tenant_slug = 'default_research_tenant'
ON CONFLICT (patient_id) DO NOTHING;

-- Least-privilege runtime grants & V10 revocations for somnisense_app.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'somnisense_app') THEN
        GRANT SELECT, INSERT, UPDATE ON
            tenants,
            users,
            patient_user_links
        TO somnisense_app;
        GRANT SELECT, INSERT, UPDATE, DELETE ON
            platform_roles,
            tenant_memberships
        TO somnisense_app;
        GRANT SELECT, INSERT ON
            tenant_patient_links,
            session_tenant_map,
            session_owner_user_map
        TO somnisense_app;

        -- V10 least-privilege revocations (verified safe against application repository usage)
        REVOKE INSERT, UPDATE ON model_versions FROM somnisense_app;
        REVOKE UPDATE, DELETE ON predicted_event_intervals FROM somnisense_app;
        REVOKE UPDATE ON stream_assets, signal_quality_assessments FROM somnisense_app;
    END IF;
END
$$;
