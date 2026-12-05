package com.dts.dts_learning_intelligence.assessment;

import com.dts.dts_learning_intelligence.assessment.policy.AssessmentPolicy;
import com.dts.dts_learning_intelligence.ingestion.LearningEvidenceHistory;
import com.dts.dts_learning_intelligence.ingestion.AdaptiveTheoryResultFixture;
import com.dts.dts_learning_intelligence.ingestion.LearningResultApplyService;
import com.dts.dts_learning_intelligence.ingestion.PracticeLearningResultRecovery;
import com.dts.dts_learning_intelligence.review.ReviewPolicy;
import com.dts.dts_learning_intelligence.review.TheoryExamReviewProjection;
import org.springframework.transaction.support.TransactionTemplate;
import com.dts.dts_learning_intelligence.execution.TheoryExecutionLedger;
import com.dts.dts_learning_intelligence.execution.TheoryExecutionService;
import com.dts.dts_learning_intelligence.execution.TheoryExecutionAccess;
import org.springframework.web.client.ResourceAccessException;
import com.dts.dts_learning_intelligence.ingestion.ApprovedTheorySourceHashes;
import com.dts.dts_learning_intelligence.recommendation.LockedTheoryPracticePreflight;
import com.dts.dts_learning_intelligence.recommendation.PracticeTheoryCatalogClient;
import com.dts.dts_learning_intelligence.recommendation.PracticeAdaptiveTheoryClient;
import com.dts.dts_learning_intelligence.recommendation.RecommendationPolicy;
import com.dts.dts_learning_intelligence.recommendation.TheoryRecommendationCatalog;
import com.dts.dts_learning_intelligence.recommendation.TheoryRecommendationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.dts.dts_learning_intelligence.recommendation.TheoryRecommendationEngine.Goal.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.ArgumentMatchers.*;

@EnabledIfEnvironmentVariable(named="DTS_RECOMMENDATION_TEST_DATABASE",matches="dts_ai_recommendation_test_[0-9a-f]{12}")
class RecommendationProposalPostgresTest {
    private static final String HASH="a".repeat(64);
    private static final String BANK="recommendation-fixture";
    private static final UUID SECOND_CONTENT=UUID.fromString("10000000-0000-0000-0000-000000000003");
    private static final UUID EXCLUDED_CONTENT=UUID.fromString("10000000-0000-0000-0000-000000000002");
    private static final UUID MISMATCH_CONTENT=UUID.fromString("10000000-0000-0000-0000-000000000004");

    @Test
    void previewIsReadOnlyAndProposalLocksEligibleItemsAndCurrentSnapshot() throws Exception {
        var data=new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:5439/"
                +System.getenv("DTS_RECOMMENDATION_TEST_DATABASE")+"?connectTimeout=5","dts_ai",
                System.getenv("DTS_RECOMMENDATION_TEST_PASSWORD"));
        Flyway.configure().dataSource(data).defaultSchema("public").schemas("public")
                .baselineOnMigrate(false).cleanDisabled(true).load().migrate();
        var db=new JdbcTemplate(data);
        var manager=new DataSourceTransactionManager(data);
        var history=new LearningEvidenceHistory(db);
        var profiles=new LearnerProfileRebuildService(db,history,manager);
        var snapshots=new LearnerProfileSnapshots(db);
        UUID user=UUID.randomUUID();
        var catalog=seedCatalog(db);
        UUID assessmentPolicy=seedPolicy(db);
        activate(db,assessmentPolicy);
        UUID recommendationPolicy=seedRecommendationPolicy(db);
        activate(db,recommendationPolicy);
        db.update("""
                UPDATE learning_intelligence.knowledge_release SET status='PUBLISHED',published_by=?,published_at=now()
                WHERE id=?
                """,UUID.randomUUID(),catalog.release());

