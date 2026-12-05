package com.dts.dts_learning_intelligence.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

import static com.dts.dts_learning_intelligence.ingestion.LearningResultEnvelopeManifest.JSON;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "DTS_RECOVERY_TEST_DATABASE", matches = "dts_ai_learning_recovery_test_[0-9a-f]{12}")
class SupplementalLearningResultsPostgresTest {
    @Test
    void reconcilesSimulationAndStagesTheoryCorrectionAndRevoke() throws Exception {
        String origin = System.getenv("DTS_RECOVERY_TEST_ORIGIN");
        assertNotNull(origin);
        assertTrue(origin.matches("dts_ai_event_link_test_[0-9a-f]{12}"));
        String original = new JdbcTemplate(source(origin)).queryForObject("""
                SELECT payload::text FROM learning_intelligence.learning_event_inbox
                WHERE source_service='dts-practice' AND event_id=? AND conflict_count=0
                """, String.class, UUID.fromString(System.getenv("DTS_RECOVERY_TEST_EVENT_ID")));
        assertNotNull(original);
        var target = source(System.getenv("DTS_RECOVERY_TEST_DATABASE"));
        Flyway.configure().dataSource(target).defaultSchema("public").schemas("public")
                .baselineOnMigrate(false).cleanDisabled(true).load().migrate();
        var db = new JdbcTemplate(target);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(target));
        var inbox = new LearningEventInbox(db);
        var processor = new LearningResultIngestion(db);

        var valid = simulation(false);
        receive(tx,inbox,valid);
        applyNext(tx,processor);
        assertEquals("PROCESSED", status(db,valid));
        assertEquals("0:NO_RESPONSE:WAITING_MAPPING",db.queryForObject("""
                SELECT score || ':' || reaction_class || ':' || status
                FROM learning_intelligence.learning_evidence WHERE activity_type='SIMULATION_ATTEMPT'
                """,String.class));
        var invalid = simulation(true);
        receive(tx,inbox,invalid);
        applyNext(tx,processor);
        assertEquals("QUARANTINED:SIMULATION_SCORE_TIMELINE_CONFLICT", status(db,invalid));

        var wrongBank = simulation(false).put("bankVersion","dts-2026-600-v1");
        receive(tx,inbox,wrongBank);
        applyNext(tx,processor);
        assertEquals("QUARANTINED:SIMULATION_SCOPE_INVALID",status(db,wrongBank));

        var range = simulation(false);
        ((ObjectNode) range.path("items").get(0)).put("score",6);
        range=manifest(range);
        receive(tx,inbox,range);
        applyNext(tx,processor);
        assertEquals("QUARANTINED:SIMULATION_SCORE_OR_ID_INVALID",status(db,range));
        assertEquals(1, db.queryForObject("""
                SELECT count(*) FROM learning_intelligence.learning_evidence WHERE activity_type='SIMULATION_ATTEMPT'
                """, Integer.class));

        var theory = (ObjectNode) JSON.readTree(LearningEventEnvelope.parse(original,"dts-practice").canonicalPayload());
        var logical = (ObjectNode) theory.path("items").get(0);
        String key = logical.path("sourceOutcomeKey").asText();
        ObjectNode correct = correction(theory,logical,2,false);
        receive(tx,inbox,correct);
        applyNext(tx,processor);
        assertEquals("RETRY_PENDING:PREDECESSOR_PENDING",status(db,correct));
        receive(tx,inbox,theory);
        applyNext(tx,processor);
        db.update("""
                UPDATE learning_intelligence.learning_event_inbox SET next_attempt_at=now() WHERE event_id=?
                """,UUID.fromString(correct.get("eventId").asText()));
        applyNext(tx,processor);
        assertEquals("PROCESSED",status(db,correct));

