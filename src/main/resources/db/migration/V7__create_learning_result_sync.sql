CREATE TABLE learning_intelligence.learning_result_sync (
    id uuid PRIMARY KEY,
    source_service varchar(64) NOT NULL,
    result_key varchar(255) NOT NULL,
    source_type varchar(40) NOT NULL,
    operation varchar(16) NOT NULL,
    target_sync_id uuid REFERENCES learning_intelligence.learning_result_sync(id) ON DELETE RESTRICT,
    user_id uuid NOT NULL,
    domain varchar(16) NOT NULL,
    license_class varchar(16) NOT NULL,
    bank_version varchar(64) NOT NULL,
    scoring_version varchar(128),
    source_session_id uuid,
    expected_count integer CHECK (expected_count > 0),
    expected_keys jsonb CHECK (jsonb_typeof(expected_keys) = 'array'),
    manifest_hash char(64) CHECK (manifest_hash ~ '^[0-9a-f]{64}$'),
    learning_timezone varchar(64) NOT NULL,
    status varchar(32) NOT NULL CHECK (status IN
        ('PENDING','PROCESSING','EVIDENCE_READY','APPLIED','RETRY_PENDING','RECONCILIATION_REQUIRED')),
    finalized_at timestamptz,
    applied_at timestamptz,
    applied_seq bigint CHECK (applied_seq > 0),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    lease_until timestamptz,
    claim_token uuid,
    last_error_code varchar(64),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (source_service,result_key),
    UNIQUE (user_id,applied_seq),
    CHECK (btrim(source_service) <> '' AND btrim(result_key) <> '' AND btrim(source_type) <> ''),
    CHECK (btrim(license_class) <> '' AND btrim(bank_version) <> '' AND btrim(learning_timezone) <> ''),
    CHECK ((operation = 'FINALIZE' AND target_sync_id IS NULL)
        OR (operation = 'CORRECTION' AND target_sync_id IS NOT NULL AND target_sync_id <> id)),
    CHECK ((domain = 'THEORY' AND scoring_version IS NULL)
        OR (domain = 'SIMULATION' AND scoring_version IS NOT NULL AND btrim(scoring_version) <> '')),
    CHECK ((expected_count IS NULL) = (expected_keys IS NULL) AND (expected_keys IS NULL) = (manifest_hash IS NULL)
        AND (expected_count IS NULL OR (expected_count = jsonb_array_length(expected_keys)) IS TRUE)),
    CHECK ((lease_until IS NULL) = (claim_token IS NULL)),
    CHECK ((status = 'APPLIED' AND expected_count IS NOT NULL AND finalized_at IS NOT NULL
        AND applied_at IS NOT NULL AND applied_seq IS NOT NULL)
        OR (status <> 'APPLIED' AND applied_at IS NULL AND applied_seq IS NULL))
);

CREATE INDEX ix_learning_result_sync_ready
    ON learning_intelligence.learning_result_sync(next_attempt_at,id)
    WHERE status IN ('PENDING','RETRY_PENDING');

CREATE INDEX ix_learning_result_sync_target
    ON learning_intelligence.learning_result_sync(target_sync_id) WHERE target_sync_id IS NOT NULL;
