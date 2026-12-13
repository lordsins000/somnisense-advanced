-- Prevent pre-commit TOCTOU duplicate concurrent runs on the same recording session
CREATE UNIQUE INDEX IF NOT EXISTS uq_prediction_runs_single_active_per_session
    ON prediction_runs (session_id)
    WHERE job_status IN (
        'QUEUED',
        'LOADING_CHECKPOINTS',
        'EXTRACTING_FEATURES',
        'INFERRING',
        'CALIBRATING',
        'POSTPROCESSING'
    );
