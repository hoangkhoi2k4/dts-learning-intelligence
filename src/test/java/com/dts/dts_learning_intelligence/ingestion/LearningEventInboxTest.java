package com.dts.dts_learning_intelligence.ingestion;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.Acknowledgment;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LearningEventInboxTest {
    static final String SOURCE = "dts-practice";
    static String fixture(UUID id) {
        return """
                {"eventId":"%s","eventType":"RESULT_FINALIZED","schemaVersion":2,"sourceService":"dts-practice",
                 "occurredAt":"2026-12-04T01:00:00+07:00","userId":"40b7838c-1fbb-4e44-988f-a620ea4cd92c",
                 "licenseClass":"B","domain":"THEORY","bankVersion":"fixture-theory","resultKey":"exam-demo",
                 "sourceType":"THEORY_EXAM","sourceSessionId":"5cec4732-28e8-46b4-8a6f-a22ec8c8f2ab",
                 "items":[{"sourceOutcomeKey":"exam-demo-question-1","sourceRevision":1,"outcome":"CORRECT",
                           "finalizedAt":"2026-12-03T18:00:00Z"}],
                 "manifest":{"expectedCount":1}}
                """.formatted(id);
    }

    @Test
    void keyOrderAndUtcRepresentTheSameEnvelope() throws Exception {
        String raw = fixture(UUID.randomUUID());
        var first = LearningEventEnvelope.parse(raw, SOURCE);
        var second = LearningEventEnvelope.parse(raw.replace("+07:00", "Z")
                .replace("2026-12-04T01:00:00Z", "2026-12-03T18:00:00Z")
                .replace("\"licenseClass\":\"B\",\"domain\":\"THEORY\"",
                         "\"domain\":\"THEORY\",\"licenseClass\":\"B\""), SOURCE);
        assertEquals(first.payloadHash(), second.payloadHash());
        assertNotEquals(first.payloadHash(),
                LearningEventEnvelope.parse(raw.replace("CORRECT", "INCORRECT"), SOURCE).payloadHash());
    }

    @Test
    void refusesMissingKeysAndAmbiguousJson() {
        String raw = fixture(UUID.randomUUID());
        assertThrows(LearningEventEnvelope.Rejected.class,
                () -> LearningEventEnvelope.parse(raw.replace("sourceOutcomeKey", "otherKey"), SOURCE));
        assertThrows(LearningEventEnvelope.Rejected.class,
                () -> LearningEventEnvelope.parse(raw.replace("\"schemaVersion\":2", "\"schemaVersion\":1"), SOURCE));
        assertThrows(LearningEventEnvelope.Rejected.class,
                () -> LearningEventEnvelope.parse(raw, "unexpected-source"));
        assertThrows(java.io.IOException.class,
                () -> LearningEventEnvelope.parse(raw.replace("\"domain\":\"THEORY\"",
                        "\"domain\":\"THEORY\",\"domain\":\"SIMULATION\""), SOURCE));
        assertThrows(java.io.IOException.class, () -> LearningEventEnvelope.parse(raw + "{}", SOURCE));
    }

    @SuppressWarnings("unchecked")
    @Test
    void ackOnlyAfterInboxOrDeadLetterSucceeds() {
        var inbox = mock(LearningEventInbox.class);
        var publisher = (KafkaTemplate<String, String>) mock(KafkaTemplate.class);
        var ack = mock(Acknowledgment.class);
        var consumer = new LearningEventInboxConsumer(inbox, publisher, SOURCE, "candidate", "candidate-rejected");
        var record = new ConsumerRecord<String, String>("candidate", 0, 0, "key", fixture(UUID.randomUUID()));
        when(inbox.receive(any())).thenReturn(LearningEventInbox.Receipt.RECEIVED)
                .thenThrow(new IllegalStateException("database unavailable"));
        consumer.receive(record, ack);
        var order = inOrder(inbox, ack);
        order.verify(inbox).receive(any());
        order.verify(ack).acknowledge();
        clearInvocations(ack);
        assertThrows(IllegalStateException.class, () -> consumer.receive(record, ack));
        verifyNoInteractions(ack);

        var invalid = new ConsumerRecord<String, String>("candidate", 0, 1, null, "private-payload");
        when(publisher.send(eq("candidate-rejected"), eq("candidate:0:1"), anyString()))
                .thenReturn(CompletableFuture.completedFuture(null),
                        CompletableFuture.failedFuture(new IllegalStateException("broker unavailable")));
        consumer.receive(invalid, ack);
        verify(publisher).send(eq("candidate-rejected"), eq("candidate:0:1"),
                argThat(value -> value.contains("INVALID_JSON") && !value.contains("private-payload")));
        verify(ack).acknowledge();
        clearInvocations(ack);
        assertThrows(IllegalStateException.class, () -> consumer.receive(invalid, ack));
        verifyNoInteractions(ack);
    }
}
