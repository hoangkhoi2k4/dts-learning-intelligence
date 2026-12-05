package com.dts.dts_learning_intelligence.ingestion;

import org.springframework.jdbc.core.JdbcTemplate;

import java.time.OffsetDateTime;
import java.util.UUID;

/** Verifies and commits the execution within the Evidence and projection transaction. */
final class TheoryExecutionResultCommit {
    private final JdbcTemplate jdbc;

    TheoryExecutionResultCommit(JdbcTemplate jdbc) {
        this.jdbc=jdbc;
    }

    record Linked(UUID executionId,UUID sessionId,int count,OffsetDateTime finalizedAt,boolean eligible) {}

    Linked find(UUID syncId,UUID releaseId) {
        return jdbc.query("""
                SELECT e.id,e.source_session_id,r.item_count,s.finalized_at,
                    (e.source_session_id=s.source_session_id AND e.source_start_payload IS NOT NULL
                     AND e.status IN ('IN_PROGRESS','COMPLETED_SYNC_PENDING')
                     AND r.status='CONSUMED'
                     AND p.user_id=s.user_id AND p.release_id=? AND r.license_class=s.license_class
                     AND p.license_class=s.license_class AND e.learning_timezone=s.learning_timezone
                     AND s.bank_version=e.source_start_payload->'order'->>'bankVersion'
                     AND e.source_start_payload->'order'->>'releaseId'=p.release_id::text
                     AND s.domain='THEORY' AND s.source_type='THEORY_EXAM' AND s.operation='FINALIZE'
                     AND s.result_key=('theory-exam:'||e.source_session_id::text)
                     AND s.expected_count=r.item_count AND s.finalized_at IS NOT NULL
                     AND s.finalized_at>=e.created_at) AS eligible
                FROM learning_intelligence.learning_result_sync s
                JOIN learning_intelligence.learning_execution e ON e.source_service=s.source_service
                     AND (e.source_session_id=s.source_session_id OR
                          (e.source_session_id IS NULL AND e.id=s.source_session_id))
                JOIN learning_intelligence.recommendation r ON r.id=e.recommendation_id
                JOIN learning_intelligence.profile_snapshot snap ON snap.id=r.profile_snapshot_id
                JOIN learning_intelligence.learner_profile p ON p.id=snap.profile_id
                WHERE s.id=? AND s.operation='FINALIZE' FOR UPDATE OF e
                """,(r,n) -> new Linked(r.getObject("id",UUID.class),r.getObject("source_session_id",UUID.class),
                r.getInt("item_count"),r.getObject("finalized_at",OffsetDateTime.class),r.getBoolean("eligible")),
                releaseId,syncId).stream().findFirst().orElse(null);
    }

    boolean authorize(Linked execution,UUID sync,PracticeLearningResultRecovery.SourceReceipt receipt) {
        if (!execution.eligible() || receipt==null || !execution.sessionId().equals(receipt.sessionId())) return false;
        Boolean matched=jdbc.queryForObject("""
                WITH expected AS (
                    SELECT item,ordinal FROM learning_intelligence.learning_execution e,
                         jsonb_array_elements(e.source_start_payload->'order'->'items')
                             WITH ORDINALITY AS locked(item,ordinal)
                    WHERE e.id=?
                ), observed AS (
                    SELECT e.id,ev.ordinal
                    FROM learning_intelligence.learning_result_sync s
                    JOIN learning_intelligence.learning_evidence e ON e.sync_id=s.id
                    JOIN learning_intelligence.learning_event_inbox i ON i.id=e.inbox_id
                    CROSS JOIN LATERAL jsonb_array_elements(i.payload->'items')
                         WITH ORDINALITY AS ev(item,ordinal)
                    JOIN expected x ON x.ordinal=ev.ordinal
                    JOIN learning_intelligence.execution_item xi ON xi.execution_id=?
                        AND xi.status IN ('IN_PROGRESS','COMPLETED_SYNC_PENDING') AND xi.sync_id IS NULL
                    JOIN learning_intelligence.recommendation_item ri ON ri.id=xi.recommendation_item_id
                        AND ri.position=x.ordinal AND ri.mapping_id=e.mapping_id
                    JOIN learning_intelligence.content_mapping m ON m.id=e.mapping_id
                    WHERE s.id=? AND i.event_id=? AND i.payload_hash=? AND i.conflict_count=0 AND i.status='PROCESSED'
                      AND jsonb_array_length(i.payload->'items')=s.expected_count
                      AND e.status='VALID' AND e.identity_status='VERIFIED' AND NOT e.is_current
                      AND e.operation='UPSERT' AND e.source_revision=1 AND e.supersedes_id IS NULL
                      AND e.source_outcome_key=ev.item->>'sourceOutcomeKey'
                      AND e.outcome=ev.item->>'outcome' AND e.source_content_hash=ev.item->>'sourceContentHash'
                      AND e.source_content_id::text=x.item->>'contentId'
                      AND e.practice_question_id::text=x.item->>'practiceId'
                      AND e.source_number::text=x.item->>'sourceNumber'
                      AND m.content_version=x.item->>'contentVersion'
                      AND e.source_content_hash=x.item->>'practiceHash'
                      AND ev.item->>'contentVersion'=m.content_version
                      AND ev.item->>'sourceContentHashSchema'='PRACTICE_QUESTION_SNAPSHOT_V1'
                      AND ev.item->>'contentBuilderQuestionId'=e.source_content_id::text
                      AND ev.item->>'practiceQuestionId'=e.practice_question_id::text
                      AND ev.item->>'sourceQuestionId'=e.source_number::text
                      AND x.item->>'position'=x.ordinal::text
                )
                SELECT (SELECT count(*) FROM expected)=?
                   AND (SELECT count(*) FROM observed)=?
                   AND (SELECT count(DISTINCT id) FROM observed)=?
                   AND (SELECT count(DISTINCT ordinal) FROM observed)=?
                   AND (SELECT count(*) FROM learning_intelligence.learning_evidence WHERE sync_id=?)=?
                """,Boolean.class,execution.executionId(),execution.executionId(),sync,receipt.eventId(),
                receipt.payloadHash(),execution.count(),execution.count(),execution.count(),execution.count(),sync,execution.count());
        if (!Boolean.TRUE.equals(matched)) return false;
        int changed=jdbc.update("""
                UPDATE learning_intelligence.learning_evidence
                SET independence_status='VERIFIED',independent_key=?
                WHERE sync_id=? AND status='VALID' AND NOT is_current
                ""","dts-practice:adaptive:"+execution.sessionId(),sync);
        if (changed!=execution.count()) throw new IllegalStateException("Execution evidence changed during verification");
        return true;
    }

    void complete(Linked execution,UUID sync) {
        int items=jdbc.update("""
                UPDATE learning_intelligence.execution_item SET status='APPLIED',sync_id=?,completed_at=?
                WHERE execution_id=? AND status IN ('IN_PROGRESS','COMPLETED_SYNC_PENDING') AND sync_id IS NULL
                """,sync,execution.finalizedAt(),execution.executionId());
        if (items!=execution.count()) throw new IllegalStateException("Execution items changed before commit");
        int changed=jdbc.update("""
                UPDATE learning_intelligence.learning_execution
                SET status='COMPLETED',completed_at=?,last_error_code=NULL,updated_at=statement_timestamp()
                WHERE id=? AND status IN ('IN_PROGRESS','COMPLETED_SYNC_PENDING')
                """,execution.finalizedAt(),execution.executionId());
        if (changed!=1) throw new IllegalStateException("Execution completion changed");
    }
}
