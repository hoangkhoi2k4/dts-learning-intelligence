CREATE FUNCTION learning_intelligence.protect_validated_knowledge_draft() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    target_id uuid;
    validated bigint;
BEGIN
    IF TG_OP = 'DELETE' THEN target_id := OLD.release_id;
    ELSE target_id := NEW.release_id;
    END IF;

    SELECT validated_revision INTO validated
    FROM learning_intelligence.knowledge_release WHERE id = target_id FOR UPDATE;

    IF validated IS NOT NULL THEN
        RAISE EXCEPTION 'Validated knowledge rows cannot be edited without a new revision';
    END IF;

    IF TG_OP = 'DELETE' THEN RETURN OLD; END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_validated_skill BEFORE INSERT OR UPDATE OR DELETE ON learning_intelligence.skill
FOR EACH ROW EXECUTE FUNCTION learning_intelligence.protect_validated_knowledge_draft();

CREATE TRIGGER trg_validated_mapping BEFORE INSERT OR UPDATE OR DELETE ON learning_intelligence.content_mapping
FOR EACH ROW EXECUTE FUNCTION learning_intelligence.protect_validated_knowledge_draft();

CREATE TRIGGER trg_validated_secondary BEFORE INSERT OR UPDATE OR DELETE ON learning_intelligence.mapping_secondary
FOR EACH ROW EXECUTE FUNCTION learning_intelligence.protect_validated_knowledge_draft();

CREATE FUNCTION learning_intelligence.require_new_draft_revision() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.status = 'DRAFT' AND NEW.status = 'DRAFT' AND OLD.validated_revision IS NOT NULL
       AND (to_jsonb(NEW) - 'updated_at') IS DISTINCT FROM (to_jsonb(OLD) - 'updated_at')
       AND (NEW.revision <= OLD.revision OR NEW.validated_revision IS NOT NULL) THEN
        RAISE EXCEPTION 'Changing a validated draft requires advancing and invalidating its revision';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_knowledge_draft_revision BEFORE UPDATE ON learning_intelligence.knowledge_release
FOR EACH ROW EXECUTE FUNCTION learning_intelligence.require_new_draft_revision();
