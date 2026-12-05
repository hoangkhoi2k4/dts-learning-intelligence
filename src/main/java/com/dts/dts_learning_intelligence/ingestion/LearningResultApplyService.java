package com.dts.dts_learning_intelligence.ingestion;

import com.dts.dts_learning_intelligence.assessment.LearnerProfileRebuildService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Service
public class LearningResultApplyService {
    private final JdbcTemplate jdbc;
    private final LearnerProfileRebuildService profiles;
    private final List<LearningResultApplyProjection> projections;
    private final TransactionTemplate apply;
    private final TheoryExecutionResultCommit executions;

    public LearningResultApplyService(JdbcTemplate jdbc, LearnerProfileRebuildService profiles,
                                     List<LearningResultApplyProjection> projections, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.profiles = profiles;
        this.projections = List.copyOf(projections);
        this.apply = new TransactionTemplate(manager);
        this.executions = new TheoryExecutionResultCommit(jdbc);
        this.apply.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.apply.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public enum Status { APPLIED, ALREADY_APPLIED, NOT_READY, INVALID_BATCH, PROJECTION_UNAVAILABLE }
    public record Result(Status status, Long cutoff) {}

    public Result apply(UUID syncId) {
        return applyVerifiedExecution(syncId,null);
    }

    public Result applyVerifiedExecution(UUID syncId,PracticeLearningResultRecovery.SourceReceipt receipt) {
        return apply.execute(status -> {
            try {
                return applyResult(syncId,receipt);
            } catch (ProjectionUnavailable e) {
                status.setRollbackOnly();
                return new Result(Status.PROJECTION_UNAVAILABLE,null);
            }
        });
    }

    private Result applyResult(UUID syncId,PracticeLearningResultRecovery.SourceReceipt receipt) {
        Sync initial = readSync(syncId,false);
        if (initial == null) return new Result(Status.NOT_READY,null);
        if ("APPLIED".equals(initial.status())) return new Result(Status.ALREADY_APPLIED,initial.cutoff());
        if (!initial.ready()) return new Result(Status.NOT_READY,null);
        if (projections.size() != 1) return new Result(Status.PROJECTION_UNAVAILABLE,null);

        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?,0))",rs -> {},initial.user().toString());
        // Lock the owning inbox first, in the same order as the evidence binder.
        jdbc.query("""
                SELECT i.id FROM learning_intelligence.learning_event_inbox i
                WHERE EXISTS (SELECT 1 FROM learning_intelligence.learning_evidence e
                              WHERE e.sync_id=? AND e.inbox_id=i.id)
                ORDER BY i.id FOR UPDATE OF i
                """,rs -> {},syncId);
        Sync sync = readSync(syncId,true);
        if (sync == null) return new Result(Status.NOT_READY,null);
        if ("APPLIED".equals(sync.status())) return new Result(Status.ALREADY_APPLIED,sync.cutoff());
        if (!sync.ready() || !sync.user().equals(initial.user())) return new Result(Status.NOT_READY,null);
        OffsetDateTime asOf = jdbc.queryForObject("SELECT clock_timestamp()",OffsetDateTime.class);
        UUID release = jdbc.query("""
                SELECT id FROM learning_intelligence.knowledge_release
                WHERE domain='THEORY' AND bank_version=? AND status='PUBLISHED' FOR SHARE
                """,(r,n) -> r.getObject("id",UUID.class),sync.bank()).stream().findFirst().orElse(null);
        if (release == null) return new Result(Status.PROJECTION_UNAVAILABLE,null);

