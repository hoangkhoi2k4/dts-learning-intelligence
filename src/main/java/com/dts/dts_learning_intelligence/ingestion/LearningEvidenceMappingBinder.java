package com.dts.dts_learning_intelligence.ingestion;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Service
public class LearningEvidenceMappingBinder {
    private final JdbcTemplate jdbc;
    private final List<LearningContentHashVerifier> verifiers;

    public LearningEvidenceMappingBinder(JdbcTemplate jdbc, List<LearningContentHashVerifier> verifiers) {
        this.jdbc = jdbc;
        this.verifiers = List.copyOf(verifiers);
    }

    @Transactional
    public boolean bindNext() {
        return bind(null);
    }

    @Transactional
    public boolean bindRecoveredSimulation(UUID eventId) {
        return bind(java.util.Objects.requireNonNull(eventId));
    }

    private boolean bind(UUID eventId) {
        // Until an authoritative contract is installed there is nothing safe to bind or poll repeatedly.
        var theoryVerifier = uniqueVerifier("THEORY");
        var simulationVerifier = uniqueVerifier("SIMULATION");
        if (eventId!=null ? simulationVerifier==null : theoryVerifier==null && simulationVerifier==null) return false;
        var conditions = eventId==null ? "" : " AND i.event_id=? AND i.source_service='dts-practice' AND s.source_type='SIMULATION_ATTEMPT' ";
        Object[] parameters = eventId==null ? new Object[]{theoryVerifier!=null,simulationVerifier!=null}
                : new Object[]{false,true,eventId};
        var claims = jdbc.query("""
                SELECT s.id,i.id AS inbox_id,i.conflict_count,s.domain
                FROM learning_intelligence.learning_result_sync s
                JOIN learning_intelligence.learning_evidence e ON e.sync_id=s.id AND
                    e.source_outcome_key=(s.expected_keys->0->>'sourceOutcomeKey')
                JOIN learning_intelligence.learning_event_inbox i ON i.id=e.inbox_id
                WHERE s.status='RETRY_PENDING' AND s.next_attempt_at<=now()
                  AND s.last_error_code IN ('MAPPING_HASH_CONTRACT_PENDING','PUBLISHED_MAPPING_PENDING')
                  AND ((? AND s.domain='THEORY' AND s.source_type='THEORY_EXAM')
                    OR (? AND s.domain='SIMULATION' AND s.source_type IN ('SIMULATION_ATTEMPT','SIMULATION_EXAM_POSITION')))
                  AND s.operation='FINALIZE'
                  AND e.source_revision=1 AND e.status='WAITING_MAPPING'
                """+conditions+" ORDER BY s.next_attempt_at,s.id LIMIT 1 FOR UPDATE OF i SKIP LOCKED",
                (r,n) -> new Claim(r.getObject("id", UUID.class), r.getObject("inbox_id", UUID.class),
                r.getInt("conflict_count"), r.getString("domain")),parameters);
        if (claims.isEmpty()) return false;
        var claim = claims.get(0);
        var required = jdbc.query("""
                SELECT expected_count FROM learning_intelligence.learning_result_sync
                WHERE id=? AND status='RETRY_PENDING' AND next_attempt_at<=now() FOR UPDATE SKIP LOCKED
                """, (r,n) -> r.getInt("expected_count"), claim.syncId());
        if (required.isEmpty()) return false;
        if (claim.conflicts() > 0) {
            requireOne(jdbc.update("""
                    UPDATE learning_intelligence.learning_result_sync
                    SET status='RECONCILIATION_REQUIRED', last_error_code='ENVELOPE_HASH_CONFLICT',updated_at=now()
                    WHERE id=?
                    """, claim.syncId()));
            return true;
        }

        boolean isSimulation = "SIMULATION".equals(claim.domain());
        var verifier = isSimulation ? simulationVerifier : theoryVerifier;
        var matches = jdbc.query("""
                SELECT e.id AS evidence_id, e.source_content_id, e.practice_question_id, e.source_number,
                       s.bank_version, s.license_class, item->>'contentVersion' AS content_version,
                       item->>'sourceContentHashSchema' AS hash_schema, e.source_content_hash AS event_hash,
                       r.id AS release_id, m.id AS mapping_id, m.source_content_hash AS catalog_hash,
                       r.source_hash AS release_source_hash, s.scoring_version,
                       e.scoring_snapshot->>'manifestSha256' AS scoring_manifest,
                       e.scoring_snapshot->>'catalogHashSchema' AS proof_schema,
                       e.scoring_snapshot->>'catalogContentHash' AS proof_hash
                FROM learning_intelligence.learning_result_sync s
                JOIN learning_intelligence.learning_evidence e ON e.sync_id=s.id AND e.inbox_id=?
                JOIN learning_intelligence.learning_event_inbox i ON i.id=e.inbox_id
                CROSS JOIN LATERAL jsonb_array_elements(i.payload->'items') AS facts(item)
                JOIN learning_intelligence.knowledge_release r ON r.status='PUBLISHED' AND r.domain=s.domain
                    AND r.bank_version=s.bank_version AND r.scoring_version IS NOT DISTINCT FROM s.scoring_version
                JOIN learning_intelligence.content_mapping m ON m.release_id=r.id
                    AND m.source_content_id=e.source_content_id AND m.source_number=e.source_number
                    AND ((s.domain='THEORY' AND m.practice_question_id=e.practice_question_id
                          AND jsonb_exists(m.applicable_licenses,s.license_class)
                          AND m.content_version=item->>'contentVersion')
                      OR (s.domain='SIMULATION' AND m.practice_question_id IS NULL AND e.practice_question_id IS NULL
                          AND e.scoring_snapshot->>'scoringVersion'=s.scoring_version
                          AND e.scoring_snapshot->>'manifestSha256'=i.payload->>'manifestSha256'
                          AND e.scoring_snapshot->>'catalogHashSchema'=item->>'catalogHashSchema'
                          AND e.scoring_snapshot->>'catalogContentHash'=item->>'catalogContentHash'))
                JOIN learning_intelligence.skill leaf ON leaf.release_id=r.id AND leaf.id=m.primary_skill_id AND leaf.is_active
                WHERE s.id=? AND e.status='WAITING_MAPPING' AND e.mapping_id IS NULL AND NOT e.is_current
                  AND e.identity_status='VERIFIED' AND e.operation='UPSERT' AND e.source_revision=1
                  AND item->>'sourceOutcomeKey'=e.source_outcome_key
                  AND item->>'sourceContentHash'=e.source_content_hash
                  AND NOT EXISTS (SELECT 1 FROM learning_intelligence.skill child
                      WHERE child.release_id=leaf.release_id AND child.parent_id=leaf.id)
                FOR SHARE OF r
                """, (r,n) -> new Match(r.getObject("evidence_id", UUID.class),
                new LearningContentHashVerifier.SourceContent(r.getObject("source_content_id", UUID.class),
                        r.getObject("practice_question_id",Integer.class), r.getInt("source_number"), r.getString("bank_version"),
                        r.getString("license_class"), r.getString("content_version"),r.getString("hash_schema"),
                        r.getString("event_hash"), isSimulation ? new LearningContentHashVerifier.SimulationProof(
                                r.getString("scoring_version"),r.getString("scoring_manifest"),r.getString("proof_schema"),
                                r.getString("proof_hash"),r.getString("release_source_hash")) : null),
                new LearningContentHashVerifier.CatalogContent(r.getObject("release_id", UUID.class),
                        r.getObject("mapping_id", UUID.class), r.getString("catalog_hash"))),
                claim.inboxId(), claim.syncId());
        int itemCount = required.get(0);
        if (itemCount <= 0 || matches.size() != itemCount
                || matches.stream().map(Match::evidenceId).distinct().count() != itemCount
                || matches.stream().map(m -> m.catalog().releaseId()).distinct().count() != 1) {
            retry(claim.syncId(), "PUBLISHED_MAPPING_PENDING");
            return true;
        }
        if (matches.stream().anyMatch(match -> !allowContract(match,verifier))) {
            retry(claim.syncId(), "MAPPING_HASH_CONTRACT_PENDING");
            return true;
        }

        for (var match : matches) {
            requireOne(jdbc.update("""
                    UPDATE learning_intelligence.learning_evidence
                    SET mapping_id=?,status='VALID'
                    WHERE id=? AND sync_id=? AND status='WAITING_MAPPING' AND mapping_id IS NULL AND NOT is_current
                    """, match.catalog().mappingId(), match.evidenceId(), claim.syncId()));
        }
        requireOne(jdbc.update("""
                UPDATE learning_intelligence.learning_result_sync
                SET status='EVIDENCE_READY',last_error_code=NULL,updated_at=now()
                WHERE id=? AND status='RETRY_PENDING'
                """, claim.syncId()));
        return true;
    }

