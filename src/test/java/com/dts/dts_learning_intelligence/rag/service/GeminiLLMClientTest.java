package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.config.RAGProperties;
import com.dts.dts_learning_intelligence.rag.dto.GeminiGenerationResult;
import com.dts.dts_learning_intelligence.rag.dto.ScoredDocumentDto;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class GeminiLLMClientTest {

    private RAGProperties properties;
    private GeminiLLMClient client;

    @BeforeEach
    void setUp() {
        properties = new RAGProperties();
        client = new GeminiLLMClient(properties, new ObjectMapper());
    }

    @Test
    @DisplayName("Parse thành công JSON phản hồi hợp lệ từ Gemini")
    void parseValidGeminiResponse() {
        String json = """
                {
                  "candidates": [
                    {
                      "content": {
                        "parts": [
                          {"text": "Theo Điều 5, mức phạt từ 400.000 đến 600.000 đồng."}
                        ]
                      }
                    }
                  ],
                  "usageMetadata": {
                    "promptTokenCount": 120,
                    "candidatesTokenCount": 35,
                    "totalTokenCount": 155
                  }
                }
                """;

        GeminiGenerationResult result = client.parseGeminiResponse(json);

        assertFalse(result.isFallback());
        assertEquals("Theo Điều 5, mức phạt từ 400.000 đến 600.000 đồng.", result.getAnswerText());
        assertEquals(120, result.getPromptTokens());
        assertEquals(35, result.getCompletionTokens());
        assertEquals(155, result.getTotalTokens());
    }

    @Test
    @DisplayName("Ném ngoại lệ rõ ràng thay vì NullPointerException khi candidates rỗng")
    void throwsClearExceptionWhenCandidatesEmpty() {
        String json = """
                {
                  "candidates": []
                }
                """;

        RuntimeException ex = assertThrows(RuntimeException.class, () -> client.parseGeminiResponse(json));
        assertInstanceOf(IllegalStateException.class, ex.getCause());
    }

    @Test
    @DisplayName("Trả về fallback hợp lệ khi chưa cấu hình API Key")
    void returnsFallbackWhenApiKeyBlank() {
        properties.getGemini().setApiKey("");
        ScoredDocumentDto doc = ScoredDocumentDto.builder()
                .id(UUID.randomUUID())
                .documentNumber("100/2019/NĐ-CP")
                .article("5")
                .content("Nội dung xử phạt mẫu")
                .build();

        GeminiGenerationResult result = client.generateAnswer("Phạt bao nhiêu?", List.of(doc), "");

        assertTrue(result.isFallback());
        assertEquals(0, result.getTotalTokens());
        assertTrue(result.getAnswerText().contains("100/2019/NĐ-CP"));
    }

    @Test
    @DisplayName("Bỏ qua phần thought=true và ghép đầy đủ các part trả lời thật")
    void skipsThoughtPartsAndConcatenatesTextParts() {
        String json = """
                {
                  "candidates": [
                    {
                      "finishReason": "STOP",
                      "content": {
                        "parts": [
                          {"thought": true, "text": "Suy nghĩ nội bộ..."},
                          {"text": "1. TRẢ LỜI TRỰC DIỆN: "},
                          {"text": "Phạt tiền từ 6 đến 40 triệu đồng."}
                        ]
                      }
                    }
                  ],
                  "usageMetadata": {
                    "promptTokenCount": 100,
                    "candidatesTokenCount": 25,
                    "thoughtsTokenCount": 40,
                    "totalTokenCount": 165
                  }
                }
                """;

        GeminiGenerationResult result = client.parseGeminiResponse(json);

        assertFalse(result.isFallback());
        assertEquals("1. TRẢ LỜI TRỰC DIỆN: Phạt tiền từ 6 đến 40 triệu đồng.", result.getAnswerText());
        assertEquals(165, result.getTotalTokens());
    }

    @Test
    @DisplayName("Kích hoạt exception để fallback khi finishReason=RECITATION cắt cụt câu trả lời")
    void rejectsSeverelyTruncatedRecitationResponse() {
        String json = """
                {
                  "candidates": [
                    {
                      "finishReason": "RECITATION",
                      "content": {
                        "parts": [
                          {"text": "Khi điều khiển xe ô tô trên đường"}
                        ]
                      }
                    }
                  ]
                }
                """;

        RuntimeException ex = assertThrows(RuntimeException.class, () -> client.parseGeminiResponse(json));
        assertInstanceOf(IllegalStateException.class, ex.getCause());
    }

    @Test
    @DisplayName("Tự động chuyển sang fallbackModel khi model chính trả 503/429")
    void switchesToFallbackModelWhenPrimaryReturns503() {
        properties.getGemini().setApiKey("test-key");
        properties.getGemini().setModel("gemini-flash-lite-latest");
        properties.getGemini().setFallbackModel("gemini-2.5-flash");

        String successJson = """
                {
                  "candidates": [
                    {
                      "finishReason": "STOP",
                      "content": {"parts": [{"text": "1. TRẢ LỜI TRỰC DIỆN: Phạt từ 6 đến 40 triệu đồng."}]}
                    }
                  ],
                  "usageMetadata": {"promptTokenCount": 50, "candidatesTokenCount": 20, "totalTokenCount": 70}
                }
                """;

        AtomicInteger calls = new AtomicInteger(0);
        RestClient stubClient = RestClient.builder()
                .requestFactory((uri, method) -> {
                    MockClientHttpRequest req = new MockClientHttpRequest(method, uri);
                    int idx = calls.incrementAndGet();
                    ClientHttpResponse resp = idx == 1
                            ? new MockClientHttpResponse("{\"error\":{\"code\":503,\"message\":\"overloaded\"}}".getBytes(StandardCharsets.UTF_8), HttpStatus.SERVICE_UNAVAILABLE)
                            : new MockClientHttpResponse(successJson.getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
                    resp.getHeaders().add(HttpHeaders.CONTENT_TYPE, "application/json");
                    return new ClientHttpRequest() {
                        @Override public ClientHttpResponse execute() { return resp; }
                        @Override public java.io.OutputStream getBody() throws java.io.IOException { return req.getBody(); }
                        @Override public HttpHeaders getHeaders() { return req.getHeaders(); }
                        @Override public org.springframework.http.HttpMethod getMethod() { return req.getMethod(); }
                        @Override public java.net.URI getURI() { return req.getURI(); }
                        @Override public Map<String, Object> getAttributes() { return req.getAttributes(); }
                    };
                })
                .build();

        GeminiLLMClient llmClient = new GeminiLLMClient(properties, new ObjectMapper(), stubClient);
        ScoredDocumentDto doc = ScoredDocumentDto.builder()
                .id(UUID.randomUUID())
                .documentNumber("100/2019/NĐ-CP")
                .article("5")
                .content("Nội dung nồng độ cồn")
                .build();

        GeminiGenerationResult result = llmClient.generateAnswer("Nồng độ cồn phạt bao nhiêu?", List.of(doc), "");

        assertEquals(2, calls.get());
        assertFalse(result.isFallback());
        assertEquals("1. TRẢ LỜI TRỰC DIỆN: Phạt từ 6 đến 40 triệu đồng.", result.getAnswerText());
    }

    @Test
    @DisplayName("Rơi về deterministic fallback khi cả model chính và fallbackModel đều lỗi")
    void fallsBackToDeterministicContextWhenBothModelsFail() {
        properties.getGemini().setApiKey("test-key");
        properties.getGemini().setModel("gemini-flash-lite-latest");
        properties.getGemini().setFallbackModel("gemini-2.5-flash");

        RestClient failingClient = RestClient.builder()
                .requestFactory((uri, method) -> {
                    throw new org.springframework.web.client.ResourceAccessException("Timeout");
                })
                .build();

        GeminiLLMClient llmClient = new GeminiLLMClient(properties, new ObjectMapper(), failingClient);
        ScoredDocumentDto doc = ScoredDocumentDto.builder()
                .id(UUID.randomUUID())
                .documentNumber("100/2019/NĐ-CP")
                .article("5")
                .content("Nội dung nồng độ cồn")
                .build();

        GeminiGenerationResult result = llmClient.generateAnswer("Nồng độ cồn phạt bao nhiêu?", List.of(doc), "");

        assertTrue(result.isFallback());
        assertTrue(result.getAnswerText().contains("100/2019/NĐ-CP"));
    }

    @Test
    @DisplayName("Áp dụng thinkingBudget cho 2.5 và thinkingLevel cho 3.5+ / -latest")
    @SuppressWarnings("unchecked")
    void appliesThinkingBudgetFor25AndThinkingLevelFor35Models() {
        Map<String, Object> bodyAnswer25 = client.buildRequestBody("gemini-2.5-flash", "sys", "user", 4096);
        Map<String, Object> configAnswer25 = (Map<String, Object>) bodyAnswer25.get("generationConfig");
        assertEquals(4096, configAnswer25.get("maxOutputTokens"));
        assertEquals(Map.of("thinkingBudget", 1024), configAnswer25.get("thinkingConfig"));

        Map<String, Object> bodyAnswer35 = client.buildRequestBody("gemini-3.5-flash-lite", "sys", "user", 4096);
        Map<String, Object> configAnswer35 = (Map<String, Object>) bodyAnswer35.get("generationConfig");
        assertEquals(Map.of("thinkingLevel", "low"), configAnswer35.get("thinkingConfig"));

        Map<String, Object> bodyRewrite35 = client.buildRequestBody("gemini-3.5-flash-lite", "sys", "user", 256, 0);
        Map<String, Object> configRewrite35 = (Map<String, Object>) bodyRewrite35.get("generationConfig");
        assertEquals(Map.of("thinkingLevel", "minimal"), configRewrite35.get("thinkingConfig"));

        Map<String, Object> bodyLatest = client.buildRequestBody("gemini-flash-latest", "sys", "user", 4096, 2048);
        Map<String, Object> configLatest = (Map<String, Object>) bodyLatest.get("generationConfig");
        assertEquals(Map.of("thinkingLevel", "medium"), configLatest.get("thinkingConfig"));

        Map<String, Object> body20 = client.buildRequestBody("gemini-2.0-flash", "sys", "user", 4096);
        Map<String, Object> config20 = (Map<String, Object>) body20.get("generationConfig");
        assertFalse(config20.containsKey("thinkingConfig"));
    }

    @Test
    @DisplayName("Ưu tiên dùng GEMINI_REWRITE_API_KEY riêng, fallback về GEMINI_API_KEY khi trống")
    void resolveRewriteApiKeyPrefersDedicatedKey() {
        properties.getGemini().setApiKey("answer-key-123456");
        properties.getGemini().setRewriteApiKey("");
        assertEquals("answer-key-123456", client.resolveRewriteApiKey());

        properties.getGemini().setRewriteApiKey("rewrite-key-abcdef");
        assertEquals("rewrite-key-abcdef", client.resolveRewriteApiKey());
    }

    @Test
    @DisplayName("Tự động chuyển sang Groq khi toàn bộ các model Gemini đều trả lỗi 503/404")
    void failsOverToGroqWhenAllGeminiModelsFail() {
        properties.getGemini().setApiKey("gemini-test-key");
        properties.getGemini().setModel("gemini-2.5-flash-lite");
        properties.getGemini().setFallbackModel("gemini-3.5-flash-lite");
        properties.getGemini().setSecondaryFallbackModel("gemini-flash-latest");
        properties.getGroq().setApiKey("gsk-test-key");
        properties.getGroq().setModel("openai/gpt-oss-120b");
        properties.getGroq().setFallbackModel("qwen/qwen3.8-27b");

        AtomicInteger geminiCalls = new AtomicInteger(0);
        RestClient failingGemini = RestClient.builder()
                .requestFactory((uri, method) -> {
                    geminiCalls.incrementAndGet();
                    MockClientHttpRequest req = new MockClientHttpRequest(method, uri);
                    ClientHttpResponse resp = new MockClientHttpResponse(
                            "{\"error\":{\"code\":503,\"message\":\"high demand\"}}".getBytes(StandardCharsets.UTF_8),
                            HttpStatus.SERVICE_UNAVAILABLE
                    );
                    resp.getHeaders().add(HttpHeaders.CONTENT_TYPE, "application/json");
                    return new ClientHttpRequest() {
                        @Override public ClientHttpResponse execute() { return resp; }
                        @Override public java.io.OutputStream getBody() throws java.io.IOException { return req.getBody(); }
                        @Override public HttpHeaders getHeaders() { return req.getHeaders(); }
                        @Override public org.springframework.http.HttpMethod getMethod() { return req.getMethod(); }
                        @Override public java.net.URI getURI() { return req.getURI(); }
                        @Override public Map<String, Object> getAttributes() { return req.getAttributes(); }
                    };
                })
                .build();

        String groqSuccessJson = """
                {
                  "choices": [
                    {
                      "finish_reason": "stop",
                      "message": {
                        "role": "assistant",
                        "content": "<think>Suy nghĩ nội bộ</think>1. TRẢ LỜI TRỰC DIỆN: Xe máy phạt 4-6 triệu đồng."
                      }
                    }
                  ],
                  "usage": {"prompt_tokens": 110, "completion_tokens": 25, "total_tokens": 135}
                }
                """;
        AtomicInteger groqCalls = new AtomicInteger(0);
        RestClient okGroq = RestClient.builder()
                .requestFactory((uri, method) -> {
                    groqCalls.incrementAndGet();
                    MockClientHttpRequest req = new MockClientHttpRequest(method, uri);
                    ClientHttpResponse resp = new MockClientHttpResponse(groqSuccessJson.getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
                    resp.getHeaders().add(HttpHeaders.CONTENT_TYPE, "application/json");
                    return new ClientHttpRequest() {
                        @Override public ClientHttpResponse execute() { return resp; }
                        @Override public java.io.OutputStream getBody() throws java.io.IOException { return req.getBody(); }
                        @Override public HttpHeaders getHeaders() { return req.getHeaders(); }
                        @Override public org.springframework.http.HttpMethod getMethod() { return req.getMethod(); }
                        @Override public java.net.URI getURI() { return req.getURI(); }
                        @Override public Map<String, Object> getAttributes() { return req.getAttributes(); }
                    };
                })
                .build();

        GeminiLLMClient llmClient = new GeminiLLMClient(properties, new ObjectMapper(), failingGemini, okGroq);
        ScoredDocumentDto doc = ScoredDocumentDto.builder()
                .id(UUID.randomUUID())
                .documentNumber("168/2024/NĐ-CP")
                .article("7")
                .content("Đi ngược chiều xe mô tô...")
                .build();

        GeminiGenerationResult result = llmClient.generateAnswer("Đi ngược chiều phạt bao nhiêu?", List.of(doc), "");

        assertEquals(3, geminiCalls.get());
        assertEquals(1, groqCalls.get());
        assertFalse(result.isFallback());
        assertEquals("GROQ", result.getProvider());
        assertEquals("openai/gpt-oss-120b", result.getModelUsed());
        assertEquals("1. TRẢ LỜI TRỰC DIỆN: Xe máy phạt 4-6 triệu đồng.", result.getAnswerText());
        assertEquals(135, result.getTotalTokens());
    }

    @Test
    @DisplayName("Đọc được phản hồi Gemini khi server trả Content-Type application/octet-stream và gắn provider GEMINI")
    void parsesGeminiResponseWhenContentTypeIsOctetStream() {
        properties.getGemini().setApiKey("gemini-test-key");
        properties.getGemini().setModel("gemini-3.5-flash-lite");

        String successJson = """
                {
                  "candidates": [
                    {
                      "finishReason": "STOP",
                      "content": {"parts": [{"text": "1. TRẢ LỜI TRỰC DIỆN:\\n- - Phạt tiền 18-20 triệu đồng."}]}
                    }
                  ],
                  "usageMetadata": {"promptTokenCount": 80, "candidatesTokenCount": 30, "thoughtsTokenCount": 15, "totalTokenCount": 125}
                }
                """;

        RestClient octetClient = RestClient.builder()
                .requestFactory((uri, method) -> {
                    MockClientHttpRequest req = new MockClientHttpRequest(method, uri);
                    ClientHttpResponse resp = new MockClientHttpResponse(successJson.getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
                    resp.getHeaders().add(HttpHeaders.CONTENT_TYPE, "application/octet-stream");
                    return new ClientHttpRequest() {
                        @Override public ClientHttpResponse execute() { return resp; }
                        @Override public java.io.OutputStream getBody() throws java.io.IOException { return req.getBody(); }
                        @Override public HttpHeaders getHeaders() { return req.getHeaders(); }
                        @Override public org.springframework.http.HttpMethod getMethod() { return req.getMethod(); }
                        @Override public java.net.URI getURI() { return req.getURI(); }
                        @Override public Map<String, Object> getAttributes() { return req.getAttributes(); }
                    };
                })
                .build();

        GeminiLLMClient llmClient = new GeminiLLMClient(properties, new ObjectMapper(), octetClient);
        ScoredDocumentDto doc = ScoredDocumentDto.builder()
                .id(UUID.randomUUID())
                .documentNumber("168/2024/NĐ-CP")
                .article("6")
                .content("Đi ngược chiều...")
                .build();

        GeminiGenerationResult result = llmClient.generateAnswer("Đi ngược chiều phạt bao nhiêu?", List.of(doc), "");

        assertFalse(result.isFallback());
        assertEquals("GEMINI", result.getProvider());
        assertEquals("gemini-3.5-flash-lite", result.getModelUsed());
        assertTrue(result.getAnswerText().contains("- Phạt tiền 18-20 triệu đồng."));
        assertFalse(result.getAnswerText().contains("- - "));
    }

    @Test
    @DisplayName("buildRequestBody gắn inlineData base64 khi có hình ảnh đính kèm")
    void buildRequestBodyIncludesInlineDataWhenImageProvided() {
        byte[] sampleBytes = new byte[]{1, 2, 3, 4};
        Map<String, Object> body = client.buildRequestBody(
                "gemini-3.5-flash-lite",
                "system",
                "Biển này là gì?",
                1024,
                0,
                sampleBytes,
                "image/png"
        );

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> contents = (List<Map<String, Object>>) body.get("contents");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> parts = (List<Map<String, Object>>) contents.get(0).get("parts");
        assertEquals(2, parts.size());
        assertTrue(parts.get(0).containsKey("inlineData"));
        @SuppressWarnings("unchecked")
        Map<String, Object> inlineData = (Map<String, Object>) parts.get(0).get("inlineData");
        assertEquals("image/png", inlineData.get("mimeType"));
        assertEquals(java.util.Base64.getEncoder().encodeToString(sampleBytes), inlineData.get("data"));
        assertEquals("Biển này là gì?", parts.get(1).get("text"));
    }
}
