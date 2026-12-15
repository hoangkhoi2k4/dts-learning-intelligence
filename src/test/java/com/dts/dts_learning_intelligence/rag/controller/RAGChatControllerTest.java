package com.dts.dts_learning_intelligence.rag.controller;

import com.dts.dts_learning_intelligence.rag.config.RAGProperties;
import com.dts.dts_learning_intelligence.rag.dto.RAGChatRequestDto;
import com.dts.dts_learning_intelligence.rag.dto.RAGChatResponseDto;
import com.dts.dts_learning_intelligence.rag.dto.RagChatHistoryDto;
import com.dts.dts_learning_intelligence.rag.service.RAGOrchestrationService;
import com.dts.dts_learning_intelligence.rag.service.RagChatHistoryService;
import com.dts.dts_learning_intelligence.rag.service.TokenQuotaGuardService;
import com.dts.dts_learning_intelligence.rag.service.UserAiRestrictionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RAGChatControllerTest {

    @Mock
    private RAGOrchestrationService orchestrationService;

    @Mock
    private TokenQuotaGuardService quotaGuardService;

    @Mock
    private RagChatHistoryService chatHistoryService;

    @Mock
    private UserAiRestrictionService restrictionService;

    private RAGProperties ragProperties;
    private RAGChatController controller;

    @BeforeEach
    void setUp() {
        ragProperties = new RAGProperties();
        ragProperties.getTokenLimits().setDailyMaxQueries(50);
        ragProperties.getTokenLimits().setRateLimitPerMinute(8);
        controller = new RAGChatController(
                orchestrationService, quotaGuardService, chatHistoryService, restrictionService, ragProperties);
    }

    @Test
    @DisplayName("Gửi câu hỏi hợp lệ trả về kết quả 200 OK kèm trích dẫn và quota")
    void testChatSuccessful() {
        UUID userId = UUID.randomUUID();
        RAGChatRequestDto request = RAGChatRequestDto.builder()
                .message("Quy tắc vượt xe thế nào?")
                .contextType("THEORY_QUESTION")
                .contextRefId("15")
                .licenseClass("B")
                .build();

        RAGChatResponseDto mockResponse = RAGChatResponseDto.builder()
                .answer("Vượt xe phải có tín hiệu báo hiệu...")
                .sources(List.of())
                .contextUsed("THEORY_QUESTION")
                .remainingDailyQueries(29)
                .isFallback(false)
                .suggestedActions(List.of("Quay lại câu hỏi đang luyện"))
                .build();

        when(orchestrationService.processChat(eq(userId), any(RAGChatRequestDto.class)))
                .thenReturn(mockResponse);

        ResponseEntity<RAGChatResponseDto> responseEntity = controller.chat(userId, request);

        assertNotNull(responseEntity);
        assertEquals(200, responseEntity.getStatusCode().value());
        assertNotNull(responseEntity.getBody());
        assertEquals("Vượt xe phải có tín hiệu báo hiệu...", responseEntity.getBody().getAnswer());
        assertEquals(29, responseEntity.getBody().getRemainingDailyQueries());
    }

    @Test
    @DisplayName("Endpoint /quota trả về đúng giới hạn hiệu lực (gồm cả bonus) từ TokenQuotaGuardService")
    void testGetQuotaReadsFromProperties() {
        UUID userId = UUID.randomUUID();
        when(quotaGuardService.getRemainingQueries(userId)).thenReturn(25);
        when(quotaGuardService.getEffectiveDailyMaxQueries(userId)).thenReturn(50);

        ResponseEntity<Map<String, Object>> responseEntity = controller.getQuota(userId);

        assertNotNull(responseEntity);
        assertEquals(200, responseEntity.getStatusCode().value());
        assertEquals(25, responseEntity.getBody().get("remainingDailyQueries"));
        assertEquals(50, responseEntity.getBody().get("maxDailyQueries"));
        assertEquals(8, responseEntity.getBody().get("rateLimitPerMinute"));
    }

    @Test
    @DisplayName("Endpoint /history trả về danh sách lịch sử và DELETE xóa theo userId")
    void testHistoryEndpoints() {
        UUID userId = UUID.randomUUID();
        UUID historyId = UUID.randomUUID();
        RagChatHistoryDto item = RagChatHistoryDto.builder()
                .id(historyId)
                .question("Vượt đèn đỏ phạt bao nhiêu?")
                .answer("1. TRẢ LỜI TRỰC DIỆN...")
                .contextType("GENERAL")
                .build();

        when(chatHistoryService.getHistory(userId, 20)).thenReturn(List.of(item));
        when(chatHistoryService.deleteHistoryItem(userId, historyId)).thenReturn(true);

        ResponseEntity<List<RagChatHistoryDto>> listResp = controller.getHistory(userId, 20);
        assertEquals(200, listResp.getStatusCode().value());
        assertEquals(1, listResp.getBody().size());
        assertEquals(historyId, listResp.getBody().get(0).getId());

        ResponseEntity<Void> deleteResp = controller.deleteHistoryItem(userId, historyId);
        assertEquals(204, deleteResp.getStatusCode().value());

        ResponseEntity<Void> clearResp = controller.clearHistory(userId);
        assertEquals(204, clearResp.getStatusCode().value());
        verify(chatHistoryService).clearHistory(userId);
    }
}
