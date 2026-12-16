package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.dto.LegalSourceDto;
import com.dts.dts_learning_intelligence.rag.dto.RAGChatRequestDto;
import com.dts.dts_learning_intelligence.rag.dto.RagChatHistoryDto;
import com.dts.dts_learning_intelligence.rag.entity.RagChatHistory;
import com.dts.dts_learning_intelligence.rag.repository.RagChatHistoryRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * Manages persisted per-question RAG Q&A history for learners.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RagChatHistoryService {

    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 100;

    private final RagChatHistoryRepository historyRepository;

    public UUID saveHistory(
            UUID userId,
            RAGChatRequestDto request,
            String answer,
            List<LegalSourceDto> sources,
            String contextUsed,
            boolean isFallback) {
        try {
            boolean hasUploadedImage = request.getImageBase64() != null && !request.getImageBase64().isBlank();
            String persistedQuestion = hasUploadedImage
                    ? "[Đính kèm hình ảnh] " + request.getMessage()
                    : request.getMessage();
            RagChatHistory entity = RagChatHistory.builder()
                    .userId(userId)
                    .question(persistedQuestion)
                    .answer(answer)
                    .sources(sources != null ? sources : List.of())
                    .contextType(contextUsed != null && !contextUsed.isBlank() ? contextUsed : "GENERAL")
                    .contextRefId(request.getContextRefId())
                    .isFallback(isFallback)
                    .build();
            return historyRepository.save(entity).getId();
        } catch (Exception ex) {
            log.warn("Could not persist RAG chat history for user {}: {}", userId, ex.getMessage());
            return null;
        }
    }

    @Transactional(readOnly = true)
    public List<RagChatHistoryDto> getHistory(UUID userId, int limit) {
        int clamped = limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        return historyRepository.findByUserIdOrderByCreatedAtDesc(userId, PageRequest.of(0, clamped))
                .stream()
                .map(this::toDto)
                .toList();
    }

    @Transactional
    public boolean deleteHistoryItem(UUID userId, UUID historyId) {
        return historyRepository.deleteByIdAndUserId(historyId, userId) > 0;
    }

    @Transactional
    public void clearHistory(UUID userId) {
        historyRepository.deleteByUserId(userId);
    }

    private RagChatHistoryDto toDto(RagChatHistory entity) {
        return RagChatHistoryDto.builder()
                .id(entity.getId())
                .question(entity.getQuestion())
                .answer(entity.getAnswer())
                .sources(entity.getSources() != null ? entity.getSources() : List.of())
                .contextType(entity.getContextType())
                .contextRefId(entity.getContextRefId())
                .isFallback(entity.isFallback())
                .createdAt(entity.getCreatedAt())
                .build();
    }
}
