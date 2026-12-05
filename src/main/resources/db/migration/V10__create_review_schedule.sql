CREATE TABLE learning_intelligence.review_schedule (
    id uuid PRIMARY KEY,
    profile_id uuid NOT NULL,
    skill_id uuid NOT NULL,
    policy_id uuid NOT NULL REFERENCES learning_intelligence.learning_policy(id) ON DELETE RESTRICT,
    level integer NOT NULL CHECK (level > 0),
    next_review_at timestamptz NOT NULL,
    last_reviewed_at timestamptz,
    timezone varchar(64) NOT NULL CHECK (btrim(timezone) <> ''),
    status varchar(16) NOT NULL CHECK (status IN ('ACTIVE','SUSPENDED','ARCHIVED')),
    revision bigint NOT NULL CHECK (revision > 0),
    source_watermark bigint NOT NULL CHECK (source_watermark >= 0),
    updated_at timestamptz NOT NULL DEFAULT now(),
    carry_from_id uuid REFERENCES learning_intelligence.review_schedule(id) ON DELETE RESTRICT,
    initial_state jsonb CHECK (jsonb_typeof(initial_state)='object'),
    UNIQUE (profile_id,skill_id,policy_id),
    FOREIGN KEY (profile_id,skill_id) REFERENCES learning_intelligence.learner_skill_profile(profile_id,skill_id)
        ON DELETE RESTRICT,
    CHECK (carry_from_id IS NULL OR (carry_from_id<>id AND initial_state IS NOT NULL))
);
CREATE UNIQUE INDEX uq_review_schedule_active
    ON learning_intelligence.review_schedule(profile_id,skill_id) WHERE status='ACTIVE';
CREATE INDEX ix_review_schedule_due
    ON learning_intelligence.review_schedule(profile_id,next_review_at) WHERE status='ACTIVE';

CREATE FUNCTION learning_intelligence.check_review_policy() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM learning_intelligence.learner_profile p
        JOIN learning_intelligence.knowledge_release r ON r.id=p.release_id
        JOIN learning_intelligence.learning_policy a ON a.id=NEW.policy_id
        WHERE p.id=NEW.profile_id AND a.policy_type='REVIEW' AND a.domain=r.domain
    ) THEN
        RAISE EXCEPTION 'Review policy must match the profile domain';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_review_schedule_policy
BEFORE INSERT OR UPDATE OF policy_id,profile_id ON learning_intelligence.review_schedule
FOR EACH ROW EXECUTE FUNCTION learning_intelligence.check_review_policy();

CREATE TABLE learning_intelligence.review_application (
    id uuid PRIMARY KEY,
    schedule_id uuid NOT NULL REFERENCES learning_intelligence.review_schedule(id) ON DELETE RESTRICT,
    sync_id uuid NOT NULL REFERENCES learning_intelligence.learning_result_sync(id) ON DELETE RESTRICT,
    execution_id uuid CONSTRAINT ck_review_execution_pending CHECK (execution_id IS NULL),
    evaluation_key varchar(255) NOT NULL CHECK (btrim(evaluation_key) <> ''),
    decision varchar(20) NOT NULL CHECK (decision IN ('INITIAL','PASS','FAIL','INSUFFICIENT','EARLY')),
    evidence_summary jsonb NOT NULL CHECK (jsonb_typeof(evidence_summary)='object'),
    occurred_at timestamptz NOT NULL,
    timezone varchar(64) NOT NULL CHECK (btrim(timezone) <> ''),
    completion_date date NOT NULL,
    applied_watermark bigint NOT NULL CHECK (applied_watermark > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    checksum char(64) NOT NULL CHECK (checksum ~ '^[0-9a-f]{64}$'),
    UNIQUE (schedule_id,evaluation_key)
);
CREATE FUNCTION learning_intelligence.protect_review_application() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Review applications are immutable';
END;
$$;
CREATE TRIGGER trg_review_application_immutable BEFORE UPDATE OR DELETE
ON learning_intelligence.review_application FOR EACH ROW
EXECUTE FUNCTION learning_intelligence.protect_review_application();
