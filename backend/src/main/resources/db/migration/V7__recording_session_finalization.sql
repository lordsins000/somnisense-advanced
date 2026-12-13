ALTER TABLE recording_sessions
    ADD COLUMN finalized_at TIMESTAMPTZ;

ALTER TABLE recording_sessions
    ADD CONSTRAINT chk_recording_sessions_finalized_after_ingested
        CHECK (finalized_at IS NULL OR finalized_at >= ingested_at);

CREATE INDEX idx_recording_sessions_finalized_at
    ON recording_sessions (finalized_at)
    WHERE finalized_at IS NOT NULL;

CREATE OR REPLACE FUNCTION reject_finalized_stream_asset_mutation() RETURNS TRIGGER AS $$
DECLARE
    v_finalized_at TIMESTAMPTZ;
BEGIN
    IF TG_OP IN ('INSERT', 'UPDATE') THEN
        SELECT finalized_at INTO v_finalized_at
        FROM recording_sessions
        WHERE session_id = NEW.session_id
        FOR KEY SHARE;
        IF v_finalized_at IS NOT NULL THEN
            RAISE EXCEPTION 'Cannot insert or update stream_assets for finalized session %', NEW.session_id
                USING ERRCODE = '23514';
        END IF;
    END IF;

    IF TG_OP IN ('UPDATE', 'DELETE') THEN
        SELECT finalized_at INTO v_finalized_at
        FROM recording_sessions
        WHERE session_id = OLD.session_id
        FOR KEY SHARE;
        IF v_finalized_at IS NOT NULL THEN
            RAISE EXCEPTION 'Cannot update or delete stream_assets for finalized session %', OLD.session_id
                USING ERRCODE = '23514';
        END IF;
    END IF;

    IF TG_OP = 'DELETE' THEN
        RETURN OLD;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_stream_assets_reject_finalized_session
    BEFORE INSERT OR UPDATE OR DELETE ON stream_assets
    FOR EACH ROW EXECUTE FUNCTION reject_finalized_stream_asset_mutation();

CREATE OR REPLACE FUNCTION enforce_finalized_recording_immutability() RETURNS TRIGGER AS $$
BEGIN
    IF OLD.finalized_at IS NOT NULL THEN
        IF NEW.session_id IS DISTINCT FROM OLD.session_id
            OR NEW.patient_id IS DISTINCT FROM OLD.patient_id
            OR NEW.owner_subject IS DISTINCT FROM OLD.owner_subject
            OR NEW.sync_contract IS DISTINCT FROM OLD.sync_contract
            OR NEW.sync_slope IS DISTINCT FROM OLD.sync_slope
            OR NEW.sync_intercept_s IS DISTINCT FROM OLD.sync_intercept_s
            OR NEW.duration_seconds IS DISTINCT FROM OLD.duration_seconds
            OR NEW.ingested_at IS DISTINCT FROM OLD.ingested_at
            OR NEW.finalized_at IS DISTINCT FROM OLD.finalized_at THEN
            RAISE EXCEPTION 'Cannot modify immutable fields on finalized session %', OLD.session_id
                USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_recording_sessions_immutable_finalized
    BEFORE UPDATE ON recording_sessions
    FOR EACH ROW EXECUTE FUNCTION enforce_finalized_recording_immutability();
