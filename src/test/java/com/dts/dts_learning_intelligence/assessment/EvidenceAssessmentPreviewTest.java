package com.dts.dts_learning_intelligence.assessment;

import com.dts.dts_learning_intelligence.assessment.policy.AssessmentPolicy;
import com.dts.dts_learning_intelligence.ingestion.LearningEvidenceHistory;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class EvidenceAssessmentPreviewTest {
    @Test
    void readsTheRequestedCutoffAndDoesNotDoubleCountAParentContentPool() {
        var at = Instant.parse("2026-12-04T01:00:00Z");
        var scope = new LearningEvidenceHistory.Scope(UUID.randomUUID(),LearningEvidenceHistory.Domain.THEORY,"B","fixture",null);
        var content = UUID.randomUUID();
        var mapping = UUID.randomUUID();
        var alternate = UUID.randomUUID();
        var history = new LearningEvidenceHistory(null) {
            @Override
            public List<AppliedEvidence> readAtCutoff(Scope requested, long cutoff, Instant asOf) {
                assertEquals(scope,requested);
                assertEquals(12L,cutoff);
                assertEquals(at,asOf);
                return List.of(attempt(at,content,mapping),attempt(at,UUID.randomUUID(),alternate));
            }
        };
        var result = new EvidenceAssessmentPreview(history).forSkill(scope,12,at,
                Map.of(mapping,content,alternate,content),AssessmentPolicy.fixtureV21());
        assertEquals(1,result.eligibleCount());
        assertEquals(1,result.history().distinct());
        assertEquals(1,result.theory().correct());
        assertEquals(1.0,result.coverage(),1e-9);
        assertEquals(AssessmentEngine.Reason.SMALL_SKILL_POOL,result.reason());
    }

    private static LearningEvidenceHistory.AppliedEvidence attempt(Instant at, UUID content, UUID mapping) {
        return new LearningEvidenceHistory.AppliedEvidence(UUID.randomUUID(),UUID.randomUUID(),"practice",
                UUID.randomUUID().toString(),1,12,at,content,1,1,mapping,UUID.randomUUID(),"THEORY_EXAM",
                "CORRECT",null,null,null,null,null,"VERIFIED","fixture-key","a".repeat(64));
    }
}
