package com.dts.dts_learning_intelligence.assessment;

import com.dts.dts_learning_intelligence.ingestion.LearningEvidenceHistory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.UUID;

/** Reconciles a published Theory bank with already-applied learning results. */
public class LearnerProfileRefresh {
    private static final Logger LOG = LoggerFactory.getLogger(LearnerProfileRefresh.class);
    private final JdbcTemplate jdbc;
    private final LearnerProfileRebuildService rebuild;
    private final String bank;

    public LearnerProfileRefresh(JdbcTemplate jdbc, LearnerProfileRebuildService rebuild, String bank) {
        this.jdbc = jdbc;
        this.rebuild = rebuild;
        this.bank = bank;
    }

    public void refreshBatch() {
        enqueueAppliedScopes();
        for (int i = 0; i < 8; i++) {
            if (!refreshNext()) return;
        }
    }

    void enqueueAppliedScopes() {
        jdbc.update("""
                WITH active AS (
                    SELECT r.id AS release_id,p.id AS policy_id
                    FROM learning_intelligence.knowledge_release r
                    JOIN learning_intelligence.learning_policy p ON p.domain=r.domain
                         AND p.policy_type='ASSESSMENT' AND p.status='ACTIVE'
                    WHERE r.domain='THEORY' AND r.status='PUBLISHED' AND r.bank_version=?
                ),
                missing AS (
                    SELECT e.user_id,e.license_class,a.release_id,a.policy_id
                    FROM active a
                    JOIN learning_intelligence.learning_result_sync e ON e.domain='THEORY'
                        AND e.bank_version=? AND e.status='APPLIED'
                    WHERE NOT EXISTS (
                        SELECT 1 FROM learning_intelligence.learner_profile x WHERE x.user_id=e.user_id
                          AND x.license_class=e.license_class AND x.scope_type='LICENSE'
                          AND x.release_id=a.release_id AND x.assessment_policy_id=a.policy_id
                    )
                    GROUP BY e.user_id,e.license_class,a.release_id,a.policy_id
                    ORDER BY min(e.applied_at),e.user_id,e.license_class LIMIT 32
                )
                INSERT INTO learning_intelligence.learner_profile
                    (id,user_id,release_id,assessment_policy_id,scope_type,license_class,
                     revision,source_watermark,projection_status)
                SELECT gen_random_uuid(),user_id,release_id,policy_id,'LICENSE',license_class,0,0,'STALE'
                FROM missing ON CONFLICT DO NOTHING
                """,bank,bank);
    }

    boolean refreshNext() {
        Claim claim = claim();
        if (claim == null) return false;
        try {
            var scope = new LearningEvidenceHistory.Scope(claim.userId(),LearningEvidenceHistory.Domain.THEORY,
                    claim.license(),bank,null);
            var result = rebuild.rebuildClaimed(scope,Instant.now(),claim.token());
            if (result.status() != LearnerProfileRebuildService.Status.WRITTEN
                    && result.status() != LearnerProfileRebuildService.Status.UNCHANGED) {
                reschedule(claim,"STALE","PROFILE_INPUTS_CHANGED");
            }
        } catch (RuntimeException failure) {
            LOG.warn("Learner Profile refresh failed ({}); scheduling retry",failure.getClass().getSimpleName());
            reschedule(claim,"FAILED","PROFILE_REFRESH_FAILED");
        }
        return true;
    }

    private Claim claim() {
        return jdbc.query("""
                WITH next_profile AS (
                    SELECT p.id
                    FROM learning_intelligence.learner_profile p
                    JOIN learning_intelligence.knowledge_release r ON r.id=p.release_id
                    JOIN learning_intelligence.learning_policy a ON a.id=p.assessment_policy_id
                    WHERE p.scope_type='LICENSE' AND r.domain='THEORY' AND r.bank_version=? AND r.status='PUBLISHED'
                      AND a.status='ACTIVE' AND (p.lease_until IS NULL OR p.lease_until<=statement_timestamp())
                      AND (p.next_rebuild_at IS NULL OR p.next_rebuild_at<=statement_timestamp())
                      AND (p.projection_status<>'READY'
                        OR (p.as_of_at AT TIME ZONE 'UTC')::date<(statement_timestamp() AT TIME ZONE 'UTC')::date
                        OR EXISTS (SELECT 1 FROM learning_intelligence.learning_result_sync e
                                  WHERE e.user_id=p.user_id AND e.status='APPLIED' AND e.applied_seq>p.source_watermark))
                    ORDER BY coalesce(p.next_rebuild_at,p.updated_at),p.id
                    LIMIT 1 FOR UPDATE OF p SKIP LOCKED
                )
                UPDATE learning_intelligence.learner_profile p
                SET projection_status='REBUILDING',claim_token=gen_random_uuid(),
                    lease_until=statement_timestamp()+interval '2 minutes',
                    rebuild_attempts=least(p.rebuild_attempts,30)+1,updated_at=statement_timestamp()
                FROM next_profile n WHERE p.id=n.id
                RETURNING p.id,p.user_id,p.license_class,p.claim_token
                """, (rs,n) -> new Claim(rs.getObject("id",UUID.class),rs.getObject("user_id",UUID.class),
                rs.getString("license_class"),rs.getObject("claim_token",UUID.class)),bank)
                .stream().findFirst().orElse(null);
    }

    private void reschedule(Claim claim, String status, String error) {
        jdbc.update("""
                UPDATE learning_intelligence.learner_profile
                SET projection_status=?,last_error_code=?,claim_token=NULL,lease_until=NULL,
                    next_rebuild_at=statement_timestamp()+interval '5 seconds'*least(rebuild_attempts,12),
                    updated_at=statement_timestamp()
                WHERE id=? AND claim_token=? AND lease_until>statement_timestamp()
                """,status,error,claim.profileId(),claim.token());
    }

    private record Claim(UUID profileId, UUID userId, String license, UUID token) {}
}
