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
    @DisplayName("Trả về empty ngay khi thiếu GEMINI_API_KEY")
    void returnsEmptyWhenApiKeyMissing() {
        properties.getGemini().setApiKey("");
        assertEquals(Optional.empty(), client.embed("đội mũ bảo hiểm"));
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
