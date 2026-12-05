-- New AI schema alongside the reviewed legacy public schema.
CREATE SCHEMA learning_intelligence;
CREATE TABLE learning_intelligence.learning_policy (
    id uuid PRIMARY KEY,
    domain varchar(16) NOT NULL CHECK (domain IN ('THEORY','SIMULATION','COMMON')),
    policy_type varchar(24) NOT NULL CHECK (policy_type IN ('ASSESSMENT','RECOMMENDATION','REVIEW','PLANNER')),
    version varchar(64) NOT NULL CHECK (length(btrim(version)) > 0),
    parameters jsonb NOT NULL CHECK (jsonb_typeof(parameters) = 'object'),
    checksum char(64) NOT NULL CHECK (checksum ~ '^[0-9a-f]{64}$'),
    status varchar(16) NOT NULL CHECK (status IN ('DRAFT','APPROVED','ACTIVE','ARCHIVED')),
    created_by uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    approved_by uuid,
    approved_at timestamptz,
    activated_at timestamptz,
    CONSTRAINT uq_policy_version UNIQUE (domain,policy_type,version),
    CONSTRAINT ck_policy_common CHECK (domain <> 'COMMON' OR policy_type = 'PLANNER'),
    CONSTRAINT ck_policy_approval_pair CHECK ((approved_by IS NULL) = (approved_at IS NULL)),
    CONSTRAINT ck_policy_approved CHECK (status NOT IN ('APPROVED','ACTIVE') OR approved_by IS NOT NULL),
    CONSTRAINT ck_policy_active CHECK (status <> 'ACTIVE' OR activated_at IS NOT NULL),
    CONSTRAINT ck_policy_activation_state CHECK (activated_at IS NULL OR status IN ('ACTIVE','ARCHIVED'))
);
CREATE UNIQUE INDEX uq_policy_active ON learning_intelligence.learning_policy(domain,policy_type) WHERE status = 'ACTIVE';
CREATE FUNCTION learning_intelligence.protect_activated_policy() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.activated_at IS NOT NULL THEN
        IF TG_OP = 'DELETE' THEN
            RAISE EXCEPTION 'Activated policy cannot be deleted';
        END IF;
        IF (to_jsonb(NEW) - 'status') IS DISTINCT FROM (to_jsonb(OLD) - 'status')
            OR (OLD.status = 'ARCHIVED' AND NEW.status <> 'ARCHIVED')
            OR NEW.status NOT IN ('ACTIVE','ARCHIVED') THEN
            RAISE EXCEPTION 'Activated policy is immutable';
        END IF;
    END IF;
    IF TG_OP = 'DELETE' THEN RETURN OLD; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_protect_activated_policy BEFORE UPDATE OR DELETE ON learning_intelligence.learning_policy
FOR EACH ROW EXECUTE FUNCTION learning_intelligence.protect_activated_policy();
