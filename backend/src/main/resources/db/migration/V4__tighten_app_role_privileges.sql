DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'somnisense_app') THEN
        REVOKE DELETE ON
            patients,
            recording_sessions,
            stream_assets,
            signal_quality_assessments,
            model_versions,
            prediction_runs
        FROM somnisense_app;
    END IF;
END
$$;
