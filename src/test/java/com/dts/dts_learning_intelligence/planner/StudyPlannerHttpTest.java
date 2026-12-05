package com.dts.dts_learning_intelligence.planner;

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
import java.time.LocalDate;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class StudyPlannerHttpTest {
    private static final String BASE="/api/learning-intelligence/v1/me";
    private static final String ISSUER="study-planner-fixture";
    private static final byte[] KEY="test-only-key-for-study-planner-fixture".getBytes(StandardCharsets.US_ASCII);

    @Test
    void acceptsOnlyAuthenticatedOwnerAndUsesTheServerRevision() throws Exception {
        try (var app=new AnnotationConfigWebApplicationContext()) {
            app.setServletContext(new MockServletContext());
            app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("planner-http-fixture",Map.of(
                    "dts.study-planner.enabled","true","jwt.issuer",ISSUER,
                    "jwt.access-secret",Base64.getEncoder().encodeToString(KEY))));
            app.register(WebFixture.class);
            app.refresh();
            var mvc=MockMvcBuilders.webAppContextSetup(app)
                    .addFilters(app.getBean("springSecurityFilterChain",Filter.class)).build();
            var service=app.getBean(StudyPlannerService.class);
            UUID learner=UUID.randomUUID(),goal=UUID.randomUUID(),plan=UUID.randomUUID(),item=UUID.randomUUID();
            String jwt="Bearer "+Jwts.builder().issuer(ISSUER).subject(learner.toString()).claim("type","access")
                    .expiration(Date.from(Instant.now().plusSeconds(120))).signWith(Keys.hmacShaKeyFor(KEY)).compact();
            String today=BASE+"/plans/today";
            var body=new StudyPlannerService.Plan(plan,goal,LocalDate.of(2026,12,4),"Asia/Ho_Chi_Minh",30,
                    1,"PLANNED",List.of(),List.of());
            when(service.today(learner,"B")).thenReturn(body);
            when(service.generate(eq(learner),eq(new StudyPlannerService.Generate("B",false,0)),eq(jwt))).thenReturn(body);
            when(service.skip(learner,plan,item,0)).thenThrow(new IllegalStateException("STUDY_PLAN_REVISION_CHANGED"));
            when(service.goalState(learner,"B")).thenReturn(new StudyPlannerService.GoalState(
                    "B",new StudyPlannerService.Goal(goal,"B","DAILY_PRACTICE",30,"Asia/Ho_Chi_Minh",2),15,60));
            mvc.perform(get(BASE+"/study-goal").param("licenseClass","B")).andExpect(status().isUnauthorized());
            mvc.perform(get(BASE+"/study-goal").param("licenseClass","B").param("userId",UUID.randomUUID().toString())
                    .header("Authorization",jwt)).andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("\"revision\":2")));
            verify(service).goalState(learner,"B");
            mvc.perform(get(today).param("licenseClass","B")).andExpect(status().isUnauthorized());
            mvc.perform(get(today).param("licenseClass","B").param("learner",UUID.randomUUID().toString())
                    .header("Authorization",jwt)).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"));
            mvc.perform(post(today+"/generate").header("Authorization",jwt).contentType("application/json")
                    .content("{\"licenseClass\":\"B\",\"expectedRevision\":0}")).andExpect(status().isOk());
            mvc.perform(post(BASE+"/plans/"+plan+"/items/"+item+"/skip").header("Authorization",jwt).contentType("application/json")
                    .content("{\"expectedRevision\":0}")).andExpect(status().isConflict());
            verify(service).today(learner,"B");
            verify(service).skip(learner,plan,item,0);
        }
    }

    @Configuration
    @EnableWebMvc
    @Import({StudyPlannerController.class,AiSecurityConfig.class})
    static class WebFixture {
        @Bean StudyPlannerService studyPlannerService() {
            return mock(StudyPlannerService.class);
        }
    }
}
