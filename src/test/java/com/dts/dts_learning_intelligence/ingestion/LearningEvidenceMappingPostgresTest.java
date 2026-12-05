package com.dts.dts_learning_intelligence.ingestion;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "DTS_MAPPING_TEST_DATABASE", matches = "dts_ai_evidence_mapping_test_[0-9a-f]{12}")
class LearningEvidenceMappingPostgresTest {
    @Test
    void waitsUntilEveryItemHasVerifiedPublishedMapping() throws Exception {
        String origin = System.getenv("DTS_MAPPING_TEST_ORIGIN");
        assertNotNull(origin);
        assertTrue(origin.matches("dts_ai_event_link_test_[0-9a-f]{12}"));
        var source = new JdbcTemplate(dataSource(origin));
        String raw = source.queryForObject("""
                SELECT payload::text FROM learning_intelligence.learning_event_inbox
                WHERE source_service='dts-practice' AND event_id=? AND conflict_count=0
                """, String.class, UUID.fromString(System.getenv("DTS_MAPPING_TEST_EVENT_ID")));
        assertNotNull(raw);
        var envelope = LearningEventEnvelope.parse(raw, "dts-practice");
        var manifest = TheoryExamResultManifest.verify(envelope);
        assertEquals(10, manifest.items().size());
        assertEquals("fixture-theory", manifest.bank());

        var target = dataSource(System.getenv("DTS_MAPPING_TEST_DATABASE"));
        Flyway.configure().dataSource(target).defaultSchema("public").schemas("public")
                .baselineOnMigrate(false).cleanDisabled(true).load().migrate();
        var jdbc = new JdbcTemplate(target);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(target));
        var inbox = new LearningEventInbox(jdbc);
        var ingestion = new LearningResultIngestion(jdbc);
        tx.executeWithoutResult(status -> {
            inbox.receive(envelope);
            assertTrue(ingestion.processNext());
        });

        var unconfigured = new LearningEvidenceMappingBinder(jdbc, List.of());
        assertFalse(tx.execute(status -> unconfigured.bindNext()).booleanValue());
        assertWaiting(jdbc, "MAPPING_HASH_CONTRACT_PENDING");
        UUID release = seedFixtureRelease(jdbc, manifest);
        LearningContentHashVerifier fixtureVerifier = (item, mapping) ->
                "PRACTICE_QUESTION_SNAPSHOT_V1".equals(item.hashSchema()) && item.hash().equals(mapping.hash());
        var binder = new LearningEvidenceMappingBinder(jdbc, List.of(fixtureVerifier));
        assertTrue(tx.execute(status -> binder.bindNext()).booleanValue());
        assertWaiting(jdbc, "PUBLISHED_MAPPING_PENDING");

        // Publish a synthetic release inside a disposable test DB only.
        assertEquals(1, jdbc.update("""
                UPDATE learning_intelligence.knowledge_release SET status='PUBLISHED',published_by=?,published_at=now()
                WHERE id=? AND status='APPROVED'
                """, UUID.randomUUID(), release));
        requeue(jdbc);
        var disagree = new LearningEvidenceMappingBinder(jdbc,
                List.of((item, mapping) -> item.practiceId() != 1 && fixtureVerifier.matches(item, mapping)));
        assertTrue(tx.execute(status -> disagree.bindNext()).booleanValue());
        assertWaiting(jdbc, "MAPPING_HASH_CONTRACT_PENDING");

        requeue(jdbc);
        assertTrue(tx.execute(status -> binder.bindNext()).booleanValue());
        assertEquals(10, count(jdbc, "status='VALID' AND mapping_id IS NOT NULL AND NOT is_current"));
        assertEquals("EVIDENCE_READY", jdbc.queryForObject("""
                SELECT status FROM learning_intelligence.learning_result_sync
                """, String.class));
        assertFalse(tx.execute(status -> binder.bindNext()).booleanValue());
        System.out.println("PASS PostgreSQL Evidence Mapping: contract guard, approved-release guard, all-or-nothing and retry");
    }

    private static UUID seedFixtureRelease(JdbcTemplate jdbc, TheoryExamResultManifest manifest) {
        UUID release = UUID.randomUUID();
        UUID skill = UUID.randomUUID();
        UUID author = UUID.randomUUID();
        String h = "a".repeat(64);
        jdbc.update("""
                INSERT INTO learning_intelligence.knowledge_release
                    (id,domain,bank_version,taxonomy_version,mapping_version,taxonomy_hash,mapping_hash,source_hash,
                     status,revision,created_by,updated_at)
                VALUES (?,'THEORY',?,'fixture-taxonomy','fixture-mapping',?,?,?,'DRAFT',1,?,now())
                """, release, manifest.bank(), h, h, h, author);
        jdbc.update("""
                INSERT INTO learning_intelligence.skill
                    (id,release_id,skill_code,skill_name,sort_order,is_active,description,inclusion_criteria,exclusion_criteria)
                VALUES (?,?,'LAW','Law',0,true,'fixture','fixture','fixture')
                """, skill, release);
        jdbc.batchUpdate("""
                INSERT INTO learning_intelligence.content_mapping
                    (id,release_id,primary_skill_id,source_content_id,source_number,practice_question_id,
                     applicable_licenses,critical_licenses,content_version,source_content_hash,reviewed_by,reviewed_at)
                VALUES (?,?,?,?,?,?,CAST('["B"]' AS jsonb),CAST('[]' AS jsonb),'1',?,?,now())
                """, manifest.items().stream().map(item -> new Object[]{UUID.randomUUID(), release, skill,
                    item.contentId(),item.sourceNumber(),item.practiceId(),item.sourceHash(),UUID.randomUUID()}).toList());
        assertEquals(1, jdbc.update("""
                UPDATE learning_intelligence.knowledge_release SET validated_revision=revision WHERE id=?
                """, release));
        assertEquals(1, jdbc.update("""
                UPDATE learning_intelligence.knowledge_release SET status='APPROVED',approved_by=?,approved_at=now()
                WHERE id=? AND status='DRAFT'
                """, UUID.randomUUID(), release));
        return release;
    }

    private static DriverManagerDataSource dataSource(String db) {
        return new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:5439/" + db + "?connectTimeout=5",
                "dts_ai", System.getenv("DTS_MAPPING_TEST_PASSWORD"));
    }

    private static void assertWaiting(JdbcTemplate jdbc, String reason) {
        assertEquals(10, count(jdbc, "status='WAITING_MAPPING' AND mapping_id IS NULL AND NOT is_current"));
        assertEquals(reason, jdbc.queryForObject("""
                SELECT last_error_code FROM learning_intelligence.learning_result_sync
                WHERE status='RETRY_PENDING'
                """, String.class));
    }

    private static void requeue(JdbcTemplate jdbc) {
        jdbc.update("UPDATE learning_intelligence.learning_result_sync SET next_attempt_at=now() WHERE status='RETRY_PENDING'");
    }

    private static int count(JdbcTemplate jdbc, String predicate) {
        return jdbc.queryForObject("SELECT count(*) FROM learning_intelligence.learning_evidence WHERE " + predicate,
                Integer.class);
    }
}
