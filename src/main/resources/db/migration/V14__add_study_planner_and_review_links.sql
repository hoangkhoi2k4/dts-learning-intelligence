CREATE TABLE learning_intelligence.study_goal (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL,
    license_class varchar(16) NOT NULL,
    goal_type varchar(24) NOT NULL CHECK (goal_type IN ('DAILY_PRACTICE','EXAM_PREPARATION')),
    daily_minutes smallint NOT NULL CHECK (daily_minutes>0),
    timezone varchar(64) NOT NULL CHECK (btrim(timezone)<>''),
    status varchar(16) NOT NULL CHECK (status IN ('ACTIVE','ARCHIVED')),
    revision bigint NOT NULL CHECK (revision>0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX uq_study_goal_active
ON learning_intelligence.study_goal(user_id,license_class) WHERE status='ACTIVE';

CREATE TABLE learning_intelligence.study_plan (
    id uuid PRIMARY KEY,
    goal_id uuid NOT NULL REFERENCES learning_intelligence.study_goal(id) ON DELETE RESTRICT,
    policy_id uuid NOT NULL REFERENCES learning_intelligence.learning_policy(id) ON DELETE RESTRICT,
    plan_date date NOT NULL,
    timezone varchar(64) NOT NULL CHECK (btrim(timezone)<>''),
    daily_minutes smallint NOT NULL CHECK (daily_minutes>0),
    revision bigint NOT NULL CHECK (revision>0),
    reason_codes jsonb NOT NULL DEFAULT '[]' CHECK (jsonb_typeof(reason_codes)='array'),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE(goal_id,plan_date)
);

CREATE TABLE learning_intelligence.study_plan_item (
    id uuid PRIMARY KEY,
    plan_id uuid NOT NULL REFERENCES learning_intelligence.study_plan(id) ON DELETE RESTRICT,
    position integer NOT NULL CHECK (position>0),
    domain varchar(16) NOT NULL CHECK (domain IN ('THEORY','SIMULATION')),
    goal varchar(24) NOT NULL CHECK (goal IN ('REVIEW_DUE','REVIEW','REINFORCEMENT','EXPLORATION','MIXED_CHECK')),
    target_skill_codes jsonb NOT NULL CHECK (jsonb_typeof(target_skill_codes)='array'),
    release_id uuid NOT NULL REFERENCES learning_intelligence.knowledge_release(id) ON DELETE RESTRICT,
    estimated_minutes smallint NOT NULL CHECK (estimated_minutes>0),
    requested_count integer NOT NULL CHECK (requested_count BETWEEN 1 AND 50),
    reason_codes jsonb NOT NULL DEFAULT '[]' CHECK (jsonb_typeof(reason_codes)='array'),
    -- Execution supplies the started, completed and abandoned statuses in read projections.
    status varchar(16) NOT NULL CHECK (status IN ('READY','SKIPPED')),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE(plan_id,position),
    CHECK (goal NOT IN ('REVIEW_DUE','REVIEW','REINFORCEMENT') OR jsonb_array_length(target_skill_codes)>0)
);

ALTER TABLE learning_intelligence.recommendation DROP CONSTRAINT ck_recommendation_plan_item_pending;
ALTER TABLE learning_intelligence.recommendation ADD CONSTRAINT fk_recommendation_plan_item
    FOREIGN KEY(plan_item_id) REFERENCES learning_intelligence.study_plan_item(id) ON DELETE RESTRICT;
CREATE INDEX ix_recommendation_plan_history ON learning_intelligence.recommendation(plan_item_id)
    WHERE plan_item_id IS NOT NULL;

CREATE OR REPLACE FUNCTION learning_intelligence.guard_recommendation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='DELETE' THEN
        RAISE EXCEPTION 'Recommendation history is immutable';
    ELSIF TG_OP='UPDATE' THEN
        IF OLD.plan_item_id IS NULL AND NEW.plan_item_id IS NOT NULL
           AND OLD.status='READY' AND NEW.status='READY'
           AND (to_jsonb(NEW)-'plan_item_id') IS NOT DISTINCT FROM (to_jsonb(OLD)-'plan_item_id') THEN
            NULL;
        ELSIF (to_jsonb(NEW)-'status'-'consumed_at') IS DISTINCT FROM (to_jsonb(OLD)-'status'-'consumed_at')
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

    IF NEW.plan_item_id IS NOT NULL AND (TG_OP='INSERT' OR NEW.plan_item_id IS DISTINCT FROM OLD.plan_item_id)
       AND NOT EXISTS (
            SELECT 1 FROM learning_intelligence.study_plan_item i
            JOIN learning_intelligence.study_plan plan ON plan.id=i.plan_id
            JOIN learning_intelligence.study_goal g ON g.id=plan.goal_id
            JOIN learning_intelligence.profile_snapshot s ON s.id=NEW.profile_snapshot_id
            JOIN learning_intelligence.learner_profile p ON p.id=s.profile_id
            JOIN learning_intelligence.knowledge_release r ON r.id=p.release_id
            WHERE i.id=NEW.plan_item_id AND i.status='READY' AND p.user_id=g.user_id
              AND g.license_class=NEW.license_class AND p.release_id=i.release_id AND r.domain=i.domain
              AND NEW.goal=i.goal AND NEW.estimated_duration_ms<=i.estimated_minutes*60000::bigint
       ) THEN
        RAISE EXCEPTION 'Recommendation is outside the study plan scope';
    END IF;
    RETURN NEW;
END;
$$;

ALTER TABLE learning_intelligence.review_application DROP CONSTRAINT ck_review_execution_pending;
ALTER TABLE learning_intelligence.review_application ADD CONSTRAINT fk_review_application_execution
    FOREIGN KEY(execution_id) REFERENCES learning_intelligence.learning_execution(id) ON DELETE RESTRICT;
CREATE INDEX ix_review_application_execution ON learning_intelligence.review_application(execution_id)
    WHERE execution_id IS NOT NULL;
