package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.config.RAGProperties;
import com.dts.dts_learning_intelligence.rag.dto.GeminiGenerationResult;
import com.dts.dts_learning_intelligence.rag.dto.ScoredDocumentDto;
import com.dts.dts_learning_intelligence.rag.util.EmbeddingClientSupport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

@Service
@Slf4j
public class GeminiLLMClient {

    private static final String GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta";
    private static final int GROQ_SAFE_MAX_TOKENS = 2048;

    private final RestClient restClient;
    private final RestClient groqRestClient;
    private final RAGProperties ragProperties;
    private final ObjectMapper objectMapper;

    @Autowired
    public GeminiLLMClient(RAGProperties ragProperties, ObjectMapper objectMapper) {
        this(
                ragProperties,
                objectMapper,
                EmbeddingClientSupport.buildTimedRestClient(
                        GEMINI_BASE_URL,
                        ragProperties.getGemini().getLlmTimeoutMs()
                ),
                EmbeddingClientSupport.buildTimedRestClient(
                        resolveGroqBaseUrl(ragProperties),
                        ragProperties.getGroq().getTimeoutMs()
                )
        );
    }

    GeminiLLMClient(RAGProperties ragProperties, ObjectMapper objectMapper, RestClient restClient) {
        this(ragProperties, objectMapper, restClient, restClient);
    }

    GeminiLLMClient(RAGProperties ragProperties, ObjectMapper objectMapper, RestClient restClient, RestClient groqRestClient) {
        this.ragProperties = ragProperties;
        this.objectMapper = objectMapper;
        this.restClient = restClient;
        this.groqRestClient = groqRestClient;
    }

    private static String resolveGroqBaseUrl(RAGProperties ragProperties) {
        String baseUrl = ragProperties.getGroq().getBaseUrl();
        return (baseUrl != null && !baseUrl.isBlank()) ? baseUrl.trim() : "https://api.groq.com/openai/v1";
    }

    /**
     * Sinh câu trả lời giải thích luật với khóa trần token và fallback an toàn.
     */
    public GeminiGenerationResult generateAnswer(String userQuestion, List<ScoredDocumentDto> contextDocuments, String learningContextSnippet) {
        return generateAnswer(userQuestion, contextDocuments, learningContextSnippet, null, null);
    }

