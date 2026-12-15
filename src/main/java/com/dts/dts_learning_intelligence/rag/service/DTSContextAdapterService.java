package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.entity.QuestionSkillMapping;
import com.dts.dts_learning_intelligence.entity.SkillTaxonomy;
import com.dts.dts_learning_intelligence.rag.util.VietnameseQueryCleaner;
import com.dts.dts_learning_intelligence.repository.QuestionSkillMappingRepository;
import com.dts.dts_learning_intelligence.repository.SkillTaxonomyRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Optional;

@Service
@RequiredArgsConstructor
@Slf4j
public class DTSContextAdapterService {

    private final QuestionSkillMappingRepository mappingRepository;
    private final SkillTaxonomyRepository taxonomyRepository;

    private static final String DEFAULT_TAXONOMY_VERSION = "tax-v1.0";
    private static final String DEFAULT_BANK_VERSION = "dts-2026-600-v1";

    public String extractContextSnippet(String contextType, String contextRefId, String licenseClass) {
        return extractContextSnippet(contextType, contextRefId, licenseClass, null);
    }

    public String extractContextSnippet(String contextType, String contextRefId, String licenseClass, String bankVersion) {
        if (contextType == null || contextRefId == null || contextRefId.isBlank()) {
            return "";
        }

        try {
            switch (contextType.toUpperCase()) {
                case "THEORY_QUESTION" -> {
                    int questionId = Integer.parseInt(contextRefId);
                    var mappingOpt = resolveMapping(questionId, bankVersion);
                    if (mappingOpt.isPresent()) {
                        QuestionSkillMapping q = mappingOpt.get();
                        String skillName = resolveSkillName(q.getPrimarySkillCode());
                        return String.format("Học viên đang hỏi về câu hỏi lý thuyết số %d (Hạng %s, Kỹ năng: %s [%s], Điểm liệt: %s).",
                                questionId, licenseClass != null ? licenseClass : "B", skillName, q.getPrimarySkillCode(), q.getIsCritical());
                    }
                    return String.format("Học viên đang hỏi về câu hỏi lý thuyết số %d.", questionId);
                }
                default -> {
                    return "";
                }
            }
        } catch (Exception e) {
            log.warn("Could not extract context for type {} with refId {}: {}", contextType, contextRefId, e.getMessage());
            return "";
        }
    }

    /**
     * Trích xuất từ khóa pháp lý cốt lõi từ ngữ cảnh để bổ trợ cho bộ tìm kiếm RAG
     */
    public String extractSearchKeywords(String contextType, String contextRefId) {
        return extractSearchKeywords(contextType, contextRefId, null);
    }

    public String extractSearchKeywords(String contextType, String contextRefId, String bankVersion) {
        if (contextType == null || contextRefId == null || contextRefId.isBlank()) {
            return "";
        }

        try {
            if ("THEORY_QUESTION".equalsIgnoreCase(contextType)) {
                int questionId = Integer.parseInt(contextRefId);
                var mappingOpt = resolveMapping(questionId, bankVersion);
                if (mappingOpt.isPresent()) {
                    String skillName = resolveSkillName(mappingOpt.get().getPrimarySkillCode());
                    return VietnameseQueryCleaner.clean(skillName).rawKeywords();
                }
            }
        } catch (Exception e) {
            log.warn("Could not extract search keywords for type {} with refId {}: {}", contextType, contextRefId, e.getMessage());
        }
        return "";
    }

    private Optional<QuestionSkillMapping> resolveMapping(int questionId, String bankVersion) {
        if (bankVersion != null && !bankVersion.isBlank()) {
            Optional<QuestionSkillMapping> matched = mappingRepository.findByBankVersionAndAnyQuestionId(bankVersion.trim(), questionId);
            if (matched.isPresent()) {
                return matched;
            }
        }
        Optional<QuestionSkillMapping> latest = mappingRepository.findLatestPublishedByAnyQuestionId(questionId);
        if (latest != null && latest.isPresent()) {
            return latest;
        }
        return mappingRepository.findByBankVersionAndAnyQuestionId(DEFAULT_BANK_VERSION, questionId);
    }

    private String resolveSkillName(String skillCode) {
        if (skillCode == null) return "Chung";
        return taxonomyRepository.findByTaxonomyVersionAndSkillCode(DEFAULT_TAXONOMY_VERSION, skillCode)
                .map(SkillTaxonomy::getSkillName)
                .orElse(skillCode);
    }
}
