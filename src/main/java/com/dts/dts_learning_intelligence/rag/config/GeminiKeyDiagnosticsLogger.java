package com.dts.dts_learning_intelligence.rag.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
public class GeminiKeyDiagnosticsLogger {

    private final RAGProperties ragProperties;

    @EventListener(ApplicationReadyEvent.class)
    public void logConfiguredKeys() {
        RAGProperties.GeminiProperties gemini = ragProperties.getGemini();
        RAGProperties.GroqProperties groq = ragProperties.getGroq();

        String answerKey = trimToEmpty(gemini.getApiKey());
        String embeddingKey = trimToEmpty(gemini.getEmbeddingApiKey());
        String resolvedEmbeddingKey = embeddingKey.isEmpty() ? answerKey : embeddingKey;
        String rewriteKey = trimToEmpty(gemini.getRewriteApiKey());
        String resolvedRewriteKey = rewriteKey.isEmpty() ? answerKey : rewriteKey;
        String groqKey = trimToEmpty(groq.getApiKey());

        log.info("Gemini RAG config -> primaryProvider='{}', Answer model='{}' (fallbacks=['{}', '{}'], timeoutMs={}, thinkingBudget={}, key={}), Embedding model='{}' (key={}, fallbackToAnswerKey={}), Rewrite model='{}' (thinkingBudget=0, key={}, fallbackToAnswerKey={}), Groq failover model='{}' (fallback='{}', key={}), topK={}, maxOutputTokens={}, dailyMaxTokens={}",
                ragProperties.getLlm() != null ? ragProperties.getLlm().getPrimaryProvider() : "gemini",
                gemini.getModel(),
                gemini.getFallbackModel(),
                gemini.getSecondaryFallbackModel(),
                gemini.getLlmTimeoutMs(),
                Math.max(0, gemini.getThinkingBudget()),
                maskKey(answerKey),
                gemini.getEmbeddingModel(),
                maskKey(resolvedEmbeddingKey),
                embeddingKey.isEmpty(),
                gemini.getRewriteModel(),
                maskKey(resolvedRewriteKey),
                rewriteKey.isEmpty(),
                groq.getModel(),
                groq.getFallbackModel(),
                maskKey(groqKey),
                Math.max(1, gemini.getRetrievalTopK()),
                ragProperties.getTokenLimits().getMaxOutputTokens(),
                ragProperties.getTokenLimits().getDailyMaxTokens()
        );

        if (!answerKey.isEmpty() && answerKey.equals(resolvedEmbeddingKey)) {
            log.warn("Gemini Embedding is sharing the same API key as Answer ({}). Separate projects are recommended to isolate quotas.", maskKey(answerKey));
        }
        if (!answerKey.isEmpty() && answerKey.equals(resolvedRewriteKey)) {
            log.warn("Gemini Rewrite is sharing the same API key as Answer ({}). Set GEMINI_REWRITE_API_KEY to isolate quotas.", maskKey(answerKey));
        }
        if (!resolvedEmbeddingKey.isEmpty() && resolvedEmbeddingKey.equals(resolvedRewriteKey)) {
            log.warn("Gemini Embedding and Rewrite are sharing the same API key ({}). Use separate Google accounts/projects for independent Free Tier quotas.", maskKey(resolvedEmbeddingKey));
        }
    }

    static String maskKey(String key) {
        if (key == null || key.isBlank()) {
            return "<NOT_SET>";
        }
        String trimmed = key.trim();
        if (trimmed.length() <= 10) {
            return "***";
        }
        return trimmed.substring(0, 6) + "..." + trimmed.substring(trimmed.length() - 4);
    }

    private String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
