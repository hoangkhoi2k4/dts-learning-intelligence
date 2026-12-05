package com.dts.dts_learning_intelligence.ingestion;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.ZoneOffset;
import java.util.UUID;

@Service
public class LearningEventInbox {
    private final JdbcTemplate jdbc;

    public LearningEventInbox(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    enum Receipt { RECEIVED, DUPLICATE, CONFLICT }

    @Transactional
    public Receipt receive(LearningEventEnvelope event) {
        int inserted = jdbc.update("""
                INSERT INTO learning_intelligence.learning_event_inbox
                    (id,source_service,event_id,event_type,schema_version,occurred_at,payload,payload_hash)
                VALUES (?,?,?,?,?,?,CAST(? AS jsonb),?)
                ON CONFLICT (source_service,event_id) DO NOTHING
                """, UUID.randomUUID(), event.source(), event.eventId(), event.eventType(), event.schemaVersion(),
                event.occurredAt().atOffset(ZoneOffset.UTC), event.canonicalPayload(), event.payloadHash());
        if (inserted == 1) return Receipt.RECEIVED;

        int conflict = jdbc.update("""
                UPDATE learning_intelligence.learning_event_inbox
                SET conflict_count=conflict_count+1, last_conflict_hash=?, last_error_code='ENVELOPE_HASH_CONFLICT',
                    status=CASE WHEN status='PROCESSED' THEN status ELSE 'QUARANTINED' END,
                    lease_until=NULL, claim_token=NULL
                WHERE source_service=? AND event_id=? AND payload_hash<>?
                """, event.payloadHash(), event.source(), event.eventId(), event.payloadHash());
        return conflict == 1 ? Receipt.CONFLICT : Receipt.DUPLICATE;
    }
}
