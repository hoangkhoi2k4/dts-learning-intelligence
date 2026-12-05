package com.dts.dts_learning_intelligence.assessment;

import com.dts.dts_learning_intelligence.assessment.policy.AssessmentPolicy;
import com.dts.dts_learning_intelligence.ingestion.LearningEvidenceHistory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** Internal read-only calculation. The caller supplies approved, compatible, PRIMARY catalog bindings. */
@Service
public class EvidenceAssessmentPreview {
    private final LearningEvidenceHistory history;
    private final AssessmentEngine engine = new AssessmentEngine();

    public EvidenceAssessmentPreview(LearningEvidenceHistory history) {
        this.history = history;
    }

    public AssessmentEngine.Metrics forSkill(LearningEvidenceHistory.Scope scope, long cutoff, Instant asOf,
                                             Map<UUID,UUID> eligibleContentByMapping, AssessmentPolicy policy) {
        // Parent skills receive the union of descendant content; duplicate mappings must not increase N.
        var accepted = Map.copyOf(eligibleContentByMapping);
        var rows = history.readAtCutoff(scope,cutoff,asOf).stream()
                .filter(row -> row.sourceContentId() != null
                        && row.sourceContentId().equals(accepted.get(row.mappingId())))
                .map(EvidenceAssessmentPreview::sample).toList();
        return engine.assess(AssessmentEngine.Domain.valueOf(scope.domain().name()),
                java.util.Set.copyOf(accepted.values()),rows,asOf,policy);
    }

    private static AssessmentEngine.Evidence sample(LearningEvidenceHistory.AppliedEvidence row) {
        return new AssessmentEngine.Evidence(row.sourceContentId(),row.source(),row.outcomeKey(),row.sourceSessionId(),
                row.independentKey(),row.occurredAt(),"VERIFIED".equals(row.independenceStatus()),
                row.outcome() == null ? null : AssessmentEngine.Outcome.valueOf(row.outcome()),row.score(),
                row.reactionClass() == null ? null : AssessmentEngine.Reaction.valueOf(row.reactionClass()));
    }
}
