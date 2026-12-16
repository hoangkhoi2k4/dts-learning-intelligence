package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.dto.AdminKnowledgeChunkDto;
import com.dts.dts_learning_intelligence.rag.dto.BackfillEmbeddingResultDto;
import com.dts.dts_learning_intelligence.rag.dto.CreateKnowledgeChunkRequestDto;
import com.dts.dts_learning_intelligence.rag.dto.ImportKnowledgeRequestDto;
import com.dts.dts_learning_intelligence.rag.dto.ImportKnowledgeResultDto;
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
        return searchChunks(documentNumber, validityStatus, keyword, null, page, size);
    }

    public Map<String, Object> searchChunks(
            String documentNumber,
            String validityStatus,
            String keyword,
            Boolean missingEmbedding,
            int page,
            int size
    ) {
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
        if (Boolean.TRUE.equals(missingEmbedding)) {
            where.append(" AND embedding_gemini IS NULL ");
        } else if (Boolean.FALSE.equals(missingEmbedding)) {
            where.append(" AND embedding_gemini IS NOT NULL ");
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

        // saveAndFlush() bắt buộc Hibernate INSERT xuống DB trước khi JdbcTemplate chạy UPDATE content_tsv/embedding_gemini
        LegalKnowledgeChunk saved = chunkRepository.saveAndFlush(LegalKnowledgeChunk.builder()
                .documentTitle(request.getDocumentTitle().trim())
                .documentNumber(request.getDocumentNumber().trim())
                .chapter(trimOrNull(request.getChapter()))
                .article(trimOrNull(request.getArticle()))
                .clause(trimOrNull(request.getClause()))
                .point(trimOrNull(request.getPoint()))
                .content(request.getContent().trim())
                .validityStatus(resolvedStatus)
                .build());

        return applyContentTsvAndEmbedding(saved);
    }

    @Transactional
    public AdminKnowledgeChunkDto reembedChunk(UUID chunkId) {
        LegalKnowledgeChunk chunk = chunkRepository.findById(chunkId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy chunk tri thức #" + chunkId));
        return applyContentTsvAndEmbedding(chunk);
    }

    public ImportKnowledgeResultDto importChunks(ImportKnowledgeRequestDto request) {
        List<CreateKnowledgeChunkRequestDto> items = request != null && request.getItems() != null
                ? request.getItems()
                : List.of();
        boolean skipDuplicates = request == null || request.isSkipDuplicates();

        List<LegalKnowledgeChunk> insertedChunks = new ArrayList<>();
        int skippedDuplicates = 0;

        for (CreateKnowledgeChunkRequestDto item : items) {
            String docNumber = item.getDocumentNumber().trim();
            String docTitle = item.getDocumentTitle().trim();
            String article = trimOrNull(item.getArticle());
            String content = item.getContent().trim();

            if (skipDuplicates) {
                Long existing = jdbcTemplate.queryForObject(
                        """
                        SELECT COUNT(*) FROM legal_knowledge_chunk
                        WHERE document_number = ?
                          AND COALESCE(article, '') = COALESCE(?, '')
                          AND content = ?
                        """,
                        Long.class,
                        docNumber,
                        article != null ? article : "",
                        content
                );
                if (existing != null && existing > 0) {
                    skippedDuplicates++;
                    continue;
                }
            }

            String resolvedStatus = item.getValidityStatus() != null && !item.getValidityStatus().isBlank()
                    ? item.getValidityStatus().trim().toUpperCase(Locale.ROOT)
                    : "VALID";

            LegalKnowledgeChunk saved = chunkRepository.saveAndFlush(LegalKnowledgeChunk.builder()
                    .documentTitle(docTitle)
                    .documentNumber(docNumber)
                    .chapter(trimOrNull(item.getChapter()))
                    .article(article)
                    .clause(trimOrNull(item.getClause()))
                    .point(trimOrNull(item.getPoint()))
                    .content(content)
                    .validityStatus(resolvedStatus)
                    .build());

            jdbcTemplate.update(
                    "UPDATE legal_knowledge_chunk SET content_tsv = to_tsvector('simple', content) WHERE id = ?",
                    saved.getId()
            );
            insertedChunks.add(saved);
        }

        int embedded = 0;
        int failedEmbeddings = 0;
        String lastError = null;
        boolean stopEmbedding = false;

        final int batchSize = 20;
        for (int start = 0; start < insertedChunks.size(); start += batchSize) {
            List<LegalKnowledgeChunk> batch = insertedChunks.subList(
                    start,
                    Math.min(start + batchSize, insertedChunks.size())
            );
            if (stopEmbedding) {
                failedEmbeddings += batch.size();
                continue;
            }

            List<GeminiEmbeddingClient.BatchDocumentInput> batchInputs = batch.stream()
                    .map(c -> new GeminiEmbeddingClient.BatchDocumentInput(c.getContent(), c.getDocumentTitle()))
                    .toList();
            GeminiEmbeddingClient.BatchEmbeddingResult batchRes =
                    geminiEmbeddingClient.embedDocumentsBatchWithDiagnostics(batchInputs);

            if (batchRes.errorMessage() != null && !batchRes.errorMessage().isBlank()) {
                lastError = batchRes.errorMessage();
            }
            for (int i = 0; i < batch.size(); i++) {
                Optional<String> vec = i < batchRes.vectors().size() ? batchRes.vectors().get(i) : Optional.empty();
                if (vec.isPresent()) {
                    try {
                        int updated = jdbcTemplate.update(
                                "UPDATE legal_knowledge_chunk SET embedding_gemini = cast(? as vector) WHERE id = ?",
                                vec.get(),
                                batch.get(i).getId()
                        );
                        if (updated > 0) {
                            embedded++;
                        } else {
                            failedEmbeddings++;
                        }
                    } catch (Exception ex) {
                        failedEmbeddings++;
                        lastError = "Lỗi lưu vector vào PostgreSQL: " + ex.getMessage();
                    }
                } else {
                    failedEmbeddings++;
                }
            }
            if (batchRes.quotaOrAuthError()) {
                stopEmbedding = true;
            }
        }

        return ImportKnowledgeResultDto.builder()
                .totalSubmitted(items.size())
                .inserted(insertedChunks.size())
                .skippedDuplicates(skippedDuplicates)
                .embedded(embedded)
                .failedEmbeddings(failedEmbeddings)
                .lastError(lastError)
                .build();
    }

    public BackfillEmbeddingResultDto backfillMissingEmbeddings(String documentNumber, boolean onlyValid, int limit) {
        int safeLimit = Math.min(100, Math.max(1, limit));

        StringBuilder filterSql = new StringBuilder(" WHERE embedding_gemini IS NULL ");
        List<Object> params = new ArrayList<>();
        if (documentNumber != null && !documentNumber.isBlank()) {
            filterSql.append(" AND document_number = ? ");
            params.add(documentNumber.trim());
        }
        if (onlyValid) {
            filterSql.append(" AND validity_status = 'VALID' ");
        }

        List<Object> fetchParams = new ArrayList<>(params);
        fetchParams.add(safeLimit);

        String selectSql = "SELECT id, document_title, content FROM legal_knowledge_chunk "
                + filterSql
                + " ORDER BY created_at DESC, id ASC LIMIT ? ";

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(selectSql, fetchParams.toArray());

        int processed = 0;
        int succeeded = 0;
        int failed = 0;
        String lastError = null;

        for (Map<String, Object> row : rows) {
            UUID id = parseUuid(row.get("id"));
            String title = row.get("document_title") != null ? row.get("document_title").toString() : "";
            String content = row.get("content") != null ? row.get("content").toString() : "";

            processed++;
            jdbcTemplate.update(
                    "UPDATE legal_knowledge_chunk SET content_tsv = to_tsvector('simple', content) WHERE id = ?",
                    id
            );

            GeminiEmbeddingClient.EmbeddingAttemptResult attempt =
                    geminiEmbeddingClient.embedDocumentWithDiagnostics(content, title);

            if (attempt.isSuccess()) {
                try {
                    int updated = jdbcTemplate.update(
                            "UPDATE legal_knowledge_chunk SET embedding_gemini = cast(? as vector) WHERE id = ?",
                            attempt.vectorLiteral().get(),
                            id
                    );
                    if (updated > 0) {
                        succeeded++;
                    } else {
                        failed++;
                        lastError = "Không tìm thấy bản ghi #" + id + " trong CSDL khi cập nhật vector.";
                    }
                } catch (Exception ex) {
                    failed++;
                    lastError = "Lỗi ghi vector vào PostgreSQL: " + ex.getMessage();
                    log.warn("Không thể lưu vector backfill cho chunk {}: {}", id, ex.getMessage());
                }
            } else {
                failed++;
                lastError = attempt.errorMessage();
                if (attempt.quotaOrAuthError()) {
                    // Dừng sớm nếu key thiếu, không hợp lệ hoặc hết quota để tránh spam API lỗi lặp lại
                    break;
                }
            }
        }

        Long remaining = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM legal_knowledge_chunk " + filterSql,
                Long.class,
                params.toArray()
        );

        return BackfillEmbeddingResultDto.builder()
                .processed(processed)
                .succeeded(succeeded)
                .failed(failed)
                .remainingMissing(remaining != null ? remaining : 0L)
                .lastError(lastError)
                .build();
    }

    @Transactional
    public AdminKnowledgeChunkDto updateChunkStatus(UUID chunkId, String validityStatus) {
        LegalKnowledgeChunk chunk = chunkRepository.findById(chunkId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy chunk tri thức #" + chunkId));
        chunk.setValidityStatus(validityStatus.trim().toUpperCase(Locale.ROOT));
        LegalKnowledgeChunk saved = chunkRepository.saveAndFlush(chunk);

        Boolean hasEmbedding = jdbcTemplate.queryForObject(
                "SELECT (embedding_gemini IS NOT NULL) FROM legal_knowledge_chunk WHERE id = ?",
                Boolean.class,
                saved.getId()
        );
        return toDto(saved, Boolean.TRUE.equals(hasEmbedding), null);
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

    @Transactional
    public void deleteChunk(UUID chunkId) {
        LegalKnowledgeChunk chunk = chunkRepository.findById(chunkId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy chunk tri thức #" + chunkId));
        chunkRepository.delete(chunk);
    }

    private AdminKnowledgeChunkDto applyContentTsvAndEmbedding(LegalKnowledgeChunk chunk) {
        int tsvUpdated = jdbcTemplate.update(
                "UPDATE legal_knowledge_chunk SET content_tsv = to_tsvector('simple', content) WHERE id = ?",
                chunk.getId()
        );
        if (tsvUpdated == 0) {
            log.warn("Không cập nhật được content_tsv cho chunk {} (0 rows affected).", chunk.getId());
        }

        GeminiEmbeddingClient.EmbeddingAttemptResult attempt =
                geminiEmbeddingClient.embedDocumentWithDiagnostics(chunk.getContent(), chunk.getDocumentTitle());

        boolean hasEmbedding = false;
        String embeddingError = null;
        if (attempt.isSuccess()) {
            try {
                int vecUpdated = jdbcTemplate.update(
                        "UPDATE legal_knowledge_chunk SET embedding_gemini = cast(? as vector) WHERE id = ?",
                        attempt.vectorLiteral().get(),
                        chunk.getId()
                );
                if (vecUpdated > 0) {
                    hasEmbedding = true;
                } else {
                    embeddingError = "Bản ghi vừa lưu chưa xuất hiện khi cập nhật embedding_gemini (0 rows affected).";
                    log.warn("Cập nhật embedding_gemini cho chunk {} ảnh hưởng 0 dòng.", chunk.getId());
                }
            } catch (Exception ex) {
                embeddingError = "Lỗi lưu vector vào PostgreSQL: " + ex.getMessage();
                log.warn("Không thể lưu vector embedding_gemini cho chunk {}: {}", chunk.getId(), ex.getMessage());
            }
        } else {
            embeddingError = attempt.errorMessage();
            Boolean alreadyHas = jdbcTemplate.queryForObject(
                    "SELECT (embedding_gemini IS NOT NULL) FROM legal_knowledge_chunk WHERE id = ?",
                    Boolean.class,
                    chunk.getId()
            );
            hasEmbedding = Boolean.TRUE.equals(alreadyHas);
        }

        return toDto(chunk, hasEmbedding, embeddingError);
    }

    private AdminKnowledgeChunkDto toDto(LegalKnowledgeChunk chunk, boolean hasEmbedding, String embeddingError) {
        return AdminKnowledgeChunkDto.builder()
                .id(chunk.getId())
                .documentTitle(chunk.getDocumentTitle())
                .documentNumber(chunk.getDocumentNumber())
                .chapter(chunk.getChapter())
                .article(chunk.getArticle())
                .clause(chunk.getClause())
                .point(chunk.getPoint())
                .content(chunk.getContent())
                .validityStatus(chunk.getValidityStatus())
                .hasGeminiEmbedding(hasEmbedding)
                .embeddingError(embeddingError)
                .createdAt(chunk.getCreatedAt())
                .build();
    }

    private UUID parseUuid(Object raw) {
        if (raw instanceof UUID uuid) {
            return uuid;
        }
        return UUID.fromString(String.valueOf(raw));
    }

    private String trimOrNull(String val) {
        return (val != null && !val.isBlank()) ? val.trim() : null;
    }
}
