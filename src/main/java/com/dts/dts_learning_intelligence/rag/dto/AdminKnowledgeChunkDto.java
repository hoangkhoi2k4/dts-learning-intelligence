package com.dts.dts_learning_intelligence.rag.dto;

import lombok.*;

import java.time.OffsetDateTime;
import java.util.UUID;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AdminKnowledgeChunkDto {
    private UUID id;
    private String documentTitle;
    private String documentNumber;
    private String chapter;
    private String article;
    private String clause;
    private String point;
    private String content;
    private String validityStatus;
    private boolean hasGeminiEmbedding;
    private String embeddingError;
    private OffsetDateTime createdAt;
}
