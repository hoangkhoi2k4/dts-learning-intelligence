package com.dts.dts_learning_intelligence.rag.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConfigurationProperties(prefix = "dts.rag")
@Getter
@Setter
public class RAGProperties {

    private boolean enabled = true;
    private LlmProperties llm = new LlmProperties();
    private GeminiProperties gemini = new GeminiProperties();
    private GroqProperties groq = new GroqProperties();
    private TokenLimitsProperties tokenLimits = new TokenLimitsProperties();
    private GuardrailProperties guardrail = new GuardrailProperties();

    @Getter
    @Setter
    public static class LlmProperties {
        private String primaryProvider = "gemini";
    }

    @Getter
    @Setter
    public static class GeminiProperties {
        private String apiKey = "";
        private String embeddingApiKey = "";
        private String rewriteApiKey = "";
        private String model = "gemini-3.5-flash-lite";
        private String rewriteModel = "gemini-3.5-flash-lite";
        private String fallbackModel = "gemini-flash-latest";
        private String secondaryFallbackModel = "";
        private int llmTimeoutMs = 10000;
        private int rewriteTimeoutMs = 4000;
        private int thinkingBudget = 1024;
        private int retrievalTopK = 4;
        private String embeddingModel = "gemini-embedding-001";
        private int embeddingDimensions = 1024;
        private int embeddingTimeoutMs = 2500;
        private int adminEmbeddingTimeoutMs = 8000;
    }

    @Getter
    @Setter
    public static class GroqProperties {
        private String apiKey = "";
        private String baseUrl = "https://api.groq.com/openai/v1";
        private String model = "openai/gpt-oss-120b";
        private String fallbackModel = "qwen/qwen3.8-27b";
        private int timeoutMs = 15000;
    }

    @Getter
    @Setter
    public static class TokenLimitsProperties {
        private int maxQueryCharacters = 500;
        private int maxOutputTokens = 4096;
        private int rateLimitPerMinute = 5;
        private int dailyMaxQueries = 30;
        private int dailyMaxTokens = 40000;
    }

    @Getter
    @Setter
    public static class GuardrailProperties {
        private boolean enabled = true;
        private double minVectorSimilarity = 0.52;
        private double whitelistMinVectorSimilarity = 0.40;
        private boolean saveBlockedHistory = false;
    }
}
