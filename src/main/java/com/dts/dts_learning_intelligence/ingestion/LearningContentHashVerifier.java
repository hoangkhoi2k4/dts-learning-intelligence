package com.dts.dts_learning_intelligence.ingestion;

import java.util.UUID;

/** Reads verified local source proofs. Implementations must not perform network calls in the binding transaction. */
public interface LearningContentHashVerifier {
    boolean matches(SourceContent source, CatalogContent catalog);

    default boolean supports(String domain) {
        return "THEORY".equals(domain);
    }

    record SourceContent(UUID contentId, Integer practiceId, int sourceNumber, String bank, String license,
                         String contentVersion, String hashSchema, String hash, SimulationProof simulationProof) {
        public SourceContent(UUID contentId, Integer practiceId, int sourceNumber, String bank, String license,
                             String contentVersion, String hashSchema, String hash) {
            this(contentId,practiceId,sourceNumber,bank,license,contentVersion,hashSchema,hash,null);
        }
    }

    record SimulationProof(String scoringVersion, String manifestSha256, String catalogHashSchema,
                           String catalogContentHash, String catalogReleaseSourceHash) {}

    record CatalogContent(UUID releaseId, UUID mappingId, String hash) {}
}
