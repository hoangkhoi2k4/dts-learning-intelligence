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

class TheoryExecutionHttpTest {
    private static final String URL = "/api/learning-intelligence/v1/me";
    private static final String ISSUER = "recommendation-http-fixture";
    private static final byte[] SIGNING_KEY = "test-only-key-for-local-profile-controller"
            .getBytes(StandardCharsets.US_ASCII);

    @Test
    void startRequiresJwtAndUsesAuthenticatedLearnerForLookup() throws Exception {
        try (var app=new AnnotationConfigWebApplicationContext()) {
            app.setServletContext(new MockServletContext());
            app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("theory-execution-fixture",Map.of(
                    "dts.theory-execution.enabled","true","dts.practice.adaptive-theory.enabled","true",
                    "dts.practice.catalog-proof.enabled","true","dts.theory-source-hashes.enabled","true",
                    "jwt.issuer",ISSUER,"jwt.access-secret",Base64.getEncoder().encodeToString(SIGNING_KEY))));
            app.register(WebFixture.class);
            app.refresh();
            var mvc=MockMvcBuilders.webAppContextSetup(app)
                    .addFilters(app.getBean("springSecurityFilterChain",Filter.class)).build();
            var service=app.getBean(TheoryExecutionService.class);
            UUID user=UUID.randomUUID(), proposal=UUID.randomUUID(), execution=UUID.randomUUID();
            String path=URL+"/recommendations/"+proposal+"/start";
            String getPath=URL+"/executions/"+execution;
            String bearer=token(user,false);
            String body="{\"licenseClass\":\"B\",\"timezone\":\"Asia/Ho_Chi_Minh\"}";
            var pending=new TheoryExecutionService.View(execution,proposal,null,"START_PENDING","Asia/Ho_Chi_Minh",null);
            when(service.start(user,proposal,"fixture-key","B","Asia/Ho_Chi_Minh",bearer)).thenReturn(pending);
            when(service.find(user,execution)).thenReturn(pending);
            mvc.perform(post(path).contentType("application/json").content(body))
                    .andExpect(status().isUnauthorized());
            mvc.perform(post(path).header("Authorization",bearer).contentType("application/json").content(body))
                    .andExpect(status().isBadRequest());
            mvc.perform(post(path).header("Authorization",bearer).header("Idempotency-Key","fixture-key")
                    .contentType("application/json").content(body)).andExpect(status().isAccepted());
            mvc.perform(get(getPath)).andExpect(status().isUnauthorized());
            mvc.perform(get(getPath).header("Authorization",bearer).param("userId",UUID.randomUUID().toString()))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"));
            mvc.perform(get(getPath).header("Authorization",token(UUID.randomUUID(),false)))
                    .andExpect(status().isNotFound());
            verify(service).find(user,execution);
        }
        System.out.println("PASS HTTP Theory Execution: JWT, idempotency and owner-scoped lookup");
    }

    @Test
    void simulationItemStartRequiresJwtAndPassesTheAuthenticatedOwner() throws Exception {
        try (var app=new AnnotationConfigWebApplicationContext()) {
            app.setServletContext(new MockServletContext());
            app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("playlist-http-fixture",Map.of(
                    "dts.theory-execution.enabled","true","dts.practice.adaptive-theory.enabled","true",
                    "dts.practice.catalog-proof.enabled","true","dts.theory-source-hashes.enabled","true",
                    "jwt.issuer",ISSUER,"jwt.access-secret",Base64.getEncoder().encodeToString(SIGNING_KEY))));
            app.register(WebFixture.class);
            app.refresh();
            var mvc=MockMvcBuilders.webAppContextSetup(app)
                    .addFilters(app.getBean("springSecurityFilterChain",Filter.class)).build();
            var playlists=app.getBean(SimulationPlaylistService.class);
            UUID learner=UUID.randomUUID(), other=UUID.randomUUID(), execution=UUID.randomUUID(), item=UUID.randomUUID();
            UUID attempt=UUID.randomUUID();
            var path=URL+"/executions/"+execution+"/items/"+item+"/start";
            var auth=token(learner,false);
            var otherAuth=token(other,false);
            var response=new SimulationPlaylistService.ItemStart(new SimulationPlaylistService.Item(
                    item,1,UUID.randomUUID(),attempt,"IN_PROGRESS"),"INTERRUPTED");
            when(playlists.startItem(learner,execution,item,"item-key",auth)).thenReturn(response);
            when(playlists.startItem(other,execution,item,"item-key",otherAuth))
                    .thenThrow(new IllegalStateException("SIMULATION_PLAYLIST_NOT_FOUND"));
            mvc.perform(post(path).header("Idempotency-Key","item-key")).andExpect(status().isUnauthorized());
            mvc.perform(post(path).header("Idempotency-Key","item-key").header("Authorization",otherAuth))
                    .andExpect(status().isNotFound());
            mvc.perform(post(path).header("Idempotency-Key","item-key").header("Authorization",auth))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.item.attemptId").value(attempt.toString()))
                    .andExpect(header().string("Cache-Control","no-store"));
        }
    }

    @Test
    void simulationReconcileUsesAuthenticatedOwnerAndPreservesRetryState() throws Exception {
        try (var app=new AnnotationConfigWebApplicationContext()) {
            app.setServletContext(new MockServletContext());
            app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("reconcile-http-fixture",Map.of(
                    "dts.theory-execution.enabled","true","dts.practice.adaptive-theory.enabled","true",
                    "dts.practice.catalog-proof.enabled","true","dts.theory-source-hashes.enabled","true",
                    "jwt.issuer",ISSUER,"jwt.access-secret",Base64.getEncoder().encodeToString(SIGNING_KEY))));
            app.register(WebFixture.class);
            app.refresh();
            var mvc=MockMvcBuilders.webAppContextSetup(app)
                    .addFilters(app.getBean("springSecurityFilterChain",Filter.class)).build();
            var reconciler=app.getBean(SimulationPlaylistReconciliation.class);
            UUID learner=UUID.randomUUID(), execution=UUID.randomUUID(), item=UUID.randomUUID();
            var path=URL+"/executions/"+execution+"/items/"+item+"/reconcile";
            var auth=token(learner,false);
            when(reconciler.reconcile(learner,execution,item,auth)).thenReturn(new SimulationPlaylistReconciliation.View(
                    execution,item,UUID.randomUUID(),"COMPLETED_SYNC_PENDING",false,"NOT_READY"));
            mvc.perform(post(path)).andExpect(status().isUnauthorized());
            mvc.perform(post(path).header("Authorization",auth)).andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.reason").value("NOT_READY"))
                    .andExpect(header().string("Cache-Control","no-store"));
            verify(reconciler).reconcile(learner,execution,item,auth);
        }
    }

    private static String token(UUID user, boolean refresh) {
        return "Bearer " + Jwts.builder().issuer(ISSUER).subject(user.toString())
                .expiration(Date.from(Instant.now().plusSeconds(120))).claim("type",refresh ? "refresh" : "access")
                .signWith(Keys.hmacShaKeyFor(SIGNING_KEY)).compact();
    }

    @Configuration
    @EnableWebMvc
    @Import({AiSecurityConfig.class,TheoryExecutionController.class})
    static class WebFixture {
        @Bean SimulationPlaylistReconciliation simulationPlaylistReconciliation() {
            return mock(SimulationPlaylistReconciliation.class);
        }

        @Bean SimulationPlaylistService simulationPlaylistService() {
            return mock(SimulationPlaylistService.class);
        }

        @Bean TheoryExecutionService theoryExecutionService() {
            return mock(TheoryExecutionService.class);
        }
    }
}