    private LearningContentHashVerifier uniqueVerifier(String domain) {
        var available = verifiers.stream().filter(verifier -> verifier.supports(domain)).toList();
        return available.size() == 1 ? available.get(0) : null;
    }

    private static boolean allowContract(Match match, LearningContentHashVerifier verifier) {
        var proof = match.source().simulationProof();
        if (proof != null && (!"DTS_CATALOG_SNAPSHOT_SHA256_V1_CANDIDATE".equals(proof.catalogHashSchema())
                || proof.manifestSha256() == null || !proof.manifestSha256().matches("[0-9a-f]{64}")
                || !match.catalog().hash().equals(proof.catalogContentHash()))) {
            return false;
        }
        return verifier.matches(match.source(),match.catalog());
    }

    private void retry(UUID syncId, String reason) {
        requireOne(jdbc.update("""
                UPDATE learning_intelligence.learning_result_sync
                SET attempts=attempts+1,next_attempt_at=now()+interval '60 seconds',
                    last_error_code=?,updated_at=now() WHERE id=? AND status='RETRY_PENDING'
                """, reason, syncId));
    }

    private static void requireOne(int changed) {
        if (changed != 1) throw new IllegalStateException("Learning result changed while binding mappings");
    }

    private record Claim(UUID syncId, UUID inboxId, int conflicts, String domain) {}
    private record Match(UUID evidenceId, LearningContentHashVerifier.SourceContent source,
                         LearningContentHashVerifier.CatalogContent catalog) {}
}