        var rebuilt=profiles.rebuild(new LearningEvidenceHistory.Scope(user,LearningEvidenceHistory.Domain.THEORY,
                "B",BANK,null),Instant.now());
        assertEquals(LearnerProfileRebuildService.Status.WRITTEN,rebuilt.status());
        TheoryRecommendationCatalog proof=(learner,license,bank) -> new TheoryRecommendationCatalog.Snapshot(
                learner,license,bank,true,Instant.now(),Map.of(
                catalog.content(),new TheoryRecommendationCatalog.Content(1,HASH),
                SECOND_CONTENT,new TheoryRecommendationCatalog.Content(3,HASH),
                EXCLUDED_CONTENT,new TheoryRecommendationCatalog.Content(2,HASH),
                MISMATCH_CONTENT,new TheoryRecommendationCatalog.Content(4,"b".repeat(64))));
        var service=new TheoryRecommendationService(db,history,snapshots,List.of(proof),manager,BANK);
        var noAuthority=new TheoryRecommendationService(db,history,snapshots,List.of(),manager,BANK);
        var request=new TheoryRecommendationService.Request("THEORY","B",EXPLORATION,3,2,catalog.parent());
        assertEquals("SOURCE_CATALOG_UNVERIFIED",noAuthority.recommend(user,request,true).status());
        var preview=service.recommend(user,request,false);
        assertEquals("PREVIEW",preview.status());
        assertEquals(2,preview.items().size());
        assertEquals(1,preview.shortfall());
        assertEquals(120000L,preview.estimatedDurationMs());
        assertTrue(preview.items().stream().allMatch(i -> i.skillId().equals(catalog.eligible())));
        assertEquals(java.util.Set.of(1,3),java.util.Set.copyOf(
                preview.items().stream().map(TheoryRecommendationService.Item::practiceQuestionId).toList()));
        assertEquals(0,rowCount(db,"recommendation"));
        assertEquals(0,rowCount(db,"profile_snapshot"));

        var due=new TheoryRecommendationService.Request("THEORY","B",REVIEW_DUE,2,2,catalog.eligible());
        assertEquals("INSUFFICIENT_ELIGIBLE_CONTENT",service.recommend(user,due,true).status());
        assertEquals("PROFILE_OR_POLICY_UNAVAILABLE",service.recommend(UUID.randomUUID(),request,true).status());
        var wrongTarget=new TheoryRecommendationService.Request("THEORY","B",EXPLORATION,2,2,catalog.excluded());
        assertEquals("INSUFFICIENT_ELIGIBLE_CONTENT",service.recommend(user,wrongTarget,true).status());

