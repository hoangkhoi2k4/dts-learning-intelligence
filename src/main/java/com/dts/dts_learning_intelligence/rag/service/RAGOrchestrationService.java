package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.config.RAGProperties;
import com.dts.dts_learning_intelligence.rag.dto.*;
import com.dts.dts_learning_intelligence.rag.util.VietnameseQueryCleaner;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
@Slf4j
public class RAGOrchestrationService {

    private final TokenQuotaGuardService quotaGuardService;
    private final UserAiRestrictionService restrictionService;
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
    private final ImageContextLoader imageContextLoader;

    public RAGOrchestrationService(
            TokenQuotaGuardService quotaGuardService,
            UserAiRestrictionService restrictionService,
            DTSContextAdapterService contextAdapterService,
            PracticeQuestionLookupService questionLookupService,
            HybridSearchService hybridSearchService,
            QueryEmbeddingFailoverService queryEmbeddingFailoverService,
            GeminiLLMClient geminiLLMClient,
            CitationValidatorService citationValidatorService,
            RagChatHistoryService chatHistoryService,
            TrafficDomainGuardService domainGuardService,
            QueryRewriteService queryRewriteService,
            RAGProperties ragProperties
    ) {
        this(
                quotaGuardService, restrictionService, contextAdapterService, questionLookupService,
                hybridSearchService, queryEmbeddingFailoverService, geminiLLMClient, citationValidatorService,
                chatHistoryService, domainGuardService, queryRewriteService, ragProperties, new ImageContextLoader()
        );
    }

    @Autowired
    public RAGOrchestrationService(
            TokenQuotaGuardService quotaGuardService,
            UserAiRestrictionService restrictionService,
            DTSContextAdapterService contextAdapterService,
            PracticeQuestionLookupService questionLookupService,
            HybridSearchService hybridSearchService,
            QueryEmbeddingFailoverService queryEmbeddingFailoverService,
            GeminiLLMClient geminiLLMClient,
            CitationValidatorService citationValidatorService,
            RagChatHistoryService chatHistoryService,
            TrafficDomainGuardService domainGuardService,
            QueryRewriteService queryRewriteService,
            RAGProperties ragProperties,
            ImageContextLoader imageContextLoader
    ) {
        this.quotaGuardService = quotaGuardService;
        this.restrictionService = restrictionService;
        this.contextAdapterService = contextAdapterService;
        this.questionLookupService = questionLookupService;
        this.hybridSearchService = hybridSearchService;
        this.queryEmbeddingFailoverService = queryEmbeddingFailoverService;
        this.geminiLLMClient = geminiLLMClient;
        this.citationValidatorService = citationValidatorService;
        this.chatHistoryService = chatHistoryService;
        this.domainGuardService = domainGuardService;
        this.queryRewriteService = queryRewriteService;
        this.ragProperties = ragProperties;
        this.imageContextLoader = imageContextLoader;
    }

