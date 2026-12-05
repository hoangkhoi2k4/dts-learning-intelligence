package com.dts.dts_learning_intelligence.ingestion;

import com.dts.dts_learning_intelligence.assessment.LearnerProfileRebuildService;
import com.dts.dts_learning_intelligence.review.SimulationReviewProjection;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.UUID;

@Service
public class SimulationPlaylistResultApply {
    private final JdbcTemplate jdbc;
    private final LearnerProfileRebuildService profiles;
    private final TransactionTemplate transaction;
    private SimulationReviewProjection review;

    public SimulationPlaylistResultApply(JdbcTemplate jdbc,LearnerProfileRebuildService profiles,
                                         PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.profiles = profiles;
        transaction = new TransactionTemplate(manager);
    }

    @Autowired(required=false)
    public void setReviewProjection(SimulationReviewProjection projection) {
        this.review=projection;
    }

    public enum Status { NOT_READY, APPLIED, ALREADY_APPLIED, PROJECTION_UNAVAILABLE }
    public record Result(Status status, boolean playlistCompleted) {}

    public Result apply(UUID learner, UUID playlist, UUID item, PracticeLearningResultRecovery.SourceReceipt receipt) {
        Objects.requireNonNull(learner);
        Objects.requireNonNull(playlist);
        Objects.requireNonNull(item);
        Objects.requireNonNull(receipt);
        return transaction.execute(tx -> {
            try {
                return applyLocked(learner,playlist,item,receipt);
            } catch (ProjectionUnavailable badProjection) {
                tx.setRollbackOnly();
                return new Result(Status.PROJECTION_UNAVAILABLE,false);
            }
        });
    }