        var applied=service.recommend(user,request,true);
        assertEquals("READY",applied.status());
        assertEquals(preview.items(),applied.items());
        assertNotNull(applied.snapshotId());
        assertEquals(1,rowCount(db,"recommendation"));
        assertEquals(2,rowCount(db,"recommendation_item"));
        assertTrue(Instant.parse(applied.expiresAt()).isAfter(Instant.now()));
        assertThrows(DataAccessException.class,() -> db.update("""
                UPDATE learning_intelligence.recommendation SET license_class='C1' WHERE id=?
                """,applied.proposalId()));
        assertThrows(DataAccessException.class,() -> db.update("""
                UPDATE learning_intelligence.recommendation_item SET position=99 WHERE recommendation_id=?
                """,applied.proposalId()));
        var bridge=mock(ApprovedTheorySourceHashes.class);
        var practice=mock(PracticeTheoryCatalogClient.class);
        var sourceRows=List.of(
                new PracticeTheoryCatalogClient.Item(SECOND_CONTENT,3,3,1,"c".repeat(64)),
                new PracticeTheoryCatalogClient.Item(catalog.content(),1,1,1,"d".repeat(64)));
        for (var row : sourceRows) {
            when(bridge.expectedPracticeContent(catalog.release(),HASH,BANK,"B",row.contentId(),row.practiceId(),
                    row.sourceNumber(),"1",HASH)).thenReturn(java.util.Optional.of(new ApprovedTheorySourceHashes.Row(
                    row.contentId(),row.practiceId(),row.sourceNumber(),"1",List.of("B"),HASH,row.sourceHash())));
        }
        when(practice.read(BANK,"B","fixture.token")).thenReturn(new PracticeTheoryCatalogClient.Proof(
                1,BANK,"B","PRACTICE_QUESTION_SNAPSHOT_V1",Instant.now().toString(),0,sourceRows));
        when(practice.verifyOrdered(any(),eq(BANK),eq("B"),eq("PRACTICE_QUESTION_SNAPSHOT_V1"),anyList()))
                .thenCallRealMethod();
        var preflight=new LockedTheoryPracticePreflight(db,bridge,practice);
        var verified=preflight.verify(user,applied.proposalId(),"B","fixture.token");
        assertEquals(applied.items().stream().map(TheoryRecommendationService.Item::contentId).toList(),
                verified.items().stream().map(LockedTheoryPracticePreflight.Item::contentId).toList());
        assertThrows(IllegalStateException.class,() -> preflight.verify(UUID.randomUUID(),applied.proposalId(),"B","fixture.token"));
        assertThrows(IllegalStateException.class,() -> preflight.verify(user,applied.proposalId(),"C1","fixture.token"));
        assertEquals("READY",db.queryForObject(
                "SELECT status FROM learning_intelligence.recommendation WHERE id=?",String.class,applied.proposalId()));
        var ledger=new TheoryExecutionLedger(db,manager);
        var adaptivePractice=mock(PracticeAdaptiveTheoryClient.class);
        TheoryExecutionAccess access=(learner,license,auth) -> new TheoryExecutionAccess.Grant(
                learner,license,"fixture.token","start.token");
        var executionService=new TheoryExecutionService(ledger,preflight,adaptivePractice,List.of(access));
        var absentAuthority=new TheoryExecutionService(ledger,preflight,adaptivePractice,List.of());
        assertThrows(IllegalStateException.class,
                () -> absentAuthority.start(user,applied.proposalId(),"same-key","B","Asia/Ho_Chi_Minh","Bearer fixture"));
        when(adaptivePractice.start(any(),eq(user),any(),eq("Asia/Ho_Chi_Minh"),eq(2),eq("start.token")))
                .thenThrow(new ResourceAccessException("fixture lost response"));
        var pending=executionService.start(user,applied.proposalId(),"same-key","B","Asia/Ho_Chi_Minh","Bearer fixture");
        assertEquals("START_PENDING",pending.status());
        assertNull(pending.sourceSessionId());
        assertEquals("CONSUMED",db.queryForObject(
                "SELECT status FROM learning_intelligence.recommendation WHERE id=?",String.class,applied.proposalId()));
        assertEquals(2,db.queryForObject("""
                SELECT count(*) FROM learning_intelligence.execution_item WHERE execution_id=?
                """,Integer.class,pending.executionId()).intValue());
        assertThrows(IllegalStateException.class,() -> executionService.start(
                user,applied.proposalId(),"different-key","B","Asia/Ho_Chi_Minh","Bearer fixture"));
        assertNull(executionService.find(UUID.randomUUID(),pending.executionId()));
        assertEquals(pending.executionId(),executionService.start(
                user,applied.proposalId(),"same-key","B","Asia/Ho_Chi_Minh","Bearer fixture").executionId());

