-- M3-B Additive Migration: Spring Session JDBC, OAuth2 Authorized Client, and Persistent OIDC Session Correlation
-- Strictly preserves V1-V10 schemas, immutable audit logs, finalized recording sessions, and terminal prediction runs.

CREATE TABLE IF NOT EXISTS spring_session (
    primary_id CHAR(36) NOT NULL,
    session_id CHAR(36) NOT NULL,
    creation_time BIGINT NOT NULL,
    last_access_time BIGINT NOT NULL,
    max_inactive_interval INT NOT NULL,
    expiry_time BIGINT NOT NULL,
    principal_name VARCHAR(512),
    CONSTRAINT spring_session_pk PRIMARY KEY (primary_id)
);

CREATE UNIQUE INDEX IF NOT EXISTS spring_session_ix1 ON spring_session (session_id);
CREATE INDEX IF NOT EXISTS spring_session_ix2 ON spring_session (expiry_time);
CREATE INDEX IF NOT EXISTS spring_session_ix3 ON spring_session (principal_name);

CREATE TABLE IF NOT EXISTS spring_session_attributes (
    session_primary_id CHAR(36) NOT NULL,
    attribute_name VARCHAR(200) NOT NULL,
    attribute_bytes BYTEA NOT NULL,
    CONSTRAINT spring_session_attributes_pk PRIMARY KEY (session_primary_id, attribute_name),
    CONSTRAINT spring_session_attributes_fk FOREIGN KEY (session_primary_id) REFERENCES spring_session (primary_id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS spring_session_attributes_ix1 ON spring_session_attributes (session_primary_id);

CREATE TABLE IF NOT EXISTS oauth2_authorized_client (
    client_registration_id VARCHAR(100) NOT NULL,
    principal_name VARCHAR(512) NOT NULL,
    access_token_type VARCHAR(100) NOT NULL,
    access_token_value BYTEA NOT NULL,
    access_token_issued_at TIMESTAMPTZ NOT NULL,
    access_token_expires_at TIMESTAMPTZ NOT NULL,
    access_token_scopes VARCHAR(1000) DEFAULT NULL,
    refresh_token_value BYTEA DEFAULT NULL,
    refresh_token_issued_at TIMESTAMPTZ DEFAULT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT oauth2_authorized_client_pk PRIMARY KEY (client_registration_id, principal_name)
);

CREATE TABLE IF NOT EXISTS oidc_provider_sessions (
    client_session_id VARCHAR(255) NOT NULL PRIMARY KEY,
    oidc_issuer VARCHAR(512) NOT NULL,
    oidc_subject VARCHAR(255) NOT NULL,
    oidc_session_id VARCHAR(255) NULL,
    oidc_audiences_json TEXT NOT NULL,
    principal_name VARCHAR(512) NOT NULL,
    authorities_json TEXT NOT NULL,
    id_token_value TEXT NOT NULL,
    id_token_issued_at TIMESTAMPTZ NOT NULL,
    id_token_expires_at TIMESTAMPTZ NULL,
    id_token_claims_json TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at TIMESTAMPTZ NULL
);

CREATE INDEX IF NOT EXISTS idx_oidc_provider_sessions_iss_sid
    ON oidc_provider_sessions (oidc_issuer, oidc_session_id);

CREATE INDEX IF NOT EXISTS idx_oidc_provider_sessions_iss_sub
    ON oidc_provider_sessions (oidc_issuer, oidc_subject);

CREATE INDEX IF NOT EXISTS idx_oidc_provider_sessions_principal
    ON oidc_provider_sessions (principal_name);

CREATE INDEX IF NOT EXISTS idx_oidc_provider_sessions_expires_at
    ON oidc_provider_sessions (expires_at);

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'somnisense_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON
            spring_session,
            spring_session_attributes,
            oauth2_authorized_client,
            oidc_provider_sessions
        TO somnisense_app;
    END IF;
END
$$;