    public GeminiGenerationResult generateAnswer(
            String userQuestion,
            List<ScoredDocumentDto> contextDocuments,
            String learningContextSnippet,
            byte[] imageBytes,
            String imageMimeType
    ) {
        String apiKey = ragProperties.getGemini().getApiKey();
        String groqApiKey = ragProperties.getGroq().getApiKey();
        int maxOutputTokens = ragProperties.getTokenLimits().getMaxOutputTokens();

        // 1. Kiểm tra an toàn: Nếu cả Gemini lẫn Groq đều chưa cấu hình API key hoặc danh sách tài liệu trống
        if ((apiKey == null || apiKey.trim().isEmpty()) && (groqApiKey == null || groqApiKey.trim().isEmpty())) {
            log.warn("Neither GEMINI_API_KEY nor GROQ_API_KEY is configured. Activating deterministic rule fallback.");
            return buildFallbackResult(contextDocuments, "Trợ lý đang chạy ở chế độ ngoại tuyến (chưa cấu hình API Key).");
        }

        if (contextDocuments == null || contextDocuments.isEmpty()) {
            return GeminiGenerationResult.builder()
                    .answerText("Dựa trên kho tri thức pháp luật giao thông hiện có, tôi chưa tìm thấy căn cứ điều khoản liên quan để giải đáp câu hỏi này. Bạn vui lòng kiểm tra lại câu hỏi hoặc hỏi kỹ năng khác.")
                    .promptTokens(0)
                    .completionTokens(0)
                    .totalTokens(0)
                    .isFallback(false)
                    .build();
        }

        // 2. Xây dựng System Instruction & Prompt
        String systemInstruction = """
                Bạn là Trợ lý Tri thức Pháp luật & Giảng viên Đào tạo Lái xe DTS hàng đầu.
                Nhiệm vụ của bạn là giải thích thấu đáo quy định pháp luật giao thông cho học viên dựa HOÀN TOÀN vào các tài liệu được cung cấp dưới đây.
                
                PHONG CÁCH GIẢNG DẠY:
                - Thân thiện, sư phạm, gần gũi, chuẩn xác pháp lý, mang phong thái một chuyên gia đào tạo lái xe tận tâm.
                - Trình bày mạch lạc, sử dụng định dạng Markdown rõ ràng, mỗi phần BẮT BUỘC xuống dòng riêng biệt.
                
                CẤU TRÚC PHẢN HỒI BẮT BUỘC (Mỗi mục lớn và mỗi ý phân tích/mẹo BẮT BUỘC phải xuống dòng riêng biệt, không viết liền dòng):
                1. TRẢ LỜI TRỰC DIỆN:
                (Trả lời thẳng vào câu hỏi trong 1-2 câu đầu tiên, nêu rõ đúng/sai hoặc kết luận chính).
                
                2. PHÂN TÍCH CHI TIẾT & MẸO GHI NHỚ:
                * Phân tích chi tiết: (Giải thích cặn kẽ vì sao, điểm mấu chốt của quy tắc hoặc câu hỏi).
                * Mẹo ghi nhớ thực chiến: (Quy tắc vàng hoặc mẹo ngắn gọn để học viên nhớ ngay khi thi hoặc lái xe ngoài đời).
                
                3. CĂN CỨ PHÁP LÝ:
                (Trích dẫn rõ Điều, Khoản, Tên văn bản pháp luật dựa trên tài liệu được cung cấp).
                
                4. LỜI KHUYÊN AN TOÀN:
                (1 câu đúc kết kinh nghiệm lái xe an toàn thực tế ngoài đời thực).
                
                QUY TẮC BẮT BUỘC:
                1. BẮT BUỘC phải xuống dòng riêng biệt cho từng mục: tiêu đề mục, 'Phân tích chi tiết:', 'Mẹo ghi nhớ thực chiến:'. Tuyệt đối không viết liền nhiều ý trên cùng 1 dòng.
                2. Không sử dụng 3 dấu sao liên tiếp (***) mà chỉ dùng định dạng in đậm chuẩn (**in đậm**). Không để dấu ** rơi rụng ở cuối câu.
                3. Chỉ sử dụng thông tin trong phần TÀI LIỆU THAM KHẢO. Tuyệt đối không tự bịa đặt điều luật, số hiệu văn bản hoặc mức tiền phạt.
                4. Nếu tài liệu không đủ thông tin kết luận, phải trả lời rõ là chưa đủ căn cứ pháp lý trong kho tri thức hiện có.
                5. Hãy tổng hợp và diễn đạt lại bằng ngôn ngữ giảng giải tự nhiên, súc tích; KHÔNG sao chép nguyên văn dài dòng từng chữ của văn bản luật.
                6. Nếu câu hỏi của học viên hoàn toàn KHÔNG liên quan đến luật giao thông đường bộ, quy tắc lái xe hoặc ôn thi GPLX (ví dụ lập trình, nấu ăn, giải trí, toán học...), hãy từ chối lịch sự trong 1-2 câu và mời học viên đặt câu hỏi về giao thông; KHÔNG áp dụng mẫu 4 mục dài dòng và KHÔNG gán ghép điều luật không liên quan.
                """;

        StringBuilder userContentBuilder = new StringBuilder();
        if (learningContextSnippet != null && !learningContextSnippet.isBlank()) {
            userContentBuilder.append("【NGỮ CẢNH HỌC TẬP】:\n").append(learningContextSnippet).append("\n\n");
        }

        userContentBuilder.append("【TÀI LIỆU THAM KHẢO】:\n");
        for (int i = 0; i < contextDocuments.size(); i++) {
            ScoredDocumentDto doc = contextDocuments.get(i);
            userContentBuilder.append(String.format("--- Tài liệu %d: %s ---\n", i + 1, doc.formatCitation()));
            userContentBuilder.append(doc.getContent()).append("\n\n");
        }

        userContentBuilder.append("【CÂU HỎI CỦA HỌC VIÊN】:\n").append(userQuestion);

        String userContent = userContentBuilder.toString();

        // 4. Gọi API theo chuỗi: Gemini (2.5 -> 3.5 -> latest) -> Groq failover
        List<String> geminiModels = collectUniqueModels(
                ragProperties.getGemini().getModel(),
                ragProperties.getGemini().getFallbackModel(),
                ragProperties.getGemini().getSecondaryFallbackModel()
        );
        int thinkingBudget = Math.max(0, ragProperties.getGemini().getThinkingBudget());
        GeminiGenerationResult result = generateWithFailover(
                geminiModels,
                apiKey,
                thinkingBudget,
                systemInstruction,
                userContent,
                maxOutputTokens,
                false,
                imageBytes,
                imageMimeType
        );
        if (result != null) {
            return result;
        }
        return buildFallbackResult(contextDocuments, "Hệ thống AI đang quá tải hoặc gặp gián đoạn tạm thời.");
    }

