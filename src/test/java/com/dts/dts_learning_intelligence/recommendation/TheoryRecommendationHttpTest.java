package com.dts.dts_learning_intelligence.recommendation;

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
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class TheoryRecommendationHttpTest {
    private static final String URL = "/api/learning-intelligence/v1/me/recommendations";
    private static final String ISSUER = "recommendation-http-fixture";
    private static final byte[] SIGNING_KEY = "test-only-key-for-local-profile-controller"
            .getBytes(StandardCharsets.US_ASCII);

    @Test
    void previewAndPostRequireAccessTokenAndIgnoreClientUser() throws Exception {
        try (var app=new AnnotationConfigWebApplicationContext()) {
            app.setServletContext(new MockServletContext());
            app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("recommendation-http-fixture",Map.of(
                    "dts.theory-recommendations.enabled","true",
                    "jwt.issuer",ISSUER,"jwt.access-secret",Base64.getEncoder().encodeToString(SIGNING_KEY))));
            app.register(WebFixture.class);
            app.refresh();
            var mvc=MockMvcBuilders.webAppContextSetup(app)
                    .addFilters(app.getBean("springSecurityFilterChain",Filter.class)).build();
            var service=app.getBean(TheoryRecommendationService.class);
            UUID user=UUID.randomUUID();
            String bearer=token(user,false);
            var request=new TheoryRecommendationService.Request("THEORY","B",
                    TheoryRecommendationEngine.Goal.EXPLORATION,2,2,null);
            when(service.recommend(user,request,false,bearer)).thenReturn(TheoryRecommendationService.unavailable("PREVIEW"));
            when(service.recommend(user,request,true,bearer)).thenReturn(new TheoryRecommendationService.Result(
                    "READY",UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),120000,0,
                    Instant.now().plusSeconds(300).toString(),List.of()));
            String body="""
                    {"domain":"THEORY","licenseClass":"B","goal":"EXPLORATION","count":2,"budgetMinutes":2}
                    """;

            mvc.perform(post(URL).contentType("application/json").content(body)).andExpect(status().isUnauthorized());
            mvc.perform(post(URL).contentType("application/json").content(body)
                    .header("Authorization",token(user,true))).andExpect(status().isUnauthorized());
            mvc.perform(get(URL).param("domain","THEORY").param("licenseClass","B")
                    .param("goal","EXPLORATION").param("count","2").param("budgetMinutes","2")
                    .param("userId",UUID.randomUUID().toString()).header("Authorization",bearer))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"));
            mvc.perform(post(URL).contentType("application/json").content(body)
                    .param("userId",UUID.randomUUID().toString()).header("Authorization",bearer))
                    .andExpect(status().isCreated());
            verify(service).recommend(user,request,false,bearer);
            verify(service).recommend(user,request,true,bearer);
            verifyNoMoreInteractions(service);
        }
        System.out.println("PASS HTTP Recommendation: authenticated preview and proposal");
    }

    private static String token(UUID user, boolean refresh) {
        return "Bearer " + Jwts.builder().issuer(ISSUER).subject(user.toString())
                .expiration(Date.from(Instant.now().plusSeconds(120))).claim("type",refresh ? "refresh" : "access")
                .signWith(Keys.hmacShaKeyFor(SIGNING_KEY)).compact();
    }

    @Configuration
    @EnableWebMvc
    @Import({AiSecurityConfig.class,TheoryRecommendationController.class})
    static class WebFixture {
        @Bean TheoryRecommendationService theoryRecommendationService() {
            return mock(TheoryRecommendationService.class);
        }
    }
}
