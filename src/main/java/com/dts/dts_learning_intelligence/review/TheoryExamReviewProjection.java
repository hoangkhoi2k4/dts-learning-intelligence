package com.dts.dts_learning_intelligence.review;

import com.dts.dts_learning_intelligence.ingestion.LearningResultApplyProjection;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;
import java.util.List;
import java.util.UUID;

@Component
@ConditionalOnProperty(prefix="dts.theory-exam-review",name="enabled",havingValue="true")
public class TheoryExamReviewProjection implements LearningResultApplyProjection {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private final JdbcTemplate jdbc;

    public TheoryExamReviewProjection(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Replays the learner's Theory review schedules from verified Practice evidence. */
    @Override
    @Transactional(propagation=Propagation.MANDATORY)
    public void update(Context context) {
        var checkedProfile = jdbc.query("""
                SELECT release_id FROM learning_intelligence.learner_profile
                WHERE id=? AND user_id=? AND scope_type='LICENSE' AND license_class=?
                  AND source_watermark=? AND revision=? AND projection_status='READY'
                """,(r,n) -> r.getObject("release_id",UUID.class),context.profileId(),context.scope().userId(),
                context.scope().license(),context.cutoff(),context.profileRevision());
        if (checkedProfile.size()!=1) throw new IllegalStateException("Review requires the same ready profile revision");
        var active = policy();
        validateNewReview(context,active);
        var seeds = jdbc.query("""
                SELECT DISTINCT ON (m.primary_skill_id)
                    m.primary_skill_id,original.id AS original_sync_id,e.source_outcome_key,
                    e.source_revision,e.id AS evidence_id,original.finalized_at,original.learning_timezone
                FROM learning_intelligence.learning_evidence e
                JOIN learning_intelligence.learning_result_sync s ON s.id=e.sync_id
                JOIN learning_intelligence.learning_result_sync original ON original.id=coalesce(s.target_sync_id,s.id)
                JOIN learning_intelligence.content_mapping m ON m.id=e.mapping_id AND m.release_id=?
                JOIN learning_intelligence.learner_skill_profile skill
                     ON skill.profile_id=? AND skill.skill_id=m.primary_skill_id AND skill.release_id=m.release_id
                WHERE s.status='APPLIED' AND s.user_id=? AND s.applied_seq<=?
                  AND s.source_service='dts-practice' AND s.domain='THEORY' AND s.source_type='THEORY_EXAM'
                  AND s.license_class=? AND s.bank_version=? AND e.is_current AND e.status='VALID'
                  AND e.operation='UPSERT' AND e.outcome IN ('CORRECT','INCORRECT')
                  AND e.identity_status='VERIFIED' AND e.independence_status='VERIFIED'
                  AND original.finalized_at<=? AND e.occurred_at<=?
                ORDER BY m.primary_skill_id,original.finalized_at,e.source_outcome_key,e.source_revision
                """, (r,n) -> new Seed(r.getObject("primary_skill_id",UUID.class),
                r.getObject("original_sync_id",UUID.class),r.getString("source_outcome_key"),
                r.getInt("source_revision"),r.getObject("evidence_id",UUID.class),
                r.getObject("finalized_at",OffsetDateTime.class).toInstant(),r.getString("learning_timezone")),
                checkedProfile.get(0),context.profileId(),context.scope().userId(),context.cutoff(),
                context.scope().license(),context.scope().bankVersion(),
                context.asOf().atOffset(ZoneOffset.UTC),context.asOf().atOffset(ZoneOffset.UTC));

        jdbc.update("""
                UPDATE learning_intelligence.review_schedule
                SET status='ARCHIVED',revision=revision+1,updated_at=transaction_timestamp()
                WHERE profile_id=? AND policy_id<>? AND status<>'ARCHIVED'
                """,context.profileId(),active.id());
        jdbc.update("""
                UPDATE learning_intelligence.review_schedule schedule
                SET status='ARCHIVED',revision=schedule.revision+1,updated_at=transaction_timestamp()
                FROM learning_intelligence.learner_profile previous
                JOIN learning_intelligence.knowledge_release kr ON kr.id=previous.release_id
                WHERE schedule.profile_id=previous.id AND schedule.status<>'ARCHIVED'
                  AND previous.user_id=? AND previous.scope_type='LICENSE' AND previous.license_class=?
                  AND kr.domain='THEORY' AND kr.bank_version=? AND kr.status='RETIRED'
                """,context.scope().userId(),context.scope().license(),context.scope().bankVersion());
        for (Seed seed : seeds) {
            rebuildInitial(context,active,seed);
        }
        jdbc.update("""
                UPDATE learning_intelligence.review_schedule
                SET status='SUSPENDED',source_watermark=?,revision=revision+1,updated_at=transaction_timestamp()
                WHERE profile_id=? AND policy_id=? AND status IN ('ACTIVE','SUSPENDED')
                  AND source_watermark<?
                """,context.cutoff(),context.profileId(),active.id(),context.cutoff());
        requireNewReceipts(context);
    }

    private void validateNewReview(Context context,ActivePolicy active) {
        Boolean invalid=jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM learning_intelligence.learning_result_sync s
                    JOIN learning_intelligence.learning_execution x ON x.source_service=s.source_service
                        AND x.source_session_id=s.source_session_id
                    JOIN learning_intelligence.recommendation r ON r.id=x.recommendation_id
                    JOIN learning_intelligence.recommendation_item ri ON ri.recommendation_id=r.id
                    JOIN learning_intelligence.content_mapping m ON m.id=ri.mapping_id
                    LEFT JOIN learning_intelligence.review_schedule sched ON sched.profile_id=? AND sched.skill_id=m.primary_skill_id
                        AND sched.policy_id=? AND sched.status='ACTIVE'
                    WHERE s.id=? AND s.operation='FINALIZE'
                      AND (r.goal IN ('REVIEW','REVIEW_DUE') OR ri.goal IN ('REVIEW','REVIEW_DUE'))
                      AND (sched.id IS NULL
                          OR x.source_start_payload->'reviewSchedules'->(m.primary_skill_id::text)->>'id' IS DISTINCT FROM sched.id::text
                          OR x.source_start_payload->'reviewSchedules'->(m.primary_skill_id::text)->>'policy' IS DISTINCT FROM sched.policy_id::text
                          OR x.source_start_payload->'reviewSchedules'->(m.primary_skill_id::text)->>'revision' IS DISTINCT FROM sched.revision::text)
                )
                """,Boolean.class,context.profileId(),active.id(),context.syncId());
        if (Boolean.TRUE.equals(invalid)) throw new IllegalStateException("Theory Review schedule changed after start");
    }

    private void requireNewReceipts(Context context) {
        Boolean missing=jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM learning_intelligence.learning_result_sync s
                    JOIN learning_intelligence.learning_execution x ON x.source_service=s.source_service
                        AND x.source_session_id=s.source_session_id
                    JOIN learning_intelligence.recommendation r ON r.id=x.recommendation_id
                    JOIN learning_intelligence.recommendation_item ri ON ri.recommendation_id=r.id
                    JOIN learning_intelligence.content_mapping m ON m.id=ri.mapping_id
                    WHERE s.id=? AND s.operation='FINALIZE'
                      AND (r.goal IN ('REVIEW','REVIEW_DUE') OR ri.goal IN ('REVIEW','REVIEW_DUE'))
                      AND NOT EXISTS (SELECT 1 FROM learning_intelligence.review_application a
                          JOIN learning_intelligence.review_schedule sched ON sched.id=a.schedule_id
                          WHERE a.execution_id=x.id AND a.sync_id=s.id AND sched.profile_id=?
                            AND sched.skill_id=m.primary_skill_id AND a.evaluation_key='REVIEW:'||x.id::text)
                )
                """,Boolean.class,context.syncId(),context.profileId());
        if (Boolean.TRUE.equals(missing)) throw new IllegalStateException("Theory Review receipt missing");
    }

    private void rebuildInitial(Context context, ActivePolicy active, Seed seed) {
        ZoneId zone = ZoneId.of(seed.zone());
        var timeline=new TheoryReviewTimeline().replay(seed.completion(),zone,active.policy(),events(context,active,seed.skill()));
        UUID schedule = jdbc.queryForObject("""
                INSERT INTO learning_intelligence.review_schedule
                    (id,profile_id,skill_id,policy_id,level,next_review_at,timezone,last_reviewed_at,status,revision,source_watermark)
                VALUES (?,?,?,?,?,?,?,?,'ACTIVE',1,?)
                ON CONFLICT (profile_id,skill_id,policy_id) DO UPDATE SET
                    level=excluded.level,next_review_at=excluded.next_review_at,timezone=excluded.timezone,status='ACTIVE',
                    last_reviewed_at=excluded.last_reviewed_at,source_watermark=excluded.source_watermark,revision=review_schedule.revision+1,
                    updated_at=transaction_timestamp()
                RETURNING id
                """,UUID.class,UUID.randomUUID(),context.profileId(),seed.skill(),active.id(),timeline.schedule().level(),
                timeline.schedule().due().atOffset(ZoneOffset.UTC),timeline.zone().getId(),
                timeline.lastReview()==null ? null : timeline.lastReview().atOffset(ZoneOffset.UTC),context.cutoff());
        String summary = encode(Map.of(
                "schemaVersion",1,"evidenceId",seed.evidence().toString(),"sourceOutcomeKey",seed.key(),
                "sourceRevision",seed.revision(),"originalSyncId",seed.originSync().toString(),
                "completion",seed.completion().toString(),"timezone",seed.zone(),
                "policyId",active.id().toString(),"watermark",context.cutoff(),"decision","INITIAL"));
        jdbc.update("""
                INSERT INTO learning_intelligence.review_application
                    (id,schedule_id,sync_id,evaluation_key,decision,evidence_summary,occurred_at,
                     timezone,completion_date,applied_watermark,checksum)
                VALUES (?,?,?,'INITIAL','INITIAL',?::jsonb,?,?,?,?,?)
                ON CONFLICT (schedule_id,evaluation_key) DO NOTHING
                """,UUID.randomUUID(),schedule,seed.originSync(),summary,seed.completion().atOffset(ZoneOffset.UTC),
                seed.zone(),seed.completion().atZone(zone).toLocalDate(),context.cutoff(),digest(summary));

        for (var step : timeline.steps()) {
            var event=step.event();
            if (!event.sync().equals(context.syncId())) continue;
            var change=step.change();
            String evidence=encode(Map.of("schemaVersion",1,"policyId",active.id().toString(),
                    "skillId",seed.skill().toString(),"syncId",event.sync().toString(),
                    "distinctContent",event.facts().stream().map(ReviewEngine.TheoryFact::contentId).distinct().count(),
                    "level",change.schedule().level(),"due",change.schedule().due().toString()));
            jdbc.update("""
                    INSERT INTO learning_intelligence.review_application
                        (id,schedule_id,sync_id,execution_id,evaluation_key,decision,evidence_summary,
                         occurred_at,timezone,completion_date,applied_watermark,checksum)
                    VALUES (?,?,?,?,?,?,?::jsonb,?,?,?,?,?)
                    ON CONFLICT (schedule_id,evaluation_key) DO NOTHING
                    """,UUID.randomUUID(),schedule,event.sync(),event.execution(),event.key(),change.decision().name(),
                    evidence,event.completion().atOffset(ZoneOffset.UTC),event.zone().getId(),
                    event.completion().atZone(event.zone()).toLocalDate(),context.cutoff(),digest(evidence));
        }
    }

    private List<TheoryReviewTimeline.Event> events(Context context,ActivePolicy active,UUID skill) {
        var rows=jdbc.query("""
                SELECT DISTINCT x.id,s.id AS sync_id,s.finalized_at,x.learning_timezone
                FROM learning_intelligence.learning_execution x
                JOIN learning_intelligence.recommendation r ON r.id=x.recommendation_id
                JOIN learning_intelligence.profile_snapshot ps ON ps.id=r.profile_snapshot_id
                JOIN learning_intelligence.learner_profile p ON p.id=ps.profile_id
                JOIN learning_intelligence.learning_result_sync s ON s.source_service=x.source_service
                    AND s.source_session_id=x.source_session_id AND s.operation='FINALIZE'
                WHERE p.id=? AND s.user_id=p.user_id AND s.domain='THEORY' AND s.status='APPLIED'
                  AND s.bank_version=? AND s.license_class=? AND s.applied_seq<=? AND s.finalized_at<=?
                  AND x.source_start_payload->'reviewSchedules'->(?::text)->>'policy'=?::text
                  AND (s.id=? OR (x.status='COMPLETED' AND EXISTS (SELECT 1
                       FROM learning_intelligence.review_application a
                       JOIN learning_intelligence.review_schedule sched ON sched.id=a.schedule_id
                       WHERE a.execution_id=x.id AND a.sync_id=s.id AND sched.profile_id=p.id AND sched.skill_id=?)))
                """,(r,n) -> new ReviewSession(r.getObject(1,UUID.class),r.getObject(2,UUID.class),
                r.getObject(3,OffsetDateTime.class).toInstant(),ZoneId.of(r.getString(4))),
                context.profileId(),context.scope().bankVersion(),context.scope().license(),context.cutoff(),
                context.asOf().atOffset(ZoneOffset.UTC),skill,active.id(),context.syncId(),skill);
        return rows.stream().map(event -> new TheoryReviewTimeline.Event("REVIEW:"+event.id(),event.sync(),event.id(),
                event.at(),event.zone(),facts(context,event,skill))).toList();
    }

    private List<ReviewEngine.TheoryFact> facts(Context context,ReviewSession event,UUID skill) {
        return jdbc.query("""
                SELECT m.source_content_id,latest.outcome,latest.independence_status,latest.operation,latest.identity_status
                FROM learning_intelligence.learning_execution x
                JOIN learning_intelligence.recommendation r ON r.id=x.recommendation_id
                JOIN learning_intelligence.recommendation_item ri ON ri.recommendation_id=r.id
                JOIN learning_intelligence.content_mapping m ON m.id=ri.mapping_id AND m.primary_skill_id=?
                LEFT JOIN LATERAL (
                    SELECT e.outcome,e.independence_status,e.operation,e.identity_status
                    FROM learning_intelligence.learning_evidence e
                    JOIN learning_intelligence.learning_result_sync s ON s.id=e.sync_id
                    WHERE (s.id=? OR s.target_sync_id=?) AND s.status='APPLIED' AND s.applied_seq<=?
                      AND e.mapping_id=m.id AND e.source_content_id=m.source_content_id
                    ORDER BY e.source_revision DESC,s.applied_seq DESC LIMIT 1
                ) latest ON true
                WHERE x.id=? AND (r.goal IN ('REVIEW','REVIEW_DUE') OR ri.goal IN ('REVIEW','REVIEW_DUE'))
                ORDER BY ri.position
                """,(r,n) -> {
            String outcome=r.getString(2);
            boolean usable="UPSERT".equals(r.getString(4)) && "VERIFIED".equals(r.getString(5));
            return new ReviewEngine.TheoryFact(r.getObject(1,UUID.class),
                    usable && "VERIFIED".equals(r.getString(3)),
                    usable && outcome!=null ? ReviewEngine.Outcome.valueOf(outcome) : null);
        },skill,event.sync(),event.sync(),context.cutoff(),event.id());
    }

    private record ReviewSession(UUID id,UUID sync,Instant at,ZoneId zone) {}

    private ActivePolicy policy() {
        var rows = jdbc.query("""
                SELECT id,parameters::text AS parameters,checksum
                FROM learning_intelligence.learning_policy
                WHERE domain='THEORY' AND policy_type='REVIEW' AND status='ACTIVE' FOR SHARE
                """,(r,n) -> new PolicyRow(r.getObject("id",UUID.class),r.getString("parameters"),r.getString("checksum")));
        if (rows.size()!=1) throw new IllegalStateException("No active Review policy for Theory");
        var row = rows.get(0);
        try {
            var policy = JSON.readValue(row.parameters(),ReviewPolicy.class);
            if (!digest(encode(JSON.convertValue(policy,Object.class))).equals(row.checksum())) {
                throw new IllegalStateException("Review policy checksum mismatch");
            }
            return new ActivePolicy(row.id(),policy);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid Review policy parameters",e);
        }
    }

    private static String encode(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to encode Review data",e);
        }
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable",e);
        }
    }

    private record Seed(UUID skill, UUID originSync, String key, int revision, UUID evidence,
                        Instant completion, String zone) {}
    private record PolicyRow(UUID id, String parameters, String checksum) {}
    private record ActivePolicy(UUID id, ReviewPolicy policy) {}
}