    /**
     * Bước 1 của Multimodal RAG: dùng GEMINI_REWRITE_API_KEY (thinkingBudget = 0) nhìn ảnh biển báo/sa hình
     * để rút trích mô tả và từ khóa giao thông phục vụ truy vấn RAG.
     */
    public GeminiGenerationResult describeTrafficImage(byte[] imageBytes, String imageMimeType, String userQuestion) {
        if (imageBytes == null || imageBytes.length == 0) {
            return null;
        }
        String resolvedKey = resolveRewriteApiKey();
        if (resolvedKey == null || resolvedKey.isBlank()) {
            return null;
        }

        String systemInstruction = """
                Bạn là chuyên gia nhận diện biển báo giao thông và sa hình đường bộ Việt Nam (QCVN 41:2024/BGTVT).
                Hãy quan sát kỹ hình ảnh và trích xuất ngắn gọn bằng tiếng Việt (tối đa 2-3 câu, dưới 80 từ):
                - Nếu có biển báo: nêu mã biển (ví dụ P.102, P.103a, W.205, R.301...) nếu nhận diện được, hình dáng, màu sắc, ký hiệu và tên/ý nghĩa chính.
                - Nếu là ảnh sa hình/giao lộ: nêu ngắn các phương tiện, hướng đi, đèn tín hiệu hoặc biển báo có trong hình.
                - Nếu ảnh hoàn toàn KHÔNG liên quan đến giao thông/xe cộ/đường bộ, chỉ trả đúng cụm: KHONG_LIEN_QUAN_GIAO_THONG.
                """;
        String prompt = (userQuestion != null && !userQuestion.isBlank())
                ? "Câu hỏi của học viên: " + userQuestion + "\nHãy mô tả nội dung giao thông trong ảnh để hỗ trợ tra cứu luật."
                : "Hãy mô tả nội dung giao thông trong ảnh để hỗ trợ tra cứu luật.";

        List<String> visionModels = collectUniqueModels(
                ragProperties.getGemini().getRewriteModel(),
                ragProperties.getGemini().getModel(),
                "gemini-3.5-flash-lite"
        );
        return tryGeminiChain(visionModels, resolvedKey, 0, systemInstruction, prompt, 220, imageBytes, imageMimeType);
    }

    /**
     * Viết lại câu hỏi đa lượt bằng key riêng (GEMINI_REWRITE_API_KEY), tự failover sang Groq nếu Gemini lỗi.
     */
    public GeminiGenerationResult rewriteQuery(String systemInstruction, String userContent) {
        String resolvedKey = resolveRewriteApiKey();
        List<String> rewriteModels = collectUniqueModels(
                ragProperties.getGemini().getRewriteModel(),
                "gemini-3.5-flash-lite"
        );
        GeminiGenerationResult result = generateWithFailover(
                rewriteModels,
                resolvedKey,
                0,
                systemInstruction,
                userContent,
                256,
                true,
                null,
                null
        );
        if (result == null) {
            throw new IllegalStateException("Cả Gemini Rewrite lẫn Groq đều không khả dụng.");
        }
        return result;
    }

    private GeminiGenerationResult generateWithFailover(
            List<String> geminiModels,
            String geminiApiKey,
            int thinkingBudget,
            String systemInstruction,
            String userContent,
            int maxOutputTokens,
            boolean fastModelFirstOnGroq,
            byte[] imageBytes,
            String imageMimeType
    ) {
        String providerPref = ragProperties.getLlm() != null ? ragProperties.getLlm().getPrimaryProvider() : "gemini";
        boolean groqPrimary = "groq".equalsIgnoreCase(providerPref) && (imageBytes == null || imageBytes.length == 0);

        if (groqPrimary) {
            GeminiGenerationResult groqFirst = tryGroqChain(systemInstruction, userContent, maxOutputTokens, fastModelFirstOnGroq);
            if (groqFirst != null) {
                return groqFirst;
            }
            return tryGeminiChain(geminiModels, geminiApiKey, thinkingBudget, systemInstruction, userContent, maxOutputTokens, imageBytes, imageMimeType);
        }

        GeminiGenerationResult geminiFirst = tryGeminiChain(geminiModels, geminiApiKey, thinkingBudget, systemInstruction, userContent, maxOutputTokens, imageBytes, imageMimeType);
        if (geminiFirst != null) {
            return geminiFirst;
        }
        return tryGroqChain(systemInstruction, userContent, maxOutputTokens, fastModelFirstOnGroq);
    }