    private Result applyLocked(UUID learner, UUID playlist, UUID item, PracticeLearningResultRecovery.SourceReceipt receipt) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?,0))",rs -> {},learner.toString());
        var inboxIds = jdbc.query("""
                SELECT id FROM learning_intelligence.learning_event_inbox
                WHERE source_service='dts-practice' AND event_id=? AND payload_hash=?
                  AND status='PROCESSED' AND conflict_count=0
                FOR UPDATE
                """,(r,n) -> r.getObject(1,UUID.class),receipt.eventId(),receipt.payloadHash());
        if (inboxIds.isEmpty()) return new Result(Status.NOT_READY,false);

        var matches = jdbc.query("""
                SELECT s.id AS sync_id,e.id AS evidence_id,k.bank_version,k.scoring_version,r.license_class,
                       s.status AS sync_status,i.status AS item_status,x.status AS execution_status,
                       e.is_current,i.sync_id AS item_sync_id,s.finalized_at,
                       (r.goal IN ('REVIEW','REVIEW_DUE') OR EXISTS (
                          SELECT 1 FROM learning_intelligence.recommendation_item check_item
                          WHERE check_item.recommendation_id=r.id AND check_item.goal IN ('REVIEW','REVIEW_DUE')
                       )) AS review_required
                FROM learning_intelligence.learning_execution x
                JOIN learning_intelligence.execution_item i ON i.execution_id=x.id
                JOIN learning_intelligence.recommendation r ON r.id=x.recommendation_id
                JOIN learning_intelligence.recommendation_item ri ON ri.id=i.recommendation_item_id AND ri.recommendation_id=r.id
                JOIN learning_intelligence.profile_snapshot ps ON ps.id=r.profile_snapshot_id
                JOIN learning_intelligence.learner_profile p ON p.id=ps.profile_id
                JOIN learning_intelligence.knowledge_release k ON k.id=p.release_id
                JOIN learning_intelligence.content_mapping m ON m.id=ri.mapping_id AND m.release_id=k.id
                JOIN learning_intelligence.learning_result_sync s ON s.source_service='dts-practice'
                    AND s.result_key='simulation-attempt:'||i.source_attempt_id::text
                JOIN learning_intelligence.learning_evidence e ON e.sync_id=s.id AND e.inbox_id=?
                WHERE x.id=? AND i.id=? AND p.user_id=? AND i.source_attempt_id=?
                  AND x.source_service='dts-practice' AND r.status='CONSUMED'
                  AND p.scope_type='LICENSE' AND p.license_class=r.license_class
                  AND k.domain='SIMULATION' AND k.status='PUBLISHED'
                  AND s.user_id=p.user_id AND s.license_class=r.license_class AND s.domain=k.domain
                  AND s.bank_version=k.bank_version AND s.scoring_version=k.scoring_version
                  AND s.source_type='SIMULATION_ATTEMPT' AND s.source_session_id=i.source_attempt_id
                  AND s.operation='FINALIZE' AND s.expected_count=1 AND s.claim_token IS NULL
                  AND e.source_service=s.source_service AND e.source_outcome_key=s.result_key
                  AND e.activity_type=s.source_type AND e.source_revision=1 AND e.operation='UPSERT'
                  AND e.status='VALID' AND e.identity_status='VERIFIED' AND e.score IS NOT NULL
                  AND e.mapping_id=m.id AND e.source_content_id=m.source_content_id
                  AND e.source_number=m.source_number AND e.practice_question_id IS NULL
                  AND e.scoring_snapshot->>'scoringVersion'=k.scoring_version
                  AND e.scoring_snapshot->>'catalogContentHash'=m.source_content_hash
                  AND e.occurred_at=s.finalized_at
                  AND s.expected_keys->0->>'sourceOutcomeKey'=e.source_outcome_key
                  AND s.expected_keys->0->'sourceRevision'=to_jsonb(e.source_revision)
                  AND s.expected_keys->0->>'itemHash'=e.outcome_hash
                  AND NOT EXISTS (
                    SELECT 1 FROM learning_intelligence.recommendation_item prior
                    LEFT JOIN learning_intelligence.execution_item prior_execution
                      ON prior_execution.recommendation_item_id=prior.id AND prior_execution.execution_id=x.id
                    WHERE prior.recommendation_id=r.id AND prior.position<ri.position
                      AND prior_execution.status IS DISTINCT FROM 'APPLIED'
                  )
                FOR UPDATE OF x,i,s,e FOR SHARE OF k
                """,(r,n) -> new Match(r.getObject(1,UUID.class),r.getObject(2,UUID.class),
                r.getString(3),r.getString(4),r.getString(5),r.getString(6),r.getString(7),r.getString(8),
                r.getBoolean(9),r.getObject(10,UUID.class),r.getObject(11,OffsetDateTime.class),r.getBoolean(12)),
                inboxIds.get(0),playlist,item,learner,receipt.sessionId());
        if (matches.size()!=1) return new Result(Status.NOT_READY,false);
        var row = matches.get(0);
        if ("APPLIED".equals(row.syncStatus()) && "APPLIED".equals(row.itemStatus())
                && row.current() && row.sync().equals(row.itemSync())) {
            return new Result(Status.ALREADY_APPLIED,"COMPLETED".equals(row.executionStatus()));
        }
        if (!"EVIDENCE_READY".equals(row.syncStatus()) || row.current() || row.itemSync()!=null
                || !"COMPLETED_SYNC_PENDING".equals(row.itemStatus())
                || !("IN_PROGRESS".equals(row.executionStatus()) || "COMPLETED_SYNC_PENDING".equals(row.executionStatus()))) {
            return new Result(Status.NOT_READY,false);
        }
        var now = jdbc.queryForObject("SELECT clock_timestamp()",OffsetDateTime.class);
        if (row.finalized().isAfter(now)) return new Result(Status.NOT_READY,false);
        var sequence = jdbc.queryForObject("""
                SELECT coalesce(max(applied_seq),0)+1 FROM learning_intelligence.learning_result_sync
                WHERE user_id=? AND status='APPLIED'
                """,Long.class,learner);
        requireOne(jdbc.update("""
                UPDATE learning_intelligence.learning_evidence
                SET is_current=true,independence_status='VERIFIED',independent_key=?
                WHERE id=? AND NOT is_current
                ""","simulation-attempt:"+receipt.sessionId(),row.evidence()));
        requireOne(jdbc.update("""
                UPDATE learning_intelligence.learning_result_sync
                SET status='APPLIED',applied_seq=?,applied_at=?,last_error_code=NULL,updated_at=?
                WHERE id=? AND status='EVIDENCE_READY'
                """,sequence,now,now,row.sync()));
        var scope = new LearningEvidenceHistory.Scope(learner,LearningEvidenceHistory.Domain.SIMULATION,
                row.license(),row.bank(),row.scoring());
        var projection=profiles.projectAppliedResult(scope,now.toInstant());
        if (projection.status()!=LearnerProfileRebuildService.Status.WRITTEN) {
            throw new ProjectionUnavailable();
        }
        requireOne(jdbc.update("""
                UPDATE learning_intelligence.execution_item SET status='APPLIED',sync_id=?,completed_at=?
                WHERE id=? AND status='COMPLETED_SYNC_PENDING'
                """,row.sync(),row.finalized(),item));
        boolean reviewPending=row.reviewRequired();
        if (review!=null) {
            var context=new SimulationReviewProjection.Context(playlist,projection.profileId(),scope,sequence,now.toInstant());
            review.initialize(context,row.sync());
            if (reviewPending) reviewPending=!review.completeReview(context);
        }
        int advanced = advancePlaylist(playlist,now,reviewPending);
        return new Result(Status.APPLIED,advanced==1 && !reviewPending);
    }

    private int advancePlaylist(UUID playlist,OffsetDateTime now,boolean reviewRequired) {
        return jdbc.update("""
                UPDATE learning_intelligence.learning_execution x
                SET status=CASE WHEN ? THEN 'COMPLETED_SYNC_PENDING' ELSE 'COMPLETED' END,
                    completed_at=CASE WHEN ? THEN NULL ELSE (
                        SELECT max(i.completed_at) FROM learning_intelligence.execution_item i WHERE i.execution_id=x.id
                    ) END,
                    updated_at=?
                FROM learning_intelligence.recommendation r
                WHERE x.id=? AND r.id=x.recommendation_id
                  AND x.status IN ('IN_PROGRESS','COMPLETED_SYNC_PENDING')
                  AND r.item_count=(SELECT count(*) FROM learning_intelligence.execution_item
                                    WHERE execution_id=x.id AND status='APPLIED')
                """,reviewRequired,reviewRequired,now,playlist);
    }

    private static void requireOne(int count) {
        if (count!=1) throw new IllegalStateException("Concurrent simulation result change");
    }

    private record Match(UUID sync,UUID evidence,String bank,String scoring,String license,String syncStatus,
                         String itemStatus,String executionStatus,boolean current,UUID itemSync,
                         OffsetDateTime finalized,boolean reviewRequired) {}
    private static final class ProjectionUnavailable extends RuntimeException {}
}
