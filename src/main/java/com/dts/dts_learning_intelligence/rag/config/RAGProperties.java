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
    private GeminiProperties gemini = new GeminiProperties();
    private HuggingFaceProperties huggingface = new HuggingFaceProperties();
    private TokenLimitsProperties tokenLimits = new TokenLimitsProperties();

    @Getter
    @Setter
    public static class GeminiProperties {
        private String apiKey = "";
        private String model = "gemini-2.5-flash";
        private String embeddingModel = "gemini-embedding-001";
        private int embeddingDimensions = 1024;
        private int embeddingTimeoutMs = 2500;
    }

    @Getter
    @Setter
    public static class HuggingFaceProperties {
        private String apiToken = "";
        private String embeddingModel = "BAAI/bge-m3";
        private int embeddingDimensions = 1024;
        private int timeoutMs = 2500;
    }

    @Getter
    @Setter
    public static class TokenLimitsProperties {
        private int maxQueryCharacters = 500;
        private int maxOutputTokens = 1000;
        private int rateLimitPerMinute = 5;
        private int dailyMaxQueries = 30;
        private int dailyMaxTokens = 40000;
    }
}
