package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.dto.ChatTurnDto;
import com.dts.dts_learning_intelligence.rag.dto.GeminiGenerationResult;
import com.dts.dts_learning_intelligence.rag.dto.QueryRewriteResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
@RequiredArgsConstructor
@Slf4j
public class QueryRewriteService {

    static final int MAX_RECENT_TURNS = 6;
    static final int MAX_ASSISTANT_CHARS = 400;

    private static final String REWRITE_SYSTEM_INSTRUCTION = """
            Bạn là bộ viết lại câu hỏi (Query Rewriter) cho hệ thống tra cứu pháp luật giao thông đường bộ Việt Nam.
            Dựa vào lịch sử hội thoại gần nhất và câu hỏi mới nhất của học viên, hãy viết lại câu hỏi mới thành MỘT câu hỏi tiếng Việt độc lập, đầy đủ chủ ngữ và đối tượng để có thể tra cứu văn bản luật mà không cần đọc lại lịch sử.

            QUY TẮC:
            1. CHỈ trả về duy nhất câu hỏi đã viết lại, không giải thích, không thêm lời chào hay dấu ngoặc kép.
            2. Nếu câu hỏi mới đã đầy đủ ý và không phụ thuộc ngữ cảnh trước, giữ nguyên ý chính của câu hỏi mới.
            3. Nếu câu hỏi mới chứa nhiều ý (hoặc hỏi tiếp nối "còn xe máy thì sao?", "mức phạt thế nào?"), phải giữ đủ các ý cần tra cứu.
            4. Không bịa thêm thông tin ngoài lịch sử và câu hỏi mới.
            """;

    private final GeminiLLMClient geminiLLMClient;

    public String rewriteIfNeeded(String latestMessage, List<ChatTurnDto> conversationHistory) {
        return rewriteWithUsage(latestMessage, conversationHistory).query();
    }

    /**
     * Viết lại câu hỏi nối tiếp thành câu độc lập và trả kèm tổng token tiêu thụ cho mục đích kế toán quota.
     */
    public QueryRewriteResult rewriteWithUsage(String latestMessage, List<ChatTurnDto> conversationHistory) {
        if (latestMessage == null || latestMessage.isBlank() || conversationHistory == null || conversationHistory.isEmpty()) {
            return QueryRewriteResult.unchanged(latestMessage);
        }

        List<ChatTurnDto> recentTurns = conversationHistory.stream()
                .filter(turn -> turn != null && turn.getContent() != null && !turn.getContent().isBlank())
                .toList();
        if (recentTurns.isEmpty()) {
            return QueryRewriteResult.unchanged(latestMessage);
        }

        int fromIndex = Math.max(0, recentTurns.size() - MAX_RECENT_TURNS);
        List<ChatTurnDto> window = recentTurns.subList(fromIndex, recentTurns.size());

        StringBuilder prompt = new StringBuilder("【LỊCH SỬ HỘI THOẠI GẦN NHẤT】:\n");
        for (ChatTurnDto turn : window) {
            boolean isAssistant = "assistant".equalsIgnoreCase(turn.getRole());
            String roleLabel = isAssistant ? "Trợ lý" : "Học viên";
            String content = turn.getContent().trim();
            if (isAssistant && content.length() > MAX_ASSISTANT_CHARS) {
                content = content.substring(0, MAX_ASSISTANT_CHARS) + "...";
            }
            prompt.append(roleLabel).append(": ").append(content).append('\n');
        }
        prompt.append("\n【CÂU HỎI MỚI CỦA HỌC VIÊN】:\n").append(latestMessage.trim());

        try {
            GeminiGenerationResult result = geminiLLMClient.rewriteQuery(REWRITE_SYSTEM_INSTRUCTION, prompt.toString());
            int tokensUsed = Math.max(0, result.getTotalTokens());
            String rewritten = result.getAnswerText() != null ? result.getAnswerText().trim() : "";
            if (rewritten.isEmpty() || rewritten.length() > 500) {
                log.warn("Query rewrite returned empty/oversized text (len={}), falling back to original message.", rewritten.length());
                return new QueryRewriteResult(latestMessage, tokensUsed, false);
            }
            log.info("Query rewritten from '{}' -> '{}' (tokens={})", latestMessage, rewritten, tokensUsed);
            return new QueryRewriteResult(rewritten, tokensUsed, !rewritten.equals(latestMessage.trim()));
        } catch (Exception ex) {
            log.warn("Query rewrite failed ({}), falling back to original message.", ex.getMessage());
            return QueryRewriteResult.unchanged(latestMessage);
        }
    }
}
