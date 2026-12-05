package com.dts.dts_learning_intelligence.review;

import com.dts.dts_learning_intelligence.ingestion.LearningEvidenceHistory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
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
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Component
@ConditionalOnProperty(prefix="dts.simulation-review",name="enabled",havingValue="true")
public class SimulationReviewProjection {
    private static final ObjectMapper JSON=new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private final ReviewEngine engine=new ReviewEngine();
    private final JdbcTemplate jdbc;
    private final LearningEvidenceHistory history;

    public SimulationReviewProjection(JdbcTemplate jdbc,LearningEvidenceHistory history) {
        this.jdbc=jdbc;
        this.history=history;
    }

    public record Context(UUID executionId,UUID profileId,LearningEvidenceHistory.Scope scope,long cutoff,Instant asOf) {}

    @Transactional(propagation=Propagation.MANDATORY)
    public void initialize(Context context,UUID sync) {
        var active=policy();
        if (active==null) return;
        var rows=jdbc.query("""
                SELECT m.primary_skill_id,s.finalized_at,x.learning_timezone,e.source_outcome_key,e.id
                FROM learning_intelligence.execution_item i
                JOIN learning_intelligence.learning_execution x ON x.id=i.execution_id
                JOIN learning_intelligence.learning_result_sync s ON s.id=i.sync_id
                JOIN learning_intelligence.learning_evidence e ON e.sync_id=s.id
                JOIN learning_intelligence.content_mapping m ON m.id=e.mapping_id
                JOIN learning_intelligence.learner_skill_profile p ON p.profile_id=? AND p.skill_id=m.primary_skill_id
                WHERE i.execution_id=? AND i.sync_id=? AND i.status='APPLIED' AND s.status='APPLIED'
                  AND e.is_current AND e.status='VALID' AND e.identity_status='VERIFIED'
                  AND e.independence_status='VERIFIED' AND e.response_recorded AND e.score IS NOT NULL
                """,(r,n) -> new Seed(r.getObject(1,UUID.class),instant(r.getObject(2,OffsetDateTime.class)),r.getString(3),
                r.getString(4),r.getObject(5,UUID.class)),context.profileId(),context.executionId(),sync);
        for (var row : rows) {
            var zone=ZoneId.of(row.zone());
            var state=engine.initial(row.completion(),zone,active.policy());
            jdbc.update("""
                    UPDATE learning_intelligence.review_schedule
                    SET status='ARCHIVED',updated_at=now(),revision=revision+1
                    WHERE profile_id=? AND skill_id=? AND policy_id<>? AND status<>'ARCHIVED'
                    """,context.profileId(),row.skill(),active.id());
            var created=jdbc.query("""
                    INSERT INTO learning_intelligence.review_schedule
                        (id,profile_id,skill_id,policy_id,level,next_review_at,timezone,status,revision,source_watermark)
                    VALUES (?,?,?,?,1,?,?,'ACTIVE',1,?)
                    ON CONFLICT (profile_id,skill_id,policy_id) DO NOTHING RETURNING id
                    """,(r,n) -> r.getObject(1,UUID.class),UUID.randomUUID(),context.profileId(),row.skill(),active.id(),
                    utc(state.schedule().due()),row.zone(),context.cutoff());
            if (!created.isEmpty()) {
                receipt(created.get(0),sync,null,"INITIAL",state.decision(),row.completion(),zone,context.cutoff(),
                        Map.of("syncId",sync.toString(),"evidenceId",row.evidence().toString(),"sourceOutcomeKey",row.key()));
            }
        }
    }

