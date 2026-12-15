package com.dts.dts_learning_intelligence.rag.dto;

/**
 * Kết quả viết lại truy vấn đa lượt kèm tổng số token tiêu thụ.
 */
public record QueryRewriteResult(String query, int totalTokens, boolean rewritten) {

    public static QueryRewriteResult unchanged(String query) {
        return new QueryRewriteResult(query, 0, false);
    }
}