    private GeminiGenerationResult tryGeminiChain(
            List<String> geminiModels,
            String geminiApiKey,
            int thinkingBudget,
            String systemInstruction,
            String userContent,
            int maxOutputTokens,
            byte[] imageBytes,
            String imageMimeType
    ) {
        if (geminiApiKey != null && !geminiApiKey.isBlank()) {
            String trimmedKey = geminiApiKey.trim();
            for (String candidateModel : geminiModels) {
                try {
                    return callModel(
                            candidateModel,
                            trimmedKey,
                            buildRequestBody(candidateModel, systemInstruction, userContent, maxOutputTokens, thinkingBudget, imageBytes, imageMimeType)
                    );
                } catch (Exception ex) {
                    log.warn("Gemini model '{}' failed: {}", candidateModel, summarizeError(ex));
                }
            }
        }
        return null;
    }

    private GeminiGenerationResult tryGroqChain(
            String systemInstruction,
            String userContent,
            int maxOutputTokens,
            boolean fastModelFirstOnGroq
    ) {
        String groqKey = ragProperties.getGroq().getApiKey();
        if (groqKey != null && !groqKey.isBlank()) {
            List<String> groqModels = fastModelFirstOnGroq
                    ? collectUniqueModels(ragProperties.getGroq().getFallbackModel(), ragProperties.getGroq().getModel())
                    : collectUniqueModels(ragProperties.getGroq().getModel(), ragProperties.getGroq().getFallbackModel());
            String trimmedGroqKey = groqKey.trim();
            int groqMaxTokens = Math.min(maxOutputTokens, GROQ_SAFE_MAX_TOKENS);
            for (String groqModel : groqModels) {
                try {
                    log.info("Calling Groq model '{}' for RAG generation.", groqModel);
                    return callGroqModel(groqModel, trimmedGroqKey, systemInstruction, userContent, groqMaxTokens);
                } catch (Exception ex) {
                    log.error("Groq model '{}' failed: {}", groqModel, summarizeError(ex));
                }
            }
        }
        return null;
    }

