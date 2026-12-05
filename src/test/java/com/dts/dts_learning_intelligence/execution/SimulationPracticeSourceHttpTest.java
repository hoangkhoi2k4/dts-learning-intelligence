package com.dts.dts_learning_intelligence.execution;

import com.dts.dts_learning_intelligence.security.JwtAccessVerifier;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SimulationPracticeSourceHttpTest {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String BANK="simulation-fixture", SCORING="scoring-fixture", MANIFEST="a".repeat(64);
    private static final String TOKEN="fixture-only";
    private static final Set<String> RIGHTS=Set.of("simulations:read","simulations:learn","media:read");

    @Test
    void sendsStableCreateEventAndReadsKnownAttemptWithoutRecreating() throws Exception {
        UUID learner=UUID.randomUUID(), scenario=UUID.randomUUID(), attempt=UUID.randomUUID(), command=UUID.randomUUID();
        var verifier=mock(JwtAccessVerifier.class);
        when(verifier.hasPermissions(TOKEN,learner,RIGHTS)).thenReturn(true);
        var selected=new AtomicReference<>("B");
        var creates=new AtomicInteger();
        var scenarioList=JSON.createArrayNode();
        scenarioList.addObject().put("scenarioId",scenario.toString()).put("durationMs",27000);
        for (int i=1;i<120;i++) scenarioList.addObject().put("scenarioId",UUID.randomUUID().toString()).put("durationMs",27000);
        var catalog=JSON.createObjectNode().put("userId",learner.toString()).put("licenseClass","B").put("bankReady",true)
                .put("bankVersion",BANK).put("scoringVersion",SCORING).put("manifestSha256",MANIFEST);
        catalog.set("scenarios",scenarioList);
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/api/v1/users/me",exchange -> reply(exchange,JSON.createObjectNode()
                .put("id",learner.toString()).put("status","ACTIVE").put("selectedLicenseClass",selected.get())));
        var roles=JSON.createArrayNode();
        var permissions=roles.addObject().putArray("permissions");
        RIGHTS.forEach(permissions::add);
        server.createContext("/api/v1/users/me/roles",exchange -> reply(exchange,roles));
        server.createContext("/api/v1/simulations/catalog",exchange -> reply(exchange,catalog));
        server.createContext("/api/v1/simulations/attempts",exchange -> {
            if ("POST".equals(exchange.getRequestMethod())) {
                creates.incrementAndGet();
                var body=JSON.readTree(exchange.getRequestBody());
                if (!command.toString().equals(body.path("eventId").asText())
                        || !scenario.toString().equals(body.path("scenarioId").asText())
                        || !BANK.equals(body.path("bankVersion").asText()) || !"B".equals(body.path("licenseClass").asText())) {
                    exchange.sendResponseHeaders(409,-1);
                    exchange.close();
                    return;
                }
            } else if (!exchange.getRequestURI().getPath().endsWith("/"+attempt)) {
                exchange.sendResponseHeaders(404,-1);
                exchange.close();
                return;
            }
            reply(exchange,JSON.createObjectNode().put("attemptId",attempt.toString()).put("scenarioId",scenario.toString())
                    .put("bankVersion",BANK).put("scoringVersion",SCORING)
                    .put("status","POST".equals(exchange.getRequestMethod()) ? "CREATED" : "INTERRUPTED"));
        });
        server.start();
        try {
            var origin=URI.create("http://127.0.0.1:"+server.getAddress().getPort());
            var source=new SimulationPracticeSource(verifier,origin,origin,"fixture-service","fixture-only");
            String authorization="Bearer "+TOKEN;
            assertThrows(IllegalStateException.class,() -> source.verify(learner,"B",authorization,BANK,SCORING,
                    "b".repeat(64),Set.of(scenario)));
            selected.set("C1");
            assertThrows(IllegalStateException.class,() -> source.verify(learner,"B",authorization,BANK,SCORING,
                    MANIFEST,Set.of(scenario)));
            selected.set("B");
            source.verify(learner,"B",authorization,BANK,SCORING,MANIFEST,Set.of(scenario));
            assertEquals(attempt,source.startOrResume(command,null,scenario,"B",BANK,SCORING,authorization).id());
            assertEquals(attempt,source.startOrResume(command,null,scenario,"B",BANK,SCORING,authorization).id());
            var resume=source.startOrResume(command,attempt,scenario,"B",BANK,SCORING,authorization);
            assertEquals(SimulationPracticeSource.SourceStatus.INTERRUPTED,resume.status());
            assertEquals(2,creates.get());
        } finally {
            server.stop(0);
        }
    }

    private static void reply(HttpExchange exchange,com.fasterxml.jackson.databind.JsonNode data) throws IOException {
        try {
            if (!("Bearer "+TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                exchange.sendResponseHeaders(401,-1);
                return;
            }
            var envelope=JSON.createObjectNode().put("success",true);
            envelope.set("data",data);
            byte[] body=JSON.writeValueAsBytes(envelope);
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(200,body.length);
            exchange.getResponseBody().write(body);
        } finally {
            exchange.close();
        }
    }
}