    public RAGChatResponseDto processChat(UUID userId, RAGChatRequestDto request) {
        // 0. Kiểm tra tài khoản có đang bị Admin khóa quyền dùng AI (tạm thời / vĩnh viễn) hay không
        restrictionService.assertUserNotBlocked(userId);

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

        boolean isFollowUpTurn = request.getConversationHistory() != null && !request.getConversationHistory().isEmpty();
        Optional<ImageContextLoader.LoadedImage> loadedImage = imageContextLoader.loadImage(request, questionDetail);
        boolean hasAttachedImage = loadedImage.isPresent();

        // 2.2 Tầng 1 Guardrail TRƯỚC QueryRewrite: chặn ngay Prompt Injection / Blacklist khỏi tốn GEMINI_REWRITE_API_KEY
        TrafficDomainGuardService.GuardDecision rawPreDecision = domainGuardService.inspectPreRetrieval(
                request.getMessage(),
                request.getContextType(),
                questionDetail,
                isFollowUpTurn,
                hasAttachedImage
        );
        if (rawPreDecision.action() != TrafficDomainGuardService.GuardAction.ALLOW) {
            return buildGuardedResponse(userId, request, rawPreDecision);
        }

        // 2.3 Viết lại câu hỏi độc lập nếu có conversationHistory (chỉ dùng nội bộ để search & trả lời, DB vẫn lưu câu hỏi gốc)
        QueryRewriteResult rewriteResult = queryRewriteService.rewriteWithUsage(request.getMessage(), request.getConversationHistory());
        String workingQuery = rewriteResult.query() != null ? rewriteResult.query() : request.getMessage();

        if (rewriteResult.rewritten()) {
            TrafficDomainGuardService.GuardDecision rewrittenPreDecision = domainGuardService.inspectPreRetrieval(
                    workingQuery,
                    request.getContextType(),
                    questionDetail,
                    false,
                    hasAttachedImage
            );
            if (rewrittenPreDecision.action() != TrafficDomainGuardService.GuardAction.ALLOW) {
                return buildGuardedResponse(userId, request, rewrittenPreDecision);
            }
        }

        // 2.4 Multimodal Vision Extract: nếu có ảnh (từ user upload hoặc từ câu hỏi thi), dùng Gemini Vision rút mô tả chữ phục vụ truy vấn
        String imageDescription = "";
        int visionExtractTokens = 0;
        if (hasAttachedImage) {
            ImageContextLoader.LoadedImage img = loadedImage.get();
            GeminiGenerationResult visionResult = geminiLLMClient.describeTrafficImage(img.bytes(), img.mimeType(), workingQuery);
            if (visionResult != null) {
                visionExtractTokens = Math.max(0, visionResult.getTotalTokens());
                String desc = visionResult.getAnswerText() != null ? visionResult.getAnswerText().trim() : "";
                if (desc.contains("KHONG_LIEN_QUAN_GIAO_THONG")) {
                    return buildGuardedResponse(
                            userId,
                            request,
                            TrafficDomainGuardService.GuardDecision.outOfScope(
                                    TrafficDomainGuardService.OUT_OF_SCOPE_RESPONSE,
                                    "image_out_of_scope"
                            )
                    );
                }
                imageDescription = desc;
            }
        }

        // 3. Trích xuất ngữ cảnh học tập & từ khóa tìm kiếm (truyền bankVersion động từ câu hỏi thực tế)
        String bankVersion = questionDetail != null ? questionDetail.getBankVersion() : null;
        String contextSnippet = buildLearningContextSnippet(request, questionDetail, bankVersion);
        if (contextSnippet == null) {
            contextSnippet = "";
        }
        if (!imageDescription.isBlank()) {
            contextSnippet = (contextSnippet.isBlank() ? "" : contextSnippet + "\n")
                    + "- Mô tả hình ảnh đính kèm: " + imageDescription;
        }
        String contextSearchKeywords = contextAdapterService.extractSearchKeywords(
                request.getContextType(),
                request.getContextRefId(),
                bankVersion
        );
        String questionSearchKeywords = (questionDetail != null && questionDetail.getQuestionText() != null)
                ? VietnameseQueryCleaner.clean(questionDetail.getQuestionText()).rawKeywords()
                : "";
        String imageKeywords = !imageDescription.isBlank()
                ? VietnameseQueryCleaner.clean(imageDescription).rawKeywords()
                : "";

        // 4. Xây dựng câu truy vấn tìm kiếm tối ưu (lượt đầu ưu tiên câu hỏi đề thi; lượt hỏi bồi ưu tiên workingQuery đã rewrite)
        String mergedQuestionKeywords = (questionSearchKeywords + " " + imageKeywords).trim();
        String effectiveSearchQuery = buildEffectiveSearchQuery(
                workingQuery,
                mergedQuestionKeywords,
                contextSearchKeywords,
                isFollowUpTurn
        );
        log.info("RAG search query formulated: '{}' (followUp={}, hasImage={}, from raw message: '{}', workingQuery: '{}', questionKeywords: '{}', context: '{}')",
                effectiveSearchQuery, isFollowUpTurn, hasAttachedImage, request.getMessage(), workingQuery, mergedQuestionKeywords, contextSearchKeywords);

        // 5. Tìm kiếm kết hợp Hybrid Search (Gemini 1024-dim Vector Search + Multi-Tier FTS + RRF)
        int topK = Math.max(1, ragProperties.getGemini().getRetrievalTopK());
        String semanticSearchQuery = buildSemanticSearchQuery(workingQuery, questionDetail, contextSearchKeywords, imageDescription, isFollowUpTurn);
        Optional<QueryEmbeddingResult> queryEmbedding = queryEmbeddingFailoverService.embedQuery(semanticSearchQuery);
        List<ScoredDocumentDto> retrievedDocs = hybridSearchService.search(
                effectiveSearchQuery,
                queryEmbedding.map(QueryEmbeddingResult::vectorLiteral).orElse(null),
                queryEmbedding.map(QueryEmbeddingResult::provider).orElse(EmbeddingProvider.GEMINI),
                topK
        );

        // 5.5 Tầng 2 Guardrail: Kiểm tra ngưỡng độ liên quan trước khi gọi Gemini LLM
        if (!domainGuardService.isRetrievalRelevant(
                workingQuery + (imageDescription.isBlank() ? "" : " " + imageDescription),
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

        // 6. Sinh câu trả lời qua Gemini LLM (gửi kèm ảnh thật nếu có, khóa trần token, có fallback)
        GeminiGenerationResult genResult = hasAttachedImage
                ? geminiLLMClient.generateAnswer(
                        workingQuery,
                        retrievedDocs,
                        contextSnippet,
                        loadedImage.get().bytes(),
                        loadedImage.get().mimeType()
                )
                : geminiLLMClient.generateAnswer(
                        workingQuery,
                        retrievedDocs,
                        contextSnippet
                );

        // 7. Hậu kiểm tra tính hợp lệ của trích dẫn nguồn & tự bổ sung căn cứ đối chiếu nếu LLM bỏ sót
        String finalAnswerText = genResult.getAnswerText();
        CitationValidatorService.CitationValidationResult citationResult =
                citationValidatorService.validate(finalAnswerText, retrievedDocs);
        if (!citationResult.hasValidCitations() && !retrievedDocs.isEmpty() && !genResult.isFallback()) {
            log.warn("LLM response for user {} lacked explicit source citations despite {} retrieved docs; appending supplemental references.",
                    userId, retrievedDocs.size());
            finalAnswerText = citationValidatorService.appendSupplementalCitationsIfNeeded(finalAnswerText, retrievedDocs);
        }
        if (!citationResult.unverifiedFines().isEmpty() && !genResult.isFallback()) {
            log.warn("LLM response for user {} mentioned fine amounts not found verbatim in retrieved sources: {}",
                    userId, citationResult.unverifiedFines());
        }

        // 8. Ghi nhận Token tiêu thụ thực tế (gồm cả QueryRewrite + Vision Extract) vào DB
        int totalConsumedTokens = Math.max(0, genResult.getTotalTokens())
                + Math.max(0, rewriteResult.totalTokens())
                + visionExtractTokens;
        if (!genResult.isFallback() && !retrievedDocs.isEmpty()) {
            quotaGuardService.recordUsage(userId, totalConsumedTokens);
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
                finalAnswerText,
                sources,
                resolvedContextUsed,
                genResult.isFallback()
        );
        List<String> suggestedActions = buildSuggestedActions(request.getContextType());

        return RAGChatResponseDto.builder()
                .historyId(historyId)
                .answer(finalAnswerText)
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

    private String buildLearningContextSnippet(RAGChatRequestDto request, QuestionDetailDto questionDetail, String bankVersion) {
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
                request.getLicenseClass(),
                bankVersion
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
            String imageDescription,
            boolean isFollowUpTurn
    ) {
        StringBuilder sb = new StringBuilder();
        if (isFollowUpTurn && userMessage != null && !userMessage.isBlank()) {
            sb.append(userMessage.trim());
            if (imageDescription != null && !imageDescription.isBlank()) {
                sb.append(' ').append(imageDescription.trim());
            }
            return sb.toString().trim();
        }
        if (questionDetail != null && questionDetail.getQuestionText() != null && !questionDetail.getQuestionText().isBlank()) {
            sb.append(questionDetail.getQuestionText().trim()).append(' ');
        } else if (contextKeywords != null && !contextKeywords.isBlank()) {
            sb.append(contextKeywords.trim()).append(' ');
        }
        if (imageDescription != null && !imageDescription.isBlank()) {
            sb.append(imageDescription.trim()).append(' ');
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