        ObjectNode revoke = correction(theory,(ObjectNode) correct.path("items").get(0),3,true);
        receive(tx,inbox,revoke);
        applyNext(tx,processor);
        assertEquals("PROCESSED",status(db,revoke));
        assertEquals(java.util.List.of("1:UPSERT:CORRECT","2:UPSERT:INCORRECT","3:REVOKE:"),
                db.queryForList("""
                        SELECT source_revision || ':' || operation || ':' || coalesce(outcome,'') AS revision
                        FROM learning_intelligence.learning_evidence WHERE source_outcome_key=? ORDER BY source_revision
                        """,String.class,key));
        assertEquals(1,db.queryForObject("""
                SELECT count(DISTINCT occurred_at) FROM learning_intelligence.learning_evidence WHERE source_outcome_key=?
                """,Integer.class,key));
        assertEquals(3,db.queryForObject("""
                SELECT count(DISTINCT s.finalized_at) FROM learning_intelligence.learning_evidence e
                JOIN learning_intelligence.learning_result_sync s ON s.id=e.sync_id WHERE e.source_outcome_key=?
                """,Integer.class,key));
        assertEquals(0, db.queryForObject("""
                SELECT count(*) FROM learning_intelligence.learning_evidence WHERE is_current
                """,Integer.class));
        System.out.println("PASS PostgreSQL Simulation and Correction staging");
    }

    private static ObjectNode simulation(boolean wrongScore) throws Exception {
        var root = (ObjectNode) JSON.readTree("""
                {"schemaVersion":2,"eventType":"RESULT_FINALIZED","sourceService":"dts-practice",
                 "occurredAt":"2026-12-04T01:00:00Z","licenseClass":"B","domain":"SIMULATION",
                 "bankVersion":"fixture-simulation","scoringVersion":"scoring-fixture",
                 "operation":"FINALIZE","sourceType":"SIMULATION_ATTEMPT"}
                """);
        UUID id = UUID.randomUUID();
        root.put("eventId",UUID.randomUUID().toString());
        root.put("userId",UUID.randomUUID().toString());
        root.put("sourceSessionId",id.toString());
        root.put("resultKey","simulation-attempt:"+id);
        root.put("manifestSha256","a".repeat(64));
        var item=(ObjectNode) JSON.readTree("""
                {"sourceRevision":1,"operation":"UPSERT","finalizedAt":"2026-12-04T01:00:00Z","position":1,
                 "scenarioNumber":1,"score":0,"responseRecorded":false,"responseMs":null,"durationMs":100,
                 "scoringTimeline":{"t5StartMs":10,"t4StartMs":20,"t3StartMs":30,"t2StartMs":40,"t1StartMs":50,"t0EndMs":60},
                 "sourceContentHashSchema":"PRACTICE_SIMULATION_SNAPSHOT_V1","independence":"UNKNOWN"}
                """);
        item.put("sourceOutcomeKey",root.path("resultKey").asText());
        item.put("scenarioId",UUID.randomUUID().toString());
        item.put("sourceContentHash","b".repeat(64));
        if (wrongScore) item.put("score",1);
        root.putArray("items").add(item);
        return manifest(root);
    }

    private static ObjectNode correction(ObjectNode theory, ObjectNode prior, int revision, boolean revoke) throws Exception {
        var root = theory.deepCopy();
        root.put("eventId",UUID.randomUUID().toString());
        root.put("eventType","RESULT_CORRECTED");
        root.put("operation","CORRECTION");
        root.put("reason","fixture correction");
        String correctedAt = java.time.Instant.parse(theory.path("occurredAt").asText()).plusSeconds(revision * 60L).toString();
        root.put("occurredAt",correctedAt);
        root.put("targetResultKey",theory.path("resultKey").asText());
        root.put("resultKey",theory.path("resultKey").asText()+":correction:"+revision);
        var item = prior.deepCopy();
        item.put("sourceRevision",revision);
        item.put("finalizedAt",correctedAt);
        item.put("priorRevision",revision-1);
        item.put("priorHash",LearningResultEnvelopeManifest.hash(prior));
        item.put("operation",revoke ? "REVOKE" : "UPSERT");
        if (revoke) item.putNull("outcome");
        else item.put("outcome","INCORRECT");
        root.putArray("items").add(item);
        return manifest(root);
    }

    private static ObjectNode manifest(ObjectNode root) throws Exception {
        root.putObject("manifest");
        var canonical = (ObjectNode) JSON.readTree(LearningEventEnvelope.parse(root.toString(),"dts-practice").canonicalPayload());
        var manifest = canonical.putObject("manifest");
        manifest.put("expectedCount",canonical.path("items").size());
        var keys = manifest.putArray("items");
        for (var item : canonical.path("items")) {
            var k = keys.addObject();
            k.put("itemHash",LearningResultEnvelopeManifest.hash(item));
            k.put("sourceOutcomeKey",item.path("sourceOutcomeKey").asText());
            k.put("sourceRevision",item.path("sourceRevision").asInt());
        }
        manifest.put("checksum",LearningResultEnvelopeManifest.hash(manifest));
        return canonical;
    }

    private static void receive(TransactionTemplate tx, LearningEventInbox inbox, JsonNode root) throws Exception {
        var parsed = LearningEventEnvelope.parse(root.toString(),"dts-practice");
        tx.executeWithoutResult(status -> assertEquals(LearningEventInbox.Receipt.RECEIVED,inbox.receive(parsed)));
    }

    private static void applyNext(TransactionTemplate tx, LearningResultIngestion processor) {
        assertTrue(tx.execute(status -> processor.processNext()).booleanValue());
    }

    private static String status(JdbcTemplate db, JsonNode root) {
        return db.queryForObject("""
                SELECT concat_ws(':',status,last_error_code) FROM learning_intelligence.learning_event_inbox WHERE event_id=?
                """,String.class,UUID.fromString(root.path("eventId").asText()));
    }

    private static DriverManagerDataSource source(String db) {
        return new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:5439/"+db+"?connectTimeout=5",
                "dts_ai",System.getenv("DTS_RECOVERY_TEST_PASSWORD"));
    }
}
