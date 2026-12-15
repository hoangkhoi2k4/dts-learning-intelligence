package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.dto.EmbeddingProvider;
import com.dts.dts_learning_intelligence.rag.dto.LegalSourceDto;
import com.dts.dts_learning_intelligence.rag.dto.ScoredDocumentDto;
import com.dts.dts_learning_intelligence.rag.entity.LegalKnowledgeChunk;
import com.dts.dts_learning_intelligence.rag.repository.LegalKnowledgeChunkRepository;
import com.dts.dts_learning_intelligence.rag.util.VietnameseQueryCleaner;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class HybridSearchService {

    private final LegalKnowledgeChunkRepository repository;

    private static final int RRF_K = 60;
    private static final double WEIGHT_VECTOR = 0.5;
    private static final double WEIGHT_KEYWORD = 0.5;
    private static final int MULTI_VEHICLE_MIN_TOP_K = 6;
    private static final int MAX_PER_VEHICLE_GROUP_IN_ROUND_ROBIN = 2;

    private enum VehicleGroup {
        TWO_WHEELER(List.of("xe may", "xe mo to", "mo to", "xe gan may", "gan may")),
        FOUR_WHEELER(List.of("o to", "xe hoi", "xe con", "xe tai", "xe khach", "xe buyt", "dau keo", "ro mooc")),
        NON_MOTORIZED(List.of("xe dap", "xe tho so", "xe xich lo")),
        PEDESTRIAN(List.of("nguoi di bo", "di bo"));

        private final List<String> keywords;

        VehicleGroup(List<String> keywords) {
            this.keywords = keywords;
        }
    }

    public List<ScoredDocumentDto> search(String queryText, String queryVector, int topK) {
        return search(queryText, queryVector, EmbeddingProvider.GEMINI, topK);
    }

    public List<ScoredDocumentDto> search(String queryText, String queryVector, EmbeddingProvider provider, int topK) {
        if (queryText == null || queryText.trim().isEmpty()) {
            return Collections.emptyList();
        }

        Set<VehicleGroup> detectedVehicleGroups = detectVehicleGroups(queryText);
        boolean isMultiVehicleComparison = detectedVehicleGroups.size() >= 2;
        int effectiveTopK = isMultiVehicleComparison ? Math.max(topK, MULTI_VEHICLE_MIN_TOP_K) : topK;
        int candidateLimit = isMultiVehicleComparison ? Math.max(effectiveTopK * 4, 24) : Math.max(topK * 3, 15);
        Map<UUID, ScoredDocumentDto> scoredMap = new HashMap<>();

        // 1. Vector Search (chỉ dùng không gian vector embedding_gemini 1024 chiều khi pgvector khả dụng)
        if (queryVector != null && !queryVector.trim().isEmpty()) {
            try {
                List<LegalKnowledgeChunkRepository.VectorSearchHit> vectorResults =
                        repository.searchSimilarGeminiVectorsWithScore(queryVector, candidateLimit);
                for (int rank = 0; rank < vectorResults.size(); rank++) {
                    LegalKnowledgeChunkRepository.VectorSearchHit hit = vectorResults.get(rank);
                    int currentRank = rank + 1;
                    double vScore = WEIGHT_VECTOR / (RRF_K + currentRank);

                    ScoredDocumentDto dto = scoredMap.computeIfAbsent(hit.getId(), id -> toDto(hit));
                    dto.setVectorRank(currentRank);
                    dto.setVectorSimilarity(hit.getSimilarity());
                    dto.setRrfScore(dto.getRrfScore() + vScore);
                }
            } catch (Exception e) {
                log.warn("Vector search failed or pgvector extension not ready, falling back to full-text search: {}", e.getMessage());
            }
        }

        // 2. Full-Text Search (Multi-Tier Keyword Search: Cleaned AND + Ranked OR + ILIKE)
        try {
            VietnameseQueryCleaner.CleanedQueryResult cleaned = VietnameseQueryCleaner.clean(queryText);
            String cleanKeywords = cleaned.rawKeywords();
            String orKeywords = cleaned.orTsQuery();

            if (!cleanKeywords.isBlank()) {
                List<LegalKnowledgeChunk> keywordResults = repository.searchMultiTierKeywordMatches(cleanKeywords, orKeywords, candidateLimit);
                for (int rank = 0; rank < keywordResults.size(); rank++) {
                    LegalKnowledgeChunk doc = keywordResults.get(rank);
                    int currentRank = rank + 1;
                    double kwScore = WEIGHT_KEYWORD / (RRF_K + currentRank);

                    ScoredDocumentDto dto = scoredMap.computeIfAbsent(doc.getId(), id -> toDto(doc));
                    dto.setKeywordRank(currentRank);
                    dto.setRrfScore(dto.getRrfScore() + kwScore);
                }
            }
        } catch (Exception e) {
            log.warn("Keyword search encountered an issue: {}", e.getMessage());
        }

        List<ScoredDocumentDto> sorted = scoredMap.values().stream()
                .sorted(Comparator.comparingDouble(ScoredDocumentDto::getRrfScore).reversed())
                .toList();

        // 3. Nếu câu hỏi so sánh >= 2 nhóm phương tiện, ưu tiên giữ đa dạng tài liệu cho từng nhóm trước khi cắt Top K
        if (isMultiVehicleComparison && sorted.size() > 1) {
            return selectDiversifiedMultiVehicleResults(sorted, detectedVehicleGroups, effectiveTopK);
        }

        return sorted.stream()
                .limit(effectiveTopK)
                .toList();
    }

    static Set<VehicleGroup> detectVehicleGroups(String queryText) {
        String padded = " " + TrafficDomainGuardService.normalize(queryText) + " ";
        EnumSet<VehicleGroup> groups = EnumSet.noneOf(VehicleGroup.class);
        for (VehicleGroup group : VehicleGroup.values()) {
            for (String kw : group.keywords) {
                if (padded.contains(" " + kw + " ")) {
                    groups.add(group);
                    break;
                }
            }
        }
        return groups;
    }

    private List<ScoredDocumentDto> selectDiversifiedMultiVehicleResults(
            List<ScoredDocumentDto> sortedDocs,
            Set<VehicleGroup> detectedGroups,
            int limit
    ) {
        Map<VehicleGroup, List<ScoredDocumentDto>> buckets = new LinkedHashMap<>();
        for (VehicleGroup group : detectedGroups) {
            buckets.put(group, new ArrayList<>());
        }

        for (ScoredDocumentDto doc : sortedDocs) {
            String docText = ((doc.getDocumentTitle() != null ? doc.getDocumentTitle() : "") + " "
                    + (doc.getContent() != null ? doc.getContent() : ""));
            Set<VehicleGroup> docGroups = detectVehicleGroups(docText);
            for (VehicleGroup group : detectedGroups) {
                if (docGroups.contains(group)) {
                    buckets.get(group).add(doc);
                }
            }
        }

        LinkedHashMap<UUID, ScoredDocumentDto> selected = new LinkedHashMap<>();
        for (int round = 0; round < MAX_PER_VEHICLE_GROUP_IN_ROUND_ROBIN && selected.size() < limit; round++) {
            for (List<ScoredDocumentDto> bucket : buckets.values()) {
                for (ScoredDocumentDto candidate : bucket) {
                    if (!selected.containsKey(candidate.getId())) {
                        selected.put(candidate.getId(), candidate);
                        break;
                    }
                }
                if (selected.size() >= limit) {
                    break;
                }
            }
        }

        for (ScoredDocumentDto doc : sortedDocs) {
            if (selected.size() >= limit) {
                break;
            }
            selected.putIfAbsent(doc.getId(), doc);
        }
        return new ArrayList<>(selected.values());
    }

    public List<LegalSourceDto> toSources(List<ScoredDocumentDto> scoredDocs) {
        List<LegalSourceDto> sources = new ArrayList<>();
        for (ScoredDocumentDto doc : scoredDocs) {
            sources.add(LegalSourceDto.builder()
                    .sourceId(doc.getId())
                    .documentTitle(doc.getDocumentTitle())
                    .documentNumber(doc.getDocumentNumber())
                    .chapter(doc.getChapter())
                    .article(doc.getArticle())
                    .clause(doc.getClause())
                    .point(doc.getPoint())
                    .citation(doc.formatCitation())
                    .snippet(doc.getContent())
                    .validityStatus(doc.getValidityStatus() != null ? doc.getValidityStatus() : "VALID")
                    .build());
        }
        return sources;
    }

    private ScoredDocumentDto toDto(LegalKnowledgeChunkRepository.VectorSearchHit hit) {
        return ScoredDocumentDto.builder()
                .id(hit.getId())
                .documentTitle(hit.getDocumentTitle())
                .documentNumber(hit.getDocumentNumber())
                .chapter(hit.getChapter())
                .article(hit.getArticle())
                .clause(hit.getClause())
                .point(hit.getPoint())
                .content(hit.getContent())
                .validityStatus(hit.getValidityStatus())
                .vectorSimilarity(hit.getSimilarity())
                .rrfScore(0.0)
                .build();
    }

    private ScoredDocumentDto toDto(LegalKnowledgeChunk chunk) {
        return ScoredDocumentDto.builder()
                .id(chunk.getId())
                .documentTitle(chunk.getDocumentTitle())
                .documentNumber(chunk.getDocumentNumber())
                .chapter(chunk.getChapter())
                .article(chunk.getArticle())
                .clause(chunk.getClause())
                .point(chunk.getPoint())
                .content(chunk.getContent())
                .metadata(chunk.getMetadata())
                .validityStatus(chunk.getValidityStatus())
                .rrfScore(0.0)
                .build();
    }
}
