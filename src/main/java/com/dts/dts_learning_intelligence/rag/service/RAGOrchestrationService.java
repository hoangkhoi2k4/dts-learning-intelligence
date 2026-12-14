package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.config.RAGProperties;
import com.dts.dts_learning_intelligence.rag.dto.*;
import com.dts.dts_learning_intelligence.rag.util.VietnameseQueryCleaner;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class RAGOrchestrationService {

    private final TokenQuotaGuardService quotaGuardService;
    private final DTSContextAdapterService contextAdapterService;
    private final PracticeQuestionLookupService questionLookupService;
    private final HybridSearchService hybridSearchService;
    private final QueryEmbeddingFailoverService queryEmbeddingFailoverService;
    private final GeminiLLMClient geminiLLMClient;
    private final CitationValidatorService citationValidatorService;
    private final RagChatHistoryService chatHistoryService;
    private final TrafficDomainGuardService domainGuardService;
    private final QueryRewriteService queryRewriteService;
    private final RAGProperties ragProperties;

    public RAGChatResponseDto processChat(UUID userId, RAGChatRequestDto request) {
        // 1. Chốt chặn Token: Tần suất (5 câu/phút) và Hạn ngạch ngày (30 câu/ngày)
        quotaGuardService.checkRateLimit(userId);
        quotaGuardService.validateDailyQuota(userId);

        // 2. Trích xuất thông tin chi tiết câu hỏi lý thuyết (nếu đang trong ngữ cảnh câu hỏi)
        QuestionDetailDto questionDetail = null;
        if ("THEORY_QUESTION".equalsIgnoreCase(request.getContextType()) && request.getContextRefId() != null) {
            try {
                int questionId = Integer.parseInt(request.getContextRefId().trim());
                questionDetail = questionLookupService.findQuestionDetail(questionId).orElse(null);
            } catch (Exception e) {
                log.warn("Invalid question ID format for contextRefId: {}", request.getContextRefId());
            }
        }

        // 2.2 Viết lại câu hỏi độc lập nếu có conversationHistory (chỉ dùng nội bộ để search & trả lời, DB vẫn lưu câu hỏi gốc)
        String workingQuery = queryRewriteService.rewriteIfNeeded(request.getMessage(), request.getConversationHistory());

        // 2.5 Tầng 1 Guardrail: Chặn chủ động chào hỏi ngắn & câu hỏi ngoài phạm vi trước khi tạo embedding
        TrafficDomainGuardService.GuardDecision preDecision = domainGuardService.inspectPreRetrieval(
                workingQuery,
                request.getContextType(),
                questionDetail
        );
        if (preDecision.action() != TrafficDomainGuardService.GuardAction.ALLOW) {
            return buildGuardedResponse(userId, request, preDecision);
        }

        // 3. Trích xuất ngữ cảnh học tập & từ khóa tìm kiếm
        String contextSnippet = buildLearningContextSnippet(request, questionDetail);
        String contextSearchKeywords = contextAdapterService.extractSearchKeywords(
                request.getContextType(),
                request.getContextRefId()
        );
        String questionSearchKeywords = (questionDetail != null && questionDetail.getQuestionText() != null)
                ? VietnameseQueryCleaner.clean(questionDetail.getQuestionText()).rawKeywords()
                : "";

        // 4. Xây dựng câu truy vấn tìm kiếm tối ưu (lượt đầu ưu tiên câu hỏi đề thi; lượt hỏi bồi ưu tiên workingQuery đã rewrite)
        boolean isFollowUpTurn = request.getConversationHistory() != null && !request.getConversationHistory().isEmpty();
        String effectiveSearchQuery = buildEffectiveSearchQuery(
                workingQuery,
                questionSearchKeywords,
                contextSearchKeywords,
                isFollowUpTurn
        );
        log.info("RAG search query formulated: '{}' (followUp={}, from raw message: '{}', workingQuery: '{}', questionKeywords: '{}', context: '{}')",
                effectiveSearchQuery, isFollowUpTurn, request.getMessage(), workingQuery, questionSearchKeywords, contextSearchKeywords);

        // 5. Tìm kiếm kết hợp Hybrid Search (Dual-Provider Vector Failover: HF BGE-M3 -> Gemini -> Multi-Tier FTS + RRF)
        int topK = Math.max(1, ragProperties.getGemini().getRetrievalTopK());
        String semanticSearchQuery = buildSemanticSearchQuery(workingQuery, questionDetail, contextSearchKeywords, isFollowUpTurn);
        Optional<QueryEmbeddingResult> queryEmbedding = queryEmbeddingFailoverService.embedQuery(semanticSearchQuery);
        List<ScoredDocumentDto> retrievedDocs = hybridSearchService.search(
                effectiveSearchQuery,
                queryEmbedding.map(QueryEmbeddingResult::vectorLiteral).orElse(null),
                queryEmbedding.map(QueryEmbeddingResult::provider).orElse(EmbeddingProvider.BGE_M3),
                topK
        );

        // 5.5 Tầng 2 Guardrail: Kiểm tra ngưỡng độ liên quan trước khi gọi Gemini LLM
        if (!domainGuardService.isRetrievalRelevant(
                workingQuery,
                request.getContextType(),
                questionDetail,
                retrievedDocs
        )) {
            return buildGuardedResponse(
                    userId,
                    request,
                    TrafficDomainGuardService.GuardDecision.outOfScope(
                            TrafficDomainGuardService.OUT_OF_SCOPE_RESPONSE,
                            "low_retrieval_relevance"
                    )
            );
        }

        List<LegalSourceDto> sources = hybridSearchService.toSources(retrievedDocs);

        // 6. Sinh câu trả lời qua Gemini LLM (khóa trần token, có fallback)
        GeminiGenerationResult genResult = geminiLLMClient.generateAnswer(
                workingQuery,
                retrievedDocs,
                contextSnippet
        );

        // 7. Hậu kiểm tra tính hợp lệ của trích dẫn nguồn
        boolean hasValidCitations = citationValidatorService.hasValidCitations(genResult.getAnswerText(), retrievedDocs);
        if (!hasValidCitations && !retrievedDocs.isEmpty() && !genResult.isFallback()) {
            log.warn("LLM response for user {} lacked explicit source citations despite {} retrieved docs.",
                    userId, retrievedDocs.size());
        }

        // 8. Ghi nhận Token tiêu thụ thực tế vào DB (không trừ lượt khi fallback hoặc không tìm thấy tài liệu)
        if (!genResult.isFallback() && !retrievedDocs.isEmpty()) {
            quotaGuardService.recordUsage(userId, genResult.getTotalTokens());
        } else {
            log.info("Skipping quota deduction for user {} (isFallback={}, retrievedDocs={})",
                    userId, genResult.isFallback(), retrievedDocs.size());
        }
        int remainingQueries = quotaGuardService.getRemainingQueries(userId);

        // 9. Tạo danh sách hành động gợi ý & Lưu lịch sử hỏi đáp
        String resolvedContextUsed = contextSnippet.isBlank() ? "GENERAL" : request.getContextType();
        UUID historyId = chatHistoryService.saveHistory(
                userId,
                request,
                genResult.getAnswerText(),
                sources,
                resolvedContextUsed,
                genResult.isFallback()
        );
        List<String> suggestedActions = buildSuggestedActions(request.getContextType());

        return RAGChatResponseDto.builder()
                .historyId(historyId)
                .answer(genResult.getAnswerText())
                .sources(sources)
                .contextUsed(resolvedContextUsed)
                .remainingDailyQueries(remainingQueries)
                .isFallback(genResult.isFallback())
                .suggestedActions(suggestedActions)
                .questionDetail(questionDetail)
                .provider(genResult.getProvider())
                .modelUsed(genResult.getModelUsed())
                .build();
    }

    private String buildLearningContextSnippet(RAGChatRequestDto request, QuestionDetailDto questionDetail) {
        if (questionDetail != null) {
            StringBuilder sb = new StringBuilder();
            sb.append(String.format("Học viên đang làm Câu hỏi lý thuyết số %d (Hạng %s)\n",
                    questionDetail.getQuestionId(), request.getLicenseClass() != null ? request.getLicenseClass() : "B"));
            sb.append(String.format("- Nội dung câu hỏi: \"%s\"\n", questionDetail.getQuestionText()));
            if (questionDetail.getOptions() != null && !questionDetail.getOptions().isEmpty()) {
                sb.append("- Các phương án lựa chọn:\n");
                for (Map<String, Object> opt : questionDetail.getOptions()) {
                    sb.append(String.format("  [%s] %s\n", opt.get("label"), opt.get("text")));
                }
            }
            if (request.getSelectedAnswer() != null && !request.getSelectedAnswer().isBlank()) {
                sb.append(String.format("- Phương án học viên đã chọn: %s\n", request.getSelectedAnswer().trim().toUpperCase()));
            }
            sb.append(String.format("- Đáp án đúng của đề thi: %s\n", questionDetail.getCorrectAnswer()));
            if (questionDetail.getExplanation() != null && !questionDetail.getExplanation().isBlank()) {
                sb.append(String.format("- Giải thích của đề thi: %s\n", questionDetail.getExplanation()));
            }
            return sb.toString();
        }

        return contextAdapterService.extractContextSnippet(
                request.getContextType(),
                request.getContextRefId(),
                request.getLicenseClass()
        );
    }

    private String buildEffectiveSearchQuery(
            String userMessage,
            String questionKeywords,
            String contextKeywords,
            boolean isFollowUpTurn
    ) {
        String cleanedUser = VietnameseQueryCleaner.clean(userMessage).rawKeywords();
        java.util.LinkedHashSet<String> mergedTokens = new java.util.LinkedHashSet<>();

        List<String> segments = isFollowUpTurn
                ? List.of(
                        cleanedUser != null ? cleanedUser : "",
                        contextKeywords != null ? contextKeywords : ""
                )
                : List.of(
                        questionKeywords != null ? questionKeywords : "",
                        contextKeywords != null ? contextKeywords : "",
                        cleanedUser != null ? cleanedUser : ""
                );

        for (String segment : segments) {
            if (!segment.isBlank()) {
                for (String token : segment.trim().split("\\s+")) {
                    if (!token.isBlank()) {
                        mergedTokens.add(token);
                    }
                    if (mergedTokens.size() >= 25) {
                        return String.join(" ", mergedTokens);
                    }
                }
            }
        }
        return String.join(" ", mergedTokens);
    }

    private String buildSemanticSearchQuery(
            String userMessage,
            QuestionDetailDto questionDetail,
            String contextKeywords,
            boolean isFollowUpTurn
    ) {
        if (isFollowUpTurn && userMessage != null && !userMessage.isBlank()) {
            return userMessage.trim();
        }
        StringBuilder sb = new StringBuilder();
        if (questionDetail != null && questionDetail.getQuestionText() != null && !questionDetail.getQuestionText().isBlank()) {
            sb.append(questionDetail.getQuestionText().trim()).append(' ');
        } else if (contextKeywords != null && !contextKeywords.isBlank()) {
            sb.append(contextKeywords.trim()).append(' ');
        }
        if (userMessage != null && !userMessage.isBlank()) {
            sb.append(userMessage.trim());
        }
        return sb.toString().trim();
    }

    private RAGChatResponseDto buildGuardedResponse(
            UUID userId,
            RAGChatRequestDto request,
            TrafficDomainGuardService.GuardDecision decision
    ) {
        boolean isOutOfScope = decision.action() == TrafficDomainGuardService.GuardAction.OUT_OF_SCOPE;
        UUID historyId = null;
        if (ragProperties.getGuardrail().isSaveBlockedHistory()) {
            historyId = chatHistoryService.saveHistory(
                    userId,
                    request,
                    decision.responseMessage(),
                    List.of(),
                    "GENERAL",
                    false
            );
        }
        int remainingQueries = quotaGuardService.getRemainingQueries(userId);
        return RAGChatResponseDto.builder()
                .historyId(historyId)
                .answer(decision.responseMessage())
                .sources(List.of())
                .contextUsed("GENERAL")
                .remainingDailyQueries(remainingQueries)
                .isFallback(false)
                .outOfScope(isOutOfScope ? Boolean.TRUE : null)
                .suggestedActions(List.of())
                .build();
    }

    private List<String> buildSuggestedActions(String contextType) {
        if ("THEORY_QUESTION".equalsIgnoreCase(contextType)) {
            return List.of("Quay lại câu hỏi đang luyện", "Xem bài ôn liên quan");
        }
        return List.of();
    }
}
