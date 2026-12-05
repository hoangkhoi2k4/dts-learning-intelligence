package com.dts.dts_learning_intelligence.execution;

import com.dts.dts_learning_intelligence.security.JwtAccessVerifier;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class IdentityLearningAccessClientTest {
    private static final String ISSUER="fixture-identity";
    private static final javax.crypto.SecretKey KEY=Jwts.SIG.HS256.key().build();
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final List<String> LEARNER_PERMISSIONS=List.of("practice:read","practice:exam");
    private static final List<String> SERVICE_PERMISSIONS=List.of("learning-results:reconcile","learning-executions:start");

    @Test
    void validatesLiveLearnerAndUsesOnlyTheDedicatedServiceIdentity() throws Exception {
        UUID learner=UUID.randomUUID(), service=UUID.randomUUID();
        String learnerBearer="Bearer "+token(learner,LEARNER_PERMISSIONS);
        String serviceToken=token(service,SERVICE_PERMISSIONS);
        var activePermission=new AtomicBoolean(true);
        var extraRole=new AtomicBoolean(false);
        var logins=new AtomicInteger();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/api/v1/users/me", exchange -> {
            if (!learnerBearer.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                reject(exchange,401);
                return;
            }
            reply(exchange,Map.of("id",learner,"status","ACTIVE","selectedLicenseClass","B"));
        });
        server.createContext("/api/v1/users/me/roles", exchange -> {
            if (!learnerBearer.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                reject(exchange,401);
                return;
            }
            var permissions=activePermission.get() ? LEARNER_PERMISSIONS : List.of("practice:read");
            reply(exchange,List.of(Map.of("permissions",permissions)));
        });
        server.createContext("/api/v1/auth/login", exchange -> {
            logins.incrementAndGet();
            var request=JSON.readTree(exchange.getRequestBody());
            if (!"learning-service".equals(request.path("username").asText())
                    || !"fixture-password".equals(request.path("password").asText())
                    || exchange.getRequestHeaders().containsKey("Authorization")) {
                reject(exchange,401);
                return;
            }
            var roles=extraRole.get() ? List.of("ROLE_LEARNING_SERVICE","ROLE_ADMIN") : List.of("ROLE_LEARNING_SERVICE");
            reply(exchange,Map.of("accessToken",serviceToken,"refreshToken","fixture-refresh","expiresIn",120,
                    "user",Map.of("id",service,"username","learning-service","roles",roles,
                            "permissions",SERVICE_PERMISSIONS)));
        });
        server.start();
        try {
            URI origin=URI.create("http://127.0.0.1:"+server.getAddress().getPort());
            var verifier=new JwtAccessVerifier(Base64.getEncoder().encodeToString(KEY.getEncoded()),ISSUER);
            var client=new IdentityLearningAccessClient(origin,verifier,"learning-service","fixture-password");
            assertNull(client.authorize(UUID.randomUUID(),"B",learnerBearer));
            assertNull(client.authorize(learner,"A",learnerBearer));
            assertNull(client.authorize(learner,"B","Bearer "+token(learner,List.of("practice:read"))));
            assertEquals(0,logins.get());
            assertEquals(serviceToken,client.authorize(learner,"B",learnerBearer));
            assertEquals(serviceToken,client.authorize(learner,"B",learnerBearer));
            assertEquals(1,logins.get());
            activePermission.set(false);
            assertNull(client.authorize(learner,"B",learnerBearer));
            assertEquals(1,logins.get());

            activePermission.set(true);
            extraRole.set(true);
            var badService=new IdentityLearningAccessClient(origin,verifier,"learning-service","fixture-password");
            assertNull(badService.authorize(learner,"B",learnerBearer));
            assertEquals(2,logins.get());
            System.out.println("PASS Identity Theory Access: signed learner scope, live permission and dedicated service account");
        } finally {
            server.stop(0);
        }
    }

    private static String token(UUID subject,List<String> permissions) {
        Instant now=Instant.now();
        return Jwts.builder().issuer(ISSUER).subject(subject.toString()).issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(120))).claim("permissions",permissions).signWith(KEY).compact();
    }

    private static void reply(HttpExchange exchange,Object data) throws IOException {
        byte[] body=JSON.writeValueAsBytes(Map.of("success",true,"data",data));
        exchange.getResponseHeaders().set("Content-Type","application/json");
        exchange.sendResponseHeaders(200,body.length);
        try (var output=exchange.getResponseBody()) { output.write(body); }
    }

    private static void reject(HttpExchange exchange,int status) throws IOException {
        exchange.sendResponseHeaders(status,-1);
        exchange.close();
    }

}
