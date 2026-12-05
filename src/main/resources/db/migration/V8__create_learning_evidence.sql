CREATE TABLE learning_intelligence.learning_evidence (
    id uuid PRIMARY KEY,
    inbox_id uuid NOT NULL REFERENCES learning_intelligence.learning_event_inbox(id) ON DELETE RESTRICT,
    sync_id uuid NOT NULL REFERENCES learning_intelligence.learning_result_sync(id) ON DELETE RESTRICT,
    source_service varchar(64) NOT NULL,
    source_outcome_key varchar(255) NOT NULL,
    source_revision integer NOT NULL CHECK (source_revision >= 1),
    outcome_hash char(64) NOT NULL CHECK (outcome_hash ~ '^[0-9a-f]{64}$'),
    operation varchar(12) NOT NULL CHECK (operation IN ('UPSERT','REVOKE')),
    supersedes_id uuid UNIQUE REFERENCES learning_intelligence.learning_evidence(id) ON DELETE RESTRICT,
    is_current boolean NOT NULL DEFAULT false,
    source_content_id uuid,
    source_number integer CHECK (source_number > 0),
    practice_question_id integer CHECK (practice_question_id > 0),
    mapping_id uuid REFERENCES learning_intelligence.content_mapping(id) ON DELETE RESTRICT,
    activity_type varchar(40) NOT NULL,
    outcome varchar(20) CHECK (outcome IN ('CORRECT','INCORRECT','UNANSWERED')),
    score smallint CHECK (score BETWEEN 0 AND 5),
    response_recorded boolean,
    first_response_ms integer CHECK (first_response_ms >= 0),
    duration_ms integer CHECK (duration_ms > 0),
    reaction_class varchar(20) CHECK (reaction_class IN ('EARLY','IN_WINDOW','LATE','NO_RESPONSE','UNKNOWN')),
    source_content_hash char(64) CHECK (source_content_hash ~ '^[0-9a-f]{64}$'),
    scoring_snapshot jsonb CHECK (jsonb_typeof(scoring_snapshot) = 'object'),
    identity_status varchar(24) NOT NULL CHECK (identity_status IN ('VERIFIED','LEGACY_UNVERIFIED','CONFLICT')),
    independence_status varchar(24) NOT NULL CHECK (independence_status IN ('VERIFIED','UNVERIFIED')),
    independent_key varchar(255),
    status varchar(24) NOT NULL CHECK (status IN ('STAGED','WAITING_MAPPING','VALID','QUARANTINED')),
    occurred_at timestamptz NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (source_service,source_outcome_key,source_revision),
    CHECK (btrim(source_service) <> '' AND btrim(source_outcome_key) <> '' AND btrim(activity_type) <> ''),
    CHECK (NOT is_current OR status = 'VALID'),
    CHECK ((source_revision = 1 AND supersedes_id IS NULL AND operation = 'UPSERT')
        OR (source_revision > 1 AND supersedes_id IS NOT NULL AND supersedes_id <> id)),
    CHECK (first_response_ms IS NULL OR duration_ms IS NULL OR first_response_ms <= duration_ms),
    CHECK (independence_status <> 'VERIFIED' OR independent_key IS NOT NULL),
    CHECK (status <> 'VALID' OR (identity_status = 'VERIFIED' AND source_content_id IS NOT NULL
        AND source_content_hash IS NOT NULL AND (operation = 'REVOKE' OR mapping_id IS NOT NULL)))
);

CREATE UNIQUE INDEX uq_learning_evidence_current
    ON learning_intelligence.learning_evidence(source_service,source_outcome_key) WHERE is_current;
CREATE INDEX ix_learning_evidence_sync ON learning_intelligence.learning_evidence(sync_id);
CREATE INDEX ix_learning_evidence_inbox ON learning_intelligence.learning_evidence(inbox_id);
CREATE INDEX ix_learning_evidence_mapping
    ON learning_intelligence.learning_evidence(mapping_id) WHERE mapping_id IS NOT NULL;

CREATE FUNCTION learning_intelligence.require_evidence_applied_sync() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM learning_intelligence.learning_evidence e
        JOIN learning_intelligence.learning_result_sync s ON s.id=e.sync_id
        WHERE e.id=NEW.id AND e.is_current AND s.status <> 'APPLIED'
    ) THEN
        RAISE EXCEPTION 'Current learning evidence requires an applied result';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER trg_learning_evidence_applied_sync
AFTER INSERT OR UPDATE ON learning_intelligence.learning_evidence
DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION learning_intelligence.require_evidence_applied_sync();

CREATE FUNCTION learning_intelligence.protect_applied_learning_result() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.status = 'APPLIED' AND NEW.status <> 'APPLIED' THEN
        RAISE EXCEPTION 'An applied result can only be corrected through a new result revision';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_learning_result_applied BEFORE UPDATE ON learning_intelligence.learning_result_sync
FOR EACH ROW EXECUTE FUNCTION learning_intelligence.protect_applied_learning_result();
