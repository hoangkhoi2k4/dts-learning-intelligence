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

    private final GeminiEmbeddingClient geminiEmbeddingClient;

    /**
     * Generates a 1024-dim query embedding via Gemini Embedding with FTS-only fallback if unavailable.
     */
    public Optional<QueryEmbeddingResult> embedQuery(String queryText) {
        if (queryText == null || queryText.isBlank()) {
            return Optional.empty();
        }

        Optional<String> geminiVector = geminiEmbeddingClient.embed(queryText);
        if (geminiVector.isPresent()) {
            return Optional.of(new QueryEmbeddingResult(geminiVector.get(), EmbeddingProvider.GEMINI));
        }

        log.warn("Gemini embedding unavailable; degrading to Multi-Tier FTS only.");
        return Optional.empty();
    }
}
