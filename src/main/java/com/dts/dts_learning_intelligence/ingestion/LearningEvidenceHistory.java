package com.dts.dts_learning_intelligence.ingestion;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Reads the applied revision of each source outcome at a user-local sequence cutoff. */
@Repository
public class LearningEvidenceHistory {
    private final JdbcTemplate jdbc;

    public LearningEvidenceHistory(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public enum Domain { THEORY, SIMULATION }

    public record Scope(UUID userId, Domain domain, String license, String bankVersion, String scoringVersion) {
        public Scope {
            Objects.requireNonNull(userId, "userId");
            Objects.requireNonNull(domain, "domain");
            if (license == null || license.isBlank() || bankVersion == null || bankVersion.isBlank()
                    || (domain == Domain.THEORY ? scoringVersion != null : scoringVersion == null || scoringVersion.isBlank())) {
                throw new IllegalArgumentException("Invalid learning evidence scope");
            }
        }
    }

    public record AppliedEvidence(UUID evidenceId, UUID syncId, String source, String outcomeKey,
            int revision, long appliedSequence, Instant occurredAt, UUID sourceContentId, Integer sourceNumber,
            Integer practiceQuestionId, UUID mappingId, UUID sourceSessionId, String activityType, String outcome,
            Integer score, Boolean responseRecorded, Integer firstResponseMs, Integer durationMs, String reactionClass,
            String independenceStatus, String independentKey, String sourceContentHash) {}

    @Transactional(readOnly = true)
    public List<AppliedEvidence> readAtCutoff(Scope scope, long cutoff, Instant asOf) {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(asOf, "asOf");
        if (cutoff < 0) throw new IllegalArgumentException("Negative learning evidence cutoff");
        if (cutoff == 0) return List.of();

        return jdbc.query("""
                WITH latest AS (
                    SELECT DISTINCT ON (e.source_service,e.source_outcome_key)
                        e.id AS evidence_id,e.sync_id,e.source_service,e.source_outcome_key,e.source_revision,
                        s.applied_seq,e.occurred_at,e.source_content_id,e.source_number,e.practice_question_id,
                        e.mapping_id,s.source_session_id,e.activity_type,e.outcome,e.score,e.response_recorded,
                        e.first_response_ms,e.duration_ms,e.reaction_class,e.independence_status,e.independent_key,
                        e.source_content_hash,e.operation,e.status,e.identity_status
                    FROM learning_intelligence.learning_result_sync s
                    JOIN learning_intelligence.learning_evidence e ON e.sync_id=s.id AND e.source_service=s.source_service
                    WHERE s.user_id=? AND s.domain=? AND s.license_class=? AND s.bank_version=?
                      AND s.scoring_version IS NOT DISTINCT FROM ? AND s.status='APPLIED' AND s.applied_seq<=?
                    ORDER BY e.source_service,e.source_outcome_key,e.source_revision DESC,s.applied_seq DESC
                )
                SELECT * FROM latest
                WHERE operation='UPSERT' AND status='VALID' AND identity_status='VERIFIED'
                  AND mapping_id IS NOT NULL AND occurred_at<=?
                ORDER BY occurred_at,source_service,source_outcome_key
                """, (r,n) -> new AppliedEvidence(
                r.getObject("evidence_id",UUID.class),r.getObject("sync_id",UUID.class),r.getString("source_service"),
                r.getString("source_outcome_key"),r.getInt("source_revision"),r.getLong("applied_seq"),
                r.getObject("occurred_at",OffsetDateTime.class).toInstant(),r.getObject("source_content_id",UUID.class),
                r.getObject("source_number",Integer.class),r.getObject("practice_question_id",Integer.class),
                r.getObject("mapping_id",UUID.class),r.getObject("source_session_id",UUID.class),r.getString("activity_type"),
                r.getString("outcome"),r.getObject("score",Integer.class),r.getObject("response_recorded",Boolean.class),
                r.getObject("first_response_ms",Integer.class),r.getObject("duration_ms",Integer.class),
                r.getString("reaction_class"),r.getString("independence_status"),r.getString("independent_key"),
                r.getString("source_content_hash")),scope.userId(),scope.domain().name(),scope.license(),scope.bankVersion(),
                scope.scoringVersion(),cutoff,asOf.atOffset(ZoneOffset.UTC));
    }
}
