package com.dts.dts_learning_intelligence.review;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

@Service
@ConditionalOnProperty(prefix="dts.theory-exam-review",name="enabled",havingValue="true")
public class DueReviewQuery {
    private final JdbcTemplate jdbc;
    private final String bank;


    public DueReviewQuery(JdbcTemplate jdbc, @Value("${dts.learner-profile.theory-bank}") String bank) {
        if (bank.isBlank() || bank.length()>64) throw new IllegalArgumentException("Invalid Theory review bank");
        this.jdbc = jdbc;
        this.bank = bank;
    }

    public record Item(UUID scheduleId, UUID skillId, String skillCode, String skillName,
                       UUID profileId, long profileRevision, UUID releaseId, UUID reviewPolicyId,
                       long scheduleRevision, int level, String dueAt, String timezone) {}
    public record Result(String domain, String licenseClass, String availability, List<Item> items) {}

    public Result theory(UUID user, String license, Instant dueBefore, int limit) {
        if (limit<1 || limit>50) throw new IllegalArgumentException("Invalid due review limit");
        var rows = jdbc.query("""
                WITH request AS (
                    SELECT ?::uuid AS user_id,?::varchar AS license,?::varchar AS bank,
                           ?::timestamptz AS due_at
                ), scope AS (
                    SELECT request.*,r.id AS release_id,a.id AS assessment_policy_id,b.id AS review_policy_id,
                           p.id AS profile_id,p.revision AS profile_revision,p.source_watermark,
                           CASE
                               WHEN r.id IS NULL OR a.id IS NULL OR b.id IS NULL THEN 'CONFIGURATION_UNAVAILABLE'
                               WHEN p.id IS NULL THEN 'PROFILE_UNAVAILABLE'
                               WHEN p.projection_status<>'READY' OR
                                    (p.as_of_at AT TIME ZONE 'UTC')::date<>(statement_timestamp() AT TIME ZONE 'UTC')::date OR
                                    EXISTS (SELECT 1 FROM learning_intelligence.learning_result_sync sync
                                            WHERE sync.user_id=request.user_id AND sync.status='APPLIED'
                                              AND sync.domain='THEORY' AND sync.license_class=request.license
                                              AND sync.bank_version=request.bank AND sync.applied_seq>p.source_watermark)
                                    THEN 'PROFILE_PENDING'
                               ELSE 'AVAILABLE'
                           END AS availability
                    FROM request
                    LEFT JOIN learning_intelligence.knowledge_release r ON r.status='PUBLISHED'
                         AND r.domain='THEORY' AND r.bank_version=request.bank
                    LEFT JOIN learning_intelligence.learning_policy a ON a.domain='THEORY'
                         AND a.policy_type='ASSESSMENT' AND a.status='ACTIVE'
                    LEFT JOIN learning_intelligence.learning_policy b ON b.domain='THEORY'
                         AND b.policy_type='REVIEW' AND b.status='ACTIVE'
                    LEFT JOIN learning_intelligence.learner_profile p ON p.user_id=request.user_id
                         AND p.license_class=request.license AND p.scope_type='LICENSE'
                         AND p.release_id=r.id AND p.assessment_policy_id=a.id
                )
                SELECT scope.availability,scope.release_id,scope.review_policy_id,scope.profile_id,scope.profile_revision,
                       due.id,due.skill_id,due.skill_code,due.skill_name,due.revision,due.level,due.next_review_at,due.timezone
                FROM scope
                LEFT JOIN LATERAL (
                    SELECT s.*,k.skill_code,k.skill_name
                    FROM learning_intelligence.review_schedule s
                    JOIN learning_intelligence.skill k ON k.id=s.skill_id AND k.release_id=scope.release_id AND k.is_active
                    WHERE scope.availability='AVAILABLE' AND s.profile_id=scope.profile_id
                      AND s.policy_id=scope.review_policy_id AND s.status='ACTIVE'
                      AND s.source_watermark<=scope.source_watermark AND s.next_review_at<=scope.due_at
                      AND NOT EXISTS (SELECT 1 FROM learning_intelligence.learning_result_sync applied
                          WHERE applied.user_id=scope.user_id AND applied.status='APPLIED'
                            AND applied.domain='THEORY' AND applied.license_class=scope.license
                            AND applied.bank_version=scope.bank AND applied.applied_seq>s.source_watermark)
                    ORDER BY s.next_review_at,s.id LIMIT ?
                ) due ON true
                ORDER BY due.next_review_at,due.id
                """,(r,n) -> {
            UUID id = r.getObject("id",UUID.class);
            Item item = id==null ? null : new Item(id,r.getObject("skill_id",UUID.class),r.getString("skill_code"),
                    r.getString("skill_name"),r.getObject("profile_id",UUID.class),r.getLong("profile_revision"),
                    r.getObject("release_id",UUID.class),r.getObject("review_policy_id",UUID.class),r.getLong("revision"),
                    r.getInt("level"),r.getObject("next_review_at",OffsetDateTime.class).toInstant().toString(),
                    r.getString("timezone"));
            return new Row(r.getString("availability"),item);
        },user,license,bank,dueBefore.atOffset(ZoneOffset.UTC),limit);
        return new Result("THEORY",license,rows.get(0).availability(),
                rows.stream().map(Row::item).filter(java.util.Objects::nonNull).toList());
    }

