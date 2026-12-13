DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'somnisense_app') THEN
        REVOKE ALL ON ALL TABLES IN SCHEMA public FROM PUBLIC;
        REVOKE ALL ON ALL SEQUENCES IN SCHEMA public FROM PUBLIC;
        REVOKE CREATE ON SCHEMA public FROM PUBLIC, somnisense_app;

        GRANT USAGE ON SCHEMA public TO somnisense_app;

        GRANT SELECT, INSERT, UPDATE, DELETE ON
            patients,
            recording_sessions,
            session_reviewer_assignments,
            stream_assets,
            signal_quality_assessments,
            model_versions,
            prediction_runs,
            predicted_event_intervals
        TO somnisense_app;

        GRANT SELECT, INSERT ON audit_logs TO somnisense_app;
        REVOKE UPDATE, DELETE, TRUNCATE ON audit_logs FROM PUBLIC, somnisense_app;
        GRANT USAGE, SELECT ON SEQUENCE audit_logs_audit_id_seq TO somnisense_app;
    END IF;
END
$$;

-- Seed non-active runtime bundle placeholder pending M1-B external parity verification (ADR-001 Decision E)
INSERT INTO model_versions (
    model_tag,
    architecture,
    calibration_kind,
    bundle_sha256,
    calibrator_sha256,
    manifest_uri,
    active_for_research
) VALUES (
    'P6B_Hardened6B_DualPath_PlattCal_PENDING',
    'CausalCNN1D+CausalAudioMelCNN1D+DualPathBoundaryFusion',
    'platt',
    '0000000000000000000000000000000000000000000000000000000000000000',
    NULL,
    'bundles/P6B_Hardened6B_DualPath_PlattCal_PENDING/bundle_manifest.json',
    false
)
ON CONFLICT (model_tag) DO NOTHING;
