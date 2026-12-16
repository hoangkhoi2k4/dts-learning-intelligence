package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.config.RAGProperties;
import com.dts.dts_learning_intelligence.rag.util.EmbeddingClientSupport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Service
@Slf4j
public class GeminiEmbeddingClient {

    private static final String GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta";

    public record EmbeddingAttemptResult(
            Optional<String> vectorLiteral,
            String errorMessage,
            boolean quotaOrAuthError
    ) {
        public static EmbeddingAttemptResult success(String vectorLiteral) {
            return new EmbeddingAttemptResult(Optional.of(vectorLiteral), null, false);
        }

        public static EmbeddingAttemptResult failure(String errorMessage, boolean quotaOrAuthError) {
            return new EmbeddingAttemptResult(Optional.empty(), errorMessage, quotaOrAuthError);
        }

        public boolean isSuccess() {
            return vectorLiteral != null && vectorLiteral.isPresent();
        }
    }

    public record BatchDocumentInput(String content, String title) {}

    public record BatchEmbeddingResult(
            List<Optional<String>> vectors,
            String errorMessage,
            boolean quotaOrAuthError
    ) {}

    private final RAGProperties ragProperties;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;
    private final RestClient adminRestClient;

    @Autowired
    public GeminiEmbeddingClient(RAGProperties ragProperties, ObjectMapper objectMapper) {
        this.ragProperties = ragProperties;
        this.objectMapper = objectMapper;
        int queryTimeout = ragProperties.getGemini().getEmbeddingTimeoutMs();
        int adminTimeout = Math.max(queryTimeout, ragProperties.getGemini().getAdminEmbeddingTimeoutMs());
        this.restClient = EmbeddingClientSupport.buildTimedRestClient(GEMINI_BASE_URL, queryTimeout);
        this.adminRestClient = EmbeddingClientSupport.buildTimedRestClient(GEMINI_BASE_URL, adminTimeout);
    }

