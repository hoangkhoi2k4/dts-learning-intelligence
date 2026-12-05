CREATE TABLE learning_intelligence.learning_execution (
    id uuid PRIMARY KEY,
    recommendation_id uuid NOT NULL UNIQUE REFERENCES learning_intelligence.recommendation(id) ON DELETE RESTRICT,
    source_service varchar(64) NOT NULL CHECK (btrim(source_service)<>''),
    source_session_id uuid,
    learning_timezone varchar(64) NOT NULL CHECK (btrim(learning_timezone)<>''),
    idempotency_key varchar(128) NOT NULL CHECK (btrim(idempotency_key)<>''),
    request_hash char(64) NOT NULL CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    source_start_payload jsonb CHECK (jsonb_typeof(source_start_payload)='object'),
    status varchar(32) NOT NULL CHECK (status IN ('START_PENDING','IN_PROGRESS','COMPLETED_SYNC_PENDING',
                                                   'COMPLETED','ABANDONED','RECONCILIATION_REQUIRED')),
    started_at timestamptz,
    completed_at timestamptz,
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts>=0),
    next_attempt_at timestamptz,
    lease_until timestamptz,
    claim_token uuid,
    last_error_code varchar(64),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CHECK ((lease_until IS NULL)=(claim_token IS NULL)),
    CHECK (claim_token IS NULL OR status='START_PENDING'),
    CHECK (status<>'COMPLETED' OR completed_at IS NOT NULL)
);

CREATE UNIQUE INDEX uq_learning_execution_source_session
ON learning_intelligence.learning_execution(source_service,source_session_id) WHERE source_session_id IS NOT NULL;

CREATE INDEX ix_learning_execution_pending
ON learning_intelligence.learning_execution(next_attempt_at,id) WHERE status='START_PENDING';

CREATE TABLE learning_intelligence.execution_item (
    id uuid PRIMARY KEY,
    execution_id uuid NOT NULL REFERENCES learning_intelligence.learning_execution(id) ON DELETE RESTRICT,
    recommendation_item_id uuid NOT NULL UNIQUE REFERENCES learning_intelligence.recommendation_item(id) ON DELETE RESTRICT,
    source_attempt_id uuid,
    sync_id uuid REFERENCES learning_intelligence.learning_result_sync(id) ON DELETE RESTRICT,
    status varchar(32) NOT NULL CHECK (status IN ('PLANNED','START_PENDING','IN_PROGRESS',
                                                   'COMPLETED_SYNC_PENDING','APPLIED','ABANDONED')),
    started_at timestamptz,
    completed_at timestamptz,
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts>=0),
    next_attempt_at timestamptz,
    lease_until timestamptz,
    claim_token uuid,
    last_error_code varchar(64),
    CHECK ((lease_until IS NULL)=(claim_token IS NULL)),
    CHECK (status<>'APPLIED' OR (sync_id IS NOT NULL AND completed_at IS NOT NULL))
);

CREATE INDEX ix_execution_item_execution ON learning_intelligence.execution_item(execution_id);
CREATE UNIQUE INDEX uq_execution_item_source_attempt ON learning_intelligence.execution_item(source_attempt_id)
    WHERE source_attempt_id IS NOT NULL;

CREATE FUNCTION learning_intelligence.guard_execution_identity() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='DELETE' THEN
        RAISE EXCEPTION 'Learning execution history is immutable';
    END IF;
    IF NEW.id<>OLD.id OR NEW.recommendation_id<>OLD.recommendation_id OR NEW.source_service<>OLD.source_service
        OR NEW.learning_timezone<>OLD.learning_timezone OR NEW.idempotency_key<>OLD.idempotency_key
        OR NEW.request_hash<>OLD.request_hash OR NEW.created_at<>OLD.created_at
        OR NEW.source_start_payload IS DISTINCT FROM OLD.source_start_payload
        OR (OLD.source_session_id IS NOT NULL AND NEW.source_session_id IS DISTINCT FROM OLD.source_session_id) THEN
        RAISE EXCEPTION 'Learning execution identity and source request are immutable';
    END IF;
    IF NEW.status='COMPLETED' AND OLD.status<>'COMPLETED' AND (
        NEW.completed_at IS NULL OR
        (SELECT count(*) FROM learning_intelligence.execution_item i WHERE i.execution_id=NEW.id AND i.status='APPLIED')
             <> (SELECT r.item_count FROM learning_intelligence.recommendation r WHERE r.id=NEW.recommendation_id)
    ) THEN
        RAISE EXCEPTION 'Completion requires every execution item to be applied';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_learning_execution_guard BEFORE UPDATE OR DELETE ON learning_intelligence.learning_execution
FOR EACH ROW EXECUTE FUNCTION learning_intelligence.guard_execution_identity();

CREATE FUNCTION learning_intelligence.guard_execution_item() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='DELETE' THEN
        RAISE EXCEPTION 'Learning execution items are immutable';
    END IF;
    IF TG_OP='UPDATE' AND (
        NEW.id<>OLD.id OR NEW.execution_id<>OLD.execution_id OR NEW.recommendation_item_id<>OLD.recommendation_item_id
        OR (OLD.source_attempt_id IS NOT NULL AND NEW.source_attempt_id IS DISTINCT FROM OLD.source_attempt_id)
    ) THEN
        RAISE EXCEPTION 'Learning execution item identity is immutable';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM learning_intelligence.learning_execution e
        JOIN learning_intelligence.recommendation_item i ON i.recommendation_id=e.recommendation_id
        WHERE e.id=NEW.execution_id AND i.id=NEW.recommendation_item_id
    ) THEN
        RAISE EXCEPTION 'Execution item must belong to the same proposal';
    END IF;
    IF NEW.status='APPLIED' AND NOT EXISTS (
        SELECT 1 FROM learning_intelligence.learning_result_sync s WHERE s.id=NEW.sync_id AND s.status='APPLIED'
    ) THEN
        RAISE EXCEPTION 'Execution item requires applied source result';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_execution_item_guard BEFORE INSERT OR UPDATE OR DELETE ON learning_intelligence.execution_item
FOR EACH ROW EXECUTE FUNCTION learning_intelligence.guard_execution_item();
