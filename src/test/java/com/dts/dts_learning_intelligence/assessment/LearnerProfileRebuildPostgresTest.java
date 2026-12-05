package com.dts.dts_learning_intelligence.assessment;

import com.dts.dts_learning_intelligence.assessment.policy.AssessmentPolicy;
import com.dts.dts_learning_intelligence.ingestion.LearningEvidenceHistory;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.dts.dts_learning_intelligence.assessment.LearnerProfileRebuildService.Status.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="DTS_PROFILE_TEST_DATABASE",matches="dts_ai_profile_test_[0-9a-f]{12}")
class LearnerProfileRebuildPostgresTest {
    private static final String HASH = "a".repeat(64);
    private static final String BANK = "profile-fixture";
    private static final Instant OCCURRED = Instant.parse("2026-12-01T01:00:00Z");
    private static final Instant AS_OF = OCCURRED.plusSeconds(300);

    @Test
    void rebuildsAtEffectiveCutoffAndPreservesSnapshots() throws Exception {
        var data = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:5439/"
                +System.getenv("DTS_PROFILE_TEST_DATABASE")+"?connectTimeout=5","dts_ai",
                System.getenv("DTS_PROFILE_TEST_PASSWORD"));
        Flyway.configure().dataSource(data).defaultSchema("public").schemas("public")
                .baselineOnMigrate(false).cleanDisabled(true).load().migrate();
        var db = new JdbcTemplate(data);
        var manager = new DataSourceTransactionManager(data);
        var tx = new TransactionTemplate(manager);
        var rebuild = new LearnerProfileRebuildService(db,new LearningEvidenceHistory(db),manager);
        var snapshots = new LearnerProfileSnapshots(db);
        UUID user = UUID.randomUUID(), session = UUID.randomUUID(), inbox = UUID.randomUUID();
        var scope = new LearningEvidenceHistory.Scope(user,LearningEvidenceHistory.Domain.THEORY,"B",BANK,null);

        Fixture fixture = seedCatalog(db);
        UUID policy = seedPolicy(db);
        assertEquals(NO_ACTIVE_CONFIGURATION,rebuild.rebuild(scope,AS_OF).status());
        db.update("""
                UPDATE learning_intelligence.knowledge_release SET status='PUBLISHED',published_by=?,published_at=now()
                WHERE id=?
                """,UUID.randomUUID(),fixture.release());
        assertEquals(NO_ACTIVE_CONFIGURATION,rebuild.rebuild(scope,AS_OF).status());
        db.update("""
                UPDATE learning_intelligence.learning_policy SET status='ACTIVE',activated_at=now() WHERE id=?
                """,policy);
        db.update("""
                INSERT INTO learning_intelligence.learning_event_inbox(id,source_service,event_id,event_type,schema_version,
                    payload,payload_hash,occurred_at,status)
                VALUES (?,'dts-practice',?,'FIXTURE',2,'{}'::jsonb,?,?,'PROCESSED')
                """,inbox,UUID.randomUUID(),HASH,OCCURRED.atOffset(ZoneOffset.UTC));
        UUID first = result(db,user,session,null,"base",1L);
        UUID original = insert(db,inbox,first,fixture.content(),fixture.mapping(),null,1,"UPSERT","CORRECT");

