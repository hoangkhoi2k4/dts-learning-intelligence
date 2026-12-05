package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.dto.LegalSourceDto;
import com.dts.dts_learning_intelligence.rag.dto.RAGChatRequestDto;
import com.dts.dts_learning_intelligence.rag.dto.RagChatHistoryDto;
import com.dts.dts_learning_intelligence.rag.entity.RagChatHistory;
import com.dts.dts_learning_intelligence.rag.repository.RagChatHistoryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class RagChatHistoryServiceTest {

    @Mock
    private RagChatHistoryRepository historyRepository;

    private RagChatHistoryService service;

    @BeforeEach
    void setUp() {
        service = new RagChatHistoryService(historyRepository);
    }

    @Test
    @DisplayName("Lưu lịch sử hỏi đáp trả về UUID và không làm lỗi chat nếu DB gặp sự cố")
    void savesHistoryAndDegradesGracefullyOnError() {
        UUID userId = UUID.randomUUID();
        UUID savedId = UUID.randomUUID();
        RAGChatRequestDto request = RAGChatRequestDto.builder()
                .message("Nồng độ cồn xe máy phạt bao nhiêu?")
                .contextType("GENERAL")
                .build();
        LegalSourceDto source = LegalSourceDto.builder()
                .citation("100/2019/NĐ-CP - Điều 6")
                .snippet("Phạt tiền...")
                .build();

        when(historyRepository.save(any(RagChatHistory.class))).thenAnswer(inv -> {
            RagChatHistory entity = inv.getArgument(0);
            entity.setId(savedId);
            return entity;
        });

        UUID returned = service.saveHistory(userId, request, "Câu trả lời", List.of(source), "GENERAL", false);

        assertEquals(savedId, returned);
        ArgumentCaptor<RagChatHistory> captor = ArgumentCaptor.forClass(RagChatHistory.class);
        verify(historyRepository).save(captor.capture());
        assertEquals("Nồng độ cồn xe máy phạt bao nhiêu?", captor.getValue().getQuestion());
        assertEquals(1, captor.getValue().getSources().size());

        when(historyRepository.save(any(RagChatHistory.class))).thenThrow(new RuntimeException("DB error"));
        assertNull(service.saveHistory(userId, request, "Câu trả lời", List.of(), "GENERAL", false));
    }

    @Test
    @DisplayName("Giới hạn limit tối đa 100 và ánh xạ đúng DTO lịch sử")
    void clampsLimitAndMapsDtos() {
        UUID userId = UUID.randomUUID();
        RagChatHistory row = RagChatHistory.builder()
                .id(UUID.randomUUID())
                .userId(userId)
                .question("Đội mũ bảo hiểm?")
                .answer("Bắt buộc đội...")
                .sources(List.of())
                .contextType("GENERAL")
                .createdAt(OffsetDateTime.now())
                .build();

        when(historyRepository.findByUserIdOrderByCreatedAtDesc(eq(userId), eq(PageRequest.of(0, 100))))
                .thenReturn(List.of(row));

        List<RagChatHistoryDto> list = service.getHistory(userId, 500);

        assertEquals(1, list.size());
        assertEquals("Đội mũ bảo hiểm?", list.get(0).getQuestion());
    }
}