    public Result simulation(UUID user,String license,Instant dueBefore,int limit) {
        if (limit<1 || limit>50) throw new IllegalArgumentException("Invalid due review limit");
        var scopes=jdbc.query("""
                SELECT p.id,p.revision,kr.id,kr.source_hash,kr.bank_version,kr.scoring_version,rp.id
                FROM learning_intelligence.learner_profile p
                JOIN learning_intelligence.knowledge_release kr ON kr.id=p.release_id
                JOIN learning_intelligence.learning_policy a ON a.id=p.assessment_policy_id
                    AND a.status='ACTIVE' AND a.domain='SIMULATION' AND a.policy_type='ASSESSMENT'
                JOIN learning_intelligence.learning_policy rp ON rp.domain='SIMULATION'
                    AND rp.policy_type='REVIEW' AND rp.status='ACTIVE'
                WHERE kr.domain='SIMULATION' AND kr.status='PUBLISHED'
                  AND p.user_id=? AND p.scope_type='LICENSE' AND p.license_class=? AND p.projection_status='READY'
                LIMIT 2
                """,(r,n) -> new SimulationScope(r.getObject(1,UUID.class),r.getLong(2),r.getObject(3,UUID.class),
                r.getString(4),r.getString(5),r.getString(6),r.getObject(7,UUID.class)),user,license);
        if (scopes.isEmpty()) return simulationWithoutReadyProfile(user,license);
        if (scopes.size()!=1) return new Result("SIMULATION",license,"CONFIGURATION_UNAVAILABLE",List.of());
        var scope=scopes.get(0);
        if (com.dts.dts_learning_intelligence.ingestion.SimulationSourceHashes.manifestFor(
                scope.release(),scope.hash(),scope.bank(),scope.scoring()).isEmpty()) {
            return new Result("SIMULATION",license,"SIMULATION_SCOPE_UNVERIFIED",List.of());
        }
        var rows=jdbc.query("""
                SELECT s.id,s.skill_id,k.skill_code,k.skill_name,s.revision,s.level,s.next_review_at,s.timezone
                FROM learning_intelligence.review_schedule s
                JOIN learning_intelligence.skill k ON k.id=s.skill_id AND k.release_id=? AND k.is_active
                WHERE s.profile_id=? AND s.policy_id=? AND s.status='ACTIVE' AND s.next_review_at<=?
                ORDER BY s.next_review_at,s.id LIMIT ?
                """,(r,n) -> new Item(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getString(3),r.getString(4),
                scope.profile(),scope.revision(),scope.release(),scope.reviewPolicy(),r.getLong(5),r.getInt(6),
                r.getObject(7,OffsetDateTime.class).toInstant().toString(),r.getString(8)),scope.release(),scope.profile(),
                scope.reviewPolicy(),dueBefore.atOffset(ZoneOffset.UTC),limit);
        return new Result("SIMULATION",license,"AVAILABLE",rows);
    }

    private Result simulationWithoutReadyProfile(UUID user,String license) {
        var candidates=jdbc.query("""
                SELECT p.id,p.revision,kr.id,kr.source_hash,kr.bank_version,kr.scoring_version,rp.id
                FROM learning_intelligence.knowledge_release kr
                JOIN learning_intelligence.learning_policy a ON a.domain='SIMULATION'
                    AND a.policy_type='ASSESSMENT' AND a.status='ACTIVE'
                JOIN learning_intelligence.learning_policy rp ON rp.domain='SIMULATION'
                    AND rp.policy_type='REVIEW' AND rp.status='ACTIVE'
                LEFT JOIN learning_intelligence.learner_profile p ON p.release_id=kr.id
                    AND p.assessment_policy_id=a.id AND p.user_id=?
                    AND p.scope_type='LICENSE' AND p.license_class=?
                WHERE kr.domain='SIMULATION' AND kr.status='PUBLISHED'
                """,(r,n) -> new SimulationScope(r.getObject(1,UUID.class),r.getLong(2),r.getObject(3,UUID.class),
                r.getString(4),r.getString(5),r.getString(6),r.getObject(7,UUID.class)),user,license);
        if (candidates.isEmpty()) return new Result("SIMULATION",license,"CONFIGURATION_UNAVAILABLE",List.of());

        var verified=candidates.stream().filter(candidate -> com.dts.dts_learning_intelligence.ingestion.SimulationSourceHashes
                .manifestFor(candidate.release(),candidate.hash(),candidate.bank(),candidate.scoring()).isPresent()).toList();
        if (verified.isEmpty()) return new Result("SIMULATION",license,"SIMULATION_SCOPE_UNVERIFIED",List.of());
        if (verified.size()!=1) return new Result("SIMULATION",license,"CONFIGURATION_UNAVAILABLE",List.of());
        String availability=verified.get(0).profile()==null ? "PROFILE_UNAVAILABLE" : "PROFILE_PENDING";
        return new Result("SIMULATION",license,availability,List.of());
    }

    private record SimulationScope(UUID profile,long revision,UUID release,String hash,String bank,
                                   String scoring,UUID reviewPolicy) {}

    private record Row(String availability, Item item) {}
}
