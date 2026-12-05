package com.dts.dts_learning_intelligence.ingestion;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static com.dts.dts_learning_intelligence.ingestion.LearningResultEnvelopeManifest.JSON;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class PracticeLearningResultRecoveryTest {
    @Test
    void recoversOnlyTheExpectedScopeAndDoesNotFollowRedirects() throws Exception {
        UUID user = UUID.randomUUID(), session = UUID.randomUUID();
        var root = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree("""
                {"schemaVersion":2,"eventType":"RESULT_FINALIZED","sourceService":"dts-practice",
                 "occurredAt":"2026-12-04T02:00:00Z","licenseClass":"B","domain":"THEORY","bankVersion":"fixture-theory",
                 "resultKey":"fixture-result","sourceType":"THEORY_EXAM"}
                """);
        root.put("userId",user.toString()); root.put("sourceSessionId",session.toString());
        root.put("eventId",UUID.randomUUID().toString());
        var item = root.putArray("items").addObject();
        item.put("finalizedAt","2026-12-04T02:00:00Z"); item.put("sourceOutcomeKey","fixture-item"); item.put("sourceRevision",1);
        var manifest = root.putObject("manifest");
        manifest.put("expectedCount",1);
        manifest.putArray("items").addObject().put("itemHash",LearningResultEnvelopeManifest.hash(item))
                .put("sourceOutcomeKey","fixture-item").put("sourceRevision",1);
        manifest.put("checksum",LearningResultEnvelopeManifest.hash(manifest));
        byte[] body = root.toString().getBytes(StandardCharsets.UTF_8);

        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var redirected = new AtomicInteger();
        server.createContext("/api/v1/internal/learning-results",exchange -> {
            try {
                if (!"Bearer fixture-only".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(403,-1);
                } else if ("resultKey=redirect".equals(exchange.getRequestURI().getRawQuery())) {
                    exchange.getResponseHeaders().add("Location","/redirected");
                    exchange.sendResponseHeaders(302,-1);
                } else {
                    exchange.getResponseHeaders().add("Content-Type","application/json");
                    exchange.sendResponseHeaders(200,body.length);
                    exchange.getResponseBody().write(body);
                }
            } finally {
                exchange.close();
            }
        });
        server.createContext("/redirected",exchange -> {
            try {
                redirected.incrementAndGet();
                exchange.sendResponseHeaders(404,-1);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            var inbox = mock(LearningEventInbox.class);
            var env = new MockEnvironment();
            env.setActiveProfiles("local");
            var service = new PracticeLearningResultRecovery(inbox,env,
                    URI.create("http://127.0.0.1:"+server.getAddress().getPort()));
            var scope = new PracticeLearningResultRecovery.Scope("fixture-result",user,session,"THEORY","fixture-theory","B");
            service.recover(scope,"fixture-only");
            verify(inbox).receive(any());
            var wrong = new PracticeLearningResultRecovery.Scope("fixture-result",UUID.randomUUID(),session,"THEORY","fixture-theory","B");
            assertThrows(IllegalArgumentException.class, () -> service.recover(wrong,"fixture-only"));
            var redirect = new PracticeLearningResultRecovery.Scope("redirect",user,session,"THEORY","fixture-theory","B");
            assertThrows(java.io.IOException.class, () -> service.recover(redirect,"fixture-only"));
            assertEquals(0,redirected.get());
            verifyNoMoreInteractions(inbox);
        } finally {
            server.stop(0);
        }
    }
}
