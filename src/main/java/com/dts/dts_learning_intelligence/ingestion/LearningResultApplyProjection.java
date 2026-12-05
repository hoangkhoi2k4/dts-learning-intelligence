package com.dts.dts_learning_intelligence.ingestion;

import java.time.Instant;
import java.util.UUID;

/** Transactional review and execution updates required to complete application of a result. */
public interface LearningResultApplyProjection {
    record Context(UUID syncId, LearningEvidenceHistory.Scope scope, long cutoff, Instant asOf,
                   UUID profileId, long profileRevision) {}

    /** Uses the caller's database transaction. Implementations must not perform network I/O. */
    void update(Context context);
}
