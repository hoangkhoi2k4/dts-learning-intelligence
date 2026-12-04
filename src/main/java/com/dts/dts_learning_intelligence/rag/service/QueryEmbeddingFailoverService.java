package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.dto.EmbeddingProvider;
import com.dts.dts_learning_intelligence.rag.dto.QueryEmbeddingResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Optional;

@Service
@RequiredArgsConstructor
@Slf4j
public class QueryEmbeddingFailoverService {

    private final HuggingFaceEmbeddingClient huggingFaceEmbeddingClient;
    private final GeminiEmbeddingClient geminiEmbeddingClient;

    /**
     * Generates a query embedding with automatic failover:
     * 1. Primary: HuggingFace Router (BAAI/bge-m3, 1024-dim)
     * 2. Secondary: Gemini Embedding (gemini-embedding-001, 1024-dim)
     * 3. Tertiary: Empty (caller degrades gracefully to Full-Text Search)
     */
    public Optional<QueryEmbeddingResult> embedQuery(String queryText) {
        if (queryText == null || queryText.isBlank()) {
            return Optional.empty();
        }

        Optional<String> primaryVector = huggingFaceEmbeddingClient.embed(queryText);
        if (primaryVector.isPresent()) {
            return Optional.of(new QueryEmbeddingResult(primaryVector.get(), EmbeddingProvider.BGE_M3));
        }

        Optional<String> secondaryVector = geminiEmbeddingClient.embed(queryText);
        if (secondaryVector.isPresent()) {
            log.info("Vector search failed over to Gemini embedding provider.");
            return Optional.of(new QueryEmbeddingResult(secondaryVector.get(), EmbeddingProvider.GEMINI));
        }

        log.warn("Both HuggingFace and Gemini embedding providers unavailable; degrading to Multi-Tier FTS only.");
        return Optional.empty();
    }
}
