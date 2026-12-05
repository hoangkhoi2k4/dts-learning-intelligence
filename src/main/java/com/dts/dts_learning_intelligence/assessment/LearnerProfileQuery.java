package com.dts.dts_learning_intelligence.assessment;

import com.dts.dts_learning_intelligence.ingestion.SimulationSourceHashes;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@ConditionalOnProperty(prefix = "dts.learner-profile", name = "enabled", havingValue = "true")
public class LearnerProfileQuery {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<Map<String,Object>>> SKILLS = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private final String bank;

    public LearnerProfileQuery(JdbcTemplate jdbc, @Value("${dts.learner-profile.theory-bank}") String bank) {
        this.jdbc = jdbc;
        this.bank = bank;
    }

    public record View(String domain, String scopeType, String licenseClass, String bankVersion, UUID releaseId,
                       UUID assessmentPolicyId, String assessmentPolicyVersion, UUID profileId,
                       Long revision, Long cutoff, String asOf, String projectionStatus, String availability,
                       List<Map<String,Object>> skills) {}

    public View simulationUnavailable(String license) {
        return new View("SIMULATION",null,license,null,null,null,null,null,null,null,null,null,
                "SIMULATION_SCOPE_UNVERIFIED",List.of());
    }

    public View theory(UUID user, String license) {
        return read(user,license,"THEORY",bank,null);
    }

    private record SimulationRelease(UUID id,String hash,String bank,String scoring) {}

    public View simulation(UUID user,String license) {
        var releases=jdbc.query("""
                SELECT id,source_hash,bank_version,scoring_version
                FROM learning_intelligence.knowledge_release
                WHERE domain='SIMULATION' AND status='PUBLISHED'
                """,(r,n)->new SimulationRelease(r.getObject(1,UUID.class),r.getString(2),r.getString(3),r.getString(4)))
                .stream().filter(r->SimulationSourceHashes.manifestFor(r.id(),r.hash(),r.bank(),r.scoring()).isPresent()).toList();
        if (releases.size()!=1) return simulationUnavailable(license);
        var release=releases.get(0);
        return read(user,license,"SIMULATION",release.bank(),release.id());
    }

    private View read(UUID user,String license,String domain,String bank,UUID release) {
        return jdbc.queryForObject("""
                WITH requested AS (SELECT ?::uuid AS user_id,?::varchar AS license,?::varchar AS bank,
                    ?::varchar AS domain,?::uuid AS exact_release),
                scoped AS (
                    SELECT q.*, r.id AS release_id,a.id AS policy_id,a.version AS policy_version,
                           p.id AS profile_id,p.revision,p.source_watermark,p.as_of_at,
                           CASE WHEN p.projection_status='READY' AND (
                                (p.as_of_at AT TIME ZONE 'UTC')::date<(statement_timestamp() AT TIME ZONE 'UTC')::date
                                OR EXISTS (SELECT 1 FROM learning_intelligence.learning_result_sync e
                                         WHERE e.user_id=q.user_id AND e.status='APPLIED'
                                           AND e.domain=q.domain AND e.bank_version=q.bank AND e.license_class=q.license
                                           AND e.applied_seq>p.source_watermark)
                           ) THEN 'STALE' ELSE p.projection_status END AS projection_status
                    FROM requested q
                    LEFT JOIN learning_intelligence.knowledge_release r ON r.domain=q.domain
                       AND r.bank_version=q.bank AND r.status='PUBLISHED'
                       AND (q.exact_release IS NULL OR r.id=q.exact_release)
                    LEFT JOIN learning_intelligence.learning_policy a ON a.domain=q.domain
                       AND a.status='ACTIVE' AND a.policy_type='ASSESSMENT'
                    LEFT JOIN learning_intelligence.learner_profile p ON p.user_id=q.user_id
                       AND p.release_id=r.id AND p.assessment_policy_id=a.id
                       AND p.scope_type='LICENSE' AND p.license_class=q.license
                )
                SELECT x.*,
                    CASE
                        WHEN release_id IS NULL OR policy_id IS NULL THEN 'CONFIGURATION_UNAVAILABLE'
                        WHEN projection_status='READY' THEN 'AVAILABLE'
                        WHEN projection_status IS NOT NULL
                             OR EXISTS (SELECT 1 FROM learning_intelligence.learning_result_sync e
                                        WHERE e.user_id=x.user_id AND e.domain=x.domain
                                          AND e.license_class=x.license AND e.bank_version=x.bank) THEN 'PROFILE_PENDING'
                        ELSE 'NO_LEARNING_DATA'
                    END AS availability,
                    CASE WHEN projection_status='READY' THEN (
                        SELECT jsonb_agg(jsonb_build_object('id',k.id,'code',k.skill_code,
                                   'name',k.skill_name,'parentId',k.parent_id,'metrics',to_jsonb(s)
                                       - 'profile_id' - 'release_id' - 'skill_id' - 'evaluated_at')
                                   ORDER BY k.sort_order,k.skill_code)
                        FROM learning_intelligence.learner_skill_profile s
                        JOIN learning_intelligence.skill k ON k.release_id=s.release_id AND k.id=s.skill_id
                        WHERE s.profile_id=x.profile_id
                    )::text END AS skills
                FROM scoped x
                """,(rs,n) -> {
            long revision = rs.getLong("revision");
            OffsetDateTime at = rs.getObject("as_of_at",OffsetDateTime.class);
            return new View(domain,"LICENSE",license,bank,rs.getObject("release_id",UUID.class),
                    rs.getObject("policy_id",UUID.class),rs.getString("policy_version"),
                    rs.getObject("profile_id",UUID.class),revision == 0 ? null : revision,
                    revision == 0 ? null : rs.getLong("source_watermark"),at == null ? null : at.toInstant().toString(),
                    rs.getString("projection_status"),rs.getString("availability"),readSkills(rs.getString("skills")));
        },user,license,bank,domain,release);
    }

    private static List<Map<String,Object>> readSkills(String json) {
        if (json == null) return List.of();
        try {
            return JSON.readValue(json,SKILLS);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid skill profile projection",e);
        }
    }
}
