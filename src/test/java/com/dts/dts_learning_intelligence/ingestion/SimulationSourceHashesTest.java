package com.dts.dts_learning_intelligence.ingestion;

import org.junit.jupiter.api.Test;
import java.util.UUID;
import static com.dts.dts_learning_intelligence.ingestion.LearningContentHashVerifier.*;
import static org.junit.jupiter.api.Assertions.*;

class SimulationSourceHashesTest {
    private static final String PRACTICE = "e3a4363462a9928a4d2071a562d0c4a6f3e95f8ad4e1e8f909433f8138311683";
    private static final String CATALOG = "e62668b04a0d7f66e7408641f87849cc2e70d42cf54065b91ccb65ec9874e164";
    private static final String MANIFEST = "5955014f0270fb44f3835b70d462dec8bed29789b608c78f8f68a53af0ccccca";
    private static final String RELEASE = "e36be5588bbad1ee2d1e49e5999c8222cbf09d67384d34fb661269cf61b77733";

    @Test
    void checksBothHashesAndPinnedSourceAndRelease() throws Exception {
        var hashes = new SimulationSourceHashes();
        var mapping = new CatalogContent(UUID.fromString("058743b8-3adf-51b5-8118-a1b6af9cf62c"), UUID.randomUUID(), CATALOG);
        assertTrue(hashes.supports("SIMULATION"));
        assertFalse(hashes.supports("THEORY"));
        assertTrue(hashes.matches(source("B", PRACTICE, MANIFEST, RELEASE), mapping));
        assertTrue(hashes.matches(source("C1", PRACTICE, MANIFEST, RELEASE), mapping));
        assertFalse(hashes.matches(source("A1", PRACTICE, MANIFEST, RELEASE), mapping));
        assertFalse(hashes.matches(source("B", CATALOG, MANIFEST, RELEASE), mapping));
        assertFalse(hashes.matches(source("B", PRACTICE, CATALOG, RELEASE), mapping));
        assertFalse(hashes.matches(source("B", PRACTICE, MANIFEST, CATALOG), mapping));
        assertFalse(hashes.matches(source("B", PRACTICE, MANIFEST, RELEASE),
                new CatalogContent(UUID.randomUUID(), mapping.mappingId(), CATALOG)));
    }

    private static SourceContent source(String license, String practice, String manifest, String release) {
        return new SourceContent(UUID.fromString("9d58103d-6b67-324e-af6e-c6d4f8f3cca4"), null, 1,
                "dts-simulation-120-card01-v1", license, null, "PRACTICE_SIMULATION_SNAPSHOT_V1", practice,
                new SimulationProof("scoring-d8eada9126437bf16a624cbe7c27ccf95b69498d2c0838a9239bca622b78b658",
                        manifest, "DTS_CATALOG_SNAPSHOT_SHA256_V1_CANDIDATE", CATALOG, release));
    }
}
