CREATE TABLE learning_intelligence.learner_profile (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL,
    release_id uuid NOT NULL REFERENCES learning_intelligence.knowledge_release(id) ON DELETE RESTRICT,
    assessment_policy_id uuid NOT NULL REFERENCES learning_intelligence.learning_policy(id) ON DELETE RESTRICT,
    scope_type varchar(32) NOT NULL CHECK (scope_type IN ('LICENSE','SHARED_BANK')),
    license_class varchar(16),
    revision bigint NOT NULL CHECK (revision >= 0),
    source_watermark bigint NOT NULL CHECK (source_watermark >= 0),
    projection_status varchar(16) NOT NULL CHECK (projection_status IN ('READY','STALE','REBUILDING','FAILED')),
    as_of_at timestamptz,
    last_evidence_at timestamptz,
    evaluated_at timestamptz,
    updated_at timestamptz NOT NULL DEFAULT now(),
    rebuild_attempts integer NOT NULL DEFAULT 0 CHECK (rebuild_attempts >= 0),
    next_rebuild_at timestamptz,
    lease_until timestamptz,
    claim_token uuid,
    last_error_code varchar(64),
    UNIQUE NULLS NOT DISTINCT (user_id,release_id,assessment_policy_id,scope_type,license_class),
    UNIQUE (release_id,id),
    CHECK ((scope_type = 'LICENSE' AND license_class IS NOT NULL AND btrim(license_class) <> '')
        OR (scope_type = 'SHARED_BANK' AND license_class IS NULL)),
    CHECK (projection_status <> 'READY' OR (as_of_at IS NOT NULL AND evaluated_at IS NOT NULL)),
    CHECK ((lease_until IS NULL) = (claim_token IS NULL))
);

CREATE FUNCTION learning_intelligence.require_profile_assessment_policy() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM learning_intelligence.knowledge_release r
        JOIN learning_intelligence.learning_policy p ON p.id=NEW.assessment_policy_id
        WHERE r.id=NEW.release_id AND p.domain=r.domain AND p.policy_type='ASSESSMENT'
          AND (NEW.scope_type='LICENSE' OR r.domain='SIMULATION')
    ) THEN
        RAISE EXCEPTION 'Profile requires an assessment policy and release in the same domain';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_learner_profile_policy
BEFORE INSERT OR UPDATE OF release_id,assessment_policy_id,scope_type ON learning_intelligence.learner_profile
FOR EACH ROW EXECUTE FUNCTION learning_intelligence.require_profile_assessment_policy();

CREATE TABLE learning_intelligence.learner_skill_profile (
    profile_id uuid NOT NULL,
    skill_id uuid NOT NULL,
    release_id uuid NOT NULL,
    attempt_count integer NOT NULL CHECK (attempt_count >= 0),
    distinct_count integer NOT NULL CHECK (distinct_count >= 0),
    independent_count integer NOT NULL CHECK (independent_count >= 0),
    independent_days integer NOT NULL CHECK (independent_days >= 0),
    eligible_count integer NOT NULL CHECK (eligible_count >= 0),
    recent_attempt_count integer NOT NULL CHECK (recent_attempt_count >= 0),
    recent_distinct_count integer NOT NULL CHECK (recent_distinct_count >= 0),
    recent_independent_count integer NOT NULL CHECK (recent_independent_count >= 0),
    recent_independent_days integer NOT NULL CHECK (recent_independent_days >= 0),
    repeat_share numeric(9,6) CHECK (repeat_share BETWEEN 0 AND 1),
    coverage_rate numeric(9,6) CHECK (coverage_rate BETWEEN 0 AND 1),
    performance_estimate numeric(9,6) CHECK (performance_estimate BETWEEN 0 AND 1),
    effective_weight numeric(16,6) NOT NULL CHECK (effective_weight >= 0),
    correct_count integer CHECK (correct_count >= 0),
    incorrect_count integer CHECK (incorrect_count >= 0),
    unanswered_count integer CHECK (unanswered_count >= 0),
    average_score numeric(9,6) CHECK (average_score BETWEEN 0 AND 5),
    high_score_rate numeric(9,6) CHECK (high_score_rate BETWEEN 0 AND 1),
    high_score_estimate numeric(9,6) CHECK (high_score_estimate BETWEEN 0 AND 1),
    reaction_counts jsonb CHECK (jsonb_typeof(reaction_counts) = 'object'),
    score_histogram jsonb CHECK (jsonb_typeof(score_histogram) = 'object'),
    confidence_level varchar(12) NOT NULL CHECK (confidence_level IN ('LOW','MEDIUM','HIGH')),
    assessment_status varchar(32) NOT NULL CHECK (assessment_status IN ('NOT_STARTED','INSUFFICIENT_DATA','NEEDS_REINFORCEMENT','ON_TRACK')),
    trend_status varchar(16) NOT NULL CHECK (trend_status IN ('UNDETERMINED','IMPROVING','DECLINING','STABLE')),
    reason_codes jsonb NOT NULL CHECK (jsonb_typeof(reason_codes) = 'array'),
    last_practiced_at timestamptz,
    evaluated_at timestamptz NOT NULL,
    PRIMARY KEY (profile_id,skill_id),
    FOREIGN KEY (release_id,profile_id) REFERENCES learning_intelligence.learner_profile(release_id,id) ON DELETE RESTRICT,
    FOREIGN KEY (release_id,skill_id) REFERENCES learning_intelligence.skill(release_id,id) ON DELETE RESTRICT,
    CHECK (distinct_count <= eligible_count AND distinct_count <= attempt_count
        AND independent_count <= attempt_count AND independent_days <= attempt_count),
    CHECK (recent_attempt_count <= attempt_count AND recent_distinct_count <= distinct_count
        AND recent_independent_count <= independent_count AND recent_independent_days <= independent_days),
    CHECK ((correct_count IS NULL AND incorrect_count IS NULL AND unanswered_count IS NULL
            AND reaction_counts IS NOT NULL AND score_histogram IS NOT NULL)
        OR (correct_count IS NOT NULL AND incorrect_count IS NOT NULL AND unanswered_count IS NOT NULL
            AND correct_count + incorrect_count = attempt_count AND average_score IS NULL
            AND high_score_rate IS NULL AND high_score_estimate IS NULL AND reaction_counts IS NULL AND score_histogram IS NULL))
);

CREATE TABLE learning_intelligence.profile_snapshot (
    id uuid PRIMARY KEY,
    profile_id uuid NOT NULL REFERENCES learning_intelligence.learner_profile(id) ON DELETE RESTRICT,
    revision bigint NOT NULL CHECK (revision >= 0),
    source_watermark bigint NOT NULL CHECK (source_watermark >= 0),
    as_of_at timestamptz NOT NULL,
    metrics jsonb NOT NULL CHECK (jsonb_typeof(metrics) = 'object'),
    checksum char(64) NOT NULL CHECK (checksum ~ '^[0-9a-f]{64}$'),
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (profile_id,revision)
);
CREATE FUNCTION learning_intelligence.protect_profile_snapshot() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Profile snapshots are immutable';
END;
$$;
CREATE TRIGGER trg_profile_snapshot_immutable
BEFORE UPDATE OR DELETE ON learning_intelligence.profile_snapshot
FOR EACH ROW EXECUTE FUNCTION learning_intelligence.protect_profile_snapshot();