        UUID expired=UUID.randomUUID();
        db.update("""
                UPDATE learning_intelligence.learning_execution
                SET claim_token=?,lease_until=statement_timestamp()-interval '1 second',
                    next_attempt_at=statement_timestamp()-interval '1 second'
                WHERE id=?
                """,expired,pending.executionId());
        assertFalse(ledger.recordSession(pending.executionId(),new TheoryExecutionLedger.Claim(expired,1),
                pending.executionId(),false));
        var order=ledger.byId(user,pending.executionId()).payload().order();
        when(adaptivePractice.lookup(pending.executionId(),user,order,"start.token")).thenReturn(java.util.Optional.of(
                new PracticeAdaptiveTheoryClient.Session(pending.executionId(),user,BANK,"B","COMPLETED",
                        order.items().stream().map(LockedTheoryPracticePreflight.Item::practiceId).toList())));
        var recovered=executionService.start(user,applied.proposalId(),"same-key","B","Asia/Ho_Chi_Minh","Bearer fixture");
        assertEquals("COMPLETED_SYNC_PENDING",recovered.status());
        assertEquals(pending.executionId(),recovered.sourceSessionId());
        assertEquals(2,db.queryForObject("""
                SELECT count(*) FROM learning_intelligence.execution_item
                WHERE execution_id=? AND status='COMPLETED_SYNC_PENDING' AND sync_id IS NULL
                """,Integer.class,pending.executionId()).intValue());
        verify(adaptivePractice,times(1)).start(any(),eq(user),any(),eq("Asia/Ho_Chi_Minh"),eq(2),eq("start.token"));
        verify(adaptivePractice,times(1)).lookup(pending.executionId(),user,order,"start.token");
        System.out.println("PASS PostgreSQL Theory Execution: durable reservation, recovery, claim fencing and sync pending");
        var received=AdaptiveTheoryResultFixture.stage(db,new TransactionTemplate(manager),user,pending.executionId(),
                order,"Asia/Ho_Chi_Minh");
        var review=new TheoryExamReviewProjection(db);
        UUID reviewPolicy=UUID.randomUUID();
        var policy=ReviewPolicy.fixtureV21();
        var mapper=new ObjectMapper();
        db.update("""
                INSERT INTO learning_intelligence.learning_policy
                    (id,domain,policy_type,version,parameters,checksum,status,created_by,approved_by,approved_at)
                VALUES (?,'THEORY','REVIEW','execution-review-fixture',?::jsonb,?,'APPROVED',?,?,now())
                """,reviewPolicy,mapper.writeValueAsString(policy),
                AssessmentPolicyChecksum.digest(mapper.convertValue(policy,Object.class)),UUID.randomUUID(),UUID.randomUUID());
        activate(db,reviewPolicy);
        var apply=new LearningResultApplyService(db,profiles,List.of(review),manager);
        assertEquals(LearningResultApplyService.Status.NOT_READY,apply.apply(received.syncId()).status());
        var wrong=new PracticeLearningResultRecovery.SourceReceipt(pending.executionId(),received.receipt().eventId(),"f".repeat(64));
        assertEquals(LearningResultApplyService.Status.NOT_READY,
                apply.applyVerifiedExecution(received.syncId(),wrong).status());

        var failAfterReview=new LearningResultApplyService(db,profiles,List.of(context -> {
            review.update(context);
            throw new IllegalStateException("fixture interruption after Review");
        }),manager);
        assertThrows(IllegalStateException.class,() -> failAfterReview.applyVerifiedExecution(received.syncId(),received.receipt()));
        assertEquals("EVIDENCE_READY",db.queryForObject(
                "SELECT status FROM learning_intelligence.learning_result_sync WHERE id=?",String.class,received.syncId()));
        assertEquals(0,rowCount(db,"review_application"));
        assertEquals(0,db.queryForObject("""
                SELECT count(*) FROM learning_intelligence.learning_evidence WHERE sync_id=? AND is_current
                """,Integer.class,received.syncId()).intValue());
        assertEquals(0,db.queryForObject("""
                SELECT count(*) FROM learning_intelligence.learning_evidence WHERE sync_id=? AND independence_status='VERIFIED'
                """,Integer.class,received.syncId()).intValue());
        assertEquals("COMPLETED_SYNC_PENDING",ledger.byId(user,pending.executionId()).status());

