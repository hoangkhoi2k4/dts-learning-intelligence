package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.dto.AdminKnowledgeChunkDto;
import com.dts.dts_learning_intelligence.rag.dto.BackfillEmbeddingResultDto;
import com.dts.dts_learning_intelligence.rag.dto.CreateKnowledgeChunkRequestDto;
import com.dts.dts_learning_intelligence.rag.dto.ImportKnowledgeRequestDto;
import com.dts.dts_learning_intelligence.rag.dto.ImportKnowledgeResultDto;
import com.dts.dts_learning_intelligence.rag.entity.LegalKnowledgeChunk;
import com.dts.dts_learning_intelligence.rag.repository.LegalKnowledgeChunkRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class RagAdminKnowledgeServiceTest {

    @Mock
    private LegalKnowledgeChunkRepository chunkRepository;
    @Mock
    private GeminiEmbeddingClient geminiEmbeddingClient;
    @Mock
    private JdbcTemplate jdbcTemplate;

    private RagAdminKnowledgeService service;

    @BeforeEach
    void setUp() {
        service = new RagAdminKnowledgeService(chunkRepository, geminiEmbeddingClient, jdbcTemplate);
    }

    @Test
    @DisplayName("createChunk gọi saveAndFlush trước khi JdbcTemplate cập nhật content_tsv và embedding_gemini")
    void createChunkFlushesBeforeJdbcVectorUpdate() {
        UUID id = UUID.randomUUID();
        when(chunkRepository.saveAndFlush(any(LegalKnowledgeChunk.class))).thenAnswer(inv -> {
            LegalKnowledgeChunk chunk = inv.getArgument(0);
            chunk.setId(id);
            return chunk;
        });
        when(jdbcTemplate.update(contains("content_tsv"), eq(id))).thenReturn(1);
        when(geminiEmbeddingClient.embedDocumentWithDiagnostics("Phạt tiền từ 4 triệu đến 6 triệu", "Nghị định 168"))
                .thenReturn(GeminiEmbeddingClient.EmbeddingAttemptResult.success("[0.1,0.2]"));
        when(jdbcTemplate.update(contains("embedding_gemini"), eq("[0.1,0.2]"), eq(id))).thenReturn(1);

        CreateKnowledgeChunkRequestDto req = CreateKnowledgeChunkRequestDto.builder()
                .documentTitle("Nghị định 168")
                .documentNumber("168/2024/NĐ-CP")
                .article("7")
                .content("Phạt tiền từ 4 triệu đến 6 triệu")
                .validityStatus("VALID")
                .build();

        AdminKnowledgeChunkDto result = service.createChunk(req);

        InOrder order = inOrder(chunkRepository, jdbcTemplate);
        order.verify(chunkRepository).saveAndFlush(any(LegalKnowledgeChunk.class));
        order.verify(jdbcTemplate).update(contains("content_tsv"), eq(id));
        order.verify(jdbcTemplate).update(contains("embedding_gemini"), eq("[0.1,0.2]"), eq(id));

        assertTrue(result.isHasGeminiEmbedding());
        assertNull(result.getEmbeddingError());
        assertEquals("VALID", result.getValidityStatus());
    }

    @Test
    @DisplayName("createChunk trả embeddingError rõ ràng khi Gemini Embedding thất bại")
    void createChunkPropagatesDiagnosticErrorWhenEmbeddingFails() {
        UUID id = UUID.randomUUID();
        when(chunkRepository.saveAndFlush(any(LegalKnowledgeChunk.class))).thenAnswer(inv -> {
            LegalKnowledgeChunk chunk = inv.getArgument(0);
            chunk.setId(id);
            return chunk;
        });
        when(jdbcTemplate.update(contains("content_tsv"), eq(id))).thenReturn(1);
        when(geminiEmbeddingClient.embedDocumentWithDiagnostics(anyString(), anyString()))
                .thenReturn(GeminiEmbeddingClient.EmbeddingAttemptResult.failure("Gemini trả HTTP 429", true));
        when(jdbcTemplate.queryForObject(contains("embedding_gemini IS NOT NULL"), eq(Boolean.class), eq(id)))
                .thenReturn(false);

        CreateKnowledgeChunkRequestDto req = CreateKnowledgeChunkRequestDto.builder()
                .documentTitle("Nghị định 168")
                .documentNumber("168/2024/NĐ-CP")
                .content("Nội dung test vượt quá mười ký tự")
                .build();

        AdminKnowledgeChunkDto result = service.createChunk(req);

        assertFalse(result.isHasGeminiEmbedding());
        assertEquals("Gemini trả HTTP 429", result.getEmbeddingError());
    }

    @Test
    @DisplayName("reembedChunk tạo lại vector 1024d cho chunk thiếu vector")
    void reembedChunkUpdatesExistingChunkVector() {
        UUID id = UUID.randomUUID();
        LegalKnowledgeChunk existing = LegalKnowledgeChunk.builder()
                .id(id)
                .documentTitle("Luật TTATGTĐB 2024")
                .documentNumber("36/2024/QH15")
                .content("Người lái xe không được buông cả hai tay.")
                .validityStatus("EXPIRED")
                .build();
        when(chunkRepository.findById(id)).thenReturn(Optional.of(existing));
        when(jdbcTemplate.update(contains("content_tsv"), eq(id))).thenReturn(1);
        when(geminiEmbeddingClient.embedDocumentWithDiagnostics(existing.getContent(), existing.getDocumentTitle()))
                .thenReturn(GeminiEmbeddingClient.EmbeddingAttemptResult.success("[0.5,0.6]"));
        when(jdbcTemplate.update(contains("embedding_gemini"), eq("[0.5,0.6]"), eq(id))).thenReturn(1);

        AdminKnowledgeChunkDto result = service.reembedChunk(id);

        assertTrue(result.isHasGeminiEmbedding());
        assertNull(result.getEmbeddingError());
    }

    @Test
    @DisplayName("backfillMissingEmbeddings cập nhật các dòng thiếu vector và dừng sớm khi gặp lỗi quota")
    void backfillMissingEmbeddingsProcessesAndStopsOnQuotaError() {
        UUID id1 = UUID.randomUUID();
        UUID id2 = UUID.randomUUID();
        when(jdbcTemplate.queryForList(contains("WHERE embedding_gemini IS NULL"), any(Object[].class)))
                .thenReturn(List.of(
                        Map.of("id", id1, "document_title", "Văn bản A", "content", "Nội dung 1"),
                        Map.of("id", id2, "document_title", "Văn bản A", "content", "Nội dung 2")
                ));
        when(jdbcTemplate.update(contains("content_tsv"), any(UUID.class))).thenReturn(1);
        when(geminiEmbeddingClient.embedDocumentWithDiagnostics("Nội dung 1", "Văn bản A"))
                .thenReturn(GeminiEmbeddingClient.EmbeddingAttemptResult.success("[0.1,0.2]"));
        when(jdbcTemplate.update(contains("embedding_gemini"), eq("[0.1,0.2]"), eq(id1))).thenReturn(1);
        when(geminiEmbeddingClient.embedDocumentWithDiagnostics("Nội dung 2", "Văn bản A"))
                .thenReturn(GeminiEmbeddingClient.EmbeddingAttemptResult.failure("HTTP 429", true));
        when(jdbcTemplate.queryForObject(startsWith("SELECT COUNT(*) FROM legal_knowledge_chunk"), eq(Long.class), any(Object[].class)))
                .thenReturn(1L);

        BackfillEmbeddingResultDto result = service.backfillMissingEmbeddings(null, true, 25);

        assertEquals(2, result.getProcessed());
        assertEquals(1, result.getSucceeded());
        assertEquals(1, result.getFailed());
        assertEquals(1L, result.getRemainingMissing());
        assertEquals("HTTP 429", result.getLastError());
    }

    @Test
    @DisplayName("deleteChunk xóa được cả chunk VALID lẫn EXPIRED và báo lỗi nếu không tồn tại")
    void deleteChunkDeletesAnyExistingStatus() {
        UUID validId = UUID.randomUUID();
        LegalKnowledgeChunk validChunk = LegalKnowledgeChunk.builder()
                .id(validId)
                .documentTitle("Luật")
                .content("Nội dung")
                .validityStatus("VALID")
                .build();
        when(chunkRepository.findById(validId)).thenReturn(Optional.of(validChunk));
        service.deleteChunk(validId);
        verify(chunkRepository).delete(validChunk);

        UUID expiredId = UUID.randomUUID();
        LegalKnowledgeChunk expiredChunk = LegalKnowledgeChunk.builder()
                .id(expiredId)
                .documentTitle("Luật")
                .content("testrag123456")
                .validityStatus("EXPIRED")
                .build();
        when(chunkRepository.findById(expiredId)).thenReturn(Optional.of(expiredChunk));
        service.deleteChunk(expiredId);
        verify(chunkRepository).delete(expiredChunk);

        UUID missingId = UUID.randomUUID();
        when(chunkRepository.findById(missingId)).thenReturn(Optional.empty());
        assertThrows(IllegalArgumentException.class, () -> service.deleteChunk(missingId));
    }

    @Test
    @DisplayName("importChunks bỏ qua đoạn trùng và gọi batchEmbedContents cho đoạn mới")
    void importChunksSkipsDuplicatesAndEmbedsNewBatch() {
        UUID id1 = UUID.randomUUID();
        when(jdbcTemplate.queryForObject(contains("COALESCE(article, '')"), eq(Long.class), any(), any(), any()))
                .thenReturn(0L, 1L);
        when(chunkRepository.saveAndFlush(any(LegalKnowledgeChunk.class))).thenAnswer(inv -> {
            LegalKnowledgeChunk c = inv.getArgument(0);
            c.setId(id1);
            return c;
        });
        when(jdbcTemplate.update(contains("content_tsv"), eq(id1))).thenReturn(1);
        when(geminiEmbeddingClient.embedDocumentsBatchWithDiagnostics(anyList()))
                .thenReturn(new GeminiEmbeddingClient.BatchEmbeddingResult(
                        List.of(Optional.of("[0.1,0.2]")), null, false
                ));
        when(jdbcTemplate.update(contains("embedding_gemini"), eq("[0.1,0.2]"), eq(id1))).thenReturn(1);

        ImportKnowledgeRequestDto req = ImportKnowledgeRequestDto.builder()
                .skipDuplicates(true)
                .items(List.of(
                        CreateKnowledgeChunkRequestDto.builder()
                                .documentNumber("QCVN 41:2024/BGTVT (Biển báo)")
                                .documentTitle("Danh mục biển báo")
                                .article("P.101")
                                .content("Biển báo P.101 Đường cấm hai chiều")
                                .build(),
                        CreateKnowledgeChunkRequestDto.builder()
                                .documentNumber("QCVN 41:2024/BGTVT (Biển báo)")
                                .documentTitle("Danh mục biển báo")
                                .article("P.102")
                                .content("Biển báo P.102 Cấm đi ngược chiều")
                                .build()
                ))
                .build();

        ImportKnowledgeResultDto result = service.importChunks(req);

        assertEquals(2, result.getTotalSubmitted());
        assertEquals(1, result.getInserted());
        assertEquals(1, result.getSkippedDuplicates());
        assertEquals(1, result.getEmbedded());
        assertEquals(0, result.getFailedEmbeddings());
    }
}