    GeminiEmbeddingClient(RAGProperties ragProperties, ObjectMapper objectMapper, RestClient restClient) {
        this.ragProperties = ragProperties;
        this.objectMapper = objectMapper;
        this.restClient = restClient;
        this.adminRestClient = restClient;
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

    /**
     * Sinh vector 1024 chiều cho văn bản tri thức Admin (dùng taskType RETRIEVAL_DOCUMENT, timeout cao hơn,
     * tự thử lại 1 lần khi lỗi tạm thời và trả kèm thông báo lỗi cụ thể nếu thất bại).
     */
    public EmbeddingAttemptResult embedDocumentWithDiagnostics(String documentText, String documentTitle) {
        if (documentText == null || documentText.isBlank()) {
            return EmbeddingAttemptResult.failure("Nội dung đoạn tri thức không được để trống.", false);
        }

        List<String> candidateKeys = resolveAdminEmbeddingKeys();
        if (candidateKeys.isEmpty()) {
            return EmbeddingAttemptResult.failure("Chưa cấu hình GEMINI_EMBEDDING_API_KEY hoặc GEMINI_API_KEY trên máy chủ.", true);
        }

        String modelName = ragProperties.getGemini().getEmbeddingModel();
        int dimensions = ragProperties.getGemini().getEmbeddingDimensions();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("content", Map.of("parts", List.of(Map.of("text", documentText))));
        body.put("taskType", "RETRIEVAL_DOCUMENT");
        if (documentTitle != null && !documentTitle.isBlank()) {
            body.put("title", documentTitle.trim());
        }
        body.put("outputDimensionality", dimensions);

        EmbeddingAttemptResult lastFailure = EmbeddingAttemptResult.failure("Không thể tạo vector embedding từ Gemini.", false);
        for (String key : candidateKeys) {
            for (int attempt = 1; attempt <= 2; attempt++) {
                try {
                    byte[] responseBytes = adminRestClient.post()
                            .uri("/models/{model}:embedContent", modelName)
                            .header("x-goog-api-key", key)
                            .body(body)
                            .retrieve()
                            .body(byte[].class);

                    String responseJson = responseBytes != null ? new String(responseBytes, StandardCharsets.UTF_8) : "";
                    Optional<String> parsed = parseEmbeddingResponse(responseJson, dimensions);
                    if (parsed.isPresent()) {
                        return EmbeddingAttemptResult.success(parsed.get());
                    }
                    lastFailure = EmbeddingAttemptResult.failure(
                            "Phản hồi vector từ Gemini không hợp lệ hoặc sai số chiều (kỳ vọng " + dimensions + ").",
                            false
                    );
                } catch (HttpStatusCodeException ex) {
                    int code = ex.getStatusCode().value();
                    boolean authOrQuota = code == 400 || code == 401 || code == 403 || code == 429;
                    String summary = summarizeHttpError(code, ex.getResponseBodyAsString());
                    log.warn("Admin Gemini embedding failed (model={}, attempt={}, status={}): {}", modelName, attempt, code, summary);
                    lastFailure = EmbeddingAttemptResult.failure(summary, authOrQuota);
                    if (authOrQuota) {
                        break; // Chuyển ngay sang key dự phòng nếu có
                    }
                } catch (Exception ex) {
                    String summary = summarizeNetworkError(ex);
                    log.warn("Admin Gemini embedding call failed (model={}, attempt={}): {}", modelName, attempt, summary);
                    lastFailure = EmbeddingAttemptResult.failure(summary, false);
                }
                if (attempt == 1) {
                    sleepQuietly(300L);
                }
            }
        }
        return lastFailure;
    }

    /**
     * Gọi Gemini :batchEmbedContents (tối đa 20 chunk/lô) để nạp nhanh các tệp tri thức lớn như 221 biển báo.
     */
    public BatchEmbeddingResult embedDocumentsBatchWithDiagnostics(List<BatchDocumentInput> items) {
        if (items == null || items.isEmpty()) {
            return new BatchEmbeddingResult(List.of(), null, false);
        }

        List<Optional<String>> emptyResult = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            emptyResult.add(Optional.empty());
        }

        List<String> candidateKeys = resolveAdminEmbeddingKeys();
        if (candidateKeys.isEmpty()) {
            return new BatchEmbeddingResult(
                    emptyResult,
                    "Chưa cấu hình GEMINI_EMBEDDING_API_KEY hoặc GEMINI_API_KEY trên máy chủ.",
                    true
            );
        }

        String modelName = ragProperties.getGemini().getEmbeddingModel();
        String fullModel = modelName != null && modelName.startsWith("models/") ? modelName : "models/" + modelName;
        int dimensions = ragProperties.getGemini().getEmbeddingDimensions();

        List<Map<String, Object>> requests = new ArrayList<>(items.size());
        for (BatchDocumentInput item : items) {
            Map<String, Object> req = new LinkedHashMap<>();
            req.put("model", fullModel);
            req.put("content", Map.of("parts", List.of(Map.of("text", item.content()))));
            req.put("taskType", "RETRIEVAL_DOCUMENT");
            if (item.title() != null && !item.title().isBlank()) {
                req.put("title", item.title().trim());
            }
            req.put("outputDimensionality", dimensions);
            requests.add(req);
        }
        Map<String, Object> body = Map.of("requests", requests);

        String lastError = "Không thể tạo vector hàng loạt từ Gemini.";
        boolean lastAuthOrQuota = false;

        for (String key : candidateKeys) {
            for (int attempt = 1; attempt <= 2; attempt++) {
                try {
                    byte[] responseBytes = adminRestClient.post()
                            .uri("/models/{model}:batchEmbedContents", modelName)
                            .header("x-goog-api-key", key)
                            .body(body)
                            .retrieve()
                            .body(byte[].class);

                    String responseJson = responseBytes != null ? new String(responseBytes, StandardCharsets.UTF_8) : "";
                    List<Optional<String>> parsed = parseBatchEmbeddingResponse(responseJson, items.size(), dimensions);
                    if (parsed.stream().anyMatch(Optional::isPresent)) {
                        return new BatchEmbeddingResult(parsed, null, false);
                    }
                    lastError = "Phản hồi batchEmbedContents từ Gemini không hợp lệ hoặc sai số chiều (" + dimensions + ").";
                    lastAuthOrQuota = false;
                } catch (HttpStatusCodeException ex) {
                    int code = ex.getStatusCode().value();
                    lastAuthOrQuota = code == 400 || code == 401 || code == 403 || code == 429;
                    lastError = summarizeHttpError(code, ex.getResponseBodyAsString());
                    log.warn("Admin Gemini batchEmbedContents failed (model={}, attempt={}, status={}): {}",
                            modelName, attempt, code, lastError);
                    if (lastAuthOrQuota) {
                        break;
                    }
                } catch (Exception ex) {
                    lastAuthOrQuota = false;
                    lastError = summarizeNetworkError(ex);
                    log.warn("Admin Gemini batchEmbedContents failed (model={}, attempt={}): {}",
                            modelName, attempt, lastError);
                }
                if (attempt == 1) {
                    sleepQuietly(400L);
                }
            }
        }
        return new BatchEmbeddingResult(emptyResult, lastError, lastAuthOrQuota);
    }

