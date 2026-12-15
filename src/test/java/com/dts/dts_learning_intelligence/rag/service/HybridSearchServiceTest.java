package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.dto.EmbeddingProvider;
import com.dts.dts_learning_intelligence.rag.dto.ScoredDocumentDto;
import com.dts.dts_learning_intelligence.rag.entity.LegalKnowledgeChunk;
import com.dts.dts_learning_intelligence.rag.repository.LegalKnowledgeChunkRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class HybridSearchServiceTest {

    @Mock
    private LegalKnowledgeChunkRepository repository;

    private HybridSearchService hybridSearchService;

    @BeforeEach
    void setUp() {
        hybridSearchService = new HybridSearchService(repository);
    }

    @Test
    @DisplayName("RRF xếp hạng cao nhất cho tài liệu xuất hiện ở cả Vector Search và Keyword Search")
    void testHybridSearchCombinesScoresCorrectly() {
        UUID doc1Id = UUID.randomUUID();
        UUID doc2Id = UUID.randomUUID();
        UUID doc3Id = UUID.randomUUID();

        LegalKnowledgeChunk doc1 = LegalKnowledgeChunk.builder()
                .id(doc1Id)
                .documentTitle("Luật GTĐB")
                .documentNumber("36/2024/QH15")
                .article("5")
                .content("Quy tắc vượt xe an toàn")
                .build();

        LegalKnowledgeChunk doc2 = LegalKnowledgeChunk.builder()
                .id(doc2Id)
                .documentTitle("Nghị định xử phạt")
                .documentNumber("100/2019/NĐ-CP")
                .article("6")
                .content("Xử phạt vi phạm vượt đèn đỏ")
                .build();

        LegalKnowledgeChunk doc3 = LegalKnowledgeChunk.builder()
                .id(doc3Id)
                .documentTitle("Luật GTĐB")
                .documentNumber("36/2024/QH15")
                .article("8")
                .content("Các hành vi bị nghiêm cấm")
                .build();

        // Vector Search trả về: doc1 (rank 1), doc2 (rank 2)
        LegalKnowledgeChunkRepository.VectorSearchHit hit1 = mockHit(doc1, 0.89);
        LegalKnowledgeChunkRepository.VectorSearchHit hit2 = mockHit(doc2, 0.76);
        when(repository.searchSimilarGeminiVectorsWithScore(anyString(), anyInt()))
                .thenReturn(List.of(hit1, hit2));

        // Keyword Search trả về: doc1 (rank 1), doc3 (rank 2)
        when(repository.searchMultiTierKeywordMatches(anyString(), anyString(), anyInt()))
                .thenReturn(List.of(doc1, doc3));

        List<ScoredDocumentDto> results = hybridSearchService.search("vượt xe an toàn", "[0.1, 0.2]", 3);

        assertNotNull(results);
        assertEquals(3, results.size());

        // Doc1 xuất hiện ở cả 2 luồng nên RRF Score phải cao nhất và đứng đầu
        assertEquals(doc1Id, results.get(0).getId());
        assertEquals(1, results.get(0).getVectorRank());
        assertEquals(0.89, results.get(0).getVectorSimilarity());
        assertEquals(1, results.get(0).getKeywordRank());
        assertTrue(results.get(0).getRrfScore() > results.get(1).getRrfScore());
    }

    @Test
    @DisplayName("Fallback hoạt động an toàn khi không có vector query (chỉ tìm kiếm keyword)")
    void testKeywordOnlySearch() {
        UUID docId = UUID.randomUUID();
        String longLegalContent = "Chương II. HÀNH VI VI PHẠM, HÌNH THỨC, MỨC XỬ PHẠT - Điều 5 Khoản 1 - "
                + "Phạt tiền từ 200.000 đến 400.000 đồng khi không có bảo hiểm trách nhiệm dân sự của chủ xe cơ giới "
                + "và bổ sung đầy đủ nội dung chi tiết điều khoản dài hơn ba trăm ký tự để kiểm tra không bị cắt cụt nội dung pháp luật "
                + "khi trả về cho giao diện hiển thị đầy đủ căn cứ đối chiếu cho học viên.";

        LegalKnowledgeChunk doc = LegalKnowledgeChunk.builder()
                .id(docId)
                .documentTitle("Nghị định 100")
                .documentNumber("100/2019/NĐ-CP")
                .article("5")
                .clause("1")
                .validityStatus("AMENDED")
                .content(longLegalContent)
                .build();

        when(repository.searchMultiTierKeywordMatches(anyString(), anyString(), anyInt()))
                .thenReturn(List.of(doc));

        List<ScoredDocumentDto> results = hybridSearchService.search("bảo hiểm xe máy", null, 5);

        assertNotNull(results);
        assertEquals(1, results.size());
        assertEquals(docId, results.get(0).getId());
        assertEquals(1, results.get(0).getKeywordRank());
        assertNull(results.get(0).getVectorRank());
        assertTrue(results.get(0).getRrfScore() > 0);

        var sources = hybridSearchService.toSources(results);
        assertEquals("AMENDED", sources.get(0).getValidityStatus());
        assertEquals(longLegalContent, sources.get(0).getSnippet());
    }

    @Test
    @DisplayName("Định tuyến đúng sang cột embedding_gemini khi provider là GEMINI")
    void routesGeminiProviderToGeminiVectorColumn() {
        UUID docId = UUID.randomUUID();
        LegalKnowledgeChunk doc = LegalKnowledgeChunk.builder()
                .id(docId)
                .documentTitle("Nghị định 100")
                .documentNumber("100/2019/NĐ-CP")
                .article("5")
                .content("Xử phạt nồng độ cồn")
                .build();

        LegalKnowledgeChunkRepository.VectorSearchHit hit = mockHit(doc, 0.91);
        when(repository.searchSimilarGeminiVectorsWithScore("[0.1, 0.2]", 15)).thenReturn(List.of(hit));
        when(repository.searchMultiTierKeywordMatches(anyString(), anyString(), anyInt())).thenReturn(List.of());

        List<ScoredDocumentDto> results = hybridSearchService.search(
                "nồng độ cồn",
                "[0.1, 0.2]",
                EmbeddingProvider.GEMINI,
                3
        );

        assertEquals(1, results.size());
        assertEquals(docId, results.get(0).getId());
        assertEquals(1, results.get(0).getVectorRank());
        assertEquals(0.91, results.get(0).getVectorSimilarity());
        verify(repository).searchSimilarGeminiVectorsWithScore("[0.1, 0.2]", 15);
    }

    @Test
    @DisplayName("Bảo toàn đủ cả điều luật xe máy và ô tô khi câu hỏi so sánh nhiều nhóm phương tiện")
    void preservesMultiVehicleDiversityWhenComparingVehicles() {
        LegalKnowledgeChunk moto1 = LegalKnowledgeChunk.builder().id(UUID.randomUUID()).documentNumber("168/2024/NĐ-CP").article("7")
                .content("Xử phạt xe mô tô, xe gắn máy đi ngược chiều phạt 4 đến 6 triệu đồng").build();
        LegalKnowledgeChunk moto2 = LegalKnowledgeChunk.builder().id(UUID.randomUUID()).documentNumber("168/2024/NĐ-CP").article("7")
                .content("Xử phạt xe mô tô, xe gắn máy đi ngược chiều gây tai nạn").build();
        LegalKnowledgeChunk moto3 = LegalKnowledgeChunk.builder().id(UUID.randomUUID()).documentNumber("168/2024/NĐ-CP").article("7")
                .content("Xe máy không đi bên phải chiều đi của mình").build();
        LegalKnowledgeChunk car1 = LegalKnowledgeChunk.builder().id(UUID.randomUUID()).documentNumber("168/2024/NĐ-CP").article("6")
                .content("Xử phạt người điều khiển xe ô tô đi ngược chiều phạt 18 đến 20 triệu đồng").build();

        var hit1 = mockHit(moto1, 0.90);
        var hit2 = mockHit(moto2, 0.88);
        var hit3 = mockHit(moto3, 0.86);
        var hit4 = mockHit(car1, 0.75);
        when(repository.searchSimilarGeminiVectorsWithScore(anyString(), anyInt()))
                .thenReturn(List.of(hit1, hit2, hit3, hit4));
        when(repository.searchMultiTierKeywordMatches(anyString(), anyString(), anyInt()))
                .thenReturn(List.of(moto1, moto2, moto3, car1));

        List<ScoredDocumentDto> results = hybridSearchService.search(
                "Khi đi vào làn ngược chiều, xe máy và ô tô bị phạt bao nhiêu?",
                "[0.1, 0.2]",
                3
        );

        assertTrue(results.size() >= 4);
        assertTrue(results.stream().anyMatch(d -> "7".equals(d.getArticle())));
        assertTrue(results.stream().anyMatch(d -> "6".equals(d.getArticle())));
    }

    private LegalKnowledgeChunkRepository.VectorSearchHit mockHit(LegalKnowledgeChunk chunk, double similarity) {
        LegalKnowledgeChunkRepository.VectorSearchHit hit = mock(LegalKnowledgeChunkRepository.VectorSearchHit.class);
        when(hit.getId()).thenReturn(chunk.getId());
        when(hit.getDocumentTitle()).thenReturn(chunk.getDocumentTitle());
        when(hit.getDocumentNumber()).thenReturn(chunk.getDocumentNumber());
        when(hit.getChapter()).thenReturn(chunk.getChapter());
        when(hit.getArticle()).thenReturn(chunk.getArticle());
        when(hit.getClause()).thenReturn(chunk.getClause());
        when(hit.getPoint()).thenReturn(chunk.getPoint());
        when(hit.getContent()).thenReturn(chunk.getContent());
        when(hit.getValidityStatus()).thenReturn(chunk.getValidityStatus());
        when(hit.getSimilarity()).thenReturn(similarity);
        return hit;
    }
}
