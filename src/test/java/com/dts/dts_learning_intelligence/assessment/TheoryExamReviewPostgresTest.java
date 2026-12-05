package com.dts.dts_learning_intelligence.assessment;

import com.dts.dts_learning_intelligence.assessment.policy.AssessmentPolicy;
import com.dts.dts_learning_intelligence.execution.TheoryExecutionLedger;
import com.dts.dts_learning_intelligence.ingestion.AdaptiveTheoryResultFixture;
import com.dts.dts_learning_intelligence.recommendation.LockedTheoryPracticePreflight;
import org.springframework.transaction.support.TransactionTemplate;
import com.dts.dts_learning_intelligence.ingestion.LearningEvidenceHistory;
import com.dts.dts_learning_intelligence.review.DueReviewQuery;
import com.dts.dts_learning_intelligence.review.ReviewPolicy;
import com.dts.dts_learning_intelligence.review.TheoryExamReviewProjection;
import org.springframework.dao.DataAccessException;
import com.dts.dts_learning_intelligence.ingestion.LearningResultApplyService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static com.dts.dts_learning_intelligence.ingestion.LearningResultApplyService.Status.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="DTS_REVIEW_TEST_DATABASE",matches="dts_ai_theory_review_test_[0-9a-f]{12}")
class TheoryExamReviewPostgresTest {
    private static final String HASH = "a".repeat(64);
    private static final String BANK = "review-fixture";
    private static final Instant OCCURRED = Instant.now().minusSeconds(600).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);

    @Test
    void appliesInitialAndReplaysLateAndRevokedEvidenceWithoutMutatingReceipt() throws Exception {
        var data = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:5439/"
                +System.getenv("DTS_REVIEW_TEST_DATABASE")+"?connectTimeout=5","dts_ai",
                System.getenv("DTS_REVIEW_TEST_PASSWORD"));
        Flyway.configure().dataSource(data).defaultSchema("public").schemas("public")
                .baselineOnMigrate(false).cleanDisabled(true).load().migrate();
        var db = new JdbcTemplate(data);
        var manager = new DataSourceTransactionManager(data);
        var profiles = new LearnerProfileRebuildService(db,new LearningEvidenceHistory(db),manager);
        var projection = new TheoryExamReviewProjection(db);
        var apply = new LearningResultApplyService(db,profiles,List.of(projection),manager);
        var catalog = seedCatalog(db);
        UUID assessmentPolicy = seedPolicy(db);
        activate(db,assessmentPolicy);
        db.update("""
                UPDATE learning_intelligence.knowledge_release SET status='PUBLISHED',published_by=?,published_at=now()
                WHERE id=?
                """,UUID.randomUUID(),catalog.release());
        UUID user = UUID.randomUUID(), inbox = UUID.randomUUID();
        UUID firstSession = UUID.randomUUID(), lateSession = UUID.randomUUID(), unansweredSession = UUID.randomUUID();
        db.update("""
                INSERT INTO learning_intelligence.learning_event_inbox(id,source_service,event_id,event_type,schema_version,
                    payload,payload_hash,occurred_at,status)
                VALUES (?,'dts-practice',?,'FIXTURE',2,'{}'::jsonb,?,?,'PROCESSED')
                """,inbox,UUID.randomUUID(),HASH,OCCURRED.atOffset(ZoneOffset.UTC));
        String initialZone = "Asia/Ho_Chi_Minh";
        String lateZone = "America/New_York";
        Instant late = OCCURRED.minusSeconds(172800);
        UUID unanswered = result(db,user,unansweredSession,null,"unanswered","unanswered-question",1,OCCURRED,initialZone);
        evidence(db,unanswered,inbox,catalog,null,"unanswered-question",1,"UPSERT","UNANSWERED",OCCURRED);
        assertThrows(IllegalStateException.class,() -> apply.apply(unanswered));
        assertEquals("EVIDENCE_READY",db.queryForObject("""
                SELECT status FROM learning_intelligence.learning_result_sync WHERE id=?
                """,String.class,unanswered));
        assertEquals(0,db.queryForObject("SELECT count(*) FROM learning_intelligence.learner_profile",
                Integer.class).intValue());

        activate(db,seedReviewPolicy(db));
        assertEquals(APPLIED,apply.apply(unanswered).status());
        assertEquals(0,receiptCount(db));
        UUID first = result(db,user,firstSession,null,"initial","initial-question",1,OCCURRED,initialZone);
        UUID firstEvidence = evidence(db,first,inbox,catalog,null,"initial-question",1,"UPSERT","INCORRECT",OCCURRED);
        assertEquals(APPLIED,apply.apply(first).status());
        UUID schedule = db.queryForObject("SELECT id FROM learning_intelligence.review_schedule",UUID.class);
        var due = due(db,schedule);
        assertEquals(OCCURRED.atZone(java.time.ZoneId.of(initialZone)).toLocalDate().plusDays(1)
                .atStartOfDay(java.time.ZoneId.of(initialZone)).toInstant(),due);
        assertEquals(1,receiptCount(db));
        var query = new DueReviewQuery(db,BANK);
        assertTrue(query.theory(user,"B",due.minusSeconds(1),20).items().isEmpty());
        var eligible = query.theory(user,"B",due,20);
        assertEquals("AVAILABLE",eligible.availability());
        assertEquals(schedule,eligible.items().get(0).scheduleId());
        assertEquals(catalog.eligible(),eligible.items().get(0).skillId());
        assertEquals("PROFILE_UNAVAILABLE",query.theory(UUID.randomUUID(),"B",due,20).availability());
        assertTrue(query.theory(user,"C1",due,20).items().isEmpty());
        db.update("UPDATE learning_intelligence.review_schedule SET source_watermark=0 WHERE id=?",schedule);
        assertTrue(query.theory(user,"B",due,20).items().isEmpty());
        db.update("UPDATE learning_intelligence.review_schedule SET source_watermark=2 WHERE id=?",schedule);
        // A later Simulation result can advance the learner-wide profile cutoff without changing this schedule.
        db.update("""
                INSERT INTO learning_intelligence.learning_result_sync
                    (id,source_service,result_key,source_type,operation,user_id,domain,license_class,bank_version,
                     scoring_version,expected_count,expected_keys,manifest_hash,learning_timezone,status,
                     finalized_at,applied_at,applied_seq)
                VALUES (?,'dts-practice','simulation-scope-fixture','SIMULATION_ATTEMPT','FINALIZE',?,
                    'SIMULATION','B','simulation-fixture','scoring-fixture',1,'["sim"]'::jsonb,?,'UTC','APPLIED',
                    now(),now(),3)
                """,UUID.randomUUID(),user,HASH);
        assertEquals(schedule,query.theory(user,"B",due,20).items().get(0).scheduleId());
        assertEquals(LearnerProfileRebuildService.Status.WRITTEN,profiles.rebuild(
                new LearningEvidenceHistory.Scope(user,LearningEvidenceHistory.Domain.THEORY,"B",BANK,null),
                Instant.now()).status());
        var afterSimulation=query.theory(user,"B",due,20).items().get(0);
        assertEquals(schedule,afterSimulation.scheduleId());
        assertEquals(eligible.items().get(0).scheduleRevision(),afterSimulation.scheduleRevision());
        assertEquals(due.toString(),afterSimulation.dueAt());
        String originalChecksum = receiptChecksum(db);
        assertEquals(ALREADY_APPLIED,apply.apply(first).status());
        assertEquals(1,receiptCount(db));

        UUID lateResult = result(db,user,lateSession,null,"late","late-question",1,late,lateZone);
        UUID lateEvidence = evidence(db,lateResult,inbox,catalog,null,"late-question",1,"UPSERT","CORRECT",late);
        assertEquals(APPLIED,apply.apply(lateResult).status());
        assertEquals(late.atZone(java.time.ZoneId.of(lateZone)).toLocalDate().plusDays(1)
                .atStartOfDay(java.time.ZoneId.of(lateZone)).toInstant(),due(db,schedule));
        assertEquals(originalChecksum,receiptChecksum(db));

        UUID revokedLate = result(db,user,lateSession,lateResult,"revoke-late","late-question",2,late,lateZone);
        evidence(db,revokedLate,inbox,catalog,lateEvidence,"late-question",2,"REVOKE",null,late);
        assertEquals(APPLIED,apply.apply(revokedLate).status());
        assertEquals(due,due(db,schedule));

        UUID revokedFirst = result(db,user,firstSession,first,"revoke-initial","initial-question",2,OCCURRED,initialZone);
        evidence(db,revokedFirst,inbox,catalog,firstEvidence,"initial-question",2,"REVOKE",null,OCCURRED);
        assertEquals(APPLIED,apply.apply(revokedFirst).status());
        assertEquals("SUSPENDED",db.queryForObject("""
                SELECT status FROM learning_intelligence.review_schedule WHERE id=?
                """,String.class,schedule));
        assertEquals(1,receiptCount(db));
        assertEquals(originalChecksum,receiptChecksum(db));
        assertThrows(DataAccessException.class,() -> db.update("""
                UPDATE learning_intelligence.review_application SET checksum=? WHERE schedule_id=?
                """,HASH,schedule));
        assertTrue(query.theory(user,"B",due.plusSeconds(86400),20).items().isEmpty());
        assertEquals("AVAILABLE",query.theory(user,"B",due.plusSeconds(86400),20).availability());
        System.out.println("PASS PostgreSQL Due Reviews: own scope, due boundary, stale and suspended filtering");
        System.out.println("PASS PostgreSQL Theory Review: atomic initial, replay by source time, revoke and immutable receipt");
        exerciseAdaptiveReview(db,manager,apply,catalog,user,inbox);
        exerciseReviewConfigurationTransition(db,apply,catalog,user,inbox);
    }

    private static void exerciseAdaptiveReview(JdbcTemplate db,DataSourceTransactionManager manager,
            LearningResultApplyService apply,Fixture catalog,UUID user,UUID inbox) throws Exception {
        var earlier=Instant.now().minusSeconds(3*86400).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        String zone="Asia/Ho_Chi_Minh";
        UUID seed=result(db,user,UUID.randomUUID(),null,"review-seed","review-seed-item",1,earlier,zone);
        evidence(db,seed,inbox,catalog,null,"review-seed-item",1,"UPSERT","CORRECT",earlier);
        assertEquals(APPLIED,apply.apply(seed).status());
        UUID policy=UUID.randomUUID();
        db.update("""
                INSERT INTO learning_intelligence.learning_policy
                    (id,domain,policy_type,version,parameters,checksum,status,created_by,approved_by,approved_at)
                VALUES (?,'THEORY','RECOMMENDATION','review-execution-fixture','{}',?,'APPROVED',?,?,now())
                """,policy,HASH,UUID.randomUUID(),UUID.randomUUID());
        activate(db,policy);
        UUID profile=db.queryForObject("SELECT id FROM learning_intelligence.learner_profile WHERE user_id=?",UUID.class,user);
        long revision=db.queryForObject("SELECT revision FROM learning_intelligence.learner_profile WHERE id=?",Long.class,profile);
        UUID snapshot=new LearnerProfileSnapshots(db).capture(user,profile,revision).id();
        var tx=new TransactionTemplate(manager);
        UUID proposal=UUID.randomUUID();
        tx.executeWithoutResult(status -> {
            db.update("""
                    INSERT INTO learning_intelligence.recommendation
                        (id,profile_snapshot_id,policy_id,license_class,goal,requested_count,item_count,candidate_checksum,
                         selection_seed,selection_input,estimated_duration_ms,status,created_at,expires_at)
                    VALUES (?,?,?,'B','REVIEW_DUE',2,2,?,0,'{}',120000,'READY',now(),now()+interval '1 hour')
                    """,proposal,snapshot,policy,HASH);
            assertEquals(2,db.update("""
                    INSERT INTO learning_intelligence.recommendation_item
                        (id,recommendation_id,mapping_id,position,goal,priority_score,estimated_duration_ms,reason_codes,reason_text)
                    SELECT gen_random_uuid(),?,id,(row_number() OVER (ORDER BY source_number))::integer,'REVIEW_DUE',1,60000,'[]','fixture'
                    FROM learning_intelligence.content_mapping WHERE release_id=? AND source_number IN (1,3)
                    """,proposal,catalog.release()));
        });
        var items=db.query("""
                SELECT i.position,m.source_content_id,m.practice_question_id,m.source_number
                FROM learning_intelligence.recommendation_item i
                JOIN learning_intelligence.content_mapping m ON m.id=i.mapping_id
                WHERE i.recommendation_id=? ORDER BY i.position
                """,(r,n) -> new LockedTheoryPracticePreflight.Item(r.getInt(1),r.getObject(2,UUID.class),
                r.getInt(3),r.getInt(4),1,HASH),proposal);
        var order=new LockedTheoryPracticePreflight.VerifiedOrder(proposal,catalog.release(),BANK,"B",items);
        var ledger=new TheoryExecutionLedger(db,manager);
        var execution=ledger.reserve(user,"review-execution","a".repeat(64),zone,order);
        UUID session=execution.id();
        assertTrue(ledger.recordSession(execution.id(),ledger.claim(execution.id()),session,true));
        var staged=AdaptiveTheoryResultFixture.stage(db,tx,user,session,order,zone,true);
        assertEquals(APPLIED,apply.applyVerifiedExecution(staged.syncId(),staged.receipt()).status());
        assertEquals("COMPLETED",ledger.byId(user,execution.id()).status());
        UUID schedule=db.queryForObject("SELECT id FROM learning_intelligence.review_schedule WHERE profile_id=? AND skill_id=?",
                UUID.class,profile,catalog.eligible());
        assertEquals(2,db.queryForObject("SELECT level FROM learning_intelligence.review_schedule WHERE id=?",Integer.class,schedule).intValue());
        assertEquals("PASS",db.queryForObject("SELECT decision FROM learning_intelligence.review_application WHERE execution_id=?",
                String.class,execution.id()));
        String receipt=db.queryForObject("SELECT checksum FROM learning_intelligence.review_application WHERE execution_id=?",
                String.class,execution.id());

        String key="theory-exam:"+session+":question:1";
        UUID prior=db.queryForObject("SELECT id FROM learning_intelligence.learning_evidence WHERE sync_id=? AND source_outcome_key=?",
                UUID.class,staged.syncId(),key);
        Instant completed=db.queryForObject("SELECT finalized_at FROM learning_intelligence.learning_result_sync WHERE id=?",
                java.time.OffsetDateTime.class,staged.syncId()).toInstant();
        UUID corrected=result(db,user,session,staged.syncId(),"correct-review",key,2,completed,zone);
        UUID replacement=evidence(db,corrected,inbox,catalog,prior,key,2,"UPSERT","INCORRECT",completed);
        assertEquals(APPLIED,apply.apply(corrected).status());
        assertEquals(1,db.queryForObject("SELECT level FROM learning_intelligence.review_schedule WHERE id=?",Integer.class,schedule).intValue());
        UUID revoked=result(db,user,session,staged.syncId(),"revoke-review",key,3,completed,zone);
        evidence(db,revoked,inbox,catalog,replacement,key,3,"REVOKE",null,completed);
        assertEquals(APPLIED,apply.apply(revoked).status());
        assertEquals(earlier.atZone(java.time.ZoneId.of(zone)).toLocalDate().plusDays(1)
                .atStartOfDay(java.time.ZoneId.of(zone)).toInstant(),due(db,schedule));
        assertEquals(receipt,db.queryForObject("SELECT checksum FROM learning_intelligence.review_application WHERE execution_id=?",
                String.class,execution.id()));
        assertEquals(1,db.queryForObject("SELECT count(*) FROM learning_intelligence.review_application WHERE execution_id=?",
                Integer.class,execution.id()).intValue());
        System.out.println("PASS Theory Review execution: verified result, receipt, correction and revoke replay");
    }

    private static void exerciseReviewConfigurationTransition(JdbcTemplate db,LearningResultApplyService apply,
            Fixture catalog,UUID user,UUID inbox) throws Exception {
        var query = new DueReviewQuery(db,BANK);
        var future = Instant.now().plusSeconds(7*86400);
        var previous = query.theory(user,"B",future,20).items().get(0);
        UUID initialReceipt = db.queryForObject("""
                SELECT id FROM learning_intelligence.review_application
                WHERE schedule_id=? AND decision='INITIAL'
                """,UUID.class,previous.scheduleId());
        String initialChecksum = db.queryForObject("SELECT checksum FROM learning_intelligence.review_application WHERE id=?",
                String.class,initialReceipt);
        String reviewChecksum = db.queryForObject("""
                SELECT checksum FROM learning_intelligence.review_application
                WHERE schedule_id=? AND execution_id IS NOT NULL
                """,String.class,previous.scheduleId());

        db.update("UPDATE learning_intelligence.learning_policy SET status='ARCHIVED' WHERE id=?",previous.reviewPolicyId());
        UUID replacementPolicy = seedReviewPolicy(db,"review-replacement-fixture");
        activate(db,replacementPolicy);
        assertTrue(query.theory(user,"B",future,20).items().isEmpty());
        var at = Instant.now().minusSeconds(10).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        String zone = "America/New_York";
        UUID underPolicy = result(db,user,UUID.randomUUID(),null,"policy-replay","policy-item",1,at,zone);
        evidence(db,underPolicy,inbox,catalog,null,"policy-item",1,"UPSERT","UNANSWERED",at);
        assertEquals(APPLIED,apply.apply(underPolicy).status());
        var reset = query.theory(user,"B",future,20).items().get(0);
        assertEquals(replacementPolicy,reset.reviewPolicyId());
        assertNotEquals(previous.scheduleId(),reset.scheduleId());
        assertEquals(1,reset.level());
        assertEquals(previous.dueAt(),reset.dueAt());
        assertEquals("ARCHIVED",scheduleStatus(db,previous.scheduleId()));
        assertEquals(ALREADY_APPLIED,apply.apply(underPolicy).status());

        var replacementCatalog = seedCatalog(db,"replacement-fixture");
        db.update("UPDATE learning_intelligence.knowledge_release SET status='RETIRED' WHERE id=?",catalog.release());
        db.update("""
                UPDATE learning_intelligence.knowledge_release SET status='PUBLISHED',published_by=?,published_at=now()
                WHERE id=?
                """,UUID.randomUUID(),replacementCatalog.release());
        assertTrue(query.theory(user,"B",future,20).items().isEmpty());
        UUID empty = result(db,user,UUID.randomUUID(),null,"release-empty","release-empty-item",1,at,zone);
        evidence(db,empty,inbox,replacementCatalog,null,"release-empty-item",1,"UPSERT","UNANSWERED",at);
        assertEquals(APPLIED,apply.apply(empty).status());
        assertTrue(query.theory(user,"B",future,20).items().isEmpty());
        assertEquals("ARCHIVED",scheduleStatus(db,reset.scheduleId()));

        UUID first = result(db,user,UUID.randomUUID(),null,"release-seed","release-seed-item",1,at,zone);
        evidence(db,first,inbox,replacementCatalog,null,"release-seed-item",1,"UPSERT","CORRECT",at);
        assertEquals(APPLIED,apply.apply(first).status());
        var next = query.theory(user,"B",future,20).items().get(0);
        assertEquals(replacementCatalog.release(),next.releaseId());
        assertEquals(replacementCatalog.eligible(),next.skillId());
        assertEquals(1,next.level());
        assertEquals(at.atZone(java.time.ZoneId.of(zone)).toLocalDate().plusDays(1)
                .atStartOfDay(java.time.ZoneId.of(zone)).toInstant(),due(db,next.scheduleId()));
        assertEquals(ALREADY_APPLIED,apply.apply(first).status());
        assertEquals(initialChecksum,db.queryForObject("SELECT checksum FROM learning_intelligence.review_application WHERE id=?",
                String.class,initialReceipt));
        assertEquals(reviewChecksum,db.queryForObject("""
                SELECT checksum FROM learning_intelligence.review_application
                WHERE schedule_id=? AND execution_id IS NOT NULL
                """,String.class,previous.scheduleId()));
        System.out.println("PASS Theory Review scope transitions: policy and release replay preserve historical receipts");
    }

    private static String scheduleStatus(JdbcTemplate db,UUID schedule) {
        return db.queryForObject("SELECT status FROM learning_intelligence.review_schedule WHERE id=?",String.class,schedule);
    }

    private static String receiptChecksum(JdbcTemplate db) {
        return db.queryForObject("SELECT checksum FROM learning_intelligence.review_application",String.class);
    }

    private static int receiptCount(JdbcTemplate db) {
        return db.queryForObject("SELECT count(*) FROM learning_intelligence.review_application",Integer.class).intValue();
    }

    private static Instant due(JdbcTemplate db,UUID id) {
        return db.queryForObject("SELECT next_review_at FROM learning_intelligence.review_schedule WHERE id=?",
                java.time.OffsetDateTime.class,id).toInstant();
    }

    private static void activate(JdbcTemplate db,UUID id) {
        db.update("UPDATE learning_intelligence.learning_policy SET status='ACTIVE',activated_at=now() WHERE id=?",id);
    }

    private static UUID seedReviewPolicy(JdbcTemplate db) throws Exception {
        return seedReviewPolicy(db,"review-fixture");
    }

    private static UUID seedReviewPolicy(JdbcTemplate db,String version) throws Exception {
        var id = UUID.randomUUID();
        var policy = ReviewPolicy.fixtureV21();
        var mapper = new ObjectMapper();
        db.update("""
                INSERT INTO learning_intelligence.learning_policy
                    (id,domain,policy_type,version,parameters,checksum,status,created_by,approved_by,approved_at)
                VALUES (?,'THEORY','REVIEW',?,?::jsonb,?,'APPROVED',?,?,now())
                """,id,version,mapper.writeValueAsString(policy),
                AssessmentPolicyChecksum.digest(mapper.convertValue(policy,Object.class)),
                UUID.randomUUID(),UUID.randomUUID());
        return id;
    }

    private static UUID result(JdbcTemplate db,UUID user,UUID session,UUID target,String key,String itemKey,int revision,Instant completed,String zone) {
        UUID id = UUID.randomUUID();
        db.update("""
                INSERT INTO learning_intelligence.learning_result_sync
                    (id,source_service,result_key,source_type,operation,target_sync_id,user_id,domain,license_class,
                     bank_version,source_session_id,expected_count,expected_keys,manifest_hash,learning_timezone,status,
                     finalized_at,last_error_code)
                VALUES (?,'dts-practice',?,'THEORY_EXAM',?,?,?,'THEORY','B',?,?,1,
                        jsonb_build_array(jsonb_build_object('sourceOutcomeKey',?::text,'sourceRevision',?::integer,
                            'itemHash',?::text)),?,?,?,?,?)
                """,id,key,target==null?"FINALIZE":"CORRECTION",target,user,BANK,session,itemKey,revision,HASH,HASH,zone,
                target==null?"EVIDENCE_READY":"RETRY_PENDING",completed.atOffset(ZoneOffset.UTC),
                target==null?null:"CORRECTION_APPLY_PENDING");
        return id;
    }

    private static UUID evidence(JdbcTemplate db,UUID sync,UUID inbox,Fixture catalog,UUID prior,
                                 String itemKey,int revision,String operation,String outcome,Instant completed) {
        UUID id = UUID.randomUUID();
        db.update("""
                INSERT INTO learning_intelligence.learning_evidence
                    (id,inbox_id,sync_id,source_service,source_outcome_key,source_revision,outcome_hash,operation,
                     supersedes_id,is_current,source_content_id,source_number,practice_question_id,mapping_id,activity_type,
                     outcome,source_content_hash,identity_status,independence_status,status,occurred_at,independent_key)
                VALUES (?,?,?,'dts-practice',?,?,?,?,?,false,?,1,1,?,'THEORY_EXAM',?,?,'VERIFIED',?,?,?,?)
                """,id,inbox,sync,itemKey,revision,HASH,operation,prior,catalog.content(),
                prior == null ? catalog.mapping() : null,outcome,HASH,prior == null ? "VERIFIED" : "UNVERIFIED",
                prior == null ? "VALID" : "STAGED",completed.atOffset(ZoneOffset.UTC),
                prior == null ? "fixture-independent" : null);
        return id;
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
        return seedCatalog(db,"fixture-mapping");
    }

    private static Fixture seedCatalog(JdbcTemplate db,String mappingVersion) {
        UUID release = UUID.randomUUID(), parent = UUID.randomUUID(), eligible = UUID.randomUUID();
        UUID excluded = UUID.randomUUID(), mapping = UUID.randomUUID(), content = UUID.randomUUID();
        db.update("""
                INSERT INTO learning_intelligence.knowledge_release
                    (id,domain,bank_version,taxonomy_version,mapping_version,taxonomy_hash,mapping_hash,source_hash,
                     status,revision,created_by,updated_at)
                VALUES (?,'THEORY',?,'fixture-taxonomy',?,?,?,?,'DRAFT',1,?,now())
                """,release,BANK,mappingVersion,HASH,HASH,HASH,UUID.randomUUID());
        addSkill(db,release,parent,null,"PARENT");
        addSkill(db,release,eligible,parent,"ELIGIBLE");
        addSkill(db,release,excluded,parent,"EXCLUDED");
        addMapping(db,release,eligible,mapping,content,1,"B");
        addMapping(db,release,excluded,UUID.randomUUID(),UUID.randomUUID(),2,"C1");
        addMapping(db,release,eligible,UUID.randomUUID(),UUID.randomUUID(),3,"B");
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
