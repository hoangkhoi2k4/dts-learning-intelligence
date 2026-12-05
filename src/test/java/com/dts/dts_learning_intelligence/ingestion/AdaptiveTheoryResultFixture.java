package com.dts.dts_learning_intelligence.ingestion;

import com.dts.dts_learning_intelligence.recommendation.LockedTheoryPracticePreflight;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

public final class AdaptiveTheoryResultFixture {
    private static final ObjectMapper JSON=new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private AdaptiveTheoryResultFixture() {}

    public record Received(UUID syncId,PracticeLearningResultRecovery.SourceReceipt receipt) {}

    public static Received stage(JdbcTemplate jdbc,TransactionTemplate tx,UUID user,UUID session,
                                 LockedTheoryPracticePreflight.VerifiedOrder locked,String timezone) throws Exception {
        return stage(jdbc,tx,user,session,locked,timezone,false);
    }

    public static Received stage(JdbcTemplate jdbc,TransactionTemplate tx,UUID user,UUID session,
                                 LockedTheoryPracticePreflight.VerifiedOrder locked,String timezone,boolean allCorrect) throws Exception {
        UUID eventId=UUID.randomUUID();
        String key="theory-exam:"+session;
        String finalized=Instant.now().truncatedTo(ChronoUnit.MICROS).toString();
        var items=new ArrayList<Map<String,Object>>();
        var keys=new ArrayList<Map<String,Object>>();
        for (var item : locked.items()) {
            String outcomeKey=key+":question:"+item.practiceId();
            var fact=Map.<String,Object>ofEntries(
                    Map.entry("sourceOutcomeKey",outcomeKey),Map.entry("sourceRevision",1),
                    Map.entry("operation","UPSERT"),Map.entry("finalizedAt",finalized),
                    Map.entry("contentBuilderQuestionId",item.contentId().toString()),
                    Map.entry("practiceQuestionId",item.practiceId()),Map.entry("sourceQuestionId",item.sourceNumber()),
                    Map.entry("contentVersion",Integer.toString(item.contentVersion())),
                    Map.entry("sourceContentHash",item.practiceHash()),
                    Map.entry("sourceContentHashSchema","PRACTICE_QUESTION_SNAPSHOT_V1"),
                    Map.entry("independence","UNKNOWN"),Map.entry("outcome",allCorrect || item.position()==1 ? "CORRECT" : "UNANSWERED"));
            items.add(fact);
            keys.add(Map.of("sourceOutcomeKey",outcomeKey,"sourceRevision",1,
                    "itemHash",LearningEventEnvelope.fingerprint(JSON.writeValueAsString(fact))));
        }
        var manifest=new java.util.TreeMap<String,Object>(Map.of("expectedCount",items.size(),"items",keys));
        manifest.put("checksum",LearningEventEnvelope.fingerprint(JSON.writeValueAsString(manifest)));
        var envelope=LearningEventEnvelope.parse(JSON.writeValueAsString(Map.ofEntries(
                Map.entry("eventId",eventId.toString()),Map.entry("schemaVersion",2),
                Map.entry("eventType","RESULT_FINALIZED"),Map.entry("sourceService","dts-practice"),
                Map.entry("occurredAt",finalized),Map.entry("userId",user.toString()),
                Map.entry("licenseClass",locked.licenseClass()),Map.entry("domain","THEORY"),
                Map.entry("bankVersion",locked.bankVersion()),Map.entry("resultKey",key),Map.entry("sourceType","THEORY_EXAM"),
                Map.entry("sourceSessionId",session.toString()),Map.entry("operation","FINALIZE"),
                Map.entry("learningTimezone",timezone),Map.entry("items",items),Map.entry("manifest",manifest))),"dts-practice");

        var inbox=new LearningEventInbox(jdbc);
        var reader=new LearningResultIngestion(jdbc);
        var binder=new LearningEvidenceMappingBinder(jdbc,List.of((source,catalog) ->
                locked.releaseId().equals(catalog.releaseId()) && locked.items().stream()
                        .anyMatch(i -> i.contentId().equals(source.contentId()) && i.practiceHash().equals(source.hash()))));
        tx.executeWithoutResult(status -> {
            inbox.receive(envelope);
            assertTrue(reader.processNext());
            assertTrue(binder.bindNext());
        });
        UUID sync=jdbc.queryForObject("SELECT id FROM learning_intelligence.learning_result_sync WHERE result_key=?",
                UUID.class,key);
        return new Received(sync,new PracticeLearningResultRecovery.SourceReceipt(session,eventId,envelope.payloadHash()));
    }
}
