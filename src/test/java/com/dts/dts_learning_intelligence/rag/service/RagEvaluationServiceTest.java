package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.config.RAGProperties;
import com.dts.dts_learning_intelligence.rag.dto.EmbeddingProvider;
import com.dts.dts_learning_intelligence.rag.dto.QueryEmbeddingResult;
import com.dts.dts_learning_intelligence.rag.dto.ScoredDocumentDto;
import com.dts.dts_learning_intelligence.rag.entity.RagEvaluationRun;
import com.dts.dts_learning_intelligence.rag.repository.RagEvaluationRunRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RagEvaluationServiceTest {

    @Mock
    private QueryEmbeddingFailoverService queryEmbeddingFailoverService;
    @Mock
    private HybridSearchService hybridSearchService;
    @Mock
    private GeminiLLMClient geminiLLMClient;
    @Mock
    private RagEvaluationRunRepository evaluationRunRepository;

    private RagEvaluationService evaluationService;

    @BeforeEach
    void setUp() {
        RAGProperties props = new RAGProperties();
        TrafficDomainGuardService guardService = new TrafficDomainGuardService(props);
        CitationValidatorService citationValidatorService = new CitationValidatorService();
        evaluationService = new RagEvaluationService(
                guardService,
                queryEmbeddingFailoverService,
                hybridSearchService,
                geminiLLMClient,
                citationValidatorService,
                evaluationRunRepository,
                props,
                new ObjectMapper()
        );
    }

    @Test
    @DisplayName("Tải đúng eval_dataset.json và chạy RETRIEVAL_ONLY tính toán Hit@K, MRR, GuardrailAccuracy")
    void loadsDatasetAndRunsRetrievalOnlyEvaluation() {
        List<RagEvaluationService.EvalCase> dataset = evaluationService.loadDataset();
        assertTrue(dataset.size() >= 10);

        ScoredDocumentDto hitDoc = ScoredDocumentDto.builder()
                .id(UUID.randomUUID())
                .documentNumber("36/2024/QH15")
                .article("9")
                .vectorSimilarity(0.85)
                .build();
        when(queryEmbeddingFailoverService.embedQuery(anyString()))
                .thenReturn(Optional.of(new QueryEmbeddingResult("[0.1,0.2]", EmbeddingProvider.GEMINI)));
        when(hybridSearchService.search(anyString(), any(), any(), anyInt())).thenReturn(List.of(hitDoc));
        when(evaluationRunRepository.save(any(RagEvaluationRun.class))).thenAnswer(inv -> inv.getArgument(0));

        var summary = evaluationService.runEvaluation(UUID.randomUUID(), "RETRIEVAL_ONLY", 1);

        assertEquals(1, summary.totalCases());
        assertEquals(1, summary.passedCases());
        assertEquals(1.0, summary.hitRateAtK());
        assertEquals(1.0, summary.meanReciprocalRank());
        assertEquals(1.0, summary.guardrailAccuracy());
        assertNull(summary.citationValidRate());
    }
}
