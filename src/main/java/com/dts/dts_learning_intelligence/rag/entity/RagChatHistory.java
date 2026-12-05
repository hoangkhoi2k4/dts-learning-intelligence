package com.dts.dts_learning_intelligence.rag.entity;

import com.dts.dts_learning_intelligence.rag.dto.LegalSourceDto;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Entity
@Table(
        name = "rag_chat_history",
        indexes = {
                @Index(name = "idx_rag_chat_history_user_time", columnList = "user_id, created_at")
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class RagChatHistory {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "question", columnDefinition = "TEXT", nullable = false)
    private String question;

    @Column(name = "answer", columnDefinition = "TEXT", nullable = false)
    private String answer;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "sources", columnDefinition = "jsonb")
    private List<LegalSourceDto> sources;

    @Builder.Default
    @Column(name = "context_type", length = 30)
    private String contextType = "GENERAL";

    @Column(name = "context_ref_id", length = 100)
    private String contextRefId;

    @Builder.Default
    @Column(name = "is_fallback", nullable = false)
    private boolean isFallback = false;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private OffsetDateTime createdAt;
}
