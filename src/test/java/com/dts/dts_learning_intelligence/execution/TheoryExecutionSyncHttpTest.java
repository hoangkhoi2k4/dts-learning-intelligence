package com.dts.dts_learning_intelligence.execution;

import com.dts.dts_learning_intelligence.config.AiSecurityConfig;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.Map;
import java.util.UUID;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class TheoryExecutionSyncHttpTest {
    private static final String URL = "/api/learning-intelligence/v1/me";
    private static final String ISSUER = "recommendation-http-fixture";
    private static final byte[] SIGNING_KEY = "test-only-key-for-local-profile-controller"
            .getBytes(StandardCharsets.US_ASCII);

    @Test
    void syncStatusIsOwnedAndRetryRequiresAuthentication() throws Exception {
        try (var app=new AnnotationConfigWebApplicationContext()) {
            app.setServletContext(new MockServletContext());
            app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("theory-sync-fixture",Map.of(
                    "dts.theory-execution-sync.enabled","true","dts.learning-results.reconciliation.enabled","true",
                    "jwt.issuer",ISSUER,"jwt.access-secret",Base64.getEncoder().encodeToString(SIGNING_KEY))));
            app.register(WebFixture.class);
            app.refresh();
            var mvc=MockMvcBuilders.webAppContextSetup(app)
                    .addFilters(app.getBean("springSecurityFilterChain",Filter.class)).build();
            var service=app.getBean(TheoryExecutionReconciliation.class);
            UUID user=UUID.randomUUID(), execution=UUID.randomUUID();
            String status=URL+"/executions/"+execution+"/sync";
            String retry=URL+"/executions/"+execution+"/reconcile";
            String bearer=token(user,false);
            var pending=new TheoryExecutionReconciliation.View(execution,execution,
                    "COMPLETED_SYNC_PENDING",null,null,null,"EVIDENCE_NOT_READY");
            when(service.status(user,execution)).thenReturn(pending);
            when(service.reconcile(user,execution,bearer)).thenReturn(pending);
            mvc.perform(post(retry)).andExpect(status().isUnauthorized());
            mvc.perform(get(status)).andExpect(status().isUnauthorized());
            mvc.perform(get(status).header("Authorization",bearer).param("userId",UUID.randomUUID().toString()))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"));
            mvc.perform(get(status).header("Authorization",token(UUID.randomUUID(),false)))
                    .andExpect(status().isNotFound());
            mvc.perform(post(retry).header("Authorization",bearer)).andExpect(status().isAccepted());
            verify(service).reconcile(user,execution,bearer);
        }
        System.out.println("PASS HTTP Theory Execution Sync: JWT, owner-scoped read and pending reconciliation");
    }

    private static String token(UUID user, boolean refresh) {
        return "Bearer " + Jwts.builder().issuer(ISSUER).subject(user.toString())
                .expiration(Date.from(Instant.now().plusSeconds(120))).claim("type",refresh ? "refresh" : "access")
                .signWith(Keys.hmacShaKeyFor(SIGNING_KEY)).compact();
    }

    @Configuration
    @EnableWebMvc
    @Import({AiSecurityConfig.class,TheoryExecutionSyncController.class})
    static class WebFixture {
        @Bean TheoryExecutionReconciliation theoryExecutionReconciliation() {
            return mock(TheoryExecutionReconciliation.class);
        }
    }
}
