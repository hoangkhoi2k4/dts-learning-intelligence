package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.dto.ScoredDocumentDto;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class CitationValidatorService {

    private static final Pattern MILLION_VND_PATTERN = Pattern.compile("(\\d+(?:[.,]\\d+)?)\\s*triệu(?:\\s*đồng)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern FULL_VND_PATTERN = Pattern.compile("(\\d{1,3}(?:\\.\\d{3})+)\\s*(?:đồng|đ)\\b", Pattern.CASE_INSENSITIVE);

    public record CitationValidationResult(
            boolean hasValidCitations,
            List<String> matchedCitations,
            List<String> unverifiedFines
    ) {
        public boolean isFullyGrounded() {
            return hasValidCitations && unverifiedFines.isEmpty();
        }
    }

    /**
     * Kiểm tra xem câu trả lời của LLM có chứa các từ khóa định danh tài liệu nguồn hay không.
     */
    public boolean hasValidCitations(String answerText, List<ScoredDocumentDto> sourceDocuments) {
        return validate(answerText, sourceDocuments).hasValidCitations();
    }

    /**
     * Đối chiếu cả định danh văn bản/Điều luật lẫn các mốc tiền phạt trong câu trả lời so với nguồn truy xuất.
     */
    public CitationValidationResult validate(String answerText, List<ScoredDocumentDto> sourceDocuments) {
        if (answerText == null || sourceDocuments == null || sourceDocuments.isEmpty()) {
            return new CitationValidationResult(false, List.of(), List.of());
        }

        String lowerAnswer = answerText.toLowerCase();
        Set<String> matched = new LinkedHashSet<>();

        for (ScoredDocumentDto doc : sourceDocuments) {
            if (doc.getDocumentNumber() != null && !doc.getDocumentNumber().isBlank()) {
                String shortNum = doc.getDocumentNumber().replaceAll("[^0-9/]", "");
                if (!shortNum.isBlank() && lowerAnswer.contains(shortNum.toLowerCase())) {
                    matched.add(doc.formatCitation());
                }
            }
            if (doc.getArticle() != null && !doc.getArticle().isBlank()) {
                String articlePattern = "điều " + doc.getArticle().trim().toLowerCase();
                if (lowerAnswer.contains(articlePattern)) {
                    matched.add(doc.formatCitation());
                }
            }
        }

        Set<Long> sourceFines = new LinkedHashSet<>();
        for (ScoredDocumentDto doc : sourceDocuments) {
            if (doc.getContent() != null) {
                sourceFines.addAll(extractNormalizedFinesVnd(doc.getContent()));
            }
        }

        List<String> unverifiedFines = new ArrayList<>();
        if (!sourceFines.isEmpty()) {
            for (Long answerFine : extractNormalizedFinesVnd(answerText)) {
                if (!sourceFines.contains(answerFine)) {
                    unverifiedFines.add(String.format("%,d đ", answerFine).replace(',', '.'));
                }
            }
        }

        return new CitationValidationResult(!matched.isEmpty(), new ArrayList<>(matched), unverifiedFines);
    }

    /**
     * Tự động bổ sung căn cứ đối chiếu từ database nếu câu trả lời LLM thiếu trích dẫn văn bản/Điều luật.
     */
    public String appendSupplementalCitationsIfNeeded(String answerText, List<ScoredDocumentDto> sourceDocuments) {
        if (answerText == null || sourceDocuments == null || sourceDocuments.isEmpty()) {
            return answerText;
        }
        CitationValidationResult validation = validate(answerText, sourceDocuments);
        if (validation.hasValidCitations()) {
            return answerText;
        }

        StringBuilder sb = new StringBuilder(answerText.trim());
        sb.append("\n\n---\n📌 **Căn cứ đối chiếu từ hệ thống:**\n");
        int count = 0;
        for (ScoredDocumentDto doc : sourceDocuments) {
            String citation = doc.formatCitation();
            if (citation != null && !citation.isBlank()) {
                sb.append("- ").append(citation).append('\n');
                count++;
                if (count >= 3) {
                    break;
                }
            }
        }
        return sb.toString().trim();
    }

    private Set<Long> extractNormalizedFinesVnd(String text) {
        Set<Long> amounts = new LinkedHashSet<>();
        Matcher fullMatcher = FULL_VND_PATTERN.matcher(text);
        while (fullMatcher.find()) {
            try {
                amounts.add(Long.parseLong(fullMatcher.group(1).replace(".", "")));
            } catch (NumberFormatException ignored) {
            }
        }
        Matcher millionMatcher = MILLION_VND_PATTERN.matcher(text);
        while (millionMatcher.find()) {
            try {
                double val = Double.parseDouble(millionMatcher.group(1).replace(',', '.'));
                amounts.add(Math.round(val * 1_000_000));
            } catch (NumberFormatException ignored) {
            }
        }
        return amounts;
    }
}
