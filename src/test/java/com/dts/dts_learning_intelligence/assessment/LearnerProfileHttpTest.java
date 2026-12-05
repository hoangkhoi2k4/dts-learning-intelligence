package com.dts.dts_learning_intelligence.assessment;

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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class LearnerProfileHttpTest {
    private static final String URL = "/api/learning-intelligence/v1/me/profile";
    private static final String ISSUER = "profile-http-fixture";
    private static final byte[] SIGNING_KEY = "test-only-key-for-local-profile-controller"
            .getBytes(StandardCharsets.US_ASCII);

    @Test
    void authenticatedLearnerReadsOwnScopeAndCannotChooseAnotherUser() throws Exception {
        try (var app = new AnnotationConfigWebApplicationContext()) {
            app.setServletContext(new MockServletContext());
            app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("profile-http-fixture",Map.of(
                    "dts.learner-profile.enabled","true",
                    "jwt.issuer",ISSUER,"jwt.access-secret",Base64.getEncoder().encodeToString(SIGNING_KEY))));
            app.register(WebFixture.class);
            app.refresh();
            var mvc = MockMvcBuilders.webAppContextSetup(app)
                    .addFilters(app.getBean("springSecurityFilterChain",Filter.class)).build();
            var query = app.getBean(LearnerProfileQuery.class);
            UUID signedUser = UUID.randomUUID();
            UUID other = UUID.randomUUID();
            String bearer = token(signedUser,false);

            when(query.theory(signedUser,"B")).thenReturn(new LearnerProfileQuery.View(
                    "THEORY","LICENSE","B","test",null,null,null,null,null,null,null,null,
                    "NO_LEARNING_DATA",List.of()));
            when(query.simulation(signedUser,"B")).thenReturn(new LearnerProfileQuery.View(
                    "SIMULATION",null,"B",null,null,null,null,null,null,null,null,null,
                    "SIMULATION_SCOPE_UNVERIFIED",List.of()));

            mvc.perform(get(URL).param("domain","THEORY").param("licenseClass","B"))
                    .andExpect(status().isUnauthorized());
            mvc.perform(get(URL).param("domain","THEORY").param("licenseClass","B")
                    .header("Authorization",token(signedUser,true)))
                    .andExpect(status().isUnauthorized());
            mvc.perform(get(URL).param("domain","THEORY").param("licenseClass","B")
                    .param("userId",other.toString()).header("Authorization",bearer))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("NO_LEARNING_DATA")));
            mvc.perform(get(URL).param("domain","THEORY").param("licenseClass","UNKNOWN")
                    .header("Authorization",bearer)).andExpect(status().isBadRequest());
            mvc.perform(get(URL).param("domain","SIMULATION").param("licenseClass","B")
                    .header("Authorization",bearer)).andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("SIMULATION_SCOPE_UNVERIFIED")));
            verify(query).theory(signedUser,"B");
            verify(query).simulation(signedUser,"B");
            verifyNoMoreInteractions(query);
        }
        System.out.println("PASS HTTP Learner Profile: JWT, own scope, invalid license and Simulation gate");
    }

    private static String token(UUID user, boolean refresh) {
        return "Bearer " + Jwts.builder().issuer(ISSUER).subject(user.toString())
                .expiration(Date.from(Instant.now().plusSeconds(120))).claim("type",refresh ? "refresh" : "access")
                .signWith(Keys.hmacShaKeyFor(SIGNING_KEY)).compact();
    }

    @Configuration
    @EnableWebMvc
    @Import({AiSecurityConfig.class,LearnerProfileController.class})
    static class WebFixture {
        @Bean LearnerProfileQuery learnerProfileQuery() {
            return mock(LearnerProfileQuery.class);
        }
    }
}
