package com.dts.dts_learning_intelligence.recommendation;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** Practice capability and content verified against the approved source hash contract. */
public interface TheoryRecommendationCatalog {
    record Content(int practiceId,String sourceHash) {}
    record Snapshot(UUID userId,String licenseClass,String bankVersion,boolean canStart,
                    Instant observedAt,Map<UUID,Content> availableContent) {
        public Snapshot {
            availableContent = Map.copyOf(availableContent);
        }
    }

    Snapshot verify(UUID userId,String licenseClass,String bankVersion);

    default Snapshot verify(UUID userId,String licenseClass,String bankVersion,String authorization) {
        return verify(userId,licenseClass,bankVersion);
    }
}
