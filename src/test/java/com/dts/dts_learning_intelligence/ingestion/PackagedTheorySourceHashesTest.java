package com.dts.dts_learning_intelligence.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PackagedTheorySourceHashesTest {
    @Test
    void bundledProofLoadsWithApprovedDigestAndResolvesBothHashSchemas() throws Exception {
        String location="knowledge/theory-source-hash-proof.json";
        String checksum="d4e76244c26495f042b14d45b5c6b40b1bc499ea7860177491452e19f8958686";
        var loader=new ApprovedTheorySourceHashes("classpath:"+location,checksum);
        var resource=new ClassPathResource(location);
        ApprovedTheorySourceHashes.Proof proof;
        try (var input=resource.getInputStream()) {
            proof=new ObjectMapper().readValue(input,ApprovedTheorySourceHashes.Proof.class);
        }
        assertEquals("APPROVED",proof.reviewState());
        assertEquals(600,proof.items().size());
        assertEquals(UUID.fromString("46b8625a-427e-57eb-8b15-2173cae517f2"),proof.releaseId());
        for (var row : proof.items()) {
            assertNotEquals(row.catalogHash(),row.practiceHash());
            String license=row.licenses().get(0);
            var source=new LearningContentHashVerifier.SourceContent(row.contentId(),row.practiceId(),
                    row.sourceNumber(),proof.bankVersion(),license,row.contentVersion(),proof.practiceHashSchema(),row.practiceHash());
            assertTrue(loader.matches(source,new LearningContentHashVerifier.CatalogContent(
                    proof.releaseId(),UUID.randomUUID(),row.catalogHash())));
            assertEquals(row,loader.expectedPracticeContent(proof.releaseId(),proof.catalogReleaseHash(),proof.bankVersion(),
                    license,row.contentId(),row.practiceId(),row.sourceNumber(),row.contentVersion(),row.catalogHash()).orElseThrow());
        }
        var first=proof.items().get(0);
        assertTrue(loader.expectedPracticeContent(proof.releaseId(),"a".repeat(64),proof.bankVersion(),"B",
                first.contentId(),first.practiceId(),first.sourceNumber(),first.contentVersion(),first.catalogHash()).isEmpty());
        System.out.println("PASS Packaged Theory Source Hashes: 600 approved source pairs");
    }
}
