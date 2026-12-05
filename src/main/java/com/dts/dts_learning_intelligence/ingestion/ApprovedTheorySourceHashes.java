package com.dts.dts_learning_intelligence.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Component
@ConditionalOnProperty(prefix="dts.theory-source-hashes",name="enabled",havingValue="true")
public class ApprovedTheorySourceHashes implements LearningContentHashVerifier {
    static final String PRACTICE_SCHEMA="PRACTICE_QUESTION_SNAPSHOT_V1";
    static final String CATALOG_SCHEMA="DTS_CATALOG_SNAPSHOT_SHA256_V1_CANDIDATE";
    private final Proof proof;
    private final Map<UUID,Row> byContent;

    @Autowired
    public ApprovedTheorySourceHashes(@Value("${dts.theory-source-hashes.proof:classpath:knowledge/theory-source-hash-proof.json}") String resource,
                                      @Value("${dts.theory-source-hashes.approved-sha256:d4e76244c26495f042b14d45b5c6b40b1bc499ea7860177491452e19f8958686}") String expected) throws IOException {
        this(packaged(resource),expected);
    }

    ApprovedTheorySourceHashes(Resource resource,String expected) throws IOException {
        byte[] bytes;
        try (var input=resource.getInputStream()) {
            bytes=input.readNBytes(500_001);
        }
        if (bytes.length>500_000 || !digest(bytes).equals(expected)) {
            throw new IllegalArgumentException("Approved Theory hash proof digest differs");
        }
        proof=new ObjectMapper().readValue(bytes,Proof.class);
        if (proof.schemaVersion()!=1 || !"APPROVED".equals(proof.reviewState()) || proof.releaseId()==null
                || proof.bankVersion()==null || proof.bankVersion().isBlank() || !hash(proof.catalogReleaseHash())
                || !PRACTICE_SCHEMA.equals(proof.practiceHashSchema())
                || !CATALOG_SCHEMA.equals(proof.catalogHashSchema()) || proof.items()==null
                || proof.items().isEmpty() || proof.items().size()>1000) {
            throw new IllegalArgumentException("Invalid approved Theory hash proof");
        }
        var byId=new HashMap<UUID,Row>();
        var practiceIds=new HashSet<Integer>();
        var sourceNumbers=new HashSet<Integer>();
        for (var row : proof.items()) {
            if (row==null || row.contentId()==null || row.practiceId()<1 || row.sourceNumber()<1
                    || row.contentVersion()==null || !row.contentVersion().matches("[1-9][0-9]{0,9}")
                    || row.licenses()==null || row.licenses().isEmpty()
                    || row.licenses().stream().anyMatch(l -> l==null || !l.matches("[A-Z0-9]{1,8}"))
                    || !hash(row.catalogHash()) || !hash(row.practiceHash())
                    || !practiceIds.add(row.practiceId()) || !sourceNumbers.add(row.sourceNumber())
                    || byId.putIfAbsent(row.contentId(),row)!=null) {
                throw new IllegalArgumentException("Invalid item in approved Theory hash proof");
            }
        }
        byContent=Map.copyOf(byId);
    }

    @Override
    public boolean matches(SourceContent source,CatalogContent catalog) {
        if (source==null || catalog==null || source.contentId()==null || source.simulationProof()!=null
                || !proof.releaseId().equals(catalog.releaseId())) return false;
        var row=byContent.get(source.contentId());
        return row!=null && proof.bankVersion().equals(source.bank()) && PRACTICE_SCHEMA.equals(source.hashSchema())
                && Objects.equals(Integer.valueOf(row.practiceId()),source.practiceId())
                && row.sourceNumber()==source.sourceNumber() && row.contentVersion().equals(source.contentVersion())
                && source.license()!=null && row.licenses().contains(source.license())
                && row.practiceHash().equals(source.hash()) && row.catalogHash().equals(catalog.hash());
    }

    /** Resolve the exact Practice digest for an item in the approved release. */
    public Optional<Row> expectedPracticeContent(UUID releaseId,String releaseHash,String bank,
            String license,UUID contentId,int practiceId,int sourceNumber,String version,String catalogHash) {
        if (contentId==null || license==null || !proof.releaseId().equals(releaseId)
                || !proof.catalogReleaseHash().equals(releaseHash) || !proof.bankVersion().equals(bank)) {
            return Optional.empty();
        }
        var row=byContent.get(contentId);
        if (row==null || row.practiceId()!=practiceId || row.sourceNumber()!=sourceNumber
                || !row.contentVersion().equals(version) || !row.licenses().contains(license)
                || !row.catalogHash().equals(catalogHash)) {
            return Optional.empty();
        }
        return Optional.of(row);
    }

    public record Proof(int schemaVersion,String reviewState,UUID releaseId,String bankVersion,String catalogReleaseHash,
                        String catalogHashSchema,String practiceHashSchema,List<Row> items) {}
    public record Row(UUID contentId,int practiceId,int sourceNumber,String contentVersion,List<String> licenses,
                      String catalogHash,String practiceHash) {}

    private static Resource packaged(String location) {
        if (!location.matches("classpath:knowledge/[A-Za-z0-9_-]+\\.json")) {
            throw new IllegalArgumentException("Theory hash proof must be a packaged knowledge resource");
        }
        return new ClassPathResource(location.substring("classpath:".length()));
    }

    private static boolean hash(String value) {
        return value!=null && value.matches("[0-9a-f]{64}");
    }

    static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
