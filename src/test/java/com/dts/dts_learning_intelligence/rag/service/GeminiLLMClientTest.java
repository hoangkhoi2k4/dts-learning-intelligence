package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.config.RAGProperties;
import com.dts.dts_learning_intelligence.rag.dto.GeminiGenerationResult;
import com.dts.dts_learning_intelligence.rag.dto.ScoredDocumentDto;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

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
}
