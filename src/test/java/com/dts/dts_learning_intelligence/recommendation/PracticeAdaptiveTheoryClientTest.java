package com.dts.dts_learning_intelligence.recommendation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class PracticeAdaptiveTheoryClientTest {
    @Test
    void looksUpTheSameExecutionAfterLostResponse() throws Exception {
        var json=new ObjectMapper();
        UUID execution=UUID.randomUUID(), learner=UUID.randomUUID(), release=UUID.randomUUID();
        var lock=new LockedTheoryPracticePreflight.VerifiedOrder(UUID.randomUUID(),release,"fixture","B",List.of(
                new LockedTheoryPracticePreflight.Item(1,UUID.randomUUID(),22,2,1,"a".repeat(64)),
                new LockedTheoryPracticePreflight.Item(2,UUID.randomUUID(),11,1,1,"b".repeat(64))));
        var saved=new AtomicReference<PracticeAdaptiveTheoryClient.Start>();
        var received=new java.util.concurrent.atomic.AtomicInteger();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/api/v1/internal/adaptive-theory-sessions",exchange -> {
            try {
                if (!"Bearer service.token".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401,-1);
                    return;
                }
                if ("POST".equals(exchange.getRequestMethod())) {
                    var request=json.readValue(exchange.getRequestBody(),PracticeAdaptiveTheoryClient.Start.class);
                    int count=received.incrementAndGet();
                    if (!saved.compareAndSet(null,request) && !request.equals(saved.get())) {
                        exchange.sendResponseHeaders(409,-1);
                        return;
                    }
                    if (count==1) {
                        exchange.sendResponseHeaders(503,-1);
                        return;
                    }
                } else if (saved.get()==null || !exchange.getRequestURI().getPath().endsWith("/"+execution)
                        || !("owner="+learner).equals(exchange.getRequestURI().getRawQuery())) {
                    exchange.sendResponseHeaders(404,-1);
                    return;
                }
                byte[] data=json.writeValueAsBytes(new PracticeAdaptiveTheoryClient.Session(
                        execution,learner,"fixture","B","IN_PROGRESS",List.of(22,11)));
                exchange.getResponseHeaders().set("Content-Type","application/json");
                exchange.sendResponseHeaders(200,data.length);
                exchange.getResponseBody().write(data);
            } finally { exchange.close(); }
        });
        server.start();
        try {
            var client=new PracticeAdaptiveTheoryClient(URI.create("http://127.0.0.1:"+server.getAddress().getPort()));
            assertTrue(client.lookup(execution,learner,lock,"service.token").isEmpty());
            assertThrows(IllegalStateException.class,
                    () -> client.start(execution,learner,lock,"Asia/Ho_Chi_Minh",2,"service.token"));
            var recovered=client.lookup(execution,learner,lock,"service.token").orElseThrow();
            assertEquals(List.of(22,11),recovered.practiceIds());
            assertEquals(recovered,client.start(execution,learner,lock,"Asia/Ho_Chi_Minh",2,"service.token"));
            assertEquals(lock.items(),saved.get().items());
            assertThrows(IllegalStateException.class,
                    () -> client.start(execution,learner,lock,"Asia/Ho_Chi_Minh",3,"service.token"));
        } finally { server.stop(0); }
        System.out.println("PASS AI Practice Adaptive client: same execution id, lookup and exact ordered questions");
    }
}
