package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.dto.ChatTurnDto;
import com.dts.dts_learning_intelligence.rag.dto.GeminiGenerationResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class QueryRewriteServiceTest {

    @Mock
    private GeminiLLMClient geminiLLMClient;

    @InjectMocks
    private QueryRewriteService queryRewriteService;

    @Test
    @DisplayName("Không gọi Key 3 rewrite khi conversationHistory rỗng")
    void returnsOriginalWhenHistoryEmpty() {
        String result = queryRewriteService.rewriteIfNeeded("Nồng độ cồn phạt bao nhiêu?", List.of());

        assertEquals("Nồng độ cồn phạt bao nhiêu?", result);
        verifyNoInteractions(geminiLLMClient);
    }

    @Test
    @DisplayName("Viết lại câu hỏi nối tiếp thành câu độc lập khi có conversationHistory")
    void rewritesFollowUpQuestionWhenHistoryPresent() {
        List<ChatTurnDto> history = List.of(
                ChatTurnDto.builder().role("user").content("Vượt đèn đỏ ô tô phạt bao nhiêu?").build(),
                ChatTurnDto.builder().role("assistant").content("Phạt tiền từ 18 đến 20 triệu đồng...").build()
        );
        when(geminiLLMClient.rewriteQuery(anyString(), anyString())).thenReturn(
                GeminiGenerationResult.builder()
                        .answerText("Xe máy vượt đèn đỏ bị phạt bao nhiêu tiền?")
                        .totalTokens(120)
                        .build()
        );

        String result = queryRewriteService.rewriteIfNeeded("Còn xe máy thì sao?", history);

        assertEquals("Xe máy vượt đèn đỏ bị phạt bao nhiêu tiền?", result);
        verify(geminiLLMClient).rewriteQuery(anyString(), anyString());

        var withUsage = queryRewriteService.rewriteWithUsage("Còn xe máy thì sao?", history);
        assertEquals(120, withUsage.totalTokens());
        assertEquals(true, withUsage.rewritten());
    }

    @Test
    @DisplayName("Fail-safe về câu hỏi gốc khi Key 3 bị lỗi hoặc timeout")
    void fallsBackToOriginalWhenRewriteThrows() {
        List<ChatTurnDto> history = List.of(
                ChatTurnDto.builder().role("user").content("Vượt đèn đỏ ô tô phạt bao nhiêu?").build()
        );
        when(geminiLLMClient.rewriteQuery(anyString(), anyString()))
                .thenThrow(new RuntimeException("429 Too Many Requests"));

        String result = queryRewriteService.rewriteIfNeeded("Còn xe máy thì sao?", history);

        assertEquals("Còn xe máy thì sao?", result);
    }
}
