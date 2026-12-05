package com.dts.dts_learning_intelligence.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Objects;
import java.util.UUID;

import static com.dts.dts_learning_intelligence.ingestion.LearningResultEnvelopeManifest.*;

final class SupplementalLearningResults {
    private final JdbcTemplate jdbc;

    SupplementalLearningResults(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void stage(UUID inboxId, LearningEventEnvelope envelope) throws IOException {
        JsonNode root = JSON.readTree(envelope.canonicalPayload());
        check("dts-practice".equals(envelope.source()), "SUPPLEMENTAL_RESULT_SOURCE_INVALID");
        String manifestHash = verify(root);
        if ("RESULT_CORRECTED".equals(envelope.eventType())) {
            stageCorrection(inboxId, envelope, root, manifestHash);
        } else {
            stageSimulation(inboxId, envelope, root, manifestHash);
        }
    }

    private void stageSimulation(UUID inboxId, LearningEventEnvelope envelope, JsonNode root, String manifestHash) throws IOException {
        String type = root.path("sourceType").asText();
        boolean exam = "SIMULATION_EXAM_POSITION".equals(type);
        String sessionKey = (exam ? "simulation-exam:" : "simulation-attempt:") + root.path("sourceSessionId").asText();
        check("RESULT_FINALIZED".equals(envelope.eventType()) && "FINALIZE".equals(root.path("operation").asText())
                && "SIMULATION".equals(root.path("domain").asText()) && (exam || "SIMULATION_ATTEMPT".equals(type))
                && sessionKey.equals(root.path("resultKey").asText())
                && !root.path("bankVersion").asText().equals("dts-2026-600-v1")
                && root.path("scoringVersion").asText().matches("[A-Za-z0-9._:-]{1,128}"),
                "SIMULATION_SCOPE_INVALID");
        var items = root.path("items");
        check(items.size() == (exam ? 10 : 1), "SIMULATION_POSITION_COUNT_INVALID");
        UUID syncId = UUID.randomUUID();
        var rows = new ArrayList<Object[]>();
        for (int index = 0; index < items.size(); index++) {
            var item = items.get(index);
            var facts = SimulationResultFacts.read(root, item, sessionKey, index+1, exam);
            rows.add(new Object[]{UUID.randomUUID(),inboxId,syncId,envelope.source(),
                    item.path("sourceOutcomeKey").asText(),hash(item),facts.scenario(),facts.number(),type,
                    facts.score(),facts.recorded(),facts.response(),facts.duration(),facts.reaction(),facts.hash(),
                    facts.snapshot(),envelope.occurredAt().atOffset(ZoneOffset.UTC)});
        }
        if (!insert(syncId, envelope, root, manifestHash, null, "MAPPING_HASH_CONTRACT_PENDING")) return;
        jdbc.batchUpdate("""
                INSERT INTO learning_intelligence.learning_evidence
                    (id,inbox_id,sync_id,source_service,source_outcome_key,source_revision,outcome_hash,operation,
                     source_content_id,source_number,activity_type,score,response_recorded,first_response_ms,
                     duration_ms,reaction_class,source_content_hash,scoring_snapshot,identity_status,
                     independence_status,status,occurred_at)
                VALUES (?,?,?,?,?,1,?,'UPSERT',?,?,?,?,?,?,?,?,?,CAST(? AS jsonb),
                        'VERIFIED','UNVERIFIED','WAITING_MAPPING',?)
                """, rows);
    }

    private void stageCorrection(UUID inboxId, LearningEventEnvelope envelope, JsonNode root, String manifestHash) throws IOException {
        String targetKey = root.path("targetResultKey").asText(), reason = root.path("reason").asText();
        check("CORRECTION".equals(root.path("operation").asText()) && "THEORY".equals(root.path("domain").asText())
                && "THEORY_EXAM".equals(root.path("sourceType").asText())
                && !targetKey.isBlank() && targetKey.length() <= 255 && !root.path("resultKey").asText().equals(targetKey)
                && !reason.isBlank() && reason.length() <= 255, "CORRECTION_SCOPE_INVALID");
        var targets = jdbc.query("""
                SELECT id,(user_id=? AND domain=? AND source_type=? AND bank_version=? AND license_class=?
                    AND source_session_id=? AND learning_timezone=?) AS same_scope
                FROM learning_intelligence.learning_result_sync
                WHERE source_service=? AND result_key=? AND operation='FINALIZE' FOR UPDATE
                """, (r,n) -> new Target(r.getObject("id",UUID.class),r.getBoolean("same_scope")),
                UUID.fromString(root.path("userId").asText()),root.path("domain").asText(),root.path("sourceType").asText(),
                root.path("bankVersion").asText(),root.path("licenseClass").asText(),
                UUID.fromString(root.path("sourceSessionId").asText()), root.path("learningTimezone").asText("Asia/Ho_Chi_Minh"),
                envelope.source(),targetKey);
        if (targets.isEmpty()) throw new WaitingForPredecessor();
        var target = targets.get(0);
        check(target.sameScope(), "CORRECTION_SCOPE_MISMATCH");

        UUID syncId = UUID.randomUUID();
        var rows = new ArrayList<Object[]>();
        for (var item : root.path("items")) {
            int revision = integer(item,"sourceRevision");
            String key = item.path("sourceOutcomeKey").asText(), operation = item.path("operation").asText();
            check(revision >= 2 && integer(item,"priorRevision") == revision-1
                    && ("UPSERT".equals(operation) || "REVOKE".equals(operation)), "CORRECTION_REVISION_INVALID");
            var prior = jdbc.query("""
                    SELECT e.id,e.outcome_hash,e.source_content_id,e.source_number,e.practice_question_id,e.source_content_hash,e.occurred_at
                    FROM learning_intelligence.learning_evidence e
                    JOIN learning_intelligence.learning_result_sync s ON s.id=e.sync_id
                    WHERE e.source_service=? AND e.source_outcome_key=? AND e.source_revision=?
                        AND (s.id=? OR s.target_sync_id=?) FOR UPDATE OF e
                    """, (r,n) -> new Prior(r.getObject("id",UUID.class),r.getString("outcome_hash"),
                    r.getObject("source_content_id",UUID.class),r.getInt("source_number"),r.getInt("practice_question_id"),
                    r.getString("source_content_hash"),r.getObject("occurred_at",OffsetDateTime.class)),
                    envelope.source(),key,revision-1,target.id(),target.id());
            if (prior.isEmpty()) throw new WaitingForPredecessor();
            Prior p = prior.get(0);
            check(p.hash().equals(sha(item,"priorHash")) && p.content().toString().equals(item.path("contentBuilderQuestionId").asText())
                    && p.number() == integer(item,"sourceQuestionId") && p.practice() == integer(item,"practiceQuestionId")
                    && p.sourceHash().equals(sha(item,"sourceContentHash")),"CORRECTION_PREDECESSOR_MISMATCH");
            String outcome = item.path("outcome").asText(null);
            check("REVOKE".equals(operation) ? item.path("outcome").isNull() :
                    java.util.Set.of("CORRECT","INCORRECT","UNANSWERED").contains(Objects.toString(outcome,"")),
                    "CORRECTION_OUTCOME_INVALID");
            String outcomeHash = hash(item);
            var successors = jdbc.query("""
                    SELECT s.result_key,e.outcome_hash FROM learning_intelligence.learning_evidence e
                    JOIN learning_intelligence.learning_result_sync s ON s.id=e.sync_id
                    WHERE e.supersedes_id=?
                    """, (r,n) -> new Successor(r.getString(1),r.getString(2)), p.id());
            check(successors.isEmpty() || (successors.get(0).key().equals(root.path("resultKey").asText())
                    && successors.get(0).hash().equals(outcomeHash)), "CORRECTION_REVISION_CONFLICT");
            rows.add(new Object[]{UUID.randomUUID(),inboxId,syncId,envelope.source(),key,revision,outcomeHash,
                    operation,p.id(),p.content(),p.number(),p.practice(),outcome,p.sourceHash(),p.occurredAt()});
        }

        if (!insert(syncId, envelope, root, manifestHash, target.id(), "CORRECTION_APPLY_PENDING")) return;
        jdbc.batchUpdate("""
                INSERT INTO learning_intelligence.learning_evidence
                    (id,inbox_id,sync_id,source_service,source_outcome_key,source_revision,outcome_hash,operation,
                     supersedes_id,source_content_id,source_number,practice_question_id,activity_type,outcome,
                     source_content_hash,identity_status,independence_status,status,occurred_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,'THEORY_EXAM',?,?,'VERIFIED','UNVERIFIED','STAGED',?)
                """, rows);
    }

    private boolean insert(UUID id, LearningEventEnvelope envelope, JsonNode root, String hash,
                           UUID target, String reason) {
        var user = UUID.fromString(root.path("userId").asText());
        var session = UUID.fromString(root.path("sourceSessionId").asText());
        String domain = root.path("domain").asText(), bank = root.path("bankVersion").asText();
        String type = root.path("sourceType").asText(), operation = root.path("operation").asText();
        String license = root.path("licenseClass").asText(), key = root.path("resultKey").asText();
        String scoring = root.path("scoringVersion").asText(null);
        String zone = root.path("learningTimezone").asText("Asia/Ho_Chi_Minh");
        var at = envelope.occurredAt().atOffset(ZoneOffset.UTC);
        check(java.time.ZoneId.getAvailableZoneIds().contains(zone)
                && java.util.Set.of("A1","A","B1","B","C1","C","D1","D2","D","BE","C1E","CE","D1E","D2E","DE").contains(license)
                && ("SIMULATION".equals(domain) || scoring == null), "RESULT_SCOPE_INVALID");
        int inserted = jdbc.update("""
                INSERT INTO learning_intelligence.learning_result_sync
                    (id,source_service,result_key,source_type,operation,target_sync_id,user_id,domain,license_class,
                     bank_version,scoring_version,source_session_id,expected_count,expected_keys,manifest_hash,
                     learning_timezone,status,finalized_at,last_error_code)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,CAST(? AS jsonb),?,?,'RETRY_PENDING',?,?)
                ON CONFLICT (source_service,result_key) DO NOTHING
                """, id,envelope.source(),key,type,operation,target,user,domain,license,bank,scoring,session,
                root.path("items").size(),root.path("manifest").path("items").toString(),hash,zone,at,reason);
        if (inserted == 1) return true;
        Boolean same = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM learning_intelligence.learning_result_sync
                WHERE source_service=? AND result_key=? AND user_id=? AND domain=? AND license_class=?
                  AND bank_version=? AND source_session_id=? AND manifest_hash=? AND source_type=? AND operation=?
                  AND target_sync_id IS NOT DISTINCT FROM ? AND scoring_version IS NOT DISTINCT FROM ?
                  AND learning_timezone=? AND finalized_at=?)
                """, Boolean.class,envelope.source(),key,user,domain,license,bank,session,hash,type,operation,target,scoring,zone,at);
        check(Boolean.TRUE.equals(same), "RESULT_SCOPE_OR_MANIFEST_CONFLICT");
        return false;
    }

    private record Successor(String key, String hash) {}
    private record Target(UUID id, boolean sameScope) {}
    private record Prior(UUID id,String hash,UUID content,int number,int practice,String sourceHash,
                         OffsetDateTime occurredAt) {}
    static final class WaitingForPredecessor extends IllegalStateException {}
}
