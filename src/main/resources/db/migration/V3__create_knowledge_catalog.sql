CREATE TABLE learning_intelligence.knowledge_release (
    id uuid PRIMARY KEY,
    domain varchar(16) NOT NULL CHECK (domain IN ('THEORY', 'SIMULATION')),
    bank_version varchar(64) NOT NULL CHECK (btrim(bank_version) <> ''),
    scoring_version varchar(64),
    taxonomy_version varchar(64) NOT NULL CHECK (btrim(taxonomy_version) <> ''),
    mapping_version varchar(64) NOT NULL CHECK (btrim(mapping_version) <> ''),
    taxonomy_hash char(64) NOT NULL CHECK (taxonomy_hash ~ '^[0-9a-f]{64}$'),
    mapping_hash char(64) NOT NULL CHECK (mapping_hash ~ '^[0-9a-f]{64}$'),
    source_hash char(64) NOT NULL CHECK (source_hash ~ '^[0-9a-f]{64}$'),
    status varchar(16) NOT NULL CHECK (status IN ('DRAFT', 'APPROVED', 'PUBLISHED', 'RETIRED')),
    revision bigint NOT NULL CHECK (revision > 0),
    validated_revision bigint CHECK (validated_revision > 0 AND validated_revision <= revision),
    created_by uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL,
    approved_by uuid,
    approved_at timestamptz,
    published_by uuid,
    published_at timestamptz,
    compatibility jsonb NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(compatibility) = 'object'),
    CONSTRAINT uq_knowledge_release_version UNIQUE NULLS NOT DISTINCT
        (domain, bank_version, scoring_version, taxonomy_version, mapping_version),
    CONSTRAINT ck_knowledge_release_scoring CHECK (
        (domain = 'THEORY' AND scoring_version IS NULL)
        OR (domain = 'SIMULATION' AND scoring_version IS NOT NULL AND btrim(scoring_version) <> '')
    ),
    CONSTRAINT ck_knowledge_release_approval CHECK (
        (status = 'DRAFT' AND approved_by IS NULL AND approved_at IS NULL)
        OR (status <> 'DRAFT' AND approved_by IS NOT NULL AND approved_by <> created_by
            AND approved_at IS NOT NULL AND validated_revision IS NOT NULL AND validated_revision = revision)
    ),
    CONSTRAINT ck_knowledge_release_publication CHECK (
        (status IN ('DRAFT', 'APPROVED') AND published_by IS NULL AND published_at IS NULL)
        OR (status IN ('PUBLISHED', 'RETIRED') AND published_by IS NOT NULL AND published_at >= approved_at
            AND published_at IS NOT NULL)
    )
);

CREATE UNIQUE INDEX uq_published_knowledge_release
    ON learning_intelligence.knowledge_release (domain, bank_version, scoring_version)
    NULLS NOT DISTINCT WHERE status = 'PUBLISHED';

CREATE TABLE learning_intelligence.skill (
    id uuid PRIMARY KEY,
    release_id uuid NOT NULL REFERENCES learning_intelligence.knowledge_release (id),
    skill_code varchar(64) NOT NULL CHECK (btrim(skill_code) <> ''),
    skill_name varchar(255) NOT NULL CHECK (btrim(skill_name) <> ''),
    parent_id uuid CHECK (parent_id <> id),
    sort_order integer NOT NULL,
    is_active boolean NOT NULL,
    description text NOT NULL,
    inclusion_criteria text NOT NULL,
    exclusion_criteria text NOT NULL,
    UNIQUE (release_id, skill_code),
    UNIQUE (release_id, id),
    FOREIGN KEY (release_id, parent_id) REFERENCES learning_intelligence.skill (release_id, id)
);

CREATE TABLE learning_intelligence.content_mapping (
    id uuid PRIMARY KEY,
    release_id uuid NOT NULL REFERENCES learning_intelligence.knowledge_release (id),
    primary_skill_id uuid NOT NULL,
    source_content_id uuid NOT NULL,
    source_number integer NOT NULL CHECK (source_number > 0),
    practice_question_id integer CHECK (practice_question_id > 0),
    theory_chapter_id uuid,
    simulation_chapter_id integer CHECK (simulation_chapter_id > 0),
    applicable_licenses jsonb CHECK (
        jsonb_typeof(applicable_licenses) = 'array'
        AND NOT jsonb_path_exists(applicable_licenses, '$[*] ? (@.type() != "string")')
    ),
    critical_licenses jsonb CHECK (
        jsonb_typeof(critical_licenses) = 'array'
        AND NOT jsonb_path_exists(critical_licenses, '$[*] ? (@.type() != "string")')
    ),
    is_critical boolean,
    content_version varchar(64),
    source_content_hash char(64) NOT NULL CHECK (source_content_hash ~ '^[0-9a-f]{64}$'),
    reviewed_by uuid,
    reviewed_at timestamptz,
    CHECK ((reviewed_by IS NULL) = (reviewed_at IS NULL)),
    CHECK (critical_licenses <@ applicable_licenses),
    UNIQUE (release_id, source_content_id),
    UNIQUE (release_id, source_number),
    UNIQUE (release_id, practice_question_id),
    UNIQUE (release_id, id),
    FOREIGN KEY (release_id, primary_skill_id) REFERENCES learning_intelligence.skill (release_id, id)
);

