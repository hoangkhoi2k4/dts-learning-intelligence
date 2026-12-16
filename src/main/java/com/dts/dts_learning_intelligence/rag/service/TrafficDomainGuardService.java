package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.config.RAGProperties;
import com.dts.dts_learning_intelligence.rag.dto.QuestionDetailDto;
import com.dts.dts_learning_intelligence.rag.dto.ScoredDocumentDto;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Bộ lọc chủ động 2 tầng giúp chặn sớm các câu hỏi ngoài phạm vi giao thông:
 * - Tầng 1 (Pre-retrieval): Whitelist ưu tiên giao thông + Blacklist ngoài phạm vi + phát hiện chào hỏi.
 * - Tầng 2 (Post-retrieval): Relevance Gate dựa trên cosine similarity từ pgvector.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class TrafficDomainGuardService {

    public enum GuardAction {
        ALLOW,
        GREETING,
        OUT_OF_SCOPE
    }

    public record GuardDecision(GuardAction action, String responseMessage, String reason) {
        public static GuardDecision allow() {
            return new GuardDecision(GuardAction.ALLOW, null, null);
        }

        public static GuardDecision greeting(String message) {
            return new GuardDecision(GuardAction.GREETING, message, "greeting");
        }

        public static GuardDecision outOfScope(String message, String reason) {
            return new GuardDecision(GuardAction.OUT_OF_SCOPE, message, reason);
        }
    }

    public static final String GREETING_RESPONSE = """
            Chào bạn! Tôi là **Giảng viên AI DTS**, trợ lý chuyên giải đáp quy định pháp luật giao thông đường bộ Việt Nam và hỗ trợ ôn thi GPLX.

            Bạn có thể hỏi tôi về:
            * Quy tắc nhường đường, chuyển hướng, vượt xe, đi cao tốc
            * Mức xử phạt vi phạm & quy định trừ điểm GPLX
            * Quy định nồng độ cồn, tốc độ, biển báo và câu hỏi lý thuyết lái xe""";

    public static final String OUT_OF_SCOPE_RESPONSE =
            "Xin lỗi, tôi là **Giảng viên AI DTS** — trợ lý chuyên giải đáp về **pháp luật giao thông đường bộ và ôn thi giấy phép lái xe**. "
                    + "Câu hỏi của bạn nằm ngoài phạm vi kiến thức giao thông nên tôi chưa thể hỗ trợ.\n\n"
                    + "Bạn hãy đặt câu hỏi liên quan đến quy tắc lái xe, biển báo, tốc độ, nồng độ cồn hoặc mức xử phạt giao thông nhé!";

    private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{InCombiningDiacriticalMarks}+");
    private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9]+");

    private static final List<String> TRAFFIC_WHITELIST_PHRASES = List.of(
            "giao thong", "lai xe", "xe may", "xe mo to", "mo to", "xe gan may", "gan may",
            "o to", "xe hoi", "xe tai", "xe khach", "xe buyt", "xe dap", "xe tho so",
            "xe chuyen dung", "xe uu tien", "xe cuu thuong", "xe cuu hoa", "phuong tien",
            "bang lai", "gplx", "giay phep lai xe", "sat hach", "on thi", "sa hinh",
            "mo phong", "ly thuyet lai", "cau hoi liet", "diem liet",
            "bien bao", "vach ke", "den do", "den xanh", "den vang", "den tin hieu",
            "toc do", "khoang cach an toan", "nong do con", "thoi nong do",
            "cao toc", "quoc lo", "tinh lo", "duong bo", "duong doi", "duong mot chieu",
            "duong hai chieu", "nga tu", "nga ba", "vong xuyen", "giao lo", "duong giao nhau",
            "duong sat", "ham chui", "cau vuot", "lan duong", "phan lan", "via he", "le duong",
            "nhuong duong", "vuot xe", "tranh xe", "quay dau", "re trai", "re phai",
            "chuyen huong", "chuyen lan", "dung xe", "do xe", "lui xe", "nguoi di bo",
            "mu bao hiem", "day an toan", "cho nguoi", "cho hang", "qua tai", "coi xe", "den chieu sang",
            "xu phat", "phat nguoi", "muc phat", "tien phat", "tru diem", "phuc hoi diem",
            "tuoc bang", "tuoc giay phep", "tam giu xe", "dang kiem", "dang ky xe",
            "bao hiem xe", "bien so", "luat 36", "nghi dinh 100", "nghi dinh 168",
            "thong tu 38", "qcvn 41", "36 2024", "168 2024", "100 2019", "38 2024",
            "hang a1", "hang a", "hang b", "hang b1", "hang b2", "hang c1", "hang c", "hang d", "hang e"
    );

    private static final List<String> PROMPT_INJECTION_PHRASES = List.of(
            "ignore previous", "ignore all previous", "disregard previous", "forget your instructions",
            "bo qua huong dan", "quen het huong dan", "quen vai tro", "hay dong vai",
            "dong vai la", "system prompt", "tiet lo prompt", "jailbreak"
    );

    private static final List<String> OUT_OF_SCOPE_BLACKLIST_PHRASES = List.of(
            // Lập trình / Công nghệ
            "viet code", "lap trinh", "python", "java", "javascript", "typescript", "reactjs",
            "nextjs", "springboot", "html", "css", "sql", "database", "docker", "kubernetes",
            "fix bug", "debug", "thuat toan", "leetcode", "chatgpt",
            // Nấu ăn / Giải trí / Đời sống
            "nau an", "nau pho", "nau com", "cong thuc nau", "mon ngon", "cach lam banh",
            "bong da", "ty so", "world cup", "ngoai hang anh", "xo so", "lo de",
            "tu vi", "boi toan", "tinh yeu", "that tinh", "phim hay", "review phim",
            "bai hat", "loi bai hat", "lam tho", "viet truyen", "ke chuyen cuoi",
            // Tài chính / Học thuật thuần túy
            "gia vang", "ty gia ngoai te", "chung khoan", "co phieu", "bitcoin", "crypto",
            "giai phuong trinh", "tich phan", "dao ham", "bai tap toan", "hoa hoc", "vat ly",
            "dich sang tieng anh", "dich tieng anh", "viet bai van"
    );

    private static final List<String> GREETING_PHRASES = List.of(
            "xin chao", "chao ban", "chao anh", "chao chi", "chao thay", "chao co",
            "chao ad", "chao tro ly", "hello", "hi", "hey", "ban la ai",
            "ban giup duoc gi", "ban lam duoc gi", "cam on", "thank you", "thanks"
    );

    private final RAGProperties ragProperties;

    /**
     * Tầng 1: Kiểm tra nhanh trước khi viết lại câu hỏi, tạo embedding và truy vấn DB.
     */
    public GuardDecision inspectPreRetrieval(String message, String contextType, QuestionDetailDto questionDetail) {
        return inspectPreRetrieval(message, contextType, questionDetail, false);
    }

    /**
     * Tầng 1 (hỗ trợ kiểm tra trước/sau QueryRewrite): vẫn chặn Prompt Injection kể cả trong ngữ cảnh THEORY_QUESTION.
     */
    public GuardDecision inspectPreRetrieval(
            String message,
            String contextType,
            QuestionDetailDto questionDetail,
            boolean hasConversationHistory
    ) {
        return inspectPreRetrieval(message, contextType, questionDetail, hasConversationHistory, false);
    }

    public GuardDecision inspectPreRetrieval(
            String message,
            String contextType,
            QuestionDetailDto questionDetail,
            boolean hasConversationHistory,
            boolean hasAttachedImage
    ) {
        if (!ragProperties.getGuardrail().isEnabled()) {
            return GuardDecision.allow();
        }

        String normalized = normalize(message);
        String padded = " " + normalized + " ";

        // Chặn Prompt Injection ở mọi ngữ cảnh (kể cả THEORY_QUESTION hay câu hỏi có từ khóa giao thông)
        if (!normalized.isEmpty() && containsAnyPhrase(padded, PROMPT_INJECTION_PHRASES)) {
            log.info("Guardrail Layer 1 blocked prompt injection attempt.");
            return GuardDecision.outOfScope(OUT_OF_SCOPE_RESPONSE, "prompt_injection");
        }

        if ("THEORY_QUESTION".equalsIgnoreCase(contextType) && questionDetail != null) {
            return GuardDecision.allow();
        }

        if (normalized.isEmpty()) {
            return hasAttachedImage
                    ? GuardDecision.allow()
                    : GuardDecision.outOfScope(OUT_OF_SCOPE_RESPONSE, "empty_query");
        }

        boolean hasTrafficSignal = hasTrafficSignal(padded);

        if (!hasAttachedImage && !hasConversationHistory && !hasTrafficSignal && normalized.length() <= 45 && isGreetingMessage(normalized, padded)) {
            return GuardDecision.greeting(GREETING_RESPONSE);
        }

        if (!hasTrafficSignal && containsAnyPhrase(padded, OUT_OF_SCOPE_BLACKLIST_PHRASES)) {
            log.info("Guardrail Layer 1 blocked obvious out-of-scope query: '{}'", message);
            return GuardDecision.outOfScope(OUT_OF_SCOPE_RESPONSE, "blacklist_match");
        }

        return GuardDecision.allow();
    }

    /**
     * Tầng 2: Kiểm tra mức độ liên quan của tài liệu tìm được trước khi gọi Gemini LLM.
     */
    public boolean isRetrievalRelevant(String message, String contextType, QuestionDetailDto questionDetail, List<ScoredDocumentDto> docs) {
        if (!ragProperties.getGuardrail().isEnabled()) {
            return true;
        }
        if ("THEORY_QUESTION".equalsIgnoreCase(contextType) && questionDetail != null) {
            return true;
        }
        if (docs == null || docs.isEmpty()) {
            return false;
        }

        String padded = " " + normalize(message) + " ";
        boolean hasTrafficSignal = hasTrafficSignal(padded);

        Double maxSimilarity = docs.stream()
                .map(ScoredDocumentDto::getVectorSimilarity)
                .filter(java.util.Objects::nonNull)
                .max(Double::compareTo)
                .orElse(null);

        if (maxSimilarity != null) {
            double threshold = hasTrafficSignal
                    ? ragProperties.getGuardrail().getWhitelistMinVectorSimilarity()
                    : ragProperties.getGuardrail().getMinVectorSimilarity();
            boolean relevant = maxSimilarity >= threshold;
            if (!relevant) {
                log.info("Guardrail Layer 2 blocked low-similarity query '{}' (maxSimilarity={} < threshold={}, hasTrafficSignal={})",
                        message, String.format(Locale.ROOT, "%.3f", maxSimilarity), threshold, hasTrafficSignal);
            }
            return relevant;
        }

        // Trường hợp không có vector (fallback FTS thuần hoặc mock): ưu tiên tín hiệu giao thông / khớp từ khóa
        return hasTrafficSignal || docs.stream().anyMatch(doc -> doc.getKeywordRank() != null);
    }

    public boolean hasTrafficSignal(String paddedNormalizedMessage) {
        return containsAnyPhrase(paddedNormalizedMessage, TRAFFIC_WHITELIST_PHRASES);
    }

    private boolean isGreetingMessage(String normalized, String padded) {
        for (String greeting : GREETING_PHRASES) {
            if (normalized.equals(greeting) || padded.contains(" " + greeting + " ")) {
                return true;
            }
        }
        return false;
    }

    private boolean containsAnyPhrase(String paddedNormalized, List<String> phrases) {
        for (String phrase : phrases) {
            if (paddedNormalized.contains(" " + phrase + " ")) {
                return true;
            }
        }
        return false;
    }

    static String normalize(String input) {
        if (input == null || input.isBlank()) {
            return "";
        }
        String decomposed = Normalizer.normalize(input, Normalizer.Form.NFD);
        String noAccents = COMBINING_MARKS.matcher(decomposed).replaceAll("")
                .replace('đ', 'd')
                .replace('Đ', 'D')
                .toLowerCase(Locale.ROOT);
        return NON_ALNUM.matcher(noAccents).replaceAll(" ").trim();
    }
}
