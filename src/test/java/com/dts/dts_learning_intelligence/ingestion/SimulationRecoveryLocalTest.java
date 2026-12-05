package com.dts.dts_learning_intelligence.ingestion;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="DTS_SIM_RECOVERY_DB",matches="dts_learning_intelligence_foundation_test_fresh_[0-9a-f]{12}")
class SimulationRecoveryLocalTest {
    private static final UUID RELEASE = UUID.fromString("058743b8-3adf-51b5-8118-a1b6af9cf62c");
    private static final String BANK = "dts-simulation-120-card01-v1";
    private static final String SCORING = "scoring-d8eada9126437bf16a624cbe7c27ccf95b69498d2c0838a9239bca622b78b658";
    private static final String MANIFEST = "5955014f0270fb44f3835b70d462dec8bed29789b608c78f8f68a53af0ccccca";
    private static final UUID SCENARIO = UUID.fromString("9d58103d-6b67-324e-af6e-c6d4f8f3cca4");
    private static final String CATALOG = "e62668b04a0d7f66e7408641f87849cc2e70d42cf54065b91ccb65ec9874e164";

    @Test
    void recoversAndStagesOnlyTheExistingAttempts() throws Exception {
        var db = System.getenv("DTS_SIM_RECOVERY_DB");
        assertNotEquals("dts_learning_intelligence_foundation_test_fresh_768658c344a8",db);
        var input = LearningResultEnvelopeManifest.JSON.readTree(Path.of(System.getenv("DTS_SIM_RECOVERY_INPUT")).toFile());
        assertTrue(input.isArray());
        assertEquals(4,input.size());
        var credential = System.getenv("DTS_SIM_RECOVERY_TOKEN");
        assertNotNull(credential,"Use the Local credential supplied by the launcher");

        var dataSource = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:5439/"+db+"?connectTimeout=5",
                "dts_ai",System.getenv("DTS_SIM_RECOVERY_SECRET"));
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.setQueryTimeout(8);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        assertEquals("APPROVED",jdbc.queryForObject("""
                SELECT status FROM learning_intelligence.knowledge_release
                WHERE id=? AND domain='SIMULATION' AND bank_version=? AND scoring_version=?
                  AND source_hash='e36be5588bbad1ee2d1e49e5999c8222cbf09d67384d34fb661269cf61b77733'
                """,String.class,RELEASE,BANK,SCORING));

        var environment = new MockEnvironment();
        environment.setActiveProfiles("local");
        var inbox = new LearningEventInbox(jdbc) {
            @Override public Receipt receive(LearningEventEnvelope event) {
                return tx.execute(status -> super.receive(event));
            }
        };
        var recovery = new PracticeLearningResultRecovery(inbox,environment,URI.create("http://127.0.0.1:8087"));
        var ingestion = new LearningResultIngestion(jdbc);
        boolean testedWrongScope = false;

        for (var item : input) {
            var owner = UUID.fromString(item.path("owner").asText());
            var attempt = UUID.fromString(item.path("attempt").asText());
            var event = UUID.fromString(item.path("event").asText());
            var license = item.path("license").asText();
            assertTrue("B".equals(license) || "C1".equals(license));

            if (!testedWrongScope) {
                var wrongOwner = new SimulationRecoveryBinding(UUID.randomUUID(),attempt,SCENARIO,license,BANK,SCORING,MANIFEST,CATALOG);
                var wrongScenario = new SimulationRecoveryBinding(owner,attempt,UUID.randomUUID(),license,BANK,SCORING,MANIFEST,CATALOG);
                var wrongScoring = new SimulationRecoveryBinding(owner,attempt,SCENARIO,license,BANK,"wrong-scoring",MANIFEST,CATALOG);
                long before = countInbox(jdbc,event);
                assertThrows(IllegalArgumentException.class,() -> recovery.recoverSimulation(wrongOwner,credential));
                assertThrows(IllegalArgumentException.class,() -> recovery.recoverSimulation(wrongScenario,credential));
                assertThrows(IllegalArgumentException.class,() -> recovery.recoverSimulation(wrongScoring,credential));
                assertEquals(before,countInbox(jdbc,event));
                testedWrongScope = true;
                System.out.println("PASS Simulation recovery rejected owner, scenario and scoring mismatches before inbox");
            }

            var expected = new SimulationRecoveryBinding(owner,attempt,SCENARIO,license,BANK,SCORING,MANIFEST,CATALOG);
            var receipt = recovery.recoverSimulation(expected,credential);
            assertEquals(event,receipt.eventId());
            tx.executeWithoutResult(status -> ingestion.processRecoveredSimulation(event));
            assertEquals(receipt,recovery.recoverSimulation(expected,credential));
            tx.executeWithoutResult(status -> ingestion.processRecoveredSimulation(event));
            assertEquals(1L,countInbox(jdbc,event));
            var observed = jdbc.queryForObject("""
                    SELECT i.status AS inbox_status,s.status AS sync_status,e.status AS evidence_status,
                           e.is_current,e.score,e.reaction_class
                    FROM learning_intelligence.learning_event_inbox i
                    JOIN learning_intelligence.learning_evidence e ON e.inbox_id=i.id
                    JOIN learning_intelligence.learning_result_sync s ON s.id=e.sync_id
                    WHERE i.source_service='dts-practice' AND i.event_id=? AND i.conflict_count=0
                      AND s.source_session_id=? AND s.user_id=? AND s.license_class=? AND s.domain='SIMULATION'
                      AND e.source_content_id=?
                    """,(r,n) -> new Observed(r.getString(1),r.getString(2),r.getString(3),r.getBoolean(4),
                    r.getInt(5),r.getString(6)),event,attempt,owner,license,SCENARIO);
            assertNotNull(observed);
            assertEquals(new Observed("PROCESSED","RETRY_PENDING","WAITING_MAPPING",false,
                    item.path("score").asInt(),item.path("reaction").asText()),observed);
            System.out.println("PASS Simulation "+observed.reaction()+": one inbox row and one waiting evidence after HTTP replay");
        }
    }

    private static long countInbox(JdbcTemplate jdbc,UUID event) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM learning_intelligence.learning_event_inbox
                WHERE source_service='dts-practice' AND event_id=?
                """,Long.class,event);
    }

    private record Observed(String inbox,String sync,String evidence,boolean current,int score,String reaction) {}
}
