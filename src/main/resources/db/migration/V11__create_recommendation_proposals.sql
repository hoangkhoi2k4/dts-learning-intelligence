CREATE TABLE learning_intelligence.recommendation (
    id uuid PRIMARY KEY,
    profile_snapshot_id uuid NOT NULL REFERENCES learning_intelligence.profile_snapshot(id) ON DELETE RESTRICT,
    policy_id uuid NOT NULL REFERENCES learning_intelligence.learning_policy(id) ON DELETE RESTRICT,
    plan_item_id uuid CONSTRAINT ck_recommendation_plan_item_pending CHECK (plan_item_id IS NULL),
    license_class varchar(16) NOT NULL,
    goal varchar(24) NOT NULL CHECK (goal IN ('REINFORCEMENT','EXPLORATION','REVIEW','REVIEW_DUE','MIXED_CHECK')),
    requested_count integer NOT NULL CHECK (requested_count BETWEEN 1 AND 50),
    item_count integer NOT NULL CHECK (item_count BETWEEN 1 AND requested_count),
    candidate_checksum char(64) NOT NULL CHECK (candidate_checksum ~ '^[0-9a-f]{64}$'),
    selection_seed bigint NOT NULL,
    selection_input jsonb NOT NULL CHECK (jsonb_typeof(selection_input)='object'),
    estimated_duration_ms bigint NOT NULL CHECK (estimated_duration_ms>0),
    status varchar(16) NOT NULL CHECK (status IN ('READY','CONSUMED','EXPIRED','CANCELLED')),
    created_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL CHECK (expires_at>created_at),
    consumed_at timestamptz,
    CHECK ((status='CONSUMED')=(consumed_at IS NOT NULL)),
    CHECK (consumed_at IS NULL OR consumed_at BETWEEN created_at AND expires_at)
);
CREATE UNIQUE INDEX uq_recommendation_plan_item_active
ON learning_intelligence.recommendation(plan_item_id)
WHERE plan_item_id IS NOT NULL AND status IN ('READY','CONSUMED');

CREATE TABLE learning_intelligence.recommendation_item (
    id uuid PRIMARY KEY,
    recommendation_id uuid NOT NULL REFERENCES learning_intelligence.recommendation(id) ON DELETE RESTRICT,
    mapping_id uuid NOT NULL REFERENCES learning_intelligence.content_mapping(id) ON DELETE RESTRICT,
    position integer NOT NULL CHECK (position>0),
    goal varchar(24) NOT NULL CHECK (goal IN ('REINFORCEMENT','EXPLORATION','REVIEW','REVIEW_DUE','MIXED_CHECK')),
    priority_score numeric(12,6) NOT NULL,
    estimated_duration_ms bigint NOT NULL CHECK (estimated_duration_ms>0),
    reason_codes jsonb NOT NULL CHECK (jsonb_typeof(reason_codes)='array'),
    reason_text text NOT NULL,
    UNIQUE (recommendation_id,position),
    UNIQUE (recommendation_id,mapping_id)
);

CREATE FUNCTION learning_intelligence.guard_recommendation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='DELETE' THEN
        RAISE EXCEPTION 'Recommendation history is immutable';
    ELSIF TG_OP='UPDATE' THEN
        IF (to_jsonb(NEW)-'status'-'consumed_at') IS DISTINCT FROM (to_jsonb(OLD)-'status'-'consumed_at')
            OR OLD.status<>'READY' OR NEW.status NOT IN ('CONSUMED','EXPIRED','CANCELLED') THEN
            RAISE EXCEPTION 'Recommendation input is immutable';
        END IF;
    ELSIF NEW.status<>'READY' OR NOT EXISTS (
        SELECT 1 FROM learning_intelligence.profile_snapshot s
        JOIN learning_intelligence.learner_profile p ON p.id=s.profile_id
        JOIN learning_intelligence.knowledge_release k ON k.id=p.release_id
        JOIN learning_intelligence.learning_policy a ON a.id=NEW.policy_id
        WHERE s.id=NEW.profile_snapshot_id AND p.license_class=NEW.license_class
          AND p.revision=s.revision AND p.projection_status='READY' AND k.status='PUBLISHED'
          AND a.policy_type='RECOMMENDATION' AND a.status='ACTIVE' AND a.domain=k.domain
    ) THEN
        RAISE EXCEPTION 'Recommendation requires current scope, snapshot and policy';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_recommendation_guard BEFORE INSERT OR UPDATE OR DELETE
ON learning_intelligence.recommendation FOR EACH ROW EXECUTE FUNCTION learning_intelligence.guard_recommendation();

CREATE FUNCTION learning_intelligence.guard_recommendation_item() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP<>'INSERT' THEN
        RAISE EXCEPTION 'Recommendation items are immutable';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM learning_intelligence.recommendation r
        JOIN learning_intelligence.profile_snapshot s ON s.id=r.profile_snapshot_id
        JOIN learning_intelligence.learner_profile p ON p.id=s.profile_id
        JOIN learning_intelligence.content_mapping m ON m.id=NEW.mapping_id AND m.release_id=p.release_id
        JOIN learning_intelligence.skill k ON k.id=m.primary_skill_id AND k.release_id=m.release_id
        WHERE r.id=NEW.recommendation_id AND r.status='READY' AND NEW.position<=r.item_count
          AND k.is_active AND jsonb_exists(m.applicable_licenses,r.license_class)
          AND NOT EXISTS (SELECT 1 FROM learning_intelligence.skill child
                          WHERE child.release_id=k.release_id AND child.parent_id=k.id)
    ) THEN
        RAISE EXCEPTION 'Recommendation item is outside the locked scope';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_recommendation_item_guard BEFORE INSERT OR UPDATE OR DELETE
ON learning_intelligence.recommendation_item FOR EACH ROW EXECUTE FUNCTION learning_intelligence.guard_recommendation_item();

CREATE FUNCTION learning_intelligence.check_recommendation_items() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE locked_count integer; locked_duration bigint;
BEGIN
    SELECT count(*),coalesce(sum(estimated_duration_ms),0) INTO locked_count,locked_duration
    FROM learning_intelligence.recommendation_item WHERE recommendation_id=NEW.id;
    IF locked_count<>NEW.item_count OR locked_duration<>NEW.estimated_duration_ms THEN
        RAISE EXCEPTION 'Recommendation items do not match the locked count or duration';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER trg_recommendation_complete AFTER INSERT ON learning_intelligence.recommendation
DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION learning_intelligence.check_recommendation_items();
