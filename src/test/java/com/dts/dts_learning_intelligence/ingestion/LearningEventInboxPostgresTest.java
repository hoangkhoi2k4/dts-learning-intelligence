package com.dts.dts_learning_intelligence.ingestion;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "DTS_INBOX_TEST_DATABASE", matches = "dts_ai_inbox_test_[0-9a-f]{12}")
class LearningEventInboxPostgresTest {
    @Test
    void preservesOriginalOnDuplicateConcurrentReceiveAndConflict() throws Exception {
        String db = System.getenv("DTS_INBOX_TEST_DATABASE");
        String password = System.getenv("DTS_INBOX_TEST_PASSWORD");
        assertNotNull(password);
        var dataSource = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:5439/" + db + "?connectTimeout=5",
                "dts_ai", password);
        Flyway.configure().dataSource(dataSource).defaultSchema("public").schemas("public")
                .baselineOnMigrate(false).cleanDisabled(true).load().migrate();

        var jdbc = new JdbcTemplate(dataSource);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        var inbox = new LearningEventInbox(jdbc);
        UUID key = UUID.randomUUID();
        var first = LearningEventEnvelope.parse(LearningEventInboxTest.fixture(key), LearningEventInboxTest.SOURCE);
        var conflict = LearningEventEnvelope.parse(LearningEventInboxTest.fixture(key).replace("CORRECT", "INCORRECT"),
                LearningEventInboxTest.SOURCE);

        // A commit failure or rollback before ACK must leave the event replayable.
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> {
            assertEquals(LearningEventInbox.Receipt.RECEIVED, inbox.receive(first));
            throw new IllegalStateException("simulated rollback");
        }));

        var pool = Executors.newFixedThreadPool(2);
        try {
            Callable<LearningEventInbox.Receipt> delivery = () -> tx.execute(status -> inbox.receive(first));
            var a = pool.submit(delivery);
            var b = pool.submit(delivery);
            assertEquals(Set.of(LearningEventInbox.Receipt.RECEIVED, LearningEventInbox.Receipt.DUPLICATE),
                    Set.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS)));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(LearningEventInbox.Receipt.DUPLICATE, tx.execute(status -> inbox.receive(first)));
        assertEquals(LearningEventInbox.Receipt.CONFLICT, tx.execute(status -> inbox.receive(conflict)));
        var row = jdbc.queryForMap("""
                SELECT status, payload_hash, conflict_count, last_conflict_hash,
                       payload->'items'->0->>'outcome' AS outcome
                FROM learning_intelligence.learning_event_inbox WHERE source_service=? AND event_id=?
                """, LearningEventInboxTest.SOURCE, key);
        assertEquals("QUARANTINED", row.get("status"));
        assertEquals(first.payloadHash(), row.get("payload_hash"));
        assertEquals(conflict.payloadHash(), row.get("last_conflict_hash"));
        assertEquals(1, row.get("conflict_count"));
        assertEquals("CORRECT", row.get("outcome"));
        assertEquals(1, jdbc.queryForObject("""
                SELECT count(*) FROM public.flyway_schema_history WHERE success AND version='6'
                """, Integer.class));
        System.out.println("PASS PostgreSQL Inbox: Flyway, rollback, concurrent delivery, replay and conflict");
    }
}
