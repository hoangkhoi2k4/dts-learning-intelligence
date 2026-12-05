package com.dts.dts_learning_intelligence.execution;

import com.dts.dts_learning_intelligence.recommendation.LockedTheoryPracticePreflight;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Repository
public class TheoryExecutionLedger {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String SELECT="""
            SELECT e.id,e.recommendation_id,e.idempotency_key,e.request_hash,e.status,e.source_session_id,
                   e.learning_timezone,e.attempts,e.source_start_payload::text AS payload,e.last_error_code
            FROM learning_intelligence.learning_execution e
            JOIN learning_intelligence.recommendation r ON r.id=e.recommendation_id
            JOIN learning_intelligence.profile_snapshot s ON s.id=r.profile_snapshot_id
            JOIN learning_intelligence.learner_profile p ON p.id=s.profile_id
            JOIN learning_intelligence.knowledge_release kr ON kr.id=p.release_id
            WHERE p.user_id=? AND kr.domain='THEORY' AND e.source_service='dts-practice' AND e.source_start_payload IS NOT NULL
            """;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public TheoryExecutionLedger(JdbcTemplate jdbc,PlatformTransactionManager manager) {
        this.jdbc=jdbc;
        this.tx=new TransactionTemplate(manager);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record ReviewLock(UUID id,long revision,UUID policy) {}
    public record Payload(LockedTheoryPracticePreflight.VerifiedOrder order,int durationMinutes,
                          java.util.Map<UUID,ReviewLock> reviewSchedules) {
        public Payload {
            reviewSchedules=reviewSchedules==null ? java.util.Map.of() : java.util.Map.copyOf(reviewSchedules);
        }
        public Payload(LockedTheoryPracticePreflight.VerifiedOrder order,int durationMinutes) {
            this(order,durationMinutes,java.util.Map.of());
        }
    }
    public record Execution(UUID id,UUID recommendationId,String key,String requestHash,String status,
                            UUID sessionId,String timezone,int attempts,Payload payload,String lastError) {}
    public record Claim(UUID token,int attempt) {}
    private record Proposed(UUID releaseId,long durationMs,int itemCount,Instant checkedAt) {}
    private record Content(int position,UUID id,int practiceId,int sourceNumber,String version) {}

    public Execution byProposal(UUID learner,UUID proposal) {
        return one(SELECT+" AND e.recommendation_id=?",learner,proposal);
    }

    public Execution byId(UUID learner,UUID execution) {
        return one(SELECT+" AND e.id=?",learner,execution);
    }

    private Execution one(String sql,UUID user,UUID id) {
        return jdbc.query(sql,TheoryExecutionLedger::execution,user,id).stream().findFirst().orElse(null);
    }

    public Execution reserve(UUID learner,String key,String requestHash,String timezone,
                             LockedTheoryPracticePreflight.VerifiedOrder order) {
        return tx.execute(status -> {
            jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?,0))",rs -> {},learner.toString());
            var existing=byProposal(learner,order.proposalId());
            if (existing!=null) {
                requireSame(existing,key,requestHash);
                return existing;
            }
            Proposed proposal=lockProposal(learner,order);
            verifyItems(order,proposal);
            int minutes=Math.toIntExact((proposal.durationMs()+59999)/60000);
            if (minutes<1 || minutes>240) throw new IllegalStateException("THEORY_PROPOSAL_DURATION_INVALID");
            UUID id=UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO learning_intelligence.learning_execution
                        (id,recommendation_id,source_service,learning_timezone,idempotency_key,request_hash,
                         source_start_payload,status,next_attempt_at)
                    VALUES (?,?,'dts-practice',?,?,?,?::jsonb,'START_PENDING',statement_timestamp())
                    """,id,order.proposalId(),timezone,key,requestHash,encode(new Payload(order,minutes,lockReview(order.proposalId()))));
            int items=jdbc.update("""
                    INSERT INTO learning_intelligence.execution_item(id,execution_id,recommendation_item_id,status)
                    SELECT gen_random_uuid(),?,id,'START_PENDING'
                    FROM learning_intelligence.recommendation_item WHERE recommendation_id=?
                    """,id,order.proposalId());
            if (items!=proposal.itemCount()) throw new IllegalStateException("THEORY_PROPOSAL_INCOMPLETE");
            int consumed=jdbc.update("""
                    UPDATE learning_intelligence.recommendation
                    SET status='CONSUMED',consumed_at=? WHERE id=? AND status='READY' AND expires_at>=?
                    """,proposal.checkedAt().atOffset(java.time.ZoneOffset.UTC),order.proposalId(),
                    proposal.checkedAt().atOffset(java.time.ZoneOffset.UTC));
            if (consumed!=1) throw new IllegalStateException("THEORY_PROPOSAL_NOT_STARTABLE");
            return byId(learner,id);
        });
    }

    private Proposed lockProposal(UUID learner,LockedTheoryPracticePreflight.VerifiedOrder order) {
        return jdbc.query("""
                SELECT bank.id AS release_id,r.estimated_duration_ms,r.item_count,statement_timestamp() AS checked_at
                FROM learning_intelligence.recommendation r
                JOIN learning_intelligence.profile_snapshot s ON s.id=r.profile_snapshot_id
                JOIN learning_intelligence.learner_profile p ON p.id=s.profile_id
                JOIN learning_intelligence.knowledge_release bank ON bank.id=p.release_id
                JOIN learning_intelligence.learning_policy a ON a.id=p.assessment_policy_id
                JOIN learning_intelligence.learning_policy recommendation ON recommendation.id=r.policy_id
                WHERE r.id=? AND p.user_id=? AND r.license_class=? AND p.license_class=r.license_class
                  AND p.scope_type='LICENSE' AND r.status='READY'
                  AND r.expires_at>statement_timestamp()
                  AND bank.id=? AND bank.bank_version=? AND bank.domain='THEORY' AND bank.status='PUBLISHED'
                  AND p.projection_status='READY' AND s.revision=p.revision AND s.source_watermark=p.source_watermark
                  AND (p.as_of_at AT TIME ZONE 'UTC')::date=(statement_timestamp() AT TIME ZONE 'UTC')::date
                  AND NOT EXISTS (SELECT 1 FROM learning_intelligence.learning_result_sync result
                                  WHERE result.user_id=p.user_id AND result.status='APPLIED'
                                    AND result.domain='THEORY' AND result.license_class=p.license_class
                                    AND result.bank_version=bank.bank_version AND result.applied_seq>p.source_watermark)
                  AND a.status='ACTIVE' AND a.policy_type='ASSESSMENT'
                  AND recommendation.status='ACTIVE' AND recommendation.policy_type='RECOMMENDATION'
                FOR UPDATE OF r FOR SHARE OF p,bank,a,recommendation
                """,(r,n) -> new Proposed(r.getObject("release_id",UUID.class),r.getLong("estimated_duration_ms"),
                r.getInt("item_count"),r.getObject("checked_at",OffsetDateTime.class).toInstant()),
                order.proposalId(),learner,order.licenseClass(),order.releaseId(),order.bankVersion())
                .stream().findFirst().orElseThrow(() -> new IllegalStateException("THEORY_PROPOSAL_NOT_STARTABLE"));
    }

    private java.util.Map<UUID,ReviewLock> lockReview(UUID proposal) {
        var rows=jdbc.query("""
                SELECT targets.skill,s.id,s.revision,s.policy_id
                FROM (
                    SELECT DISTINCT m.primary_skill_id AS skill,p.id AS profile
                    FROM learning_intelligence.recommendation r
                    JOIN learning_intelligence.recommendation_item ri ON ri.recommendation_id=r.id
                    JOIN learning_intelligence.content_mapping m ON m.id=ri.mapping_id
                    JOIN learning_intelligence.profile_snapshot ps ON ps.id=r.profile_snapshot_id
                    JOIN learning_intelligence.learner_profile p ON p.id=ps.profile_id
                    WHERE r.id=? AND (r.goal IN ('REVIEW','REVIEW_DUE') OR ri.goal IN ('REVIEW','REVIEW_DUE'))
                ) targets
                LEFT JOIN learning_intelligence.review_schedule s ON s.profile_id=targets.profile
                    AND s.skill_id=targets.skill AND s.status='ACTIVE'
                    AND EXISTS (SELECT 1 FROM learning_intelligence.learning_policy policy WHERE policy.id=s.policy_id
                        AND policy.domain='THEORY' AND policy.policy_type='REVIEW' AND policy.status='ACTIVE')
                """,(r,n) -> {
            UUID id=r.getObject(2,UUID.class);
            if (id==null) throw new IllegalStateException("THEORY_REVIEW_SCHEDULE_UNAVAILABLE");
            return java.util.Map.entry(r.getObject(1,UUID.class),new ReviewLock(id,r.getLong(3),r.getObject(4,UUID.class)));
        },proposal);
        return rows.stream().collect(java.util.stream.Collectors.toUnmodifiableMap(java.util.Map.Entry::getKey,java.util.Map.Entry::getValue));
    }

    private void verifyItems(LockedTheoryPracticePreflight.VerifiedOrder order,Proposed proposal) {
        var locked=jdbc.query("""
                SELECT i.position,m.source_content_id,m.practice_question_id,m.source_number,m.content_version
                FROM learning_intelligence.recommendation_item i
                JOIN learning_intelligence.content_mapping m ON m.id=i.mapping_id AND m.release_id=?
                JOIN learning_intelligence.skill k ON k.id=m.primary_skill_id AND k.release_id=m.release_id
                WHERE i.recommendation_id=? AND k.is_active AND jsonb_exists(m.applicable_licenses,?)
                  AND NOT EXISTS (SELECT 1 FROM learning_intelligence.skill child WHERE child.release_id=k.release_id
                                  AND child.parent_id=k.id)
                ORDER BY i.position
                """,(r,n) -> new Content(r.getInt("position"),r.getObject("source_content_id",UUID.class),
                r.getInt("practice_question_id"),r.getInt("source_number"),r.getString("content_version")),
                proposal.releaseId(),order.proposalId(),order.licenseClass());
        var incoming=order.items().stream().map(i -> new Content(i.position(),i.contentId(),i.practiceId(),
                i.sourceNumber(),Integer.toString(i.contentVersion()))).toList();
        if (locked.size()!=proposal.itemCount() || !locked.equals(incoming)) {
            throw new IllegalStateException("THEORY_PROPOSAL_CHANGED");
        }
    }

    public void awaitResult(UUID user,UUID execution,UUID session) {
        tx.executeWithoutResult(status -> {
            int changed=jdbc.update("""
                    UPDATE learning_intelligence.learning_execution e
                    SET status='COMPLETED_SYNC_PENDING',updated_at=statement_timestamp()
                    WHERE e.id=? AND e.source_session_id=? AND e.source_service='dts-practice'
                      AND e.status='IN_PROGRESS' AND EXISTS (
                          SELECT 1 FROM learning_intelligence.recommendation r
                          JOIN learning_intelligence.profile_snapshot snap ON snap.id=r.profile_snapshot_id
                          JOIN learning_intelligence.learner_profile p ON p.id=snap.profile_id
                          WHERE r.id=e.recommendation_id AND p.user_id=?)
                    """,execution,session,user);
            if (changed==1) {
                jdbc.update("""
                        UPDATE learning_intelligence.execution_item SET status='COMPLETED_SYNC_PENDING'
                        WHERE execution_id=? AND status='IN_PROGRESS'
                        """,execution);
            }
        });
    }

    public Claim claim(UUID id) {
        return jdbc.query("""
                UPDATE learning_intelligence.learning_execution
                SET attempts=least(attempts,1000000)+1,claim_token=gen_random_uuid(),
                    lease_until=clock_timestamp()+interval '30 seconds',updated_at=statement_timestamp()
                WHERE id=? AND status='START_PENDING' AND next_attempt_at<=statement_timestamp()
                  AND (lease_until IS NULL OR lease_until<=clock_timestamp())
                RETURNING claim_token,attempts
                """,(r,n) -> new Claim(r.getObject("claim_token",UUID.class),r.getInt("attempts")),id)
                .stream().findFirst().orElse(null);
    }

    public boolean recordSession(UUID id,Claim claim,UUID session,boolean finalized) {
        if (!id.equals(session)) throw new IllegalArgumentException("Practice execution ID differs");
        return Boolean.TRUE.equals(tx.execute(status -> {
            String next=finalized ? "COMPLETED_SYNC_PENDING" : "IN_PROGRESS";
            var expected=jdbc.query("""
                    UPDATE learning_intelligence.learning_execution
                    SET source_session_id=?,status=?,started_at=coalesce(started_at,statement_timestamp()),
                        claim_token=NULL,lease_until=NULL,next_attempt_at=NULL,last_error_code=NULL,
                        updated_at=statement_timestamp()
                    WHERE id=? AND status='START_PENDING' AND claim_token=? AND lease_until>clock_timestamp()
                    RETURNING jsonb_array_length(source_start_payload->'order'->'items') AS count
                    """,(r,n) -> r.getInt("count"),session,next,id,claim.token());
            if (expected.isEmpty()) return false;
            int items=jdbc.update("""
                    UPDATE learning_intelligence.execution_item
                    SET status=?,started_at=coalesce(started_at,statement_timestamp())
                    WHERE execution_id=? AND status='START_PENDING'
                    """,next,id);
            if (items!=expected.get(0)) throw new IllegalStateException("THEORY_EXECUTION_ITEMS_CHANGED");
            return true;
        }));
    }

    public void fail(UUID id,Claim claim,boolean conflict) {
        jdbc.update("""
                UPDATE learning_intelligence.learning_execution
                SET claim_token=NULL,lease_until=NULL,status=?,last_error_code=?,
                    next_attempt_at=CASE WHEN ? THEN NULL ELSE statement_timestamp()+ interval '5 seconds' *
                        least(attempts,12) END,updated_at=statement_timestamp()
                WHERE id=? AND status='START_PENDING' AND claim_token=? AND lease_until>clock_timestamp()
                """,conflict ? "RECONCILIATION_REQUIRED" : "START_PENDING",
                conflict ? "PRACTICE_START_CONFLICT" : "PRACTICE_START_RETRY",conflict,id,claim.token());
    }

    public static void requireSame(Execution execution,String key,String requestHash) {
        if (!execution.key().equals(key) || !execution.requestHash().equals(requestHash)) {
            throw new IllegalStateException("THEORY_START_REQUEST_CONFLICT");
        }
    }

    private static Execution execution(ResultSet row,int n) throws SQLException {
        try {
            return new Execution(row.getObject("id",UUID.class),row.getObject("recommendation_id",UUID.class),
                    row.getString("idempotency_key"),row.getString("request_hash"),row.getString("status"),
                    row.getObject("source_session_id",UUID.class),row.getString("learning_timezone"),
                    row.getInt("attempts"),JSON.readValue(row.getString("payload"),Payload.class),
                    row.getString("last_error_code"));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid persisted source start request",e);
        }
    }

    private static String encode(Payload payload) {
        try {
            return JSON.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot retain source start request",e);
        }
    }
}
