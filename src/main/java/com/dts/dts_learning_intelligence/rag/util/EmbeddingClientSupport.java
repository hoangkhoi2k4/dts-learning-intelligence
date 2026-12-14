package com.dts.dts_learning_intelligence.rag.util;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.Optional;

/**
 * Shared HTTP client factory and pgvector literal validator/formatter for embedding clients.
 */
public final class EmbeddingClientSupport {

    private EmbeddingClientSupport() {
    }

    public static RestClient buildTimedRestClient(String baseUrl, int timeoutMs) {
        Duration timeout = Duration.ofMillis(Math.max(100, timeoutMs));
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(timeout);
        requestFactory.setReadTimeout(timeout);

        return RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(requestFactory)
                .defaultHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .defaultHeader("Accept", MediaType.APPLICATION_JSON_VALUE)
                .build();
    }

    public static Optional<String> toPgVectorLiteral(JsonNode arrayNode, int expectedDim) {
        if (arrayNode == null || !arrayNode.isArray() || arrayNode.isEmpty()) {
            return Optional.empty();
        }
        if (expectedDim > 0 && arrayNode.size() != expectedDim) {
            return Optional.empty();
        }

        StringBuilder sb = new StringBuilder(arrayNode.size() * 10 + 2);
        sb.append('[');
        for (int i = 0; i < arrayNode.size(); i++) {
            JsonNode item = arrayNode.get(i);
            if (item == null || !item.isNumber()) {
                return Optional.empty();
            }
            double value = item.asDouble();
            if (!Double.isFinite(value)) {
                return Optional.empty();
            }
            if (i > 0) {
                sb.append(',');
            }
            sb.append(value);
        }
        sb.append(']');
        return Optional.of(sb.toString());
    }
}
