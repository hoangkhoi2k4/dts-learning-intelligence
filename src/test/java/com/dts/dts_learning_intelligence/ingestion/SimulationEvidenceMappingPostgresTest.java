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

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static com.dts.dts_learning_intelligence.ingestion.LearningResultEnvelopeManifest.JSON;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="DTS_SIM_MAPPING_TEST_DATABASE",matches="dts_ai_sim_mapping_test_[0-9a-f]{12}")
class SimulationEvidenceMappingPostgresTest {
    @Test
    void simulationProofRequiresPublishedScopeAndAnIndependentVerifierBeforeBinding() throws Exception {
        var catalog = JSON.readTree(Path.of(System.getenv("DTS_SIM_MAPPING_TEST_FIXTURE")).toFile());
        var source = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:5439/"
                +System.getenv("DTS_SIM_MAPPING_TEST_DATABASE")+"?connectTimeout=5","dts_ai",
                System.getenv("DTS_SIM_MAPPING_TEST_PASSWORD"));
        Flyway.configure().dataSource(source).defaultSchema("public").schemas("public")
                .baselineOnMigrate(false).cleanDisabled(true).load().migrate();
        var jdbc = new JdbcTemplate(source);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var inbox = new LearningEventInbox(jdbc);
        var ingestion = new LearningResultIngestion(jdbc);
        UUID release = seedTestRelease(jdbc,catalog);
        var event = envelope(catalog,catalog.path("manifestSha256").asText());
        ingest(tx,inbox,ingestion,event);
        UUID originalSync = sync(jdbc,event);

        var verifier = new LearningContentHashVerifier() {
            @Override public boolean supports(String domain) { return "SIMULATION".equals(domain); }
            @Override public boolean matches(SourceContent item, CatalogContent mapping) {
                var proof = item.simulationProof();
                return release.equals(mapping.releaseId()) && "B".equals(item.license())
                        && item.practiceId() == null && "PRACTICE_SIMULATION_SNAPSHOT_V1".equals(item.hashSchema())
                        && catalog.path("bankVersion").asText().equals(item.bank())
                        && catalog.path("scoringVersion").asText().equals(proof.scoringVersion())
                        && catalog.path("manifestSha256").asText().equals(proof.manifestSha256())
                        && catalog.path("catalogReleaseSourceHash").asText().equals(proof.catalogReleaseSourceHash());
            }
        };

        var empty = new LearningEvidenceMappingBinder(jdbc,List.of());
        assertFalse(tx.execute(status -> empty.bindNext()).booleanValue());
        assertEquals("WAITING_MAPPING",evidenceStatus(jdbc,originalSync));

        var binder = new LearningEvidenceMappingBinder(jdbc,List.of(verifier));
        assertTrue(tx.execute(status -> binder.bindNext()).booleanValue());
        assertEquals("PUBLISHED_MAPPING_PENDING",lastError(jdbc,originalSync));
        assertEquals("WAITING_MAPPING",evidenceStatus(jdbc,originalSync));
        assertEquals(1,jdbc.update("""
                UPDATE learning_intelligence.knowledge_release SET status='PUBLISHED',published_by=?,published_at=now()
                WHERE id=? AND status='APPROVED'
                """,UUID.randomUUID(),release));
        jdbc.update("UPDATE learning_intelligence.learning_result_sync SET next_attempt_at=now() WHERE id=?",originalSync);
        assertTrue(tx.execute(status -> binder.bindNext()).booleanValue());
        assertEquals("EVIDENCE_READY",jdbc.queryForObject("""
                SELECT status FROM learning_intelligence.learning_result_sync WHERE id=?
                """,String.class,originalSync));
        assertEquals("VALID",evidenceStatus(jdbc,originalSync));

