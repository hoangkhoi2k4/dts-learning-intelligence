package com.dts.dts_learning_intelligence.ingestion;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.time.ZoneOffset;
import java.util.UUID;

@Service
public class LearningResultIngestion {
    private final JdbcTemplate jdbc;

    public LearningResultIngestion(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public boolean processNext() {
        var ready = jdbc.query("""
                SELECT id,source_service,event_id,payload::text AS payload,payload_hash
                FROM learning_intelligence.learning_event_inbox
                WHERE status IN ('RECEIVED','RETRY_PENDING') AND next_attempt_at<=now()
                ORDER BY next_attempt_at,id LIMIT 1 FOR UPDATE SKIP LOCKED
                """, LearningResultIngestion::readInboxRow);
        return !ready.isEmpty() && process(ready.get(0));
    }

    @Transactional
    public boolean processRecoveredSimulation(UUID eventId) {
        var rows = jdbc.query("""
                SELECT id,source_service,event_id,payload::text AS payload,payload_hash
                FROM learning_intelligence.learning_event_inbox
                WHERE source_service='dts-practice' AND event_id=?
                  AND event_type='RESULT_FINALIZED' AND payload->>'domain'='SIMULATION'
                  AND payload->>'sourceType'='SIMULATION_ATTEMPT'
                  AND status IN ('RECEIVED','RETRY_PENDING') AND next_attempt_at<=now()
                FOR UPDATE SKIP LOCKED
                """, LearningResultIngestion::readInboxRow,eventId);
        return !rows.isEmpty() && process(rows.get(0));
    }

    private static InboxRow readInboxRow(java.sql.ResultSet row,int index) throws java.sql.SQLException {
        return new InboxRow(row.getObject("id",UUID.class),row.getString("source_service"),
                row.getObject("event_id",UUID.class),row.getString("payload"),row.getString("payload_hash"));
    }

    private boolean process(InboxRow row) {
        TheoryExamResultManifest manifest;
        try {
            var envelope = LearningEventEnvelope.parse(row.payload(), row.source());
            if (!row.eventId().equals(envelope.eventId()) || !row.hash().equals(envelope.payloadHash())) {
                finish(row.id(), "QUARANTINED", "INBOX_IDENTITY_MISMATCH");
                return true;
            }
            var payload = LearningResultEnvelopeManifest.JSON.readTree(envelope.canonicalPayload());
            if ("SIMULATION".equals(payload.path("domain").asText()) || "RESULT_CORRECTED".equals(envelope.eventType())) {
                new SupplementalLearningResults(jdbc).stage(row.id(), envelope);
                finish(row.id(), "PROCESSED", null);
                return true;
            }
            manifest = TheoryExamResultManifest.verify(envelope);
        } catch (SupplementalLearningResults.WaitingForPredecessor waiting) {
            jdbc.update("""
                    UPDATE learning_intelligence.learning_event_inbox
                    SET status='RETRY_PENDING', last_error_code='PREDECESSOR_PENDING', attempts=attempts+1,
                        next_attempt_at=now()+interval '60 seconds',claim_token=NULL,lease_until=NULL
                    WHERE id=?
                    """, row.id());
            return true;
        } catch (LearningEventEnvelope.Rejected | TheoryExamResultManifest.Rejected rejected) {
            finish(row.id(), "QUARANTINED", rejected.getMessage());
            return true;
        } catch (IOException invalid) {
            finish(row.id(), "QUARANTINED", "INBOX_JSON_INVALID");
            return true;
        }

        UUID syncId = UUID.randomUUID();
        int inserted = jdbc.update("""
                INSERT INTO learning_intelligence.learning_result_sync
                    (id,source_service,result_key,source_type,operation,user_id,domain,license_class,bank_version,
                     source_session_id,expected_count,expected_keys,manifest_hash,learning_timezone,status,finalized_at,
                     last_error_code)
                VALUES (?,?,?,'THEORY_EXAM','FINALIZE',?,'THEORY',?,?,?,?,CAST(? AS jsonb),?,?,
                        'RETRY_PENDING',?,'MAPPING_HASH_CONTRACT_PENDING')
                ON CONFLICT (source_service,result_key) DO NOTHING
                """, syncId, manifest.source(), manifest.resultKey(), manifest.userId(), manifest.license(),
                manifest.bank(), manifest.sessionId(), manifest.items().size(), manifest.expectedKeys(),
                manifest.manifestHash(), manifest.timezone(), manifest.finalizedAt().atOffset(ZoneOffset.UTC));
        if (inserted == 0) {
            reconcileReplay(row.id(), manifest);
            return true;
        }

        // The Practice snapshot digest has a different field set from the AI catalog candidate digest.
        // No mapping is bound until identity, eligibility and the agreed content hash can be checked together.
        jdbc.batchUpdate("""
                INSERT INTO learning_intelligence.learning_evidence
                    (id,inbox_id,sync_id,source_service,source_outcome_key,source_revision,outcome_hash,operation,
                     source_content_id,source_number,practice_question_id,activity_type,outcome,source_content_hash,
                     identity_status,independence_status,status,occurred_at)
                VALUES (?,?,?,?,?,1,?,'UPSERT',?,?,?,'THEORY_EXAM',?,?,'VERIFIED','UNVERIFIED','WAITING_MAPPING',?)
                """, manifest.items().stream().map(item -> new Object[]{
                    UUID.randomUUID(), row.id(), syncId, manifest.source(), item.key(), item.outcomeHash(),
                    item.contentId(), item.sourceNumber(), item.practiceId(), item.outcome(), item.sourceHash(),
                    manifest.finalizedAt().atOffset(ZoneOffset.UTC)
                }).toList());
        finish(row.id(), "PROCESSED", null);
        return true;
    }

    private void reconcileReplay(UUID inboxId, TheoryExamResultManifest manifest) {
        var existing = jdbc.queryForObject("""
                SELECT id,(user_id=? AND domain='THEORY' AND source_type='THEORY_EXAM'
                    AND operation='FINALIZE' AND license_class=? AND bank_version=? AND source_session_id=?
                    AND finalized_at=? AND learning_timezone=? AND expected_count=? AND manifest_hash=?) AS same_result
                FROM learning_intelligence.learning_result_sync
                WHERE source_service=? AND result_key=? FOR UPDATE
                """, (r,i) -> new ResultReplay(r.getObject("id", UUID.class), r.getBoolean("same_result")),
                manifest.userId(), manifest.license(), manifest.bank(), manifest.sessionId(),
                manifest.finalizedAt().atOffset(ZoneOffset.UTC), manifest.timezone(), manifest.items().size(),
                manifest.manifestHash(), manifest.source(), manifest.resultKey());
        if (existing == null) throw new IllegalStateException("Missing locked learning result");
        if (existing.same()) {
            finish(inboxId, "PROCESSED", null);
            return;
        }
        jdbc.update("""
                UPDATE learning_intelligence.learning_result_sync
                SET status='RECONCILIATION_REQUIRED', last_error_code='RESULT_SCOPE_OR_MANIFEST_CONFLICT', updated_at=now()
                WHERE id=? AND status<>'APPLIED'
                """, existing.id());
        finish(inboxId, "QUARANTINED", "RESULT_SCOPE_OR_MANIFEST_CONFLICT");
    }

    private void finish(UUID inboxId, String status, String code) {
        jdbc.update("""
                UPDATE learning_intelligence.learning_event_inbox
                SET status=?, last_error_code=?, attempts=attempts+1, processed_at=now(),
                    claim_token=NULL, lease_until=NULL
                WHERE id=?
                """, status, code, inboxId);
    }

    private record InboxRow(UUID id, String source, UUID eventId, String payload, String hash) {}
    private record ResultReplay(UUID id, boolean same) {}
}