        var committed=apply.applyVerifiedExecution(received.syncId(),received.receipt());
        assertEquals(LearningResultApplyService.Status.APPLIED,committed.status());
        assertEquals(Long.valueOf(1),committed.cutoff());
        assertEquals("COMPLETED",ledger.byId(user,pending.executionId()).status());
        assertEquals(2,db.queryForObject("""
                SELECT count(*) FROM learning_intelligence.execution_item
                WHERE execution_id=? AND status='APPLIED' AND sync_id=?
                """,Integer.class,pending.executionId(),received.syncId()).intValue());
        assertEquals(1,rowCount(db,"review_application"));
        assertEquals(1,db.queryForObject("""
                SELECT correct_count FROM learning_intelligence.learner_skill_profile WHERE profile_id=? AND skill_id=?
                """,Integer.class,rebuilt.profileId(),catalog.eligible()).intValue());
        assertEquals(1,db.queryForObject("""
                SELECT unanswered_count FROM learning_intelligence.learner_skill_profile WHERE profile_id=? AND skill_id=?
                """,Integer.class,rebuilt.profileId(),catalog.eligible()).intValue());
        assertEquals(LearningResultApplyService.Status.ALREADY_APPLIED,
                apply.applyVerifiedExecution(received.syncId(),received.receipt()).status());
        assertEquals(1,rowCount(db,"review_application"));
        System.out.println("PASS PostgreSQL Theory Execution Result: verified manifest, rollback and atomic completion");


        db.update("UPDATE learning_intelligence.learner_profile SET projection_status='STALE' WHERE id=?",
                rebuilt.profileId());
        assertThrows(IllegalStateException.class,() -> preflight.verify(user,applied.proposalId(),"B","fixture.token"));
        System.out.println("PASS Locked Theory Practice preflight: owner, current scope, exact order and read-only");
        assertEquals("PROFILE_OR_POLICY_UNAVAILABLE",service.recommend(user,request,true).status());
        assertEquals(1,rowCount(db,"recommendation"));
        System.out.println("PASS PostgreSQL Recommendation: eligibility, budget, read-only preview, immutable proposal and stale guard");

        profiles.rebuild(new LearningEvidenceHistory.Scope(user,LearningEvidenceHistory.Domain.THEORY,"B",BANK,null),
                Instant.now());
        assertEquals(1,db.update("""
                UPDATE learning_intelligence.review_schedule SET next_review_at=now()-interval '1 day'
                WHERE profile_id=? AND skill_id=? AND status='ACTIVE'
                """,rebuilt.profileId(),catalog.eligible()));
        var existing=service.recommend(user,request,true);
        assertEquals("READY",existing.status());
        service.offerForPlan(user,"B",2,"fixture");
        assertEquals(catalog.eligible().toString(),db.queryForObject("""
                SELECT selection_input#>>'{request,targetSkillId}' FROM learning_intelligence.recommendation
                WHERE goal='REVIEW_DUE' AND status='READY'
                """,String.class));
        assertEquals(1,db.queryForObject("""
                SELECT count(*) FROM learning_intelligence.recommendation WHERE id=? AND status='READY'
                """,Integer.class,existing.proposalId()).intValue());
        service.offerForPlan(user,"B",2,"fixture");
        assertEquals(3,rowCount(db,"recommendation"));
    }

    private static int rowCount(JdbcTemplate db,String table) {
        return db.queryForObject("SELECT count(*) FROM learning_intelligence."+table,Integer.class).intValue();
    }

    private static void activate(JdbcTemplate db,UUID id) {
        db.update("UPDATE learning_intelligence.learning_policy SET status='ACTIVE',activated_at=now() WHERE id=?",id);
    }

    private static UUID seedRecommendationPolicy(JdbcTemplate db) throws Exception {
        var id=UUID.randomUUID();
        var policy=RecommendationPolicy.fixtureV21();
        var mapper=new ObjectMapper();
        db.update("""
                INSERT INTO learning_intelligence.learning_policy
                    (id,domain,policy_type,version,parameters,checksum,status,created_by,approved_by,approved_at)
                VALUES (?,'THEORY','RECOMMENDATION','recommendation-fixture',?::jsonb,?,'APPROVED',?,?,now())
                """,id,mapper.writeValueAsString(policy),AssessmentPolicyChecksum.digest(mapper.convertValue(policy,Object.class)),
                UUID.randomUUID(),UUID.randomUUID());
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
        addMapping(db,release,excluded,UUID.randomUUID(),EXCLUDED_CONTENT,2,"C1");
        addMapping(db,release,eligible,UUID.randomUUID(),SECOND_CONTENT,3,"B");
        addMapping(db,release,eligible,UUID.randomUUID(),MISMATCH_CONTENT,4,"B");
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
