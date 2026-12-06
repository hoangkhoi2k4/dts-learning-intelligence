package com.dts.dts_learning_intelligence.rag.controller;

import com.dts.dts_learning_intelligence.rag.config.RAGProperties;
import com.dts.dts_learning_intelligence.rag.dto.RAGChatRequestDto;
import com.dts.dts_learning_intelligence.rag.dto.RAGChatResponseDto;
import com.dts.dts_learning_intelligence.rag.dto.RagChatHistoryDto;
import com.dts.dts_learning_intelligence.rag.service.RAGOrchestrationService;
import com.dts.dts_learning_intelligence.rag.service.RagChatHistoryService;
import com.dts.dts_learning_intelligence.rag.service.TokenQuotaGuardService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/learning-intelligence/v1/rag")
@RequiredArgsConstructor
public class RAGChatController {

    private final RAGOrchestrationService orchestrationService;
    private final TokenQuotaGuardService quotaGuardService;
    private final RagChatHistoryService chatHistoryService;
    private final RAGProperties ragProperties;

    @PostMapping("/chat")
    public ResponseEntity<RAGChatResponseDto> chat(
            @RequestHeader("X-User-Id") UUID userId,
            @Valid @RequestBody RAGChatRequestDto request) {
        RAGChatResponseDto response = orchestrationService.processChat(userId, request);
        return ResponseEntity.ok(response);
    }

    @GetMapping("/quota")
    public ResponseEntity<Map<String, Object>> getQuota(@RequestHeader("X-User-Id") UUID userId) {
        int remaining = quotaGuardService.getRemainingQueries(userId);
        int maxDailyQueries = quotaGuardService.getEffectiveDailyMaxQueries(userId);
        return ResponseEntity.ok(Map.of(
                "userId", userId,
                "remainingDailyQueries", remaining,
                "maxDailyQueries", maxDailyQueries,
                "rateLimitPerMinute", ragProperties.getTokenLimits().getRateLimitPerMinute()
        ));
    }

    @GetMapping("/history")
    public ResponseEntity<List<RagChatHistoryDto>> getHistory(
            @RequestHeader("X-User-Id") UUID userId,
            @RequestParam(defaultValue = "50") int limit) {
        return ResponseEntity.ok(chatHistoryService.getHistory(userId, limit));
    }

    @DeleteMapping("/history/{historyId}")
    public ResponseEntity<Void> deleteHistoryItem(
            @RequestHeader("X-User-Id") UUID userId,
            @PathVariable UUID historyId) {
        return chatHistoryService.deleteHistoryItem(userId, historyId)
                ? ResponseEntity.noContent().build()
                : ResponseEntity.notFound().build();
    }

    @DeleteMapping("/history")
    public ResponseEntity<Void> clearHistory(@RequestHeader("X-User-Id") UUID userId) {
        chatHistoryService.clearHistory(userId);
        return ResponseEntity.noContent().build();
    }
}
