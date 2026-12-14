package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.config.RAGProperties;
import com.dts.dts_learning_intelligence.rag.util.EmbeddingClientSupport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Service
@Slf4j
public class GeminiEmbeddingClient {

    private static final String GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta";

    private final RAGProperties ragProperties;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;

    @Autowired
    public GeminiEmbeddingClient(RAGProperties ragProperties, ObjectMapper objectMapper) {
        this(
                ragProperties,
                objectMapper,
                EmbeddingClientSupport.buildTimedRestClient(
                        GEMINI_BASE_URL,
                        ragProperties.getGemini().getEmbeddingTimeoutMs()
                )
        );
    }

    GeminiEmbeddingClient(RAGProperties ragProperties, ObjectMapper objectMapper, RestClient restClient) {
        this.ragProperties = ragProperties;
        this.objectMapper = objectMapper;
        this.restClient = restClient;
    }

    /**
     * Calls Gemini embedContent endpoint with configured outputDimensionality (1024-dim) for query search.
     */
    public Optional<String> embed(String queryText) {
        if (queryText == null || queryText.isBlank()) {
            return Optional.empty();
        }
        String apiKey = resolveEmbeddingApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            log.debug("Neither GEMINI_EMBEDDING_API_KEY nor GEMINI_API_KEY is configured; skipping Gemini embedding.");
            return Optional.empty();
        }

        String modelName = ragProperties.getGemini().getEmbeddingModel();
        int dimensions = ragProperties.getGemini().getEmbeddingDimensions();

        try {
            Map<String, Object> body = Map.of(
                    "content", Map.of("parts", List.of(Map.of("text", queryText))),
                    "taskType", "RETRIEVAL_QUERY",
                    "outputDimensionality", dimensions
            );
            byte[] responseBytes = restClient.post()
                    .uri("/models/{model}:embedContent", modelName)
                    .header("x-goog-api-key", apiKey.trim())
                    .body(body)
                    .retrieve()
                    .body(byte[].class);

            String responseJson = responseBytes != null ? new String(responseBytes, StandardCharsets.UTF_8) : "";
            return parseEmbeddingResponse(responseJson, dimensions);
        } catch (Exception ex) {
            log.warn("Gemini embedding call failed ({}): {}", modelName, ex.getMessage());
            return Optional.empty();
        }
    }

    Optional<String> parseEmbeddingResponse(String responseJson, int expectedDim) {
        if (responseJson == null || responseJson.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode root = objectMapper.readTree(responseJson);
            JsonNode valuesNode = root.path("embedding").path("values");
            Optional<String> literal = EmbeddingClientSupport.toPgVectorLiteral(valuesNode, expectedDim);
            if (literal.isEmpty()) {
                log.warn("Gemini embedding response had unexpected vector shape or dimension (expected {}).", expectedDim);
            }
            return literal;
        } catch (Exception ex) {
            log.warn("Failed to parse Gemini embedding response: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    String resolveEmbeddingApiKey() {
        String dedicated = ragProperties.getGemini().getEmbeddingApiKey();
        if (dedicated != null && !dedicated.isBlank()) {
            return dedicated;
        }
        return ragProperties.getGemini().getApiKey();
    }
}