    @Transactional(propagation=Propagation.MANDATORY)
    public boolean completeReview(Context context) {
        var active=policy();
        if (active==null) return false;
        var subject=playlist(context);
        if (subject==null || subject.syncs().isEmpty() || subject.targets().isEmpty()) return false;
        var key="REVIEW:"+context.executionId();
        var zone=ZoneId.of(subject.zone());
        var checks=new ArrayList<Evaluation>();

        for (UUID skill : subject.targets()) {
            var schedule=schedule(context.profileId(),skill,active.id());
            if (schedule==null) return false;
            var lock=subject.lock().path("reviewSchedules").path(skill.toString());
            if (!schedule.id().toString().equals(lock.path("id").asText())
                    || !active.id().toString().equals(lock.path("policy").asText())) return false;
            if (hasReceipt(schedule.id(),key)) continue;
            if (schedule.revision()!=lock.path("revision").asLong(-1)) return false;
            if (hasLaterReceipt(schedule.id(),subject.completion(),key)) return false;
            var locked=lockedFacts(context.executionId(),skill);
            if (locked.isEmpty()) return false;
            var older=earlierFacts(context,skill,subject,active.policy().simulationWindowDays());
            var change=engine.simulation(new ReviewEngine.Schedule(schedule.level(),schedule.due()),
                    subject.completion(),zone,active.policy(),locked,older);
            checks.add(new Evaluation(schedule,skill,change));
        }

        for (var item : checks) {
            var change=item.change();
            var summary=Map.of("schemaVersion",1,"executionId",context.executionId().toString(),"policyId",active.id().toString(),
                    "anchorSyncId",subject.anchor().toString(),"syncIds",subject.syncs().stream().map(UUID::toString).toList(),
                    "skillId",item.skill().toString(),"levelBefore",item.schedule().level(),"levelAfter",change.schedule().level(),
                    "dueBefore",item.schedule().due().toString(),"dueAfter",change.schedule().due().toString());
            receipt(item.schedule().id(),subject.anchor(),context.executionId(),key,change.decision(),subject.completion(),
                    zone,context.cutoff(),summary);
            jdbc.update("""
                    UPDATE learning_intelligence.review_schedule
                    SET level=?,next_review_at=?,last_reviewed_at=CASE WHEN ? THEN ? ELSE last_reviewed_at END,
                        timezone=CASE WHEN ? THEN ? ELSE timezone END,
                        revision=revision+1,source_watermark=greatest(source_watermark,?),updated_at=now()
                    WHERE id=?
                    """,change.schedule().level(),utc(change.schedule().due()),
                    change.decision()==ReviewEngine.Decision.PASS || change.decision()==ReviewEngine.Decision.FAIL,
                    utc(subject.completion()),
                    change.decision()==ReviewEngine.Decision.PASS || change.decision()==ReviewEngine.Decision.FAIL,
                    zone.getId(),context.cutoff(),item.schedule().id());
        }
        return true;
    }

    private Playlist playlist(Context context) {
        var rows=jdbc.query("""
                SELECT s.id,s.finalized_at,x.learning_timezone,m.primary_skill_id,
                       (r.goal IN ('REVIEW','REVIEW_DUE') OR ri.goal IN ('REVIEW','REVIEW_DUE')) AS review_item,r.item_count,x.source_start_payload::text AS review_lock
                FROM learning_intelligence.learning_execution x
                JOIN learning_intelligence.recommendation r ON r.id=x.recommendation_id
                JOIN learning_intelligence.execution_item i ON i.execution_id=x.id AND i.status='APPLIED'
                JOIN learning_intelligence.recommendation_item ri ON ri.id=i.recommendation_item_id
                JOIN learning_intelligence.content_mapping m ON m.id=ri.mapping_id
                JOIN learning_intelligence.learning_result_sync s ON s.id=i.sync_id AND s.status='APPLIED'
                WHERE x.id=? AND s.user_id=? AND s.domain='SIMULATION' AND s.applied_seq<=?
                ORDER BY s.finalized_at DESC,s.result_key DESC
                """,(r,n) -> new ReviewItem(r.getObject(1,UUID.class),instant(r.getObject(2,OffsetDateTime.class)),
                r.getString(3),r.getObject(4,UUID.class),r.getBoolean(5),r.getInt(6),r.getString(7)),context.executionId(),context.scope().userId(),context.cutoff());
        if (rows.isEmpty() || rows.size()!=rows.get(0).total()) return null;
        var anchor=rows.get(0);
        if (anchor.lock()==null) return null;
        try {
            var lock=JSON.readTree(anchor.lock());
            return new Playlist(anchor.sync(),anchor.at(),anchor.zone(),rows.stream().map(ReviewItem::sync).distinct().toList(),
                    rows.stream().filter(ReviewItem::reviewItem).map(ReviewItem::skill).distinct().sorted().toList(),lock);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("SIMULATION_REVIEW_LOCK_INVALID",invalid);
        }
    }

    private List<ReviewEngine.SimulationFact> lockedFacts(UUID execution,UUID skill) {
        return jdbc.query("""
                SELECT e.source_content_id,e.independent_key,s.finalized_at,e.independence_status,e.score,e.reaction_class
                FROM learning_intelligence.execution_item i
                JOIN learning_intelligence.recommendation_item ri ON ri.id=i.recommendation_item_id
                JOIN learning_intelligence.recommendation r ON r.id=ri.recommendation_id
                JOIN learning_intelligence.learning_result_sync s ON s.id=i.sync_id AND s.status='APPLIED'
                JOIN learning_intelligence.learning_evidence e ON e.sync_id=s.id AND e.is_current AND e.status='VALID'
                JOIN learning_intelligence.content_mapping m ON m.id=e.mapping_id
                WHERE i.execution_id=? AND i.status='APPLIED' AND m.primary_skill_id=?
                  AND (r.goal IN ('REVIEW','REVIEW_DUE') OR ri.goal IN ('REVIEW','REVIEW_DUE'))
                """,(r,n) -> new ReviewEngine.SimulationFact(r.getObject(1,UUID.class),r.getString(2),
                instant(r.getObject(3,OffsetDateTime.class)),"VERIFIED".equals(r.getString(4)),r.getObject(5,Integer.class),
                inWindow(r.getString(6))),execution,skill);
    }

