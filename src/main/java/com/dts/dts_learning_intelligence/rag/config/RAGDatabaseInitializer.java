package com.dts.dts_learning_intelligence.rag.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@Order(1)
@RequiredArgsConstructor
@Slf4j
public class RAGDatabaseInitializer implements CommandLineRunner {

    private final JdbcTemplate jdbcTemplate;
    private final RAGProperties ragProperties;

    @Override
    public void run(String... args) {
        if (!ragProperties.isEnabled()) {
            return;
        }

        try {
            // 1. Kiểm tra xem PostgreSQL có sẵn extension vector không trước khi kích hoạt
            Boolean hasVectorExtension = jdbcTemplate.queryForObject(
                    "SELECT EXISTS(SELECT 1 FROM pg_available_extensions WHERE name = 'vector')",
                    Boolean.class
            );

            if (Boolean.TRUE.equals(hasVectorExtension)) {
                jdbcTemplate.execute("CREATE EXTENSION IF NOT EXISTS vector;");
                log.info("pgvector extension is available and enabled.");
            } else {
                log.info("PostgreSQL host does not have pgvector installed. Operating in native Full-Text Search mode (no extension required).");
            }

            // 2. Tự động kiểm tra và tạo cột/index Full-Text Search nếu bảng đã được Hibernate tạo
            jdbcTemplate.execute("""
                DO $$
                BEGIN
                    IF EXISTS (SELECT FROM information_schema.tables WHERE table_name = 'legal_knowledge_chunk') THEN
                        ALTER TABLE legal_knowledge_chunk ADD COLUMN IF NOT EXISTS content_tsv TSVECTOR;
                        UPDATE legal_knowledge_chunk SET content_tsv = to_tsvector('simple', content) WHERE content_tsv IS NULL;
                        CREATE INDEX IF NOT EXISTS idx_legal_knowledge_tsv ON legal_knowledge_chunk USING gin(content_tsv);
                    END IF;
                END $$;
            """);

            // 3. Tự động chuẩn hóa cột embedding (TEXT -> VECTOR(1024)), tạo cột embedding_gemini (1024-dim) và Vector HNSW Index nếu có extension vector
            jdbcTemplate.execute("""
                DO $$
                BEGIN
                    IF EXISTS (SELECT FROM information_schema.tables WHERE table_name = 'legal_knowledge_chunk') THEN
                        IF EXISTS (
                            SELECT 1 FROM information_schema.columns
                            WHERE table_name = 'legal_knowledge_chunk'
                              AND column_name = 'embedding'
                              AND udt_name <> 'vector'
                        ) THEN
                            BEGIN
                                ALTER TABLE legal_knowledge_chunk
                                ALTER COLUMN embedding TYPE VECTOR(1024)
                                USING CASE
                                    WHEN embedding IS NULL OR btrim(embedding) = '' THEN NULL
                                    ELSE btrim(embedding)::vector
                                END;
                            EXCEPTION WHEN OTHERS THEN
                                NULL;
                            END;
                        END IF;
                        BEGIN
                            CREATE INDEX IF NOT EXISTS idx_legal_knowledge_embedding 
                            ON legal_knowledge_chunk USING hnsw (embedding vector_cosine_ops);
                        EXCEPTION WHEN OTHERS THEN
                            -- Bỏ qua nếu cột embedding chưa có dữ liệu hoặc kiểu dữ liệu đang cập nhật
                            NULL;
                        END;
                        BEGIN
                            ALTER TABLE legal_knowledge_chunk ADD COLUMN IF NOT EXISTS embedding_gemini VECTOR(1024);
                        EXCEPTION WHEN OTHERS THEN
                            -- Bỏ qua nếu pgvector chưa khả dụng hoặc cột đang cập nhật
                            NULL;
                        END;
                        BEGIN
                            CREATE INDEX IF NOT EXISTS idx_legal_knowledge_embedding_gemini
                            ON legal_knowledge_chunk USING hnsw (embedding_gemini vector_cosine_ops);
                        EXCEPTION WHEN OTHERS THEN
                            -- Bỏ qua nếu index HNSW chưa tạo được; ALTER TABLE phía trên vẫn được giữ nguyên
                            NULL;
                        END;
                    END IF;
                END $$;
            """);

            // 4. Đảm bảo cột gia hạn lượt (bonus_queries) và chỉ mục cho quản lý AI & lịch sử chat
            jdbcTemplate.execute("""
                DO $$
                BEGIN
                    IF EXISTS (SELECT FROM information_schema.tables WHERE table_name = 'user_rag_usage') THEN
                        ALTER TABLE user_rag_usage ADD COLUMN IF NOT EXISTS bonus_queries INT NOT NULL DEFAULT 0;
                        ALTER TABLE user_rag_usage ADD COLUMN IF NOT EXISTS bonus_note VARCHAR(255);
                        CREATE INDEX IF NOT EXISTS idx_user_rag_usage_only_date
                        ON user_rag_usage (usage_date, query_count DESC);
                    END IF;
                    IF EXISTS (SELECT FROM information_schema.tables WHERE table_name = 'rag_chat_history') THEN
                        CREATE INDEX IF NOT EXISTS idx_rag_chat_history_user_time
                        ON rag_chat_history (user_id, created_at DESC);
                    END IF;
                    IF EXISTS (SELECT FROM information_schema.tables WHERE table_name = 'user_ai_restriction') THEN
                        CREATE INDEX IF NOT EXISTS idx_user_ai_restriction_active
                        ON user_ai_restriction (active, expires_at);
                    END IF;
                    IF EXISTS (SELECT FROM information_schema.tables WHERE table_name = 'rag_evaluation_run') THEN
                        CREATE INDEX IF NOT EXISTS idx_rag_eval_run_created
                        ON rag_evaluation_run (created_at DESC);
                    END IF;
                END $$;
            """);

            log.info("RAG database initialization completed successfully.");
        } catch (Exception e) {
            log.warn("Notice during RAG database initialization: {}. (System will continue to operate)", e.getMessage());
        }
    }
}
