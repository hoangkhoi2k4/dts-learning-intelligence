package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.dto.EmbeddingProvider;
import com.dts.dts_learning_intelligence.rag.dto.QueryEmbeddingResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class QueryEmbeddingFailoverServiceTest {

    @Mock
    private GeminiEmbeddingClient geminiEmbeddingClient;

    private QueryEmbeddingFailoverService service;

    @BeforeEach
    void setUp() {
        service = new QueryEmbeddingFailoverService(geminiEmbeddingClient);
    }

    @Test
    @DisplayName("Trả về vector và EmbeddingProvider.GEMINI khi Gemini Embedding thành công")
    void returnsGeminiEmbeddingWhenAvailable() {
        when(geminiEmbeddingClient.embed("nồng độ cồn")).thenReturn(Optional.of("[0.3,0.4]"));

        Optional<QueryEmbeddingResult> result = service.embedQuery("nồng độ cồn");

        assertTrue(result.isPresent());
        assertEquals(EmbeddingProvider.GEMINI, result.get().provider());
        assertEquals("[0.3,0.4]", result.get().vectorLiteral());
    }

    @Test
    @DisplayName("Trả về empty để hệ thống rơi về Multi-Tier FTS khi Gemini Embedding lỗi hoặc thiếu key")
    void returnsEmptyWhenGeminiUnavailable() {
        when(geminiEmbeddingClient.embed("nồng độ cồn")).thenReturn(Optional.empty());

        assertTrue(service.embedQuery("nồng độ cồn").isEmpty());
    }
}
