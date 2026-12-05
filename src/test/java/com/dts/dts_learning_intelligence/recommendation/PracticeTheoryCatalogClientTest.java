package com.dts.dts_learning_intelligence.recommendation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PracticeTheoryCatalogClientTest {
    private static final String HASH="a".repeat(64);
    private static final String BANK="practice-fixture";
    private static final String SCHEMA="PRACTICE_QUESTION_SNAPSHOT_V1";

    @Test
    void authenticatedReadChecksScopeAndPreservesLockedOrder() throws Exception {
        var first=new PracticeTheoryCatalogClient.Item(UUID.randomUUID(),1,21,2,HASH);
        var second=new PracticeTheoryCatalogClient.Item(UUID.randomUUID(),2,22,3,"b".repeat(64));
        var body=new PracticeTheoryCatalogClient.Proof(1,BANK,"B",SCHEMA,Instant.now().toString(),0,List.of(first,second));
        byte[] encoded=new ObjectMapper().writeValueAsBytes(body);
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/api/v1/internal/learning-catalog/theory",exchange -> {
            try {
                if (!"Bearer fixture.token".equals(exchange.getRequestHeaders().getFirst("Authorization"))
                        || !"licenseClass=B".equals(exchange.getRequestURI().getRawQuery())) {
                    exchange.sendResponseHeaders(401,-1);
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type","application/json");
                exchange.sendResponseHeaders(200,encoded.length);
                exchange.getResponseBody().write(encoded);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            var client=new PracticeTheoryCatalogClient(URI.create("http://127.0.0.1:"+server.getAddress().getPort()));
            var proof=client.read(BANK,"B","fixture.token");
            assertEquals(List.of(second,first),client.verifyOrdered(proof,BANK,"B",SCHEMA,
                    List.of(expect(second),expect(first))));
            assertEquals("SOURCE_HASH_SCHEMA_MISMATCH",assertThrows(PracticeTheoryCatalogClient.Rejected.class,
                    () -> client.verifyOrdered(proof,BANK,"B","DTS_CATALOG_SNAPSHOT_SHA256_V1_CANDIDATE",
                            List.of(expect(first)))).getMessage());
            assertThrows(PracticeTheoryCatalogClient.Rejected.class,() -> client.read("wrong-bank","B","fixture.token"));
            assertThrows(PracticeTheoryCatalogClient.Rejected.class,() -> client.read(BANK,"B","invalid.token"));
            assertThrows(PracticeTheoryCatalogClient.Rejected.class,() -> client.verifyOrdered(proof,BANK,"B",SCHEMA,
                    List.of(new PracticeTheoryCatalogClient.Expected(first.contentId(),first.practiceId(),
                            first.sourceNumber(),first.contentVersion()+1,HASH))));
            assertThrows(PracticeTheoryCatalogClient.Rejected.class,() -> client.verifyOrdered(
                    new PracticeTheoryCatalogClient.Proof(1,BANK,"B",SCHEMA,Instant.now().minusSeconds(300).toString(),
                            0,List.of(first)),BANK,"B",SCHEMA,List.of(expect(first))));
        } finally {
            server.stop(0);
        }
        System.out.println("PASS AI Practice catalog proof: authenticated scope, ordered IDs, digest, version and freshness");
    }

    private static PracticeTheoryCatalogClient.Expected expect(PracticeTheoryCatalogClient.Item item) {
        return new PracticeTheoryCatalogClient.Expected(item.contentId(),item.practiceId(),item.sourceNumber(),
                item.contentVersion(),item.sourceHash());
    }
}
