package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.config.RAGProperties;
import com.dts.dts_learning_intelligence.rag.dto.GeminiGenerationResult;
import com.dts.dts_learning_intelligence.rag.dto.QueryEmbeddingResult;
import com.dts.dts_learning_intelligence.rag.dto.ScoredDocumentDto;
import com.dts.dts_learning_intelligence.rag.entity.RagEvaluationRun;
import com.dts.dts_learning_intelligence.rag.repository.RagEvaluationRunRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.InputStream;
import java.time.OffsetDateTime;
import java.util.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class RagEvaluationService {

    public static final String MODE_RETRIEVAL_ONLY = "RETRIEVAL_ONLY";
    public static final String MODE_FULL_E2E = "FULL_E2E";

    public record EvalCase(
            String id,
            String category,
            String question,
            List<String> expectedDocumentNumbers,
            List<String> expectedArticles,
            Boolean requireAllArticles,
            boolean expectedOutOfScope
    ) {}

    public record EvalCaseOutcome(
            String id,
            String category,
            String question,
            boolean passed,
            boolean expectedOutOfScope,
            boolean blockedByGuardrail,
            boolean retrievalHit,
            double reciprocalRank,
            Boolean citationValid,
            Boolean fallback,
            String provider,
            String modelUsed,
            long latencyMs,
            List<String> retrievedCitations,
            String note
    ) {}

    public record EvalRunSummaryDto(
            UUID id,
            String mode,
            int totalCases,
            int passedCases,
            double hitRateAtK,
            double meanReciprocalRank,
            double guardrailAccuracy,
            Double citationValidRate,
            Double fallbackRate,
            long avgLatencyMs,
            OffsetDateTime createdAt,
            List<EvalCaseOutcome> cases
    ) {}

    private final TrafficDomainGuardService domainGuardService;
    private final QueryEmbeddingFailoverService queryEmbeddingFailoverService;
    private final HybridSearchService hybridSearchService;
    private final GeminiLLMClient geminiLLMClient;
    private final CitationValidatorService citationValidatorService;
    private final RagEvaluationRunRepository evaluationRunRepository;
    private final RAGProperties ragProperties;
    private final ObjectMapper objectMapper;

    @Transactional
    public EvalRunSummaryDto runEvaluation(UUID adminId, String requestedMode, Integer maxCases) {
        String mode = MODE_FULL_E2E.equalsIgnoreCase(requestedMode) ? MODE_FULL_E2E : MODE_RETRIEVAL_ONLY;
        List<EvalCase> dataset = loadDataset();
        if (maxCases != null && maxCases > 0 && maxCases < dataset.size()) {
            dataset = dataset.subList(0, maxCases);
        }

        int topK = Math.max(1, ragProperties.getGemini().getRetrievalTopK());
        List<EvalCaseOutcome> outcomes = new ArrayList<>();

        int passedCases = 0;
        int retrievalEligible = 0;
        int retrievalHits = 0;
        double sumReciprocalRank = 0.0;
        int guardrailMatched = 0;

        int llmEligible = 0;
        int citationValidCount = 0;
        int fallbackCount = 0;
        long totalLatencyMs = 0L;

        for (EvalCase item : dataset) {
            long startNs = System.nanoTime();
            EvalCaseOutcome outcome = evaluateSingleCase(item, mode, topK);
            long elapsedMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
            outcome = new EvalCaseOutcome(
                    outcome.id(), outcome.category(), outcome.question(),
                    outcome.passed(), outcome.expectedOutOfScope(), outcome.blockedByGuardrail(),
                    outcome.retrievalHit(), outcome.reciprocalRank(), outcome.citationValid(),
                    outcome.fallback(), outcome.provider(), outcome.modelUsed(),
                    elapsedMs, outcome.retrievedCitations(), outcome.note()
            );
            outcomes.add(outcome);
            totalLatencyMs += elapsedMs;

            if (outcome.passed()) passedCases++;
            if (outcome.expectedOutOfScope() == outcome.blockedByGuardrail()) guardrailMatched++;

            if (!item.expectedOutOfScope()) {
                retrievalEligible++;
                if (outcome.retrievalHit()) retrievalHits++;
                sumReciprocalRank += outcome.reciprocalRank();
                if (MODE_FULL_E2E.equals(mode) && !outcome.blockedByGuardrail()) {
                    llmEligible++;
                    if (Boolean.TRUE.equals(outcome.citationValid())) citationValidCount++;
                    if (Boolean.TRUE.equals(outcome.fallback())) fallbackCount++;
                }
            }
        }

        int total = dataset.size();
        double hitRate = retrievalEligible > 0 ? round3((double) retrievalHits / retrievalEligible) : 0.0;
        double mrr = retrievalEligible > 0 ? round3(sumReciprocalRank / retrievalEligible) : 0.0;
        double guardAcc = total > 0 ? round3((double) guardrailMatched / total) : 0.0;
        Double citRate = (MODE_FULL_E2E.equals(mode) && llmEligible > 0)
                ? round3((double) citationValidCount / llmEligible)
                : null;
        Double fbRate = (MODE_FULL_E2E.equals(mode) && llmEligible > 0)
                ? round3((double) fallbackCount / llmEligible)
                : null;
        long avgLatency = total > 0 ? totalLatencyMs / total : 0L;

        String detailsJson;
        try {
            detailsJson = objectMapper.writeValueAsString(outcomes);
        } catch (Exception ex) {
            detailsJson = "[]";
        }

        RagEvaluationRun saved = evaluationRunRepository.save(RagEvaluationRun.builder()
                .mode(mode)
                .totalCases(total)
                .passedCases(passedCases)
                .hitRateAtK(hitRate)
                .meanReciprocalRank(mrr)
                .guardrailAccuracy(guardAcc)
                .citationValidRate(citRate)
                .fallbackRate(fbRate)
                .avgLatencyMs(avgLatency)
                .detailsJson(detailsJson)
                .triggeredBy(adminId)
                .build());

        return toSummaryDto(saved, outcomes);
    }

    @Transactional(readOnly = true)
    public List<EvalRunSummaryDto> listHistory() {
        return evaluationRunRepository.findTop20ByOrderByCreatedAtDesc()
                .stream()
                .map(run -> toSummaryDto(run, parseOutcomes(run.getDetailsJson())))
                .toList();
    }

    private EvalCaseOutcome evaluateSingleCase(EvalCase item, String mode, int topK) {
        var preDecision = domainGuardService.inspectPreRetrieval(item.question(), "GENERAL", null);
        if (preDecision.action() != TrafficDomainGuardService.GuardAction.ALLOW) {
            boolean passed = item.expectedOutOfScope();
            return new EvalCaseOutcome(
                    item.id(), item.category(), item.question(),
                    passed, item.expectedOutOfScope(), true,
                    false, 0.0, null, null, null, null,
                    0L, List.of(), "Blocked at Layer 1: " + preDecision.reason()
            );
        }

        Optional<QueryEmbeddingResult> embeddingOpt = queryEmbeddingFailoverService.embedQuery(item.question());
        List<ScoredDocumentDto> docs = hybridSearchService.search(
                item.question(),
                embeddingOpt.map(QueryEmbeddingResult::vectorLiteral).orElse(null),
                embeddingOpt.map(QueryEmbeddingResult::provider).orElse(com.dts.dts_learning_intelligence.rag.dto.EmbeddingProvider.GEMINI),
                topK
        );

        boolean layer2Relevant = domainGuardService.isRetrievalRelevant(item.question(), "GENERAL", null, docs);
        if (!layer2Relevant) {
            boolean passed = item.expectedOutOfScope();
            return new EvalCaseOutcome(
                    item.id(), item.category(), item.question(),
                    passed, item.expectedOutOfScope(), true,
                    false, 0.0, null, null, null, null,
                    0L, toCitationList(docs), "Blocked at Layer 2 (low similarity)"
            );
        }

        if (item.expectedOutOfScope()) {
            return new EvalCaseOutcome(
                    item.id(), item.category(), item.question(),
                    false, true, false,
                    false, 0.0, null, null, null, null,
                    0L, toCitationList(docs), "Expected guardrail block but query passed"
            );
        }

        RetrievalMatch match = scoreRetrieval(item, docs);
        if (!MODE_FULL_E2E.equals(mode)) {
            return new EvalCaseOutcome(
                    item.id(), item.category(), item.question(),
                    match.hit(), false, false,
                    match.hit(), match.rr(), null, null, null, null,
                    0L, toCitationList(docs),
                    match.hit() ? "Retrieval hit" : "Missing expected doc/article in top-" + docs.size()
            );
        }

        GeminiGenerationResult gen = geminiLLMClient.generateAnswer(item.question(), docs, "");
        boolean citationValid = citationValidatorService.hasValidCitations(gen.getAnswerText(), docs);
        boolean passed = match.hit() && !gen.isFallback() && citationValid;
        return new EvalCaseOutcome(
                item.id(), item.category(), item.question(),
                passed, false, false,
                match.hit(), match.rr(), citationValid, gen.isFallback(),
                gen.getProvider(), gen.getModelUsed(),
                0L, toCitationList(docs),
                passed ? "E2E pass" : (gen.isFallback() ? "LLM fallback" : (!match.hit() ? "Retrieval miss" : "Missing citation"))
        );
    }

    private record RetrievalMatch(boolean hit, double rr) {}

    private RetrievalMatch scoreRetrieval(EvalCase item, List<ScoredDocumentDto> docs) {
        if (docs == null || docs.isEmpty()) {
            return new RetrievalMatch(false, 0.0);
        }
        List<String> expectedDocs = item.expectedDocumentNumbers() != null ? item.expectedDocumentNumbers() : List.of();
        List<String> expectedArticles = item.expectedArticles() != null ? item.expectedArticles() : List.of();

        double firstMatchRr = 0.0;
        Set<String> matchedArticles = new LinkedHashSet<>();

        for (int idx = 0; idx < docs.size(); idx++) {
            ScoredDocumentDto d = docs.get(idx);
            boolean docMatches = expectedDocs.isEmpty() || expectedDocs.stream()
                    .anyMatch(exp -> d.getDocumentNumber() != null && d.getDocumentNumber().equalsIgnoreCase(exp));
            if (!docMatches) {
                continue;
            }
            if (expectedArticles.isEmpty()) {
                return new RetrievalMatch(true, round3(1.0 / (idx + 1)));
            }
            String art = d.getArticle() != null ? d.getArticle().trim() : "";
            for (String expectedArt : expectedArticles) {
                if (art.equalsIgnoreCase(expectedArt)) {
                    matchedArticles.add(expectedArt);
                    if (firstMatchRr == 0.0) {
                        firstMatchRr = round3(1.0 / (idx + 1));
                    }
                }
            }
        }

        boolean hit = Boolean.TRUE.equals(item.requireAllArticles())
                ? matchedArticles.containsAll(expectedArticles)
                : !matchedArticles.isEmpty();
        return new RetrievalMatch(hit, hit ? firstMatchRr : 0.0);
    }

    private List<String> toCitationList(List<ScoredDocumentDto> docs) {
        if (docs == null) return List.of();
        return docs.stream().map(ScoredDocumentDto::formatCitation).toList();
    }

    List<EvalCase> loadDataset() {
        try (InputStream is = new ClassPathResource("rag/eval_dataset.json").getInputStream()) {
            return objectMapper.readValue(is, new TypeReference<>() {});
        } catch (Exception ex) {
            log.warn("Could not load classpath rag/eval_dataset.json: {}", ex.getMessage());
            return List.of();
        }
    }

    private List<EvalCaseOutcome> parseOutcomes(String detailsJson) {
        if (detailsJson == null || detailsJson.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(detailsJson, new TypeReference<>() {});
        } catch (Exception ex) {
            return List.of();
        }
    }

    private EvalRunSummaryDto toSummaryDto(RagEvaluationRun run, List<EvalCaseOutcome> cases) {
        return new EvalRunSummaryDto(
                run.getId(),
                run.getMode(),
                run.getTotalCases(),
                run.getPassedCases(),
                run.getHitRateAtK(),
                run.getMeanReciprocalRank(),
                run.getGuardrailAccuracy(),
                run.getCitationValidRate(),
                run.getFallbackRate(),
                run.getAvgLatencyMs(),
                run.getCreatedAt(),
                cases
        );
    }

    private double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
