CREATE TABLE learning_intelligence.learning_event_inbox (
    id uuid PRIMARY KEY,
    source_service varchar(64) NOT NULL CHECK (btrim(source_service) <> ''),
    event_id uuid NOT NULL,
    event_type varchar(64) NOT NULL CHECK (btrim(event_type) <> ''),
    schema_version integer NOT NULL CHECK (schema_version >= 1),
    payload jsonb NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    payload_hash char(64) NOT NULL CHECK (payload_hash ~ '^[0-9a-f]{64}$'),
    received_at timestamptz NOT NULL DEFAULT now(),
    occurred_at timestamptz NOT NULL,
    status varchar(24) NOT NULL DEFAULT 'RECEIVED'
        CHECK (status IN ('RECEIVED','PROCESSING','PROCESSED','RETRY_PENDING','QUARANTINED')),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    lease_until timestamptz,
    claim_token uuid,
    last_error_code varchar(64),
    processed_at timestamptz,
    conflict_count integer NOT NULL DEFAULT 0 CHECK (conflict_count >= 0),
    last_conflict_hash char(64) CHECK (last_conflict_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT uq_learning_event_source_event UNIQUE (source_service,event_id),
    CONSTRAINT ck_learning_event_lease CHECK ((lease_until IS NULL) = (claim_token IS NULL))
);

CREATE INDEX ix_learning_event_inbox_ready
    ON learning_intelligence.learning_event_inbox(next_attempt_at,id)
    WHERE status IN ('RECEIVED','RETRY_PENDING');

CREATE INDEX ix_learning_event_inbox_lease
    ON learning_intelligence.learning_event_inbox(lease_until)
    WHERE status = 'PROCESSING';
