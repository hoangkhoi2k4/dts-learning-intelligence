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
    private HuggingFaceEmbeddingClient huggingFaceEmbeddingClient;
    @Mock
    private GeminiEmbeddingClient geminiEmbeddingClient;

    private QueryEmbeddingFailoverService service;

    @BeforeEach
    void setUp() {
        service = new QueryEmbeddingFailoverService(huggingFaceEmbeddingClient, geminiEmbeddingClient);
    }

    @Test
    @DisplayName("Dùng BGE_M3 làm primary và không gọi Gemini khi HuggingFace thành công")
    void usesPrimaryHuggingFaceWithoutCallingGemini() {
        when(huggingFaceEmbeddingClient.embed("nồng độ cồn"))
                .thenReturn(Optional.of("[0.1,0.2]"));

        Optional<QueryEmbeddingResult> result = service.embedQuery("nồng độ cồn");

        assertTrue(result.isPresent());
        assertEquals(EmbeddingProvider.BGE_M3, result.get().provider());
        assertEquals("[0.1,0.2]", result.get().vectorLiteral());
        verifyNoInteractions(geminiEmbeddingClient);
    }

    @Test
    @DisplayName("Tự động swap sang Gemini khi HuggingFace lỗi hoặc timeout")
    void failsOverToGeminiWhenHuggingFaceEmpty() {
        when(huggingFaceEmbeddingClient.embed("nồng độ cồn")).thenReturn(Optional.empty());
        when(geminiEmbeddingClient.embed("nồng độ cồn")).thenReturn(Optional.of("[0.3,0.4]"));

        Optional<QueryEmbeddingResult> result = service.embedQuery("nồng độ cồn");

        assertTrue(result.isPresent());
        assertEquals(EmbeddingProvider.GEMINI, result.get().provider());
        assertEquals("[0.3,0.4]", result.get().vectorLiteral());
    }

    @Test
    @DisplayName("Trả về empty để hệ thống rơi về Multi-Tier FTS khi cả 2 provider lỗi")
    void returnsEmptyWhenBothProvidersFail() {
        when(huggingFaceEmbeddingClient.embed("nồng độ cồn")).thenReturn(Optional.empty());
        when(geminiEmbeddingClient.embed("nồng độ cồn")).thenReturn(Optional.empty());

        assertTrue(service.embedQuery("nồng độ cồn").isEmpty());
    }
}
