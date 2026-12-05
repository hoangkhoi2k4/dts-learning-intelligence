package com.dts.dts_learning_intelligence.ingestion;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
@ConditionalOnProperty(prefix = "dts", name = {"kafka.enabled", "learning-inbox.enabled"}, havingValue = "true")
class LearningEventInboxConsumer {
    private final LearningEventInbox inbox;
    private final KafkaTemplate<String, String> publisher;
    private final String source;
    private final String deadLetterTopic;
    private final ObjectMapper json = new ObjectMapper();

    LearningEventInboxConsumer(LearningEventInbox inbox,
            @Qualifier("learningInboxDeadLetterTemplate") KafkaTemplate<String, String> publisher,
            @Value("${dts.learning-inbox.source-service}") String source,
            @Value("${dts.learning-inbox.topic}") String topic,
            @Value("${dts.learning-inbox.dead-letter-topic}") String deadLetterTopic) {
        if (source.isBlank() || topic.isBlank() || deadLetterTopic.isBlank() || topic.equals(deadLetterTopic)) {
            throw new IllegalArgumentException("Distinct Inbox and dead-letter topics and a source are required");
        }
        this.inbox = inbox;
        this.publisher = publisher;
        this.source = source;
        this.deadLetterTopic = deadLetterTopic;
    }

    @KafkaListener(id = "learningEventInbox", topics = "${dts.learning-inbox.topic}",
            groupId = "${dts.learning-inbox.group-id}", containerFactory = "learningInboxListenerFactory",
            properties = {"enable.auto.commit=false"})
    public void receive(ConsumerRecord<String, String> record, Acknowledgment ack) {
        LearningEventEnvelope envelope;
        try {
            envelope = LearningEventEnvelope.parse(record.value(), source);
        } catch (LearningEventEnvelope.Rejected e) {
            reject(record, e.getMessage());
            ack.acknowledge();
            return;
        } catch (IOException e) {
            reject(record, "INVALID_JSON");
            ack.acknowledge();
            return;
        }
        inbox.receive(envelope);
        ack.acknowledge();
    }

    private void reject(ConsumerRecord<String, String> record, String reason) {
        String key = record.topic() + ":" + record.partition() + ":" + record.offset();
        try {
            String value = json.writeValueAsString(Map.of(
                    "reason", reason,
                    "topic", record.topic(),
                    "partition", record.partition(),
                    "offset", record.offset(),
                    "payloadFingerprint", LearningEventEnvelope.fingerprint(record.value())));
            publisher.send(deadLetterTopic, key, value).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted publishing Inbox dead letter");
        } catch (IOException | ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Could not durably publish Inbox dead letter");
        }
    }
}
