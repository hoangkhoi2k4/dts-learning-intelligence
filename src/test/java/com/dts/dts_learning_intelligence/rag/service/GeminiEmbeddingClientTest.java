package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.config.RAGProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class GeminiEmbeddingClientTest {

    private RAGProperties properties;
    private GeminiEmbeddingClient client;

    @BeforeEach
    void setUp() {
        properties = new RAGProperties();
        client = new GeminiEmbeddingClient(properties, new ObjectMapper());
    }

    @Test
    @DisplayName("Trả về empty ngay khi thiếu cả GEMINI_EMBEDDING_API_KEY và GEMINI_API_KEY")
    void returnsEmptyWhenApiKeyMissing() {
        properties.getGemini().setEmbeddingApiKey("");
        properties.getGemini().setApiKey("");
        assertEquals(Optional.empty(), client.embed("đội mũ bảo hiểm"));
    }

    @Test
    @DisplayName("Ưu tiên dùng GEMINI_EMBEDDING_API_KEY riêng, fallback về GEMINI_API_KEY nếu trống")
    void resolvesDedicatedEmbeddingKeyFirstWithFallback() {
        properties.getGemini().setApiKey("llm-key");
        properties.getGemini().setEmbeddingApiKey("embed-key");
        assertEquals("embed-key", client.resolveEmbeddingApiKey());

        properties.getGemini().setEmbeddingApiKey("");
        assertEquals("llm-key", client.resolveEmbeddingApiKey());
    }

    @Test
    @DisplayName("Parse thành công embedding.values từ Gemini embedContent")
    void parsesValidGeminiEmbeddingResponse() {
        String json = """
                {
                  "embedding": {
                    "values": [0.25, -0.5, 0.75]
                  }
                }
                """;

        Optional<String> result = client.parseEmbeddingResponse(json, 3);
        assertEquals(Optional.of("[0.25,-0.5,0.75]"), result);
    }

    @Test
    @DisplayName("Từ chối response sai chiều hoặc thiếu trường values")
    void rejectsInvalidDimensionOrMissingValues() {
        assertEquals(Optional.empty(), client.parseEmbeddingResponse("{\"embedding\":{\"values\":[0.1,0.2]}}", 3));
        assertEquals(Optional.empty(), client.parseEmbeddingResponse("{}", 3));
    }
}
