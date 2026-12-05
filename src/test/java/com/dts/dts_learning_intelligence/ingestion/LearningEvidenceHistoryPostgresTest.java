package com.dts.dts_learning_intelligence.ingestion;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="DTS_HISTORY_TEST_DATABASE",matches="dts_ai_learning_recovery_test_[0-9a-f]{12}")
class LearningEvidenceHistoryPostgresTest {
    private static final String HASH = "a".repeat(64);
    private static final String BANK = "history-fixture";
    private static final Instant OCCURRED = Instant.parse("2026-12-04T01:00:00Z");
    private static final Instant AS_OF = OCCURRED.plusSeconds(300);

    @Test
    void historicalCutoffUsesLatestAppliedRevisionAndHidesRevoke() {
        var data = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:5439/"
                +System.getenv("DTS_HISTORY_TEST_DATABASE")+"?connectTimeout=5","dts_ai",
                System.getenv("DTS_HISTORY_TEST_PASSWORD"));
        Flyway.configure().dataSource(data).defaultSchema("public").schemas("public")
                .baselineOnMigrate(false).cleanDisabled(true).load().migrate();
        var db = new JdbcTemplate(data);
        var reader = new LearningEvidenceHistory(db);
        UUID user = UUID.randomUUID(), content = UUID.randomUUID(), session = UUID.randomUUID(), inbox = UUID.randomUUID();
        UUID mapping = retiredFixtureMapping(db,content);
        db.update("""
                INSERT INTO learning_intelligence.learning_event_inbox(id,source_service,event_id,event_type,schema_version,
                    payload,payload_hash,occurred_at,status)
                VALUES (?,'dts-practice',?,'FIXTURE',2,'{}'::jsonb,?,?,'PROCESSED')
                """,inbox,UUID.randomUUID(),HASH,OCCURRED.atOffset(ZoneOffset.UTC));
        UUID first = result(db,user,session,null,"base",1L);
        UUID corrected = result(db,user,session,first,"corrected",2L);
        UUID revoked = result(db,user,session,first,"revoked",3L);
        UUID stillWaiting = result(db,user,session,first,"unfinished-correction",null);
        UUID original = insert(db,inbox,first,content,mapping,null,1,"UPSERT","CORRECT");
        UUID correction = insert(db,inbox,corrected,content,mapping,original,2,"UPSERT","INCORRECT");
        UUID revoke = insert(db,inbox,revoked,content,null,correction,3,"REVOKE",null);
        insert(db,inbox,stillWaiting,content,mapping,revoke,4,"UPSERT","CORRECT");

        var scope = new LearningEvidenceHistory.Scope(user,LearningEvidenceHistory.Domain.THEORY,"B",BANK,null);
        assertTrue(reader.readAtCutoff(scope,0,AS_OF).isEmpty());
        var r1 = reader.readAtCutoff(scope,1,AS_OF);
        var r2 = reader.readAtCutoff(scope,2,AS_OF);
        assertEquals(List.of("CORRECT"),r1.stream().map(LearningEvidenceHistory.AppliedEvidence::outcome).toList());
        assertEquals(List.of("INCORRECT"),r2.stream().map(LearningEvidenceHistory.AppliedEvidence::outcome).toList());
        assertEquals(2,r2.get(0).revision());
        assertEquals(OCCURRED,r2.get(0).occurredAt());
        assertEquals(mapping,r2.get(0).mappingId());
        assertTrue(reader.readAtCutoff(scope,3,AS_OF).isEmpty());
        assertTrue(reader.readAtCutoff(scope,99,AS_OF).isEmpty());
        assertTrue(reader.readAtCutoff(scope,2,OCCURRED.minusSeconds(1)).isEmpty());
        var other = new LearningEvidenceHistory.Scope(UUID.randomUUID(),LearningEvidenceHistory.Domain.THEORY,"B",BANK,null);
        assertTrue(reader.readAtCutoff(other,2,AS_OF).isEmpty());
        System.out.println("PASS PostgreSQL Evidence History: cutoff 1/2/3 -> CORRECT, INCORRECT, revoked");
    }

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
                     outcome,source_content_hash,identity_status,independence_status,status,occurred_at)
                VALUES (?,?,?,'dts-practice','history-fixture-key',?,?,?,?,false,?,1,1,?,'THEORY_EXAM',?,?,
                        'VERIFIED','UNVERIFIED','VALID',?)
                """,id,inbox,sync,revision,HASH,operation,prior,content,mapping,outcome,HASH,OCCURRED.atOffset(ZoneOffset.UTC));
        return id;
    }

    private static UUID retiredFixtureMapping(JdbcTemplate db, UUID content) {
        UUID release = UUID.randomUUID(), author = UUID.randomUUID(), skill = UUID.randomUUID(), mapping = UUID.randomUUID();
        db.update("""
                INSERT INTO learning_intelligence.knowledge_release
                    (id,domain,bank_version,taxonomy_version,mapping_version,taxonomy_hash,mapping_hash,source_hash,
                     status,revision,created_by,updated_at)
                VALUES (?,'THEORY',?,'history-taxonomy','history-mapping',?,?,?,'DRAFT',1,?,now())
                """,release,BANK,HASH,HASH,HASH,author);
        db.update("""
                INSERT INTO learning_intelligence.skill
                    (id,release_id,skill_code,skill_name,sort_order,is_active,description,inclusion_criteria,exclusion_criteria)
                VALUES (?,?,'FIXTURE','Fixture',0,true,'fixture','fixture','fixture')
                """,skill,release);
        db.update("""
                INSERT INTO learning_intelligence.content_mapping
                    (id,release_id,primary_skill_id,source_content_id,source_number,practice_question_id,content_version,
                     source_content_hash,applicable_licenses,critical_licenses,reviewed_by,reviewed_at)
                VALUES (?,?,?,?,1,1,'1',?,'["B"]'::jsonb,'[]'::jsonb,?,now())
                """,mapping,release,skill,content,HASH,UUID.randomUUID());
        assertEquals(1,db.update("UPDATE learning_intelligence.knowledge_release SET validated_revision=revision WHERE id=?",release));
        assertEquals(1,db.update("""
                UPDATE learning_intelligence.knowledge_release SET status='APPROVED',approved_by=?,approved_at=now() WHERE id=?
                """,UUID.randomUUID(),release));
        assertEquals(1,db.update("""
                UPDATE learning_intelligence.knowledge_release SET status='PUBLISHED',published_by=?,published_at=now() WHERE id=?
                """,UUID.randomUUID(),release));
        assertEquals(1,db.update("UPDATE learning_intelligence.knowledge_release SET status='RETIRED' WHERE id=?",release));
        return mapping;
    }
}
