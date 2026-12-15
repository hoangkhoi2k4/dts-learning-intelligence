package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.dto.AdminKnowledgeChunkDto;
import com.dts.dts_learning_intelligence.rag.dto.CreateKnowledgeChunkRequestDto;
import com.dts.dts_learning_intelligence.rag.dto.LegalDocumentSummaryDto;
import com.dts.dts_learning_intelligence.rag.entity.LegalKnowledgeChunk;
import com.dts.dts_learning_intelligence.rag.repository.LegalKnowledgeChunkRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class RagAdminKnowledgeService {

    private final LegalKnowledgeChunkRepository chunkRepository;
    private final GeminiEmbeddingClient geminiEmbeddingClient;
    private final JdbcTemplate jdbcTemplate;

    public List<LegalDocumentSummaryDto> listDocumentSummaries() {
        String sql = """
                SELECT document_number,
                       MIN(document_title) AS document_title,
                       COUNT(*) AS total_chunks,
                       COUNT(*) FILTER (WHERE validity_status = 'VALID') AS valid_chunks,
                       COUNT(*) FILTER (WHERE validity_status = 'EXPIRED') AS expired_chunks,
                       COUNT(*) FILTER (WHERE validity_status = 'AMENDED') AS amended_chunks,
                       COUNT(*) FILTER (WHERE embedding_gemini IS NOT NULL) AS embedded_chunks
                FROM legal_knowledge_chunk
                GROUP BY document_number
                ORDER BY total_chunks DESC, document_number ASC
                """;
        return jdbcTemplate.query(sql, (rs, rowNum) -> LegalDocumentSummaryDto.builder()
                .documentNumber(rs.getString("document_number"))
                .documentTitle(rs.getString("document_title"))
                .totalChunks(rs.getLong("total_chunks"))
                .validChunks(rs.getLong("valid_chunks"))
                .expiredChunks(rs.getLong("expired_chunks"))
                .amendedChunks(rs.getLong("amended_chunks"))
                .embeddedChunks(rs.getLong("embedded_chunks"))
                .build());
    }

    public Map<String, Object> searchChunks(String documentNumber, String validityStatus, String keyword, int page, int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.min(100, Math.max(1, size));
        int offset = safePage * safeSize;

        StringBuilder where = new StringBuilder(" WHERE 1=1 ");
        List<Object> params = new ArrayList<>();

        if (documentNumber != null && !documentNumber.isBlank()) {
            where.append(" AND document_number = ? ");
            params.add(documentNumber.trim());
        }
        if (validityStatus != null && !validityStatus.isBlank()) {
            where.append(" AND validity_status = ? ");
            params.add(validityStatus.trim().toUpperCase(Locale.ROOT));
        }
        if (keyword != null && !keyword.isBlank()) {
            String likePattern = "%" + keyword.trim() + "%";
            where.append(" AND (content ILIKE ? OR COALESCE(article, '') ILIKE ? OR COALESCE(document_title, '') ILIKE ?) ");
            params.add(likePattern);
            params.add(likePattern);
            params.add(likePattern);
        }

        Long total = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM legal_knowledge_chunk" + where, Long.class, params.toArray());

        List<Object> rowParams = new ArrayList<>(params);
        rowParams.add(safeSize);
        rowParams.add(offset);

        String querySql = """
                SELECT id, document_title, document_number, chapter, article, clause, point, content,
                       validity_status, (embedding_gemini IS NOT NULL) AS has_gemini_embedding, created_at
                FROM legal_knowledge_chunk
                """ + where + " ORDER BY created_at DESC, id ASC LIMIT ? OFFSET ? ";

        List<AdminKnowledgeChunkDto> items = jdbcTemplate.query(querySql, (rs, rowNum) -> {
            Timestamp ts = rs.getTimestamp("created_at");
            OffsetDateTime createdAt = ts != null ? ts.toInstant().atOffset(ZoneOffset.UTC) : null;
            return AdminKnowledgeChunkDto.builder()
                    .id(UUID.fromString(rs.getString("id")))
                    .documentTitle(rs.getString("document_title"))
                    .documentNumber(rs.getString("document_number"))
                    .chapter(rs.getString("chapter"))
                    .article(rs.getString("article"))
                    .clause(rs.getString("clause"))
                    .point(rs.getString("point"))
                    .content(rs.getString("content"))
                    .validityStatus(rs.getString("validity_status"))
                    .hasGeminiEmbedding(rs.getBoolean("has_gemini_embedding"))
                    .createdAt(createdAt)
                    .build();
        }, rowParams.toArray());

        return Map.of(
                "page", safePage,
                "size", safeSize,
                "totalElements", total != null ? total : 0L,
                "items", items
        );
    }

    @Transactional
    public AdminKnowledgeChunkDto createChunk(CreateKnowledgeChunkRequestDto request) {
        String resolvedStatus = request.getValidityStatus() != null
                ? request.getValidityStatus().trim().toUpperCase(Locale.ROOT)
                : "VALID";

        LegalKnowledgeChunk saved = chunkRepository.save(LegalKnowledgeChunk.builder()
                .documentTitle(request.getDocumentTitle().trim())
                .documentNumber(request.getDocumentNumber().trim())
                .chapter(trimOrNull(request.getChapter()))
                .article(trimOrNull(request.getArticle()))
                .clause(trimOrNull(request.getClause()))
                .point(trimOrNull(request.getPoint()))
                .content(request.getContent().trim())
                .validityStatus(resolvedStatus)
                .build());

        jdbcTemplate.update(
                "UPDATE legal_knowledge_chunk SET content_tsv = to_tsvector('simple', content) WHERE id = ?",
                saved.getId()
        );

        Optional<String> vectorOpt = geminiEmbeddingClient.embed(saved.getContent());
        boolean hasEmbedding = false;
        if (vectorOpt.isPresent()) {
            try {
                jdbcTemplate.update(
                        "UPDATE legal_knowledge_chunk SET embedding_gemini = cast(? as vector) WHERE id = ?",
                        vectorOpt.get(), saved.getId()
                );
                hasEmbedding = true;
            } catch (Exception ex) {
                log.warn("Không thể lưu vector embedding_gemini cho chunk mới {}: {}", saved.getId(), ex.getMessage());
            }
        }

        return AdminKnowledgeChunkDto.builder()
                .id(saved.getId())
                .documentTitle(saved.getDocumentTitle())
                .documentNumber(saved.getDocumentNumber())
                .chapter(saved.getChapter())
                .article(saved.getArticle())
                .clause(saved.getClause())
                .point(saved.getPoint())
                .content(saved.getContent())
                .validityStatus(saved.getValidityStatus())
                .hasGeminiEmbedding(hasEmbedding)
                .createdAt(saved.getCreatedAt())
                .build();
    }

    @Transactional
    public AdminKnowledgeChunkDto updateChunkStatus(UUID chunkId, String validityStatus) {
        LegalKnowledgeChunk chunk = chunkRepository.findById(chunkId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy chunk tri thức #" + chunkId));
        chunk.setValidityStatus(validityStatus.trim().toUpperCase(Locale.ROOT));
        LegalKnowledgeChunk saved = chunkRepository.save(chunk);

        Boolean hasEmbedding = jdbcTemplate.queryForObject(
                "SELECT (embedding_gemini IS NOT NULL) FROM legal_knowledge_chunk WHERE id = ?",
                Boolean.class,
                saved.getId()
        );
        return AdminKnowledgeChunkDto.builder()
                .id(saved.getId())
                .documentTitle(saved.getDocumentTitle())
                .documentNumber(saved.getDocumentNumber())
                .chapter(saved.getChapter())
                .article(saved.getArticle())
                .clause(saved.getClause())
                .point(saved.getPoint())
                .content(saved.getContent())
                .validityStatus(saved.getValidityStatus())
                .hasGeminiEmbedding(Boolean.TRUE.equals(hasEmbedding))
                .createdAt(saved.getCreatedAt())
                .build();
    }

    @Transactional
    public int updateDocumentStatus(String documentNumber, String validityStatus) {
        if (documentNumber == null || documentNumber.isBlank()) {
            throw new IllegalArgumentException("Số hiệu văn bản không được để trống.");
        }
        return jdbcTemplate.update(
                "UPDATE legal_knowledge_chunk SET validity_status = ? WHERE document_number = ?",
                validityStatus.trim().toUpperCase(Locale.ROOT),
                documentNumber.trim()
        );
    }

    private String trimOrNull(String val) {
        return (val != null && !val.isBlank()) ? val.trim() : null;
    }
}
