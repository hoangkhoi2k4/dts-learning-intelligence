package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.config.RAGProperties;
import com.dts.dts_learning_intelligence.rag.util.EmbeddingClientSupport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

@Service
@Slf4j
public class HuggingFaceEmbeddingClient {

    private static final String HF_ROUTER_BASE_URL = "https://router.huggingface.co/hf-inference/models";
    private static final Duration CREDITS_COOLDOWN = Duration.ofMinutes(60);

    private final RAGProperties ragProperties;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;
    private volatile Instant cooldownUntil = Instant.MIN;

    @Autowired
    public HuggingFaceEmbeddingClient(RAGProperties ragProperties, ObjectMapper objectMapper) {
        this(
                ragProperties,
                objectMapper,
                EmbeddingClientSupport.buildTimedRestClient(
                        HF_ROUTER_BASE_URL,
                        ragProperties.getHuggingface().getTimeoutMs()
                )
        );
    }

    HuggingFaceEmbeddingClient(RAGProperties ragProperties, ObjectMapper objectMapper, RestClient restClient) {
        this.ragProperties = ragProperties;
        this.objectMapper = objectMapper;
        this.restClient = restClient;
    }

    /**
     * Calls HuggingFace Inference Router to embed the search query into BGE-M3 1024-dim space.
     */
    public Optional<String> embed(String queryText) {
        if (queryText == null || queryText.isBlank()) {
            return Optional.empty();
        }
        String apiToken = ragProperties.getHuggingface().getApiToken();
        if (apiToken == null || apiToken.isBlank()) {
            log.debug("HF_TOKEN is not configured; skipping HuggingFace primary embedding.");
            return Optional.empty();
        }
        if (Instant.now().isBefore(cooldownUntil)) {
            log.debug("HuggingFace embedding is in cooldown until {}; failing over directly.", cooldownUntil);
            return Optional.empty();
        }

        String modelName = sanitizeModelPath(ragProperties.getHuggingface().getEmbeddingModel());
        int expectedDim = ragProperties.getHuggingface().getEmbeddingDimensions();

        try {
            Map<String, Object> body = Map.of(
                    "inputs", queryText,
                    "options", Map.of("wait_for_model", false)
            );
            String responseJson = restClient.post()
                    .uri("/" + modelName + "/pipeline/feature-extraction")
                    .header("Authorization", "Bearer " + apiToken.trim())
                    .body(body)
                    .retrieve()
                    .body(String.class);

            return parseEmbeddingResponse(responseJson, expectedDim);
        } catch (HttpClientErrorException ex) {
            int code = ex.getStatusCode().value();
            if (code == 401 || code == 402 || code == 403) {
                cooldownUntil = Instant.now().plus(CREDITS_COOLDOWN);
                log.warn("HuggingFace embedding disabled for {} minutes due to HTTP {}: {}",
                        CREDITS_COOLDOWN.toMinutes(), code, ex.getMessage());
            } else {
                log.warn("HuggingFace embedding call failed ({}): {}", modelName, ex.getMessage());
            }
            return Optional.empty();
        } catch (Exception ex) {
            log.warn("HuggingFace embedding call failed ({}): {}", modelName, ex.getMessage());
            return Optional.empty();
        }
    }

    Optional<String> parseEmbeddingResponse(String responseJson, int expectedDim) {
        if (responseJson == null || responseJson.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode root = objectMapper.readTree(responseJson);
            JsonNode vectorNode = root;
            if (root.isArray() && !root.isEmpty() && root.get(0).isArray()) {
                vectorNode = root.get(0);
            }
            Optional<String> literal = EmbeddingClientSupport.toPgVectorLiteral(vectorNode, expectedDim);
            if (literal.isEmpty()) {
                log.warn("HuggingFace embedding response had unexpected vector shape or dimension (expected {}).", expectedDim);
            }
            return literal;
        } catch (Exception ex) {
            log.warn("Failed to parse HuggingFace embedding response: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    private String sanitizeModelPath(String modelName) {
        if (modelName == null || modelName.isBlank()) {
            return "BAAI/bge-m3";
        }
        return modelName.trim().replaceAll("^/+|/+$", "");
    }
}