        LearnerProfileRebuildService.Result initial;
        var start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var left = workers.submit(() -> { start.await(); return rebuild.rebuild(scope,AS_OF); });
            var right = workers.submit(() -> { start.await(); return rebuild.rebuild(scope,AS_OF); });
            start.countDown();
            var a = left.get(30,TimeUnit.SECONDS);
            var b = right.get(30,TimeUnit.SECONDS);
            assertEquals(Set.of(WRITTEN,UNCHANGED),Set.of(a.status(),b.status()));
            assertEquals(a.profileId(),b.profileId());
            initial = a;
        } finally {
            workers.shutdownNow();
        }

        UUID profile = initial.profileId();
        assertEquals(Long.valueOf(1),initial.revision());
        assertEquals("1:1:1",counts(db,profile,fixture.parent()));
        assertEquals("1:1:1",counts(db,profile,fixture.eligible()));
        assertEquals("0:0:0",counts(db,profile,fixture.excluded()));
        assertEquals(0,db.queryForObject("SELECT count(*) FROM learning_intelligence.profile_snapshot",Integer.class).intValue());
        var snapshot = tx.execute(s -> snapshots.capture(user,profile,1));
        assertNotNull(snapshot);
        assertTrue(snapshot.checksum().matches("[0-9a-f]{64}"));
        assertEquals(snapshot,tx.execute(s -> snapshots.capture(user,profile,1)));
        assertThrows(IllegalArgumentException.class,() -> tx.execute(s -> snapshots.capture(UUID.randomUUID(),profile,1)));
        assertThrows(DataAccessException.class,() -> db.update("""
                UPDATE learning_intelligence.profile_snapshot SET checksum=? WHERE id=?
                """,HASH,snapshot.id()));

        UUID correction = result(db,user,session,first,"corrected",2L);
        UUID corrected = insert(db,inbox,correction,fixture.content(),fixture.mapping(),original,2,"UPSERT","INCORRECT");
        var updated = rebuild.rebuild(scope,AS_OF);
        assertEquals(WRITTEN,updated.status());
        assertEquals(Long.valueOf(2),updated.revision());
        assertEquals("1:1:0",counts(db,profile,fixture.parent()));
        assertEquals(STALE,rebuild.rebuild(scope,AS_OF.minusSeconds(1)).status());
        UUID revoke = result(db,user,session,first,"revoked",3L);
        insert(db,inbox,revoke,fixture.content(),null,corrected,3,"REVOKE",null);
        assertEquals(Long.valueOf(3),rebuild.rebuild(scope,AS_OF.plusSeconds(86400)).revision());
        assertEquals("1:0:0",counts(db,profile,fixture.parent()));
        var nextDay = rebuild.rebuild(scope,AS_OF.plusSeconds(172800));
        assertEquals(Long.valueOf(4),nextDay.revision());
        assertEquals(WRITTEN,nextDay.status());
        assertEquals(UNCHANGED,rebuild.rebuild(scope,AS_OF.plusSeconds(172800)).status());
        var otherLicense = new LearningEvidenceHistory.Scope(user,LearningEvidenceHistory.Domain.THEORY,"C1",BANK,null);
        var otherProfile = rebuild.rebuild(otherLicense,AS_OF);
        assertEquals(WRITTEN,otherProfile.status());
        assertNotEquals(profile,otherProfile.profileId());
        assertEquals("1:0:0",counts(db,otherProfile.profileId(),fixture.excluded()));
        assertEquals("0:0:0",counts(db,otherProfile.profileId(),fixture.eligible()));
        assertEquals(snapshot,tx.execute(s -> snapshots.capture(user,profile,1)));
        assertEquals(1,db.queryForObject("""
                SELECT count(*) FROM learning_intelligence.profile_snapshot
                WHERE id=? AND source_watermark=1 AND revision=1
                """,Integer.class,snapshot.id()).intValue());
        var query = new LearnerProfileQuery(db,BANK);
        var refresh = new LearnerProfileRefresh(db,rebuild,BANK);
        assertEquals("STALE",query.theory(user,"B").projectionStatus());
        assertTrue(query.theory(user,"B").skills().isEmpty());
        assertEquals("NO_LEARNING_DATA",query.theory(UUID.randomUUID(),"B").availability());
        UUID newLearner = UUID.randomUUID();
        result(db,newLearner,UUID.randomUUID(),null,"first-applied-scope",1L);
        assertEquals("PROFILE_PENDING",query.theory(newLearner,"B").availability());

        UUID expired = UUID.randomUUID();
        db.update("""
                UPDATE learning_intelligence.learner_profile
                SET projection_status='REBUILDING',claim_token=?,lease_until=now()-interval '5 seconds'
                WHERE id=?
                """,expired,profile);
        assertEquals(STALE,rebuild.rebuildClaimed(scope,Instant.now(),expired).status());
        refresh.refreshBatch();
        var ready = query.theory(user,"B");
        assertEquals("AVAILABLE",ready.availability());
        assertEquals("READY",ready.projectionStatus());
        assertEquals(Long.valueOf(3),ready.cutoff());
        assertEquals(3,ready.skills().size());
        assertEquals(profile,ready.profileId());
        assertEquals("READY",query.theory(newLearner,"B").projectionStatus());
        assertFalse(refresh.refreshNext());

        UUID late = result(db,user,session,first,"late-correction",4L);
        UUID previousEvidence = db.queryForObject("""
                SELECT id FROM learning_intelligence.learning_evidence WHERE operation='REVOKE'
                """,UUID.class);
        insert(db,inbox,late,fixture.content(),fixture.mapping(),previousEvidence,4,"UPSERT","UNANSWERED");
        assertEquals("PROFILE_PENDING",query.theory(user,"B").availability());
        assertTrue(query.theory(user,"B").skills().isEmpty());
        refresh.refreshBatch();
        assertEquals(Long.valueOf(4),query.theory(user,"B").cutoff());
        assertEquals(1,db.queryForObject("""
                SELECT unanswered_count FROM learning_intelligence.learner_skill_profile WHERE profile_id=? AND skill_id=?
                """,Integer.class,profile,fixture.eligible()).intValue());
        assertEquals(snapshot,tx.execute(s -> snapshots.capture(user,profile,1)));

        db.update("UPDATE learning_intelligence.learning_policy SET status='ARCHIVED' WHERE id=?",policy);
        assertEquals("CONFIGURATION_UNAVAILABLE",query.theory(user,"B").availability());
        assertTrue(query.theory(user,"B").skills().isEmpty());
        System.out.println("PASS PostgreSQL Profile Runtime: UTC refresh, expired lease, new scope, correction and read isolation");
        System.out.println("PASS PostgreSQL Learner Profile: eligibility, concurrent rebuild, correction, revoke and immutable snapshot");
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
                VALUES (?,'THEORY','ASSESSMENT','profile-fixture',?::jsonb,?,'APPROVED',?,?,now())
                """,id,parameters,checksum,UUID.randomUUID(),UUID.randomUUID());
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

    private static UUID result(JdbcTemplate db, UUID user, UUID session, UUID target, String key, Long sequence) {
        UUID id = UUID.randomUUID();
        db.update("""
                INSERT INTO learning_intelligence.learning_result_sync
                    (id,source_service,result_key,source_type,operation,target_sync_id,user_id,domain,license_class,
                    bank_version,source_session_id,expected_count,expected_keys,manifest_hash,learning_timezone,status,
                    finalized_at,applied_at,applied_seq)
                VALUES (?,'dts-practice',?,'THEORY_EXAM',?,?,?,'THEORY','B',?,?,1,
                        '[{}]'::jsonb,?,'Asia/Ho_Chi_Minh',?, ?,?,?)
                """,id,key,target==null?"FINALIZE":"CORRECTION",target,user,BANK,session,HASH,
                sequence==null?"EVIDENCE_READY":"APPLIED",OCCURRED.atOffset(ZoneOffset.UTC),
                sequence==null?null:AS_OF.atOffset(ZoneOffset.UTC),sequence);
        return id;
    }

    private static UUID insert(JdbcTemplate db, UUID inbox, UUID sync, UUID content, UUID mapping, UUID prior,
                               int revision, String operation, String outcome) {
        UUID id = UUID.randomUUID();
        db.update("""
                INSERT INTO learning_intelligence.learning_evidence
                    (id,inbox_id,sync_id,source_service,source_outcome_key,source_revision,outcome_hash,operation,
                     supersedes_id,is_current,source_content_id,source_number,practice_question_id,mapping_id,activity_type,
                     outcome,source_content_hash,identity_status,independence_status,status,occurred_at,independent_key)
                VALUES (?,?,?,'dts-practice','history-fixture-key',?,?,?,?,false,?,1,1,?,'THEORY_EXAM',?,?,
                        'VERIFIED',?,'VALID',?,?)
                """,id,inbox,sync,revision,HASH,operation,prior,content,mapping,outcome,HASH,mapping == null ? "UNVERIFIED" : "VERIFIED",OCCURRED.atOffset(ZoneOffset.UTC),
                mapping == null ? null : "fixture-independent");
        return id;
    }

}