        var execution=executions.find(syncId,release);
        if ((execution==null && receipt!=null)
                || (execution!=null && !executions.authorize(execution,syncId,receipt))) {
            return new Result(Status.NOT_READY,null);
        }
        List<Item> items = items(syncId,release,asOf);
        boolean correction = "CORRECTION".equals(sync.operation());
        if (sync.expectedCount() == 0 || items.size() != sync.expectedCount()
                || items.stream().anyMatch(i -> !i.valid() || (i.predecessorId() != null) != correction)) {
            if (execution!=null) throw new ProjectionUnavailable();
            return new Result(Status.INVALID_BATCH,null);
        }
        long cutoff = jdbc.queryForObject("""
                SELECT coalesce(max(applied_seq),0)+1 FROM learning_intelligence.learning_result_sync
                WHERE user_id=? AND status='APPLIED'
                """,Long.class,sync.user());
        for (Item item : items) {
            if (item.predecessorId() != null) {
                requireOne(jdbc.update("""
                        UPDATE learning_intelligence.learning_evidence
                        SET is_current=false WHERE id=? AND is_current
                        """,item.predecessorId()));
            }
            requireOne(jdbc.update("""
                    UPDATE learning_intelligence.learning_evidence
                    SET is_current=true,status='VALID',mapping_id=?,
                        independence_status=?,independent_key=?
                    WHERE id=? AND sync_id=? AND NOT is_current
                    """,item.mappingId(),item.independence(),item.independentKey(),item.id(),syncId));
        }
        requireOne(jdbc.update("""
                UPDATE learning_intelligence.learning_result_sync
                SET status='APPLIED',applied_seq=?,applied_at=?,updated_at=?,last_error_code=NULL,
                    claim_token=NULL,lease_until=NULL
                WHERE id=? AND status=? AND claim_token IS NULL
                """,cutoff,asOf,asOf,syncId,sync.status()));
        var scope = new LearningEvidenceHistory.Scope(sync.user(),LearningEvidenceHistory.Domain.THEORY,
                sync.license(),sync.bank(),null);
        var profile = profiles.projectAppliedResult(scope,asOf.toInstant());
        if (profile.status() != LearnerProfileRebuildService.Status.WRITTEN) throw new ProjectionUnavailable();
        projections.get(0).update(new LearningResultApplyProjection.Context(
                syncId,scope,cutoff,asOf.toInstant(),profile.profileId(),profile.revision()));
        if (execution!=null) executions.complete(execution,syncId);
        return new Result(Status.APPLIED,cutoff);
    }

    private Sync readSync(UUID id, boolean lock) {
        return jdbc.query("""
                SELECT user_id,license_class,bank_version,operation,status,last_error_code,expected_count,applied_seq,
                       claim_token IS NULL AS unclaimed
                FROM learning_intelligence.learning_result_sync
                WHERE id=? AND domain='THEORY' AND source_service='dts-practice' AND source_type='THEORY_EXAM'
                """+(lock ? " FOR UPDATE" : ""), (r,n) -> new Sync(
                r.getObject("user_id",UUID.class),r.getString("license_class"),r.getString("bank_version"),
                r.getString("operation"),r.getString("status"),r.getString("last_error_code"),r.getInt("expected_count"),
                r.getObject("applied_seq",Long.class),r.getBoolean("unclaimed")),id).stream().findFirst().orElse(null);
    }

    private List<Item> items(UUID syncId, UUID release, OffsetDateTime asOf) {
        return jdbc.query("""
                SELECT e.id,e.supersedes_id,coalesce(prior.mapping_id,e.mapping_id) AS mapping_id,
                       coalesce(prior.independence_status,e.independence_status) AS independence,
                       coalesce(prior.independent_key,e.independent_key) AS independent_key,
                       (
                          e.source_service=s.source_service AND e.activity_type=s.source_type
                          AND e.identity_status='VERIFIED' AND NOT e.is_current
                          AND coalesce(prior.independence_status,e.independence_status)='VERIFIED'
                          AND i.source_service=s.source_service AND i.status='PROCESSED' AND i.conflict_count=0
                          AND e.occurred_at<=? AND m.id IS NOT NULL AND leaf.is_active
                          AND NOT EXISTS (SELECT 1 FROM learning_intelligence.skill child
                                          WHERE child.release_id=m.release_id AND child.parent_id=leaf.id)
                          AND 1=(SELECT count(*) FROM jsonb_array_elements(s.expected_keys) manifest_entry(item)
                                 WHERE item->>'sourceOutcomeKey'=e.source_outcome_key
                                   AND item->'sourceRevision'=to_jsonb(e.source_revision)
                                   AND item->>'itemHash'=e.outcome_hash)
                          AND ((s.operation='FINALIZE' AND e.operation='UPSERT' AND e.source_revision=1
                                  AND e.status='VALID' AND e.supersedes_id IS NULL AND e.outcome IS NOT NULL)
                               OR (s.operation='CORRECTION' AND e.status IN ('STAGED','VALID')
                                  AND origin.status='APPLIED' AND origin.operation='FINALIZE'
                                  AND (prev.id=origin.id OR prev.target_sync_id=origin.id)
                                  AND prev.status='APPLIED' AND prev.user_id=s.user_id AND prev.domain=s.domain
                                  AND prev.source_service=s.source_service AND prev.source_type=s.source_type
                                  AND prev.license_class=s.license_class AND prev.bank_version=s.bank_version
                                  AND prev.source_session_id=s.source_session_id
                                  AND (e.mapping_id IS NULL OR e.mapping_id=prior.mapping_id)
                                  AND prior.status='VALID' AND prior.is_current AND prior.source_service=e.source_service
                                  AND prior.source_outcome_key=e.source_outcome_key
                                  AND prior.source_revision=e.source_revision-1
                                  AND prior.source_content_id=e.source_content_id
                                  AND prior.source_number=e.source_number AND prior.practice_question_id=e.practice_question_id
                                  AND prior.source_content_hash=e.source_content_hash AND prior.occurred_at=e.occurred_at
                                  AND ((e.operation='REVOKE' AND e.outcome IS NULL)
                                     OR (e.operation='UPSERT' AND e.outcome IS NOT NULL))))
                       ) AS valid
                FROM learning_intelligence.learning_result_sync s
                JOIN learning_intelligence.learning_evidence e ON e.sync_id=s.id
                JOIN learning_intelligence.learning_event_inbox i ON i.id=e.inbox_id
                LEFT JOIN learning_intelligence.learning_evidence prior ON prior.id=e.supersedes_id
                LEFT JOIN learning_intelligence.learning_result_sync prev ON prev.id=prior.sync_id
                LEFT JOIN learning_intelligence.learning_result_sync origin ON origin.id=s.target_sync_id
                LEFT JOIN learning_intelligence.content_mapping m ON m.id=coalesce(prior.mapping_id,e.mapping_id)
                     AND m.release_id=? AND m.source_content_id=e.source_content_id
                     AND m.source_number=e.source_number AND m.practice_question_id=e.practice_question_id
                     AND jsonb_exists(m.applicable_licenses,s.license_class)
                LEFT JOIN learning_intelligence.skill leaf ON leaf.id=m.primary_skill_id AND leaf.release_id=m.release_id
                WHERE s.id=? ORDER BY e.id FOR UPDATE OF e
                """,LearningResultApplyService::readItem,asOf,release,syncId);
    }

    private static Item readItem(ResultSet r,int n) throws SQLException {
        return new Item(r.getObject("id",UUID.class),r.getObject("supersedes_id",UUID.class),
                r.getObject("mapping_id",UUID.class),r.getString("independence"),
                r.getString("independent_key"),r.getBoolean("valid"));
    }

    private static void requireOne(int changed) {
        if (changed != 1) throw new IllegalStateException("Concurrent learning result change");
    }

    private record Item(UUID id, UUID predecessorId, UUID mappingId, String independence, String independentKey,
                        boolean valid) {}
    private record Sync(UUID user, String license, String bank, String operation, String status,
                        String error, int expectedCount, Long cutoff, boolean unclaimed) {
        boolean ready() {
            return unclaimed && ("EVIDENCE_READY".equals(status)
                    || ("CORRECTION".equals(operation) && "RETRY_PENDING".equals(status)
                    && "CORRECTION_APPLY_PENDING".equals(error)));
        }
    }
    private static final class ProjectionUnavailable extends RuntimeException {}
}