    List<Optional<String>> parseBatchEmbeddingResponse(String responseJson, int expectedCount, int expectedDim) {
        List<Optional<String>> vectors = new ArrayList<>(expectedCount);
        for (int i = 0; i < expectedCount; i++) {
            vectors.add(Optional.empty());
        }
        if (responseJson == null || responseJson.isBlank()) {
            return vectors;
        }
        try {
            JsonNode embeddingsNode = objectMapper.readTree(responseJson).path("embeddings");
            if (!embeddingsNode.isArray()) {
                return vectors;
            }
            int limit = Math.min(expectedCount, embeddingsNode.size());
            for (int i = 0; i < limit; i++) {
                JsonNode valuesNode = embeddingsNode.get(i).path("values");
                vectors.set(i, EmbeddingClientSupport.toPgVectorLiteral(valuesNode, expectedDim));
            }
        } catch (Exception ex) {
            log.warn("Failed to parse Gemini batch embedding response: {}", ex.getMessage());
        }
        return vectors;
    }

    private List<String> resolveAdminEmbeddingKeys() {
        LinkedHashSet<String> keys = new LinkedHashSet<>();
        String dedicated = ragProperties.getGemini().getEmbeddingApiKey();
        if (dedicated != null && !dedicated.isBlank()) {
            keys.add(dedicated.trim());
        }
        String primary = ragProperties.getGemini().getApiKey();
        if (primary != null && !primary.isBlank()) {
            keys.add(primary.trim());
        }
        return new ArrayList<>(keys);
    }

    private String summarizeHttpError(int statusCode, String body) {
        if (statusCode == 429) {
            return "Gemini trả HTTP 429: Vượt giới hạn số lượt/phút hoặc hạn mức ngày của API key.";
        }
        if (statusCode == 401 || statusCode == 403) {
            return "Gemini từ chối HTTP " + statusCode + ": API key không có quyền hoặc đã bị thu hồi.";
        }
        if (statusCode == 400) {
            return "Gemini báo HTTP 400: Yêu cầu hoặc API key không hợp lệ.";
        }
        String snippet = body != null ? body.replaceAll("\\s+", " ").trim() : "";
        if (snippet.length() > 140) {
            snippet = snippet.substring(0, 140) + "...";
        }
        return "Gemini trả HTTP " + statusCode + (snippet.isEmpty() ? "" : (": " + snippet));
    }

    private String summarizeNetworkError(Exception ex) {
        Throwable cause = ex;
        while (cause != null) {
            if (cause instanceof SocketTimeoutException) {
                return "Kết nối Gemini Embedding bị timeout (quá "
                        + Math.max(ragProperties.getGemini().getEmbeddingTimeoutMs(), ragProperties.getGemini().getAdminEmbeddingTimeoutMs())
                        + "ms).";
            }
            cause = cause.getCause();
        }
        if (ex instanceof ResourceAccessException) {
            return "Không kết nối được tới Gemini Embedding API (lỗi mạng tạm thời).";
        }
        String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        return "Lỗi gọi Gemini Embedding: " + (msg.length() > 140 ? msg.substring(0, 140) + "..." : msg);
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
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
