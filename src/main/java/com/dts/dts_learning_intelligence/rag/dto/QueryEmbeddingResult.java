package com.dts.dts_learning_intelligence.rag.dto;

/**
 * Formatted pgvector literal paired with the embedding provider whose column it targets.
 */
public record QueryEmbeddingResult(String vectorLiteral, EmbeddingProvider provider) {
}