        var wrongManifest = envelope(catalog,"f".repeat(64));
        ingest(tx,inbox,ingestion,wrongManifest);
        UUID wrongSync = sync(jdbc,wrongManifest);
        assertTrue(tx.execute(status -> binder.bindNext()).booleanValue());
        assertEquals("MAPPING_HASH_CONTRACT_PENDING",lastError(jdbc,wrongSync));
        assertEquals("WAITING_MAPPING",evidenceStatus(jdbc,wrongSync));
        assertEquals(0,jdbc.queryForObject("""
                SELECT count(*) FROM learning_intelligence.learning_evidence WHERE is_current
                """,Integer.class));
        assertFalse(tx.execute(status -> binder.bindNext()).booleanValue());
        System.out.println("PASS PostgreSQL Simulation Mapping: published scope, exact manifest proof and retry");
    }

    private static void ingest(TransactionTemplate tx, LearningEventInbox inbox, LearningResultIngestion ingestion,
                               JsonNode root) throws Exception {
        var event = LearningEventEnvelope.parse(root.toString(),"dts-practice");
        tx.executeWithoutResult(status -> {
            assertEquals(LearningEventInbox.Receipt.RECEIVED,inbox.receive(event));
            assertTrue(ingestion.processNext());
        });
    }

    private static ObjectNode envelope(JsonNode catalog,String manifestHash) throws Exception {
        var root = (ObjectNode) JSON.readTree("""
                {"schemaVersion":2,"eventType":"RESULT_FINALIZED","sourceService":"dts-practice",
                 "occurredAt":"2026-12-04T01:00:00Z","licenseClass":"B","domain":"SIMULATION",
                 "operation":"FINALIZE","sourceType":"SIMULATION_ATTEMPT"}
                """);
        UUID session = UUID.randomUUID();
        root.put("eventId",UUID.randomUUID().toString());
        root.put("userId",UUID.randomUUID().toString());
        root.put("sourceSessionId",session.toString());
        root.put("resultKey","simulation-attempt:"+session);
        root.put("bankVersion",catalog.path("bankVersion").asText());
        root.put("scoringVersion",catalog.path("scoringVersion").asText());
        root.put("manifestSha256",manifestHash);
        var item = (ObjectNode) JSON.readTree("""
                {"sourceRevision":1,"operation":"UPSERT","position":1,"finalizedAt":"2026-12-04T01:00:00Z",
                 "score":0,"responseRecorded":false,"responseMs":null,"independence":"UNKNOWN",
                 "sourceContentHashSchema":"PRACTICE_SIMULATION_SNAPSHOT_V1",
                 "catalogHashSchema":"DTS_CATALOG_SNAPSHOT_SHA256_V1_CANDIDATE"}
                """);
        JsonNode data = catalog.path("scenario");
        item.put("sourceOutcomeKey",root.path("resultKey").asText());
        item.put("scenarioId",data.path("scenarioId").asText());
        item.put("scenarioNumber",data.path("scenarioNumber").intValue());
        item.put("durationMs",data.path("durationMs").intValue());
        item.put("sourceContentHash","a".repeat(64));
        item.put("catalogContentHash",data.path("expectedCatalogHash").asText());
        item.set("scoringTimeline",data.path("scoringTimeline"));
        root.putArray("items").add(item);
        root.putObject("manifest");
        var canonical = (ObjectNode) JSON.readTree(LearningEventEnvelope.parse(root.toString(),"dts-practice").canonicalPayload());
        var manifest = canonical.putObject("manifest");
        manifest.put("expectedCount",1);
        manifest.putArray("items").addObject()
                .put("itemHash",LearningResultEnvelopeManifest.hash(canonical.path("items").get(0)))
                .put("sourceOutcomeKey",item.path("sourceOutcomeKey").asText()).put("sourceRevision",1);
        manifest.put("checksum",LearningResultEnvelopeManifest.hash(manifest));
        return canonical;
    }

    private static UUID seedTestRelease(JdbcTemplate jdbc, JsonNode catalog) {
        UUID release = UUID.randomUUID(), skill = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO learning_intelligence.knowledge_release
                    (id,domain,bank_version,scoring_version,taxonomy_version,mapping_version,taxonomy_hash,mapping_hash,
                    source_hash,status,revision,created_by,updated_at)
                VALUES (?,'SIMULATION',?,?,'fixture-taxonomy','fixture-mapping',?,?,?,'DRAFT',1,?,now())
                """,release,catalog.path("bankVersion").asText(),catalog.path("scoringVersion").asText(),
                "b".repeat(64),"c".repeat(64),catalog.path("catalogReleaseSourceHash").asText(),UUID.randomUUID());
        jdbc.update("""
                INSERT INTO learning_intelligence.skill
                    (id,release_id,skill_code,skill_name,sort_order,is_active,description,inclusion_criteria,exclusion_criteria)
                VALUES (?,?,'SIM','Simulation',0,true,'fixture','fixture','fixture')
                """,skill,release);
        JsonNode item = catalog.path("scenario");
        jdbc.update("""
                INSERT INTO learning_intelligence.content_mapping
                    (id,release_id,primary_skill_id,source_content_id,source_number,simulation_chapter_id,
                    source_content_hash,reviewed_by,reviewed_at)
                VALUES (?,?,?,?,?,?,?,?,now())
                """,UUID.randomUUID(),release,skill,UUID.fromString(item.path("scenarioId").asText()),
                item.path("scenarioNumber").intValue(),item.path("chapterId").intValue(),
                item.path("expectedCatalogHash").asText(),UUID.randomUUID());
        assertEquals(1,jdbc.update("UPDATE learning_intelligence.knowledge_release SET validated_revision=revision WHERE id=?",release));
        assertEquals(1,jdbc.update("""
                UPDATE learning_intelligence.knowledge_release SET status='APPROVED', approved_by=?,approved_at=now() WHERE id=?
                """,UUID.randomUUID(),release));
        return release;
    }

    private static UUID sync(JdbcTemplate jdbc, JsonNode event) {
        return jdbc.queryForObject("SELECT id FROM learning_intelligence.learning_result_sync WHERE result_key=?",
                UUID.class,event.path("resultKey").asText());
    }

    private static String evidenceStatus(JdbcTemplate jdbc, UUID sync) {
        return jdbc.queryForObject("SELECT status FROM learning_intelligence.learning_evidence WHERE sync_id=?",
                String.class,sync);
    }

    private static String lastError(JdbcTemplate jdbc, UUID sync) {
        return jdbc.queryForObject("SELECT last_error_code FROM learning_intelligence.learning_result_sync WHERE id=?",
                String.class,sync);
    }
}
