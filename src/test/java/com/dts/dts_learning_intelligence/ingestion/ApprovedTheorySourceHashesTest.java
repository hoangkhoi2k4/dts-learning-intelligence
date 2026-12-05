package com.dts.dts_learning_intelligence.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ApprovedTheorySourceHashesTest {
    @Test
    void approvalPinsBytesAndScopeWithoutEquatingHashSchemas() throws Exception {
        UUID release=UUID.randomUUID(),content=UUID.randomUUID(),mapping=UUID.randomUUID();
        String practice="a".repeat(64), catalog="b".repeat(64);
        var items=List.of(new ApprovedTheorySourceHashes.Row(content,31,1,"2",List.of("B"),catalog,practice));
        var proof=new ApprovedTheorySourceHashes.Proof(1,"APPROVED",release,"fixture-bank",catalog,
                ApprovedTheorySourceHashes.CATALOG_SCHEMA,ApprovedTheorySourceHashes.PRACTICE_SCHEMA,items);
        var json=new ObjectMapper();
        byte[] verified=json.writeValueAsBytes(proof);
        var verifier=new ApprovedTheorySourceHashes(new ByteArrayResource(verified),ApprovedTheorySourceHashes.digest(verified));
        var correct=new LearningContentHashVerifier.SourceContent(content,31,1,"fixture-bank","B","2",
                ApprovedTheorySourceHashes.PRACTICE_SCHEMA,practice);
        var binding=new LearningContentHashVerifier.CatalogContent(release,mapping,catalog);
        assertTrue(verifier.matches(correct,binding));
        assertFalse(verifier.matches(correct,new LearningContentHashVerifier.CatalogContent(UUID.randomUUID(),mapping,catalog)));
        assertFalse(verifier.matches(new LearningContentHashVerifier.SourceContent(content,31,1,"fixture-bank","C1","2",
                ApprovedTheorySourceHashes.PRACTICE_SCHEMA,practice),binding));
        assertFalse(verifier.matches(new LearningContentHashVerifier.SourceContent(content,31,1,"fixture-bank","B","3",
                ApprovedTheorySourceHashes.PRACTICE_SCHEMA,practice),binding));
        assertFalse(verifier.matches(new LearningContentHashVerifier.SourceContent(content,31,1,"fixture-bank","B","2",
                ApprovedTheorySourceHashes.CATALOG_SCHEMA,catalog),binding));
        assertThrows(IllegalArgumentException.class,() -> new ApprovedTheorySourceHashes(
                new ByteArrayResource(verified),"c".repeat(64)));
        var candidate=json.writeValueAsBytes(new ApprovedTheorySourceHashes.Proof(1,"CANDIDATE",release,"fixture-bank",
                catalog,ApprovedTheorySourceHashes.CATALOG_SCHEMA,ApprovedTheorySourceHashes.PRACTICE_SCHEMA,items));
        assertThrows(IllegalArgumentException.class,() -> new ApprovedTheorySourceHashes(
                new ByteArrayResource(candidate),ApprovedTheorySourceHashes.digest(candidate)));
        System.out.println("PASS Theory source hash bridge: approved bytes, scope and version");
    }
}
