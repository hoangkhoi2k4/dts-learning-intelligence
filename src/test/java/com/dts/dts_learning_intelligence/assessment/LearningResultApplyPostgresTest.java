package com.dts.dts_learning_intelligence.assessment;

import com.dts.dts_learning_intelligence.assessment.policy.AssessmentPolicy;
import com.dts.dts_learning_intelligence.ingestion.LearningEvidenceHistory;
import com.dts.dts_learning_intelligence.ingestion.LearningResultApplyProjection;
import com.dts.dts_learning_intelligence.ingestion.LearningResultApplyService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.dts.dts_learning_intelligence.ingestion.LearningResultApplyService.Status.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="DTS_APPLY_TEST_DATABASE",matches="dts_ai_learning_apply_test_[0-9a-f]{12}")
class LearningResultApplyPostgresTest {
    private static final String HASH = "a".repeat(64);
    private static final String BANK = "apply-fixture";
    private static final String ITEM_KEY = "apply-fixture-question";
    private static final Instant OCCURRED = Instant.now().minusSeconds(600).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);

    @Test
    void appliesAndRollsBackLedgerAndProfileTogether() throws Exception {
        var data = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:5439/"
                +System.getenv("DTS_APPLY_TEST_DATABASE")+"?connectTimeout=5","dts_ai",
                System.getenv("DTS_APPLY_TEST_PASSWORD"));
        Flyway.configure().dataSource(data).defaultSchema("public").schemas("public")
                .baselineOnMigrate(false).cleanDisabled(true).load().migrate();
        var db = new JdbcTemplate(data);
        var manager = new DataSourceTransactionManager(data);
        var tx = new TransactionTemplate(manager);
        var history = new LearningEvidenceHistory(db);
        var profiles = new LearnerProfileRebuildService(db,history,manager);
        var snapshots = new LearnerProfileSnapshots(db);
        UUID user = UUID.randomUUID(), session = UUID.randomUUID(), inbox = UUID.randomUUID();
        var scope = new LearningEvidenceHistory.Scope(user,LearningEvidenceHistory.Domain.THEORY,"B",BANK,null);
        var catalog = seedCatalog(db);
        UUID policy = seedPolicy(db);
        db.update("""
                UPDATE learning_intelligence.knowledge_release SET status='PUBLISHED',published_by=?,published_at=now()
                WHERE id=?
                """,UUID.randomUUID(),catalog.release());
        db.update("""
                INSERT INTO learning_intelligence.learning_event_inbox(id,source_service,event_id,event_type,
                    schema_version,payload,payload_hash,occurred_at,status)
                VALUES (?,'dts-practice',?,'FIXTURE',2,'{}'::jsonb,?,?,'PROCESSED')
                """,inbox,UUID.randomUUID(),HASH,OCCURRED.atOffset(ZoneOffset.UTC));

        // This table is a transaction probe in the isolated acceptance database only.
        db.execute("CREATE TABLE public.profile_apply_probe(sync_id uuid PRIMARY KEY, cutoff bigint NOT NULL)");
        LearningResultApplyProjection projection = ctx -> {
            assertEquals(Long.valueOf(ctx.cutoff()),db.queryForObject("""
                    SELECT source_watermark FROM learning_intelligence.learner_profile WHERE id=?
                    """,Long.class,ctx.profileId()));
            db.update("INSERT INTO public.profile_apply_probe VALUES (?,?)",ctx.syncId(),ctx.cutoff());
        };
        var apply = new LearningResultApplyService(db,profiles,List.of(projection),manager);
        var unavailable = new LearningResultApplyService(db,profiles,List.of(),manager);

        UUID first = result(db,user,session,null,"original",1);
        UUID original = evidence(db,first,inbox,catalog,null,1,"UPSERT","CORRECT");
        assertEquals(PROJECTION_UNAVAILABLE,unavailable.apply(first).status());
        assertEquals(PROJECTION_UNAVAILABLE,apply.apply(first).status());
        assertEquals("EVIDENCE_READY",status(db,first));
        assertEquals(0,currentCount(db,original));
        db.update("UPDATE learning_intelligence.learning_policy SET status='ACTIVE',activated_at=now() WHERE id=?",policy);

        db.update("UPDATE learning_intelligence.learning_evidence SET outcome_hash=? WHERE id=?","b".repeat(64),original);
        assertEquals(INVALID_BATCH,apply.apply(first).status());
        assertEquals("EVIDENCE_READY",status(db,first));
        db.update("UPDATE learning_intelligence.learning_evidence SET outcome_hash=? WHERE id=?",HASH,original);
        db.update("UPDATE learning_intelligence.learning_event_inbox SET conflict_count=1 WHERE id=?",inbox);
        assertEquals(INVALID_BATCH,apply.apply(first).status());
        db.update("UPDATE learning_intelligence.learning_event_inbox SET conflict_count=0 WHERE id=?",inbox);
        db.update("""
                UPDATE learning_intelligence.learning_result_sync SET expected_count=2,expected_keys=expected_keys
                    || jsonb_build_array(jsonb_build_object('sourceOutcomeKey','missing-fixture-item',
                                                            'sourceRevision',1,'itemHash',?::text))
                WHERE id=?
                """,HASH,first);
        assertEquals(INVALID_BATCH,apply.apply(first).status());
        assertEquals(0,currentCount(db,original));
        db.update("""
                UPDATE learning_intelligence.learning_result_sync
                SET expected_count=1,expected_keys=jsonb_build_array(expected_keys->0) WHERE id=?
                """,first);

        var failAfterProjection = new LearningResultApplyService(db,profiles,List.of(ctx -> {
            projection.update(ctx);
            throw new IllegalStateException("Fixture interruption after profile and required hook");
        }),manager);
        assertThrows(IllegalStateException.class,() -> failAfterProjection.apply(first));
        assertEquals("EVIDENCE_READY",status(db,first));
        assertEquals(0,currentCount(db,original));
        assertEquals(0,tableCount(db,"learning_intelligence.learner_profile"));
        assertEquals(0,tableCount(db,"public.profile_apply_probe"));

        var start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var left = workers.submit(() -> { start.await(); return apply.apply(first); });
            var right = workers.submit(() -> { start.await(); return apply.apply(first); });
            start.countDown();
            var a = left.get(30,TimeUnit.SECONDS);
            var b = right.get(30,TimeUnit.SECONDS);
            assertNotEquals(a.status(),b.status());
            assertTrue(List.of(a.status(),b.status()).containsAll(List.of(APPLIED,ALREADY_APPLIED)));
            assertEquals(Long.valueOf(1),a.cutoff());
            assertEquals(a.cutoff(),b.cutoff());
        } finally {
            workers.shutdownNow();
        }

        UUID profile = db.queryForObject("SELECT id FROM learning_intelligence.learner_profile WHERE user_id=?",UUID.class,user);
        assertEquals("1:1:1",counts(db,profile,catalog.parent()));
        var snapshot = tx.execute(status -> snapshots.capture(user,profile,1));
        assertNotNull(snapshot);

        UUID corrected = result(db,user,session,first,"corrected",2);
        UUID replacement = evidence(db,corrected,inbox,catalog,original,2,"UPSERT","INCORRECT");
        assertThrows(IllegalStateException.class,() -> failAfterProjection.apply(corrected));
        assertEquals("RETRY_PENDING",status(db,corrected));
        assertEquals(1,currentCount(db,original));
        assertEquals(0,currentCount(db,replacement));
        assertEquals("1:1:1",counts(db,profile,catalog.parent()));
        assertEquals(Long.valueOf(2),apply.apply(corrected).cutoff());
        assertEquals(0,currentCount(db,original));
        assertEquals(1,currentCount(db,replacement));
        assertEquals("1:1:0",counts(db,profile,catalog.parent()));

        UUID revoked = result(db,user,session,first,"revoked",3);
        evidence(db,revoked,inbox,catalog,replacement,3,"REVOKE",null);
        assertEquals(Long.valueOf(3),apply.apply(revoked).cutoff());
        assertEquals("1:0:0",counts(db,profile,catalog.parent()));
        Instant now = Instant.now();
        assertEquals("CORRECT",history.readAtCutoff(scope,1,now).get(0).outcome());
        assertEquals("INCORRECT",history.readAtCutoff(scope,2,now).get(0).outcome());
        assertTrue(history.readAtCutoff(scope,3,now).isEmpty());
        assertEquals(snapshot,tx.execute(status -> snapshots.capture(user,profile,1)));
        assertEquals(3,tableCount(db,"public.profile_apply_probe"));

        db.update("UPDATE learning_intelligence.learning_policy SET status='ARCHIVED' WHERE id=?",policy);
        UUID newPolicy = seedPolicy(db);
        db.update("UPDATE learning_intelligence.learning_policy SET status='ACTIVE',activated_at=now() WHERE id=?",newPolicy);
        var replay = profiles.rebuild(scope,Instant.now());
        assertEquals(LearnerProfileRebuildService.Status.WRITTEN,replay.status());
        assertNotEquals(profile,replay.profileId());
        assertEquals("1:0:0",counts(db,replay.profileId(),catalog.parent()));
        assertEquals(snapshot,tx.execute(status -> snapshots.capture(user,profile,1)));
        System.out.println("PASS PostgreSQL Learning Result Apply: manifest/conflict, rollback/retry, concurrent apply, revision and policy replay");
    }

    private static String status(JdbcTemplate db, UUID sync) {
        return db.queryForObject("SELECT status FROM learning_intelligence.learning_result_sync WHERE id=?",String.class,sync);
    }

    private static int currentCount(JdbcTemplate db, UUID evidence) {
        return db.queryForObject("""
                SELECT count(*) FROM learning_intelligence.learning_evidence WHERE id=? AND is_current
                """,Integer.class,evidence).intValue();
    }

    private static int tableCount(JdbcTemplate db, String table) {
        return db.queryForObject("SELECT count(*) FROM "+table,Integer.class).intValue();
    }

    private static UUID result(JdbcTemplate db,UUID user,UUID session,UUID target,String key,int revision) {
        UUID id = UUID.randomUUID();
        db.update("""
                INSERT INTO learning_intelligence.learning_result_sync
                    (id,source_service,result_key,source_type,operation,target_sync_id,user_id,domain,license_class,
                     bank_version,source_session_id,expected_count,expected_keys,manifest_hash,learning_timezone,status,
                     finalized_at,last_error_code)
                VALUES (?,'dts-practice',?,'THEORY_EXAM',?,?,?,'THEORY','B',?,?,1,
                        jsonb_build_array(jsonb_build_object('sourceOutcomeKey',?::text,'sourceRevision',?::integer,
                            'itemHash',?::text)),?,'Asia/Ho_Chi_Minh',?,?,?)
                """,id,key,target==null?"FINALIZE":"CORRECTION",target,user,BANK,session,ITEM_KEY,revision,HASH,HASH,
                target==null?"EVIDENCE_READY":"RETRY_PENDING",OCCURRED.atOffset(ZoneOffset.UTC),
                target==null?null:"CORRECTION_APPLY_PENDING");
        return id;
    }

    private static UUID evidence(JdbcTemplate db,UUID sync,UUID inbox,Fixture catalog,UUID prior,
                                 int revision,String operation,String outcome) {
        UUID id = UUID.randomUUID();
        db.update("""
                INSERT INTO learning_intelligence.learning_evidence
                    (id,inbox_id,sync_id,source_service,source_outcome_key,source_revision,outcome_hash,operation,
                     supersedes_id,is_current,source_content_id,source_number,practice_question_id,mapping_id,activity_type,
                     outcome,source_content_hash,identity_status,independence_status,status,occurred_at,independent_key)
                VALUES (?,?,?,'dts-practice',?,?,?,?,?,false,?,1,1,?,'THEORY_EXAM',?,?,'VERIFIED',?,?,?,?)
                """,id,inbox,sync,ITEM_KEY,revision,HASH,operation,prior,catalog.content(),
                prior == null ? catalog.mapping() : null,outcome,HASH,prior == null ? "VERIFIED" : "UNVERIFIED",
                prior == null ? "VALID" : "STAGED",OCCURRED.atOffset(ZoneOffset.UTC),
                prior == null ? "fixture-independent" : null);
        return id;
    }

    private static String counts(JdbcTemplate db,UUID profile,UUID skill) {
        return db.queryForObject("""
                SELECT concat_ws(':',eligible_count,attempt_count,correct_count)
                FROM learning_intelligence.learner_skill_profile WHERE profile_id=? AND skill_id=?
                """,String.class,profile,skill);
    }

    private static UUID seedPolicy(JdbcTemplate db) throws Exception {
        var id = UUID.randomUUID();
        var policy = AssessmentPolicy.fixtureV21();
        var mapper = new ObjectMapper();
        var parameters = mapper.writeValueAsString(policy);
        var checksum = AssessmentPolicyChecksum.hash(policy);
        assertEquals(policy,AssessmentPolicyChecksum.read(parameters,checksum));
        assertThrows(IllegalStateException.class,() -> AssessmentPolicyChecksum.read(parameters,HASH));
        db.update("""
                INSERT INTO learning_intelligence.learning_policy
                    (id,domain,policy_type,version,parameters,checksum,status,created_by,approved_by,approved_at)
                VALUES (?,'THEORY','ASSESSMENT',?,?::jsonb,?,'APPROVED',?,?,now())
                """,id,id.toString(),parameters,checksum,UUID.randomUUID(),UUID.randomUUID());
        return id;
    }

    private static Fixture seedCatalog(JdbcTemplate db) {
        UUID release = UUID.randomUUID(), parent = UUID.randomUUID(), eligible = UUID.randomUUID();
        UUID excluded = UUID.randomUUID(), mapping = UUID.randomUUID(), content = UUID.randomUUID();
        db.update("""
                INSERT INTO learning_intelligence.knowledge_release
                    (id,domain,bank_version,taxonomy_version,mapping_version,taxonomy_hash,mapping_hash,source_hash,
                     status,revision,created_by,updated_at)
                VALUES (?,'THEORY',?,'fixture-taxonomy','fixture-mapping',?,?,?,'DRAFT',1,?,now())
                """,release,BANK,HASH,HASH,HASH,UUID.randomUUID());
        addSkill(db,release,parent,null,"PARENT");
        addSkill(db,release,eligible,parent,"ELIGIBLE");
        addSkill(db,release,excluded,parent,"EXCLUDED");
        addMapping(db,release,eligible,mapping,content,1,"B");
        addMapping(db,release,excluded,UUID.randomUUID(),UUID.randomUUID(),2,"C1");
        db.update("UPDATE learning_intelligence.knowledge_release SET validated_revision=revision WHERE id=?",release);
        db.update("""
                UPDATE learning_intelligence.knowledge_release SET status='APPROVED',approved_by=?,approved_at=now() WHERE id=?
                """,UUID.randomUUID(),release);
        return new Fixture(release,parent,eligible,excluded,mapping,content);
    }

    private static void addSkill(JdbcTemplate db,UUID release,UUID id,UUID parent,String code) {
        db.update("""
                INSERT INTO learning_intelligence.skill
                    (id,release_id,parent_id,skill_code,skill_name,sort_order,is_active,description,inclusion_criteria,exclusion_criteria)
                VALUES (?,?,?,?,?,0,true,'fixture','fixture','fixture')
                """,id,release,parent,code,code);
    }

    private static void addMapping(JdbcTemplate db,UUID release,UUID skill,UUID id,UUID content,int number,String license) {
        db.update("""
                INSERT INTO learning_intelligence.content_mapping
                    (id,release_id,primary_skill_id,source_content_id,source_number,practice_question_id,content_version,
                     source_content_hash,applicable_licenses,critical_licenses,reviewed_by,reviewed_at)
                VALUES (?,?,?,?,?,?,'1',?,?::jsonb,'[]'::jsonb,?,now())
                """,id,release,skill,content,number,number,HASH,"[\"" + license + "\"]",UUID.randomUUID());
    }

    private record Fixture(UUID release,UUID parent,UUID eligible,UUID excluded,UUID mapping,UUID content) {}

}
