package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.config.RAGProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.Optional;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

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

    @Test
    @DisplayName("embedDocumentWithDiagnostics gửi RETRIEVAL_DOCUMENT và fallback key khi gặp HTTP 429")
    void embedDocumentUsesRetrievalDocumentAndFallsBackOn429() {
        properties.getGemini().setEmbeddingDimensions(3);
        properties.getGemini().setEmbeddingApiKey("embed-key");
        properties.getGemini().setApiKey("answer-key");

        RestClient.Builder builder = RestClient.builder().baseUrl("https://generativelanguage.googleapis.com/v1beta");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        GeminiEmbeddingClient mockClient = new GeminiEmbeddingClient(properties, new ObjectMapper(), builder.build());

        server.expect(requestTo(containsString("/models/gemini-embedding-001:embedContent")))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-goog-api-key", "embed-key"))
                .andExpect(jsonPath("$.taskType").value("RETRIEVAL_DOCUMENT"))
                .andExpect(jsonPath("$.title").value("Nghị định 168"))
                .andExpect(jsonPath("$.outputDimensionality").value(3))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).body("{\"error\":\"rate limited\"}"));

        server.expect(requestTo(containsString("/models/gemini-embedding-001:embedContent")))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-goog-api-key", "answer-key"))
                .andRespond(withSuccess("{\"embedding\":{\"values\":[0.1,0.2,0.3]}}", MediaType.APPLICATION_JSON));

        GeminiEmbeddingClient.EmbeddingAttemptResult result =
                mockClient.embedDocumentWithDiagnostics("Nội dung xử phạt đi ngược chiều", "Nghị định 168");

        server.verify();
        assertTrue(result.isSuccess());
        assertEquals(Optional.of("[0.1,0.2,0.3]"), result.vectorLiteral());
        assertNull(result.errorMessage());
    }

    @Test
    @DisplayName("embedDocumentWithDiagnostics trả thông báo lỗi rõ ràng khi thiếu key")
    void embedDocumentReportsMissingKeys() {
        properties.getGemini().setEmbeddingApiKey("");
        properties.getGemini().setApiKey("");

        GeminiEmbeddingClient.EmbeddingAttemptResult result =
                client.embedDocumentWithDiagnostics("Điều khoản kiểm tra", "Nghị định 168");

        assertFalse(result.isSuccess());
        assertTrue(result.quotaOrAuthError());
        assertNotNull(result.errorMessage());
        assertTrue(result.errorMessage().contains("GEMINI_EMBEDDING_API_KEY"));
    }

    @Test
    @DisplayName("embedDocumentsBatchWithDiagnostics gọi batchEmbedContents và parse đúng danh sách vector")
    void embedDocumentsBatchParsesAllVectors() {
        properties.getGemini().setEmbeddingDimensions(3);
        properties.getGemini().setEmbeddingApiKey("embed-key");

        RestClient.Builder builder = RestClient.builder().baseUrl("https://generativelanguage.googleapis.com/v1beta");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        GeminiEmbeddingClient mockClient = new GeminiEmbeddingClient(properties, new ObjectMapper(), builder.build());

        server.expect(requestTo(containsString("/models/gemini-embedding-001:batchEmbedContents")))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-goog-api-key", "embed-key"))
                .andExpect(jsonPath("$.requests.length()").value(2))
                .andExpect(jsonPath("$.requests[0].taskType").value("RETRIEVAL_DOCUMENT"))
                .andRespond(withSuccess(
                        "{\"embeddings\":[{\"values\":[0.1,0.2,0.3]},{\"values\":[0.4,0.5,0.6]}]}",
                        MediaType.APPLICATION_JSON
                ));

        GeminiEmbeddingClient.BatchEmbeddingResult result = mockClient.embedDocumentsBatchWithDiagnostics(
                java.util.List.of(
                        new GeminiEmbeddingClient.BatchDocumentInput("Biển P.101", "Danh mục biển báo"),
                        new GeminiEmbeddingClient.BatchDocumentInput("Biển P.102", "Danh mục biển báo")
                )
        );

        server.verify();
        assertNull(result.errorMessage());
        assertEquals(2, result.vectors().size());
        assertEquals(Optional.of("[0.1,0.2,0.3]"), result.vectors().get(0));
        assertEquals(Optional.of("[0.4,0.5,0.6]"), result.vectors().get(1));
    }
}
