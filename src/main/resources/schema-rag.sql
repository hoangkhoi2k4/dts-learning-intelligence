-- ====================================================================
-- Script khởi tạo hạ tầng RAG cho dts-learning-intelligence
-- Bảng tri thức pháp luật giao thông & Bảng quản lý hạn mức Token/Quota
-- ====================================================================

-- 1. Kích hoạt extension pgvector
CREATE EXTENSION IF NOT EXISTS vector;

-- 2. Bảng lưu trữ tri thức pháp luật giao thông
CREATE TABLE IF NOT EXISTS legal_knowledge_chunk (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    document_title VARCHAR(500) NOT NULL,
    document_number VARCHAR(100),       -- Ví dụ: 36/2024/QH15, 100/2019/ND-CP
    chapter VARCHAR(100),
    article VARCHAR(50),                -- Điều
    clause VARCHAR(50),                 -- Khoản
    point VARCHAR(50),                  -- Điểm
    content TEXT NOT NULL,
    metadata JSONB,                     -- { "loai_phuong_tien": "xe_may", "hanh_vi": "chay_qua_toc_do" }
    embedding VECTOR,                   -- Vector embedding (1024-dim BGE-M3)
    embedding_gemini VECTOR(1024),      -- Vector embedding dự phòng (1024-dim gemini-embedding-001)
    validity_status VARCHAR(50) DEFAULT 'VALID', -- VALID, EXPIRED, AMENDED
    created_at TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP
);

ALTER TABLE legal_knowledge_chunk ADD COLUMN IF NOT EXISTS embedding_gemini VECTOR(1024);

-- Index tìm kiếm vector Cosine Distance
CREATE INDEX IF NOT EXISTS idx_legal_knowledge_embedding 
ON legal_knowledge_chunk USING hnsw (embedding vector_cosine_ops);

CREATE INDEX IF NOT EXISTS idx_legal_knowledge_embedding_gemini
ON legal_knowledge_chunk USING hnsw (embedding_gemini vector_cosine_ops);

-- Cột và Index Full-Text Search
ALTER TABLE legal_knowledge_chunk ADD COLUMN IF NOT EXISTS content_tsv TSVECTOR;
UPDATE legal_knowledge_chunk SET content_tsv = to_tsvector('simple', content) WHERE content_tsv IS NULL;
CREATE INDEX IF NOT EXISTS idx_legal_knowledge_tsv ON legal_knowledge_chunk USING gin(content_tsv);

-- 3. Bảng quản lý hạn mức sử dụng Token theo từng học viên
CREATE TABLE IF NOT EXISTS user_rag_usage (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL,
    usage_date DATE NOT NULL,
    query_count INT DEFAULT 0,
    bonus_queries INT NOT NULL DEFAULT 0,
    bonus_note VARCHAR(255),
    total_tokens_consumed INT DEFAULT 0,
    last_requested_at TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_user_rag_usage UNIQUE(user_id, usage_date)
);
ALTER TABLE user_rag_usage ADD COLUMN IF NOT EXISTS bonus_queries INT NOT NULL DEFAULT 0;
ALTER TABLE user_rag_usage ADD COLUMN IF NOT EXISTS bonus_note VARCHAR(255);
CREATE INDEX IF NOT EXISTS idx_user_rag_usage_date ON user_rag_usage(user_id, usage_date);
CREATE INDEX IF NOT EXISTS idx_user_rag_usage_only_date ON user_rag_usage(usage_date, query_count DESC);

-- 4. Bảng lưu lịch sử hỏi đáp Trợ lý AI theo từng câu hỏi của học viên
CREATE TABLE IF NOT EXISTS rag_chat_history (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL,
    question TEXT NOT NULL,
    answer TEXT NOT NULL,
    sources JSONB,
    context_type VARCHAR(30) DEFAULT 'GENERAL',
    context_ref_id VARCHAR(100),
    is_fallback BOOLEAN DEFAULT FALSE,
    created_at TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_rag_chat_history_user_time
    ON rag_chat_history (user_id, created_at DESC);

-- 5. Bảng quản lý khóa quyền sử dụng AI của học viên
CREATE TABLE IF NOT EXISTS user_ai_restriction (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL,
    restriction_type VARCHAR(20) NOT NULL,
    reason VARCHAR(500),
    locked_by UUID,
    locked_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    expires_at TIMESTAMPTZ,
    unlocked_at TIMESTAMPTZ,
    unlocked_by UUID,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    CONSTRAINT uk_user_ai_restriction_user UNIQUE(user_id)
);
CREATE INDEX IF NOT EXISTS idx_user_ai_restriction_active
    ON user_ai_restriction (active, expires_at);

-- 6. Bảng lưu lịch sử chạy đánh giá tự động hệ thống RAG
CREATE TABLE IF NOT EXISTS rag_evaluation_run (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    mode VARCHAR(30) NOT NULL,
    total_cases INT NOT NULL,
    passed_cases INT NOT NULL,
    hit_rate_at_k DOUBLE PRECISION NOT NULL,
    mean_reciprocal_rank DOUBLE PRECISION NOT NULL,
    guardrail_accuracy DOUBLE PRECISION NOT NULL,
    citation_valid_rate DOUBLE PRECISION,
    fallback_rate DOUBLE PRECISION,
    avg_latency_ms BIGINT NOT NULL,
    details_json JSONB,
    triggered_by UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_rag_eval_run_created
    ON rag_evaluation_run (created_at DESC);