CREATE TABLE learning_intelligence.mapping_secondary (
    release_id uuid NOT NULL,
    mapping_id uuid NOT NULL,
    skill_id uuid NOT NULL,
    PRIMARY KEY (mapping_id, skill_id),
    FOREIGN KEY (release_id, mapping_id) REFERENCES learning_intelligence.content_mapping (release_id, id),
    FOREIGN KEY (release_id, skill_id) REFERENCES learning_intelligence.skill (release_id, id)
);

CREATE FUNCTION learning_intelligence.require_draft_knowledge_release() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    target_release uuid;
    release_status varchar;
    release_domain varchar;
BEGIN
    IF TG_OP = 'UPDATE' AND NEW.release_id <> OLD.release_id THEN
        RAISE EXCEPTION 'Knowledge rows cannot move between releases';
    END IF;
    IF TG_OP = 'DELETE' THEN
        target_release := OLD.release_id;
    ELSE
        target_release := NEW.release_id;
    END IF;

    SELECT status, domain INTO release_status, release_domain
    FROM learning_intelligence.knowledge_release WHERE id = target_release FOR UPDATE;

    IF release_status IS DISTINCT FROM 'DRAFT' THEN
        RAISE EXCEPTION 'Only a draft knowledge release can be edited';
    END IF;
    IF TG_OP = 'DELETE' THEN RETURN OLD; END IF;

    IF TG_TABLE_NAME = 'content_mapping' THEN
        IF release_domain = 'THEORY' AND (
            NEW.practice_question_id IS NULL OR NEW.simulation_chapter_id IS NOT NULL
            OR NEW.applicable_licenses IS NULL OR NEW.critical_licenses IS NULL
        ) THEN
            RAISE EXCEPTION 'Theory mapping requires Practice identity and license data';
        ELSIF release_domain = 'SIMULATION' AND (
            NEW.practice_question_id IS NOT NULL OR NEW.theory_chapter_id IS NOT NULL
            OR NEW.applicable_licenses IS NOT NULL OR NEW.critical_licenses IS NOT NULL
        ) THEN
            RAISE EXCEPTION 'Simulation mapping uses the simulation source contract';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_draft_skill BEFORE INSERT OR UPDATE OR DELETE ON learning_intelligence.skill
FOR EACH ROW EXECUTE FUNCTION learning_intelligence.require_draft_knowledge_release();

CREATE TRIGGER trg_draft_content_mapping BEFORE INSERT OR UPDATE OR DELETE ON learning_intelligence.content_mapping
FOR EACH ROW EXECUTE FUNCTION learning_intelligence.require_draft_knowledge_release();

CREATE TRIGGER trg_draft_mapping_secondary BEFORE INSERT OR UPDATE OR DELETE ON learning_intelligence.mapping_secondary
FOR EACH ROW EXECUTE FUNCTION learning_intelligence.require_draft_knowledge_release();

CREATE FUNCTION learning_intelligence.protect_knowledge_release() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'DRAFT' THEN
            RAISE EXCEPTION 'Knowledge releases must start as drafts';
        END IF;
        RETURN NEW;
    END IF;

    IF TG_OP = 'DELETE' THEN
        IF OLD.status <> 'DRAFT' THEN
            RAISE EXCEPTION 'Only draft knowledge releases can be deleted';
        END IF;
        RETURN OLD;
    END IF;

    IF NEW.id <> OLD.id OR NEW.created_by <> OLD.created_by OR NEW.created_at <> OLD.created_at
       OR NEW.domain <> OLD.domain OR NEW.revision < OLD.revision THEN
        RAISE EXCEPTION 'Invalid knowledge release identity or revision change';
    END IF;

    IF OLD.status = 'DRAFT' AND NEW.status = 'DRAFT' THEN
        RETURN NEW;
    END IF;

    IF NOT (
        (OLD.status = 'DRAFT' AND NEW.status = 'APPROVED')
        OR (OLD.status = 'APPROVED' AND NEW.status = 'PUBLISHED')
        OR (OLD.status = 'PUBLISHED' AND NEW.status = 'RETIRED')
    ) THEN
        RAISE EXCEPTION 'Invalid knowledge release transition';
    END IF;

    IF (to_jsonb(NEW) - ARRAY['status','updated_at','approved_by','approved_at','published_by','published_at'])
       IS DISTINCT FROM
       (to_jsonb(OLD) - ARRAY['status','updated_at','approved_by','approved_at','published_by','published_at'])
       OR (OLD.status <> 'DRAFT' AND (
           NEW.approved_by IS DISTINCT FROM OLD.approved_by OR NEW.approved_at IS DISTINCT FROM OLD.approved_at
       ))
       OR (OLD.status = 'PUBLISHED' AND (
           NEW.published_by IS DISTINCT FROM OLD.published_by OR NEW.published_at IS DISTINCT FROM OLD.published_at
       )) THEN
        RAISE EXCEPTION 'Knowledge release content or audit changed during transition';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_protect_knowledge_release BEFORE INSERT OR UPDATE OR DELETE ON learning_intelligence.knowledge_release
FOR EACH ROW EXECUTE FUNCTION learning_intelligence.protect_knowledge_release();