    private List<ReviewEngine.SimulationFact> earlierFacts(Context context,UUID skill,Playlist playlist,int days) {
        var mappings=jdbc.query("""
                SELECT m.id FROM learning_intelligence.content_mapping m
                JOIN learning_intelligence.learner_profile p ON p.release_id=m.release_id
                WHERE p.id=? AND m.primary_skill_id=?
                """,(r,n) -> r.getObject(1,UUID.class),context.profileId(),skill);
        var allowed=java.util.Set.copyOf(mappings);
        var included=java.util.Set.copyOf(playlist.syncs());
        var earliest=playlist.completion().minus(days,ChronoUnit.DAYS);
        return history.readAtCutoff(context.scope(),context.cutoff(),playlist.completion()).stream()
                .filter(e -> allowed.contains(e.mappingId()) && !included.contains(e.syncId()) && !e.occurredAt().isBefore(earliest))
                .map(e -> new ReviewEngine.SimulationFact(e.sourceContentId(),e.independentKey(),e.occurredAt(),
                        "VERIFIED".equals(e.independenceStatus()),e.score(),inWindow(e.reactionClass()))).toList();
    }

    private ScheduleRow schedule(UUID profile,UUID skill,UUID policy) {
        return jdbc.query("""
                SELECT id,level,next_review_at,revision FROM learning_intelligence.review_schedule
                WHERE profile_id=? AND skill_id=? AND policy_id=? AND status='ACTIVE' FOR UPDATE
                """,(r,n) -> new ScheduleRow(r.getObject(1,UUID.class),r.getInt(2),instant(r.getObject(3,OffsetDateTime.class)),r.getLong(4)),
                profile,skill,policy).stream().findFirst().orElse(null);
    }

    private boolean hasReceipt(UUID schedule,String key) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM learning_intelligence.review_application WHERE schedule_id=? AND evaluation_key=?)
                """,Boolean.class,schedule,key));
    }

    private boolean hasLaterReceipt(UUID schedule,Instant at,String key) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM learning_intelligence.review_application
                    WHERE schedule_id=? AND (occurred_at>? OR (occurred_at=? AND evaluation_key>?)))
                """,Boolean.class,schedule,utc(at),utc(at),key));
    }

    private ActivePolicy policy() {
        return jdbc.query("""
                SELECT id,parameters::text,checksum FROM learning_intelligence.learning_policy
                WHERE domain='SIMULATION' AND policy_type='REVIEW' AND status='ACTIVE' FOR SHARE
                """,(r,n) -> {
            try {
                var policy=JSON.readValue(r.getString(2),ReviewPolicy.class);
                if (!digest(encode(JSON.convertValue(policy,Object.class))).equals(r.getString(3))) {
                    throw new IllegalStateException("SIMULATION_REVIEW_POLICY_INVALID");
                }
                return new ActivePolicy(r.getObject(1,UUID.class),policy);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("SIMULATION_REVIEW_POLICY_INVALID",e);
            }
        }).stream().findFirst().orElse(null);
    }

    private void receipt(UUID schedule,UUID sync,UUID execution,String key,ReviewEngine.Decision decision,
                         Instant at,ZoneId zone,long cutoff,Map<String,?> evidence) {
        String json=encode(evidence);
        if (jdbc.update("""
                INSERT INTO learning_intelligence.review_application
                    (id,schedule_id,sync_id,execution_id,evaluation_key,decision,evidence_summary,occurred_at,
                     timezone,completion_date,applied_watermark,checksum)
                VALUES (?,?,?,?,?,?,?::jsonb,?,?,?,?,?)
                ON CONFLICT (schedule_id,evaluation_key) DO NOTHING
                """,UUID.randomUUID(),schedule,sync,execution,key,decision.name(),json,utc(at),zone.getId(),
                at.atZone(zone).toLocalDate(),cutoff,digest(json))!=1) {
            throw new IllegalStateException("SIMULATION_REVIEW_RECEIPT_CONFLICT");
        }
    }

    private static Boolean inWindow(String reaction) {
        return reaction==null || "UNKNOWN".equals(reaction) ? null : "IN_WINDOW".equals(reaction);
    }

    private static String encode(Object value) {
        try { return JSON.writeValueAsString(value); }
        catch (JsonProcessingException ex) { throw new IllegalStateException(ex); }
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }

    private static OffsetDateTime utc(Instant at) { return at.atOffset(ZoneOffset.UTC); }
    private static Instant instant(OffsetDateTime at) { return at.toInstant(); }

    private record ActivePolicy(UUID id,ReviewPolicy policy) {}
    private record Seed(UUID skill,Instant completion,String zone,String key,UUID evidence) {}
    private record ScheduleRow(UUID id,int level,Instant due,long revision) {}
    private record ReviewItem(UUID sync,Instant at,String zone,UUID skill,boolean reviewItem,int total,String lock) {}
    private record Playlist(UUID anchor,Instant completion,String zone,List<UUID> syncs,List<UUID> targets,JsonNode lock) {}
    private record Evaluation(ScheduleRow schedule,UUID skill,ReviewEngine.Change change) {}
}
