CREATE OR REPLACE FUNCTION learning_intelligence.guard_recommendation_item() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP<>'INSERT' THEN
        RAISE EXCEPTION 'Recommendation items are immutable';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM learning_intelligence.recommendation r
        JOIN learning_intelligence.profile_snapshot s ON s.id=r.profile_snapshot_id
        JOIN learning_intelligence.learner_profile p ON p.id=s.profile_id
        JOIN learning_intelligence.knowledge_release kr ON kr.id=p.release_id
        JOIN learning_intelligence.content_mapping m ON m.id=NEW.mapping_id AND m.release_id=p.release_id
        JOIN learning_intelligence.skill k ON k.id=m.primary_skill_id AND k.release_id=m.release_id
        WHERE r.id=NEW.recommendation_id AND r.status='READY' AND NEW.position<=r.item_count
          AND k.is_active
          AND ((kr.domain='THEORY' AND jsonb_exists(m.applicable_licenses,r.license_class))
            OR (kr.domain='SIMULATION' AND m.applicable_licenses IS NULL
                AND p.scope_type='LICENSE' AND p.license_class=r.license_class))
          AND NOT EXISTS (SELECT 1 FROM learning_intelligence.skill child
                          WHERE child.release_id=k.release_id AND child.parent_id=k.id)
    ) THEN
        RAISE EXCEPTION 'Recommendation item is outside the locked scope';
    END IF;
    RETURN NEW;
END;
$$;
