package com.dts.dts_learning_intelligence.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "DTS_RESULT_TEST_DATABASE", matches = "dts_ai_learning_result_test_[0-9a-f]{12}")
class LearningResultIngestionPostgresTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SOURCE = "dts-practice";

    @Test
    void stagesTheRealLocalKafkaFixtureAndRejectsBadManifestAndReplayConflict() throws Exception {
        String sourceDatabase = System.getenv("DTS_RESULT_TEST_ORIGIN");
        assertNotNull(sourceDatabase);
        assertTrue(sourceDatabase.matches("dts_ai_event_link_test_[0-9a-f]{12}"));
        UUID eventId = UUID.fromString(System.getenv("DTS_RESULT_TEST_EVENT_ID"));
        var origin = new JdbcTemplate(dataSource(sourceDatabase));
        String original = origin.queryForObject("""
                SELECT payload::text FROM learning_intelligence.learning_event_inbox
                WHERE source_service=? AND event_id=? AND status='RECEIVED' AND conflict_count=0
                """, String.class, SOURCE, eventId);
        assertNotNull(original);

        var target = dataSource(System.getenv("DTS_RESULT_TEST_DATABASE"));
        Flyway.configure().dataSource(target).defaultSchema("public").schemas("public")
                .baselineOnMigrate(false).cleanDisabled(true).load().migrate();
        var db = new JdbcTemplate(target);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(target));
        var inbox = new LearningEventInbox(db);
        var processor = new LearningResultIngestion(db);

        receive(tx, inbox, original);
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> {
            assertTrue(processor.processNext());
            throw new IllegalStateException("rollback after staging");
        }));
        assertEquals(0, count(db, "learning_result_sync"));
        assertEquals(0, count(db, "learning_evidence"));

        assertTrue(tx.execute(status -> processor.processNext()).booleanValue());
        assertEquals(1, count(db, "learning_result_sync"));
        assertEquals(10, count(db, "learning_evidence"));
        var totals = db.queryForMap("""
                SELECT count(*) FILTER (WHERE outcome='CORRECT') AS correct,
                       count(*) FILTER (WHERE outcome='INCORRECT') AS incorrect,
                       count(*) FILTER (WHERE outcome='UNANSWERED') AS unanswered,
                       count(*) FILTER (WHERE status='WAITING_MAPPING' AND mapping_id IS NULL AND NOT is_current) AS waiting
                FROM learning_intelligence.learning_evidence
                """);
        assertEquals(7L, totals.get("correct"));
        assertEquals(2L, totals.get("incorrect"));
        assertEquals(1L, totals.get("unanswered"));
        assertEquals(10L, totals.get("waiting"));
        assertEquals("RETRY_PENDING:MAPPING_HASH_CONTRACT_PENDING", db.queryForObject("""
                SELECT status || ':' || last_error_code FROM learning_intelligence.learning_result_sync
                """, String.class));
        System.out.println("PASS Theory Evidence: 10 WAITING_MAPPING, 7 CORRECT, 2 INCORRECT, 1 UNANSWERED");

        ObjectNode replay = withNewEventId(original);
        receive(tx, inbox, JSON.writeValueAsString(replay));
        assertTrue(tx.execute(status -> processor.processNext()).booleanValue());
        assertEquals("PROCESSED", status(db, replay));
        assertEquals(10, count(db, "learning_evidence"));

        ObjectNode tampered = withNewEventId(original);
        ((ObjectNode) tampered.path("items").get(0)).put("outcome", "INCORRECT");
        receive(tx, inbox, JSON.writeValueAsString(tampered));
        assertTrue(tx.execute(status -> processor.processNext()).booleanValue());
        assertEquals("QUARANTINED:MANIFEST_ITEM_HASH_MISMATCH", status(db, tampered));

        ObjectNode missing = withNewEventId(original);
        ((com.fasterxml.jackson.databind.node.ArrayNode) missing.path("items")).remove(0);
        receive(tx, inbox, JSON.writeValueAsString(missing));
        assertTrue(tx.execute(status -> processor.processNext()).booleanValue());
        assertEquals("QUARANTINED:MANIFEST_ITEM_COUNT_MISMATCH", status(db, missing));

        ObjectNode changedScope = withNewEventId(original);
        changedScope.put("userId", UUID.randomUUID().toString());
        receive(tx, inbox, JSON.writeValueAsString(changedScope));
        assertTrue(tx.execute(status -> processor.processNext()).booleanValue());
        assertEquals("QUARANTINED:RESULT_SCOPE_OR_MANIFEST_CONFLICT", status(db, changedScope));
        assertEquals("RECONCILIATION_REQUIRED", db.queryForObject("""
                SELECT status FROM learning_intelligence.learning_result_sync
                """, String.class));
        assertEquals(10, count(db, "learning_evidence"));
        assertEquals(0, db.queryForObject("""
                SELECT count(*) FROM learning_intelligence.learning_evidence WHERE is_current
                """, Integer.class));
        assertFalse(tx.execute(status -> processor.processNext()).booleanValue());
        assertEquals(8, db.queryForObject("""
                SELECT count(*) FROM public.flyway_schema_history WHERE success AND version IN ('1','2','3','4','5','6','7','8')
                """, Integer.class));
        System.out.println("PASS PostgreSQL Learning Result: Flyway V1-V8, rollback, replay and manifest quarantine");
    }

    private static void receive(TransactionTemplate tx, LearningEventInbox inbox, String body) throws Exception {
        var envelope = LearningEventEnvelope.parse(body, SOURCE);
        assertEquals(LearningEventInbox.Receipt.RECEIVED, tx.execute(status -> inbox.receive(envelope)));
    }

    private static ObjectNode withNewEventId(String raw) throws Exception {
        return ((ObjectNode) JSON.readTree(raw)).put("eventId", UUID.randomUUID().toString());
    }

    private static String status(JdbcTemplate db, ObjectNode row) {
        return db.queryForObject("""
                SELECT concat_ws(':',status,last_error_code) FROM learning_intelligence.learning_event_inbox
                WHERE source_service=? AND event_id=?
                """, String.class, SOURCE, UUID.fromString(row.path("eventId").asText()));
    }

    private static int count(JdbcTemplate db, String table) {
        return db.queryForObject("SELECT count(*) FROM learning_intelligence." + table, Integer.class);
    }

    private static DriverManagerDataSource dataSource(String db) {
        return new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:5439/" + db + "?connectTimeout=5",
                "dts_ai", System.getenv("DTS_RESULT_TEST_PASSWORD"));
    }
}