    private List<String> collectUniqueModels(String... candidates) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        if (candidates != null) {
            for (String candidate : candidates) {
                if (candidate != null && !candidate.isBlank()) {
                    set.add(candidate.trim());
                }
            }
        }
        return new ArrayList<>(set);
    }

    String resolveRewriteApiKey() {
        String dedicated = ragProperties.getGemini().getRewriteApiKey();
        if (dedicated != null && !dedicated.isBlank()) {
            return dedicated;
        }
        return ragProperties.getGemini().getApiKey();
    }

    Map<String, Object> buildRequestBody(String modelName, String systemInstruction, String userContent, int maxOutputTokens) {
        return buildRequestBody(modelName, systemInstruction, userContent, maxOutputTokens, ragProperties.getGemini().getThinkingBudget());
    }

    Map<String, Object> buildRequestBody(String modelName, String systemInstruction, String userContent, int maxOutputTokens, int thinkingBudget) {
        return buildRequestBody(modelName, systemInstruction, userContent, maxOutputTokens, thinkingBudget, null, null);
    }

    Map<String, Object> buildRequestBody(
            String modelName,
            String systemInstruction,
            String userContent,
            int maxOutputTokens,
            int thinkingBudget,
            byte[] imageBytes,
            String imageMimeType
    ) {
        Map<String, Object> generationConfig = new LinkedHashMap<>();
        generationConfig.put("maxOutputTokens", maxOutputTokens);
        generationConfig.put("temperature", 0.2);
        generationConfig.put("topP", 0.8);
        if (modelName != null && modelName.contains("2.5")) {
            generationConfig.put("thinkingConfig", Map.of("thinkingBudget", Math.max(0, thinkingBudget)));
        } else if (modelName != null && (modelName.contains("3.") || modelName.contains("4.") || modelName.contains("-latest"))) {
            generationConfig.put("thinkingConfig", Map.of("thinkingLevel", resolveThinkingLevel(thinkingBudget)));
        }

        List<Map<String, Object>> userParts = new ArrayList<>();
        if (imageBytes != null && imageBytes.length > 0) {
            String safeMime = (imageMimeType != null && !imageMimeType.isBlank()) ? imageMimeType.trim() : "image/jpeg";
            userParts.add(Map.of(
                    "inlineData", Map.of(
                            "mimeType", safeMime,
                            "data", java.util.Base64.getEncoder().encodeToString(imageBytes)
                    )
            ));
        }
        userParts.add(Map.of("text", userContent));

        return Map.of(
                "contents", List.of(
                        Map.of("role", "user", "parts", userParts)
                ),
                "systemInstruction", Map.of(
                        "parts", List.of(Map.of("text", systemInstruction))
                ),
                "generationConfig", generationConfig
        );
    }

    static String resolveThinkingLevel(int thinkingBudget) {
        if (thinkingBudget <= 0) {
            return "minimal";
        }
        if (thinkingBudget <= 1024) {
            return "low";
        }
        if (thinkingBudget <= 4096) {
            return "medium";
        }
        return "high";
    }

    private GeminiGenerationResult callModel(String modelName, String apiKey, Map<String, Object> requestBody) {
        byte[] responseBytes = restClient.post()
                .uri("/models/{model}:generateContent", modelName)
                .header("x-goog-api-key", apiKey)
                .body(requestBody)
                .retrieve()
                .body(byte[].class);

        String responseString = responseBytes != null ? new String(responseBytes, StandardCharsets.UTF_8) : "";
        GeminiGenerationResult parsed = parseGeminiResponse(responseString);
        parsed.setProvider("GEMINI");
        parsed.setModelUsed(modelName);
        return parsed;
    }

    private GeminiGenerationResult callGroqModel(
            String modelName,
            String apiKey,
            String systemInstruction,
            String userContent,
            int maxTokens
    ) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", modelName);
        body.put("messages", List.of(
                Map.of("role", "system", "content", systemInstruction),
                Map.of("role", "user", "content", userContent)
        ));
        body.put("temperature", 0.2);
        body.put("top_p", 0.8);
        body.put("max_tokens", maxTokens);

        byte[] responseBytes = groqRestClient.post()
                .uri("/chat/completions")
                .header("Authorization", "Bearer " + apiKey)
                .body(body)
                .retrieve()
                .body(byte[].class);

        String responseString = responseBytes != null ? new String(responseBytes, StandardCharsets.UTF_8) : "";
        GeminiGenerationResult parsed = parseOpenAICompatibleResponse(responseString);
        parsed.setProvider("GROQ");
        parsed.setModelUsed(modelName);
        return parsed;
    }

    GeminiGenerationResult parseOpenAICompatibleResponse(String responseJson) {
        try {
            JsonNode root = objectMapper.readTree(responseJson);
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                throw new IllegalStateException("Groq không trả về choice hợp lệ.");
            }
            JsonNode firstChoice = choices.get(0);
            String finishReason = firstChoice.path("finish_reason").asText("UNKNOWN");
            String rawContent = firstChoice.path("message").path("content").asText("");
            String text = normalizeOutputText(stripThinkTags(rawContent));
            if (text.isBlank()) {
                throw new IllegalStateException("Groq trả về nội dung rỗng (finish_reason=" + finishReason + ").");
            }

            JsonNode usage = root.path("usage");
            int promptTokens = usage.path("prompt_tokens").asInt(0);
            int completionTokens = usage.path("completion_tokens").asInt(0);
            int totalTokens = usage.path("total_tokens").asInt(promptTokens + completionTokens);

            log.info("Groq response finishReason={}, promptTokens={}, completionTokens={}, totalTokens={}, chars={}",
                    finishReason, promptTokens, completionTokens, totalTokens, text.length());

            return GeminiGenerationResult.builder()
                    .answerText(text)
                    .promptTokens(promptTokens)
                    .completionTokens(completionTokens)
                    .totalTokens(totalTokens)
                    .isFallback(false)
                    .provider("GROQ")
                    .build();
        } catch (Exception e) {
            log.error("Failed to parse Groq response JSON: {}", e.getMessage());
            throw new RuntimeException("Lỗi cấu trúc phản hồi từ Groq LLM", e);
        }
    }

    static String stripThinkTags(String text) {
        if (text == null) {
            return "";
        }
        return text.replaceAll("(?s)<think>.*?</think>", "").trim();
    }

    static String normalizeOutputText(String text) {
        if (text == null) {
            return "";
        }
        return text.replaceAll("(?m)^\\s*-\\s+-\\s+", "- ").trim();
    }

    private String summarizeError(Exception ex) {
        if (ex instanceof RestClientResponseException httpEx) {
            String body = httpEx.getResponseBodyAsString();
            String compactBody = body != null ? body.replaceAll("\\s+", " ").trim() : "";
            if (compactBody.length() > 300) {
                compactBody = compactBody.substring(0, 300) + "...";
            }
            return "HTTP " + httpEx.getStatusCode().value() + (compactBody.isEmpty() ? "" : ": " + compactBody);
        }
        return ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
    }

    GeminiGenerationResult parseGeminiResponse(String responseJson) {
        try {
            JsonNode root = objectMapper.readTree(responseJson);
            JsonNode candidatesNode = root.path("candidates");
            if (!candidatesNode.isArray() || candidatesNode.isEmpty()) {
                throw new IllegalStateException("Gemini không trả về candidate hợp lệ (có thể bị chặn bởi bộ lọc an toàn).");
            }
            JsonNode firstCandidate = candidatesNode.get(0);
            String finishReason = firstCandidate.path("finishReason").asText("UNKNOWN");
            JsonNode partsNode = firstCandidate.path("content").path("parts");
            if (!partsNode.isArray() || partsNode.isEmpty()) {
                throw new IllegalStateException("Gemini trả về nội dung rỗng (finishReason=" + finishReason + ").");
            }

            StringBuilder textBuilder = new StringBuilder();
            for (JsonNode part : partsNode) {
                if (part.path("thought").asBoolean(false)) {
                    continue;
                }
                String partText = part.path("text").asText("");
                if (!partText.isEmpty()) {
                    textBuilder.append(partText);
                }
            }
            String text = textBuilder.toString().trim();

            JsonNode usageNode = root.path("usageMetadata");
            int promptTokens = usageNode.path("promptTokenCount").asInt(0);
            int completionTokens = usageNode.path("candidatesTokenCount").asInt(0);
            int thoughtsTokens = usageNode.path("thoughtsTokenCount").asInt(0);
            int totalTokens = usageNode.path("totalTokenCount").asInt(promptTokens + completionTokens + thoughtsTokens);

            log.info("Gemini response finishReason={}, promptTokens={}, candidatesTokens={}, thoughtsTokens={}, totalTokens={}, chars={}",
                    finishReason, promptTokens, completionTokens, thoughtsTokens, totalTokens, text.length());

            boolean blockedOrTruncated = text.isBlank()
                    || (("RECITATION".equalsIgnoreCase(finishReason) || "SAFETY".equalsIgnoreCase(finishReason)) && text.length() < 200)
                    || ("MAX_TOKENS".equalsIgnoreCase(finishReason) && text.length() < 120);
            if (blockedOrTruncated) {
                throw new IllegalStateException("Gemini phản hồi bị cắt/chặn sớm (finishReason=" + finishReason + ", chars=" + text.length() + ").");
            }

            return GeminiGenerationResult.builder()
                    .answerText(normalizeOutputText(text))
                    .promptTokens(promptTokens)
                    .completionTokens(completionTokens)
                    .totalTokens(totalTokens)
                    .isFallback(false)
                    .provider("GEMINI")
                    .build();
        } catch (Exception e) {
            log.error("Failed to parse Gemini response JSON: {}", e.getMessage());
            throw new RuntimeException("Lỗi cấu trúc phản hồi từ Gemini LLM", e);
        }
    }

    private GeminiGenerationResult buildFallbackResult(List<ScoredDocumentDto> contextDocuments, String note) {
        StringBuilder sb = new StringBuilder();
        sb.append(note).append("\n\nDưới đây là các căn cứ quy định pháp luật được trích xuất trực tiếp liên quan đến câu hỏi của bạn:\n\n");
        for (int i = 0; i < Math.min(3, contextDocuments.size()); i++) {
            ScoredDocumentDto doc = contextDocuments.get(i);
            sb.append(String.format("📌 **%s**:\n%s\n\n", doc.formatCitation(), doc.getContent()));
        }

        return GeminiGenerationResult.builder()
                .answerText(sb.toString())
                .promptTokens(0)
                .completionTokens(0)
                .totalTokens(0)
                .isFallback(true)
                .provider("FALLBACK")
                .build();
    }
}
