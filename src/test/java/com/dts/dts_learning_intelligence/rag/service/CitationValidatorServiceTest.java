package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.dto.ScoredDocumentDto;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CitationValidatorServiceTest {

    private final CitationValidatorService validator = new CitationValidatorService();

    @Test
    @DisplayName("Trả về true khi câu trả lời có chứa số hiệu văn bản nguồn")
    void returnsTrueWhenDocumentNumberIsCited() {
        ScoredDocumentDto doc = ScoredDocumentDto.builder()
                .id(UUID.randomUUID())
                .documentNumber("100/2019/NĐ-CP")
                .article("5")
                .build();

        assertTrue(validator.hasValidCitations("Căn cứ Nghị định 100/2019/NĐ-CP quy định...", List.of(doc)));
    }

    @Test
    @DisplayName("Trả về true khi câu trả lời có trích dẫn Điều luật khớp nguồn")
    void returnsTrueWhenArticleIsCited() {
        ScoredDocumentDto doc = ScoredDocumentDto.builder()
                .id(UUID.randomUUID())
                .documentNumber("36/2024/QH15")
                .article("10")
                .build();

        assertTrue(validator.hasValidCitations("Theo Điều 10 của Luật Giao thông...", List.of(doc)));
    }

    @Test
    @DisplayName("Trả về false khi câu trả lời không trích dẫn bất kỳ số hiệu hay Điều nào từ nguồn")
    void returnsFalseWhenAnswerHasNoMatchingCitation() {
        ScoredDocumentDto doc = ScoredDocumentDto.builder()
                .id(UUID.randomUUID())
                .documentNumber("36/2024/QH15")
                .article("10")
                .build();

        assertFalse(validator.hasValidCitations("Bạn cần chú ý quan sát an toàn khi đi đường.", List.of(doc)));

        String enriched = validator.appendSupplementalCitationsIfNeeded(
                "Bạn cần chú ý quan sát an toàn khi đi đường.", List.of(doc));
        assertTrue(enriched.contains("Căn cứ đối chiếu từ hệ thống"));
        assertTrue(enriched.contains("36/2024/QH15"));
    }

    @Test
    @DisplayName("Phát hiện số tiền phạt không xuất hiện trong nguồn truy xuất")
    void flagsUnverifiedFineAmounts() {
        ScoredDocumentDto doc = ScoredDocumentDto.builder()
                .id(UUID.randomUUID())
                .documentNumber("168/2024/NĐ-CP")
                .article("7")
                .content("Phạt tiền từ 4.000.000 đồng đến 6.000.000 đồng đối với hành vi đi ngược chiều.")
                .build();

        var okResult = validator.validate("Theo Điều 7 Nghị định 168/2024/NĐ-CP phạt 4 triệu đến 6 triệu đồng.", List.of(doc));
        assertTrue(okResult.isFullyGrounded());

        var mismatchResult = validator.validate("Theo Điều 7 Nghị định 168/2024/NĐ-CP phạt 50.000.000 đồng.", List.of(doc));
        assertTrue(mismatchResult.hasValidCitations());
        assertFalse(mismatchResult.unverifiedFines().isEmpty());
    }
}
