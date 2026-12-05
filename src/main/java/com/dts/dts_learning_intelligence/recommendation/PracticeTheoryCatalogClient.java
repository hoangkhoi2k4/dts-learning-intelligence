package com.dts.dts_learning_intelligence.recommendation;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

@Component
@ConditionalOnProperty(prefix="dts.practice.catalog-proof",name="enabled",havingValue="true")
public class PracticeTheoryCatalogClient {
    private static final String SOURCE_HASH_SCHEMA="PRACTICE_QUESTION_SNAPSHOT_V1";
    private static final int MAX_BYTES=512_000;
    private static final ObjectMapper JSON=new ObjectMapper();
    private final URI origin;
    private final RestClient practice;

    public PracticeTheoryCatalogClient(@Value("${dts.practice.catalog-proof.origin}") URI origin) {
        boolean local=List.of("localhost","127.0.0.1","[::1]").contains(
                origin.getHost()==null ? "" : origin.getHost());
        if (origin.getHost()==null || !("https".equals(origin.getScheme())
                || ("http".equals(origin.getScheme()) && local)) || origin.getUserInfo()!=null
                || origin.getQuery()!=null || origin.getFragment()!=null
                || !List.of("","/").contains(origin.getPath())) {
            throw new IllegalArgumentException("Invalid Practice proof origin");
        }
        this.origin=origin;
        var http=HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(2)).build();
        var factory=new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(4));
        this.practice=RestClient.builder().requestFactory(factory).build();
    }

    public record Item(UUID contentId,int practiceId,int sourceNumber,int contentVersion,String sourceHash) {}
    public record Proof(int schemaVersion,String bankVersion,String licenseClass,String hashSchema,
                        String observedAt,int excluded,List<Item> items) {}
    public record Expected(UUID contentId,int practiceId,int sourceNumber,int contentVersion,String sourceHash) {}

    public Proof read(String bank,String license,String token) {
        if (bank==null || bank.isBlank() || bank.length()>64 || license==null || !license.matches("[A-Z0-9]{1,8}")
                || token==null || !token.matches("[A-Za-z0-9._~-]{1,8192}")) {
            throw new IllegalArgumentException("INVALID_CATALOG_REQUEST");
        }
        URI uri=origin.resolve("/api/v1/internal/learning-catalog/theory?licenseClass="+license);
        var raw=practice.get().uri(uri).headers(h -> h.setBearerAuth(token)).exchange((request,response) -> {
            if (!response.getStatusCode().is2xxSuccessful()) throw new Rejected("PRACTICE_CATALOG_UNAVAILABLE");
            byte[] bytes=response.getBody().readNBytes(MAX_BYTES+1);
            if (bytes.length>MAX_BYTES) throw new Rejected("PRACTICE_CATALOG_TOO_LARGE");
            return JSON.readValue(bytes,Proof.class);
        });
        validate(raw,bank,license);
        return new Proof(raw.schemaVersion(),raw.bankVersion(),raw.licenseClass(),raw.hashSchema(),raw.observedAt(),
                raw.excluded(),List.copyOf(raw.items()));
    }

    public List<Item> verifyOrdered(Proof proof,String bank,String license,String expectedHashSchema,List<Expected> order) {
        validate(proof,bank,license);
        if (!proof.hashSchema().equals(expectedHashSchema)) throw new Rejected("SOURCE_HASH_SCHEMA_MISMATCH");
        if (order==null || order.isEmpty() || order.size()>50) throw new Rejected("INVALID_LOCKED_ORDER");
        var byContent=new HashMap<UUID,Item>();
        for (var item : proof.items()) byContent.put(item.contentId(),item);
        var seen=new HashSet<UUID>();
        var ordered=new ArrayList<Item>();
        for (var expected : order) {
            if (expected==null || expected.contentId()==null || !seen.add(expected.contentId())) {
                throw new Rejected("INVALID_LOCKED_ORDER");
            }
            Item actual=byContent.get(expected.contentId());
            if (actual==null || expected.practiceId()!=actual.practiceId() || expected.sourceNumber()!=actual.sourceNumber()
                    || expected.contentVersion()!=actual.contentVersion() || !actual.sourceHash().equals(expected.sourceHash())) {
                throw new Rejected("LOCKED_CONTENT_UNAVAILABLE");
            }
            ordered.add(actual);
        }
        return List.copyOf(ordered);
    }

    private static void validate(Proof proof,String bank,String license) {
        if (proof==null || proof.schemaVersion()!=1 || proof.excluded()<0 || !bank.equals(proof.bankVersion())
                || !license.equals(proof.licenseClass()) || !SOURCE_HASH_SCHEMA.equals(proof.hashSchema())
                || proof.items()==null || proof.items().size()>1000) {
            throw new Rejected("PRACTICE_CATALOG_SCOPE_MISMATCH");
        }
        try {
            Instant observed=Instant.parse(proof.observedAt());
            Instant now=Instant.now();
            if (observed.isBefore(now.minusSeconds(60)) || observed.isAfter(now.plusSeconds(5))) {
                throw new Rejected("PRACTICE_CATALOG_STALE");
            }
        } catch (java.time.format.DateTimeParseException | NullPointerException error) {
            throw new Rejected("INVALID_CATALOG_TIMESTAMP");
        }
        var content=new HashSet<UUID>();
        var practice=new HashSet<Integer>();
        var source=new HashSet<Integer>();
        for (var item : proof.items()) {
            if (item==null || item.contentId()==null || item.contentId().equals(new UUID(0,0))
                    || item.practiceId()<1 || item.sourceNumber()<1 || item.contentVersion()<1
                    || item.sourceHash()==null || !item.sourceHash().matches("[0-9a-f]{64}")
                    || !content.add(item.contentId()) || !practice.add(item.practiceId()) || !source.add(item.sourceNumber())) {
                throw new Rejected("INVALID_PRACTICE_CATALOG_ITEM");
            }
        }
    }

    public static final class Rejected extends IllegalStateException {
        Rejected(String code) { super(code); }
    }
}
