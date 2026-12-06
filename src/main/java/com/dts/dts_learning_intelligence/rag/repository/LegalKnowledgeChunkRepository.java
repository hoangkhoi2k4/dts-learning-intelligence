package com.dts.dts_learning_intelligence.rag.repository;

import com.dts.dts_learning_intelligence.rag.entity.LegalKnowledgeChunk;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface LegalKnowledgeChunkRepository extends JpaRepository<LegalKnowledgeChunk, UUID> {

    interface VectorSearchHit {
        UUID getId();
        String getDocumentTitle();
        String getDocumentNumber();
        String getChapter();
        String getArticle();
        String getClause();
        String getPoint();
        String getContent();
        String getValidityStatus();
        Double getSimilarity();
    }

    List<LegalKnowledgeChunk> findByValidityStatus(String validityStatus);

    @Query(value = """
            SELECT id, document_title AS documentTitle, document_number AS documentNumber,
                   chapter, article, clause, point, content, validity_status AS validityStatus,
                   (1.0 - (embedding <=> cast(:queryVector as vector))) AS similarity
            FROM legal_knowledge_chunk
            WHERE validity_status = 'VALID'
              AND embedding IS NOT NULL
            ORDER BY embedding <=> cast(:queryVector as vector)
            LIMIT :topK
            """, nativeQuery = true)
    List<VectorSearchHit> searchSimilarVectorsWithScore(@Param("queryVector") String queryVector, @Param("topK") int topK);

    @Query(value = """
            SELECT id, document_title AS documentTitle, document_number AS documentNumber,
                   chapter, article, clause, point, content, validity_status AS validityStatus,
                   (1.0 - (embedding_gemini <=> cast(:queryVector as vector))) AS similarity
            FROM legal_knowledge_chunk
            WHERE validity_status = 'VALID'
              AND embedding_gemini IS NOT NULL
            ORDER BY embedding_gemini <=> cast(:queryVector as vector)
            LIMIT :topK
            """, nativeQuery = true)
    List<VectorSearchHit> searchSimilarGeminiVectorsWithScore(@Param("queryVector") String queryVector, @Param("topK") int topK);

    @Query(value = """
            SELECT id, document_title, document_number, chapter, article, clause, point, content, metadata, validity_status, created_at
            FROM legal_knowledge_chunk
            WHERE validity_status = 'VALID'
              AND embedding IS NOT NULL
            ORDER BY embedding <=> cast(:queryVector as vector)
            LIMIT :topK
            """, nativeQuery = true)
    List<LegalKnowledgeChunk> searchSimilarVectors(@Param("queryVector") String queryVector, @Param("topK") int topK);

    @Query(value = """
            SELECT id, document_title, document_number, chapter, article, clause, point, content, metadata, validity_status, created_at
            FROM legal_knowledge_chunk
            WHERE validity_status = 'VALID'
              AND embedding_gemini IS NOT NULL
            ORDER BY embedding_gemini <=> cast(:queryVector as vector)
            LIMIT :topK
            """, nativeQuery = true)
    List<LegalKnowledgeChunk> searchSimilarGeminiVectors(@Param("queryVector") String queryVector, @Param("topK") int topK);

    @Query(value = """
            SELECT id, document_title, document_number, chapter, article, clause, point, content, metadata, validity_status, created_at
            FROM legal_knowledge_chunk
            WHERE validity_status = 'VALID'
              AND (
                   COALESCE(content_tsv, to_tsvector('simple', content)) @@ plainto_tsquery('simple', :cleanKeywords)
                   OR (:orKeywords != '' AND COALESCE(content_tsv, to_tsvector('simple', content)) @@ to_tsquery('simple', :orKeywords))
                   OR content ILIKE CONCAT('%', :cleanKeywords, '%')
              )
            ORDER BY
              CASE WHEN COALESCE(content_tsv, to_tsvector('simple', content)) @@ plainto_tsquery('simple', :cleanKeywords) THEN 1 ELSE 0 END DESC,
              (
                  SELECT COUNT(DISTINCT w)
                  FROM unnest(string_to_array(:cleanKeywords, ' ')) AS w
                  WHERE w <> ''
                    AND COALESCE(content_tsv, to_tsvector('simple', content)) @@ plainto_tsquery('simple', w)
              ) DESC,
              CASE WHEN :orKeywords != '' THEN ts_rank(COALESCE(content_tsv, to_tsvector('simple', content)), to_tsquery('simple', :orKeywords), 1) ELSE 0 END DESC
            LIMIT :topK
            """, nativeQuery = true)
    List<LegalKnowledgeChunk> searchMultiTierKeywordMatches(
            @Param("cleanKeywords") String cleanKeywords,
            @Param("orKeywords") String orKeywords,
            @Param("topK") int topK
    );
}
