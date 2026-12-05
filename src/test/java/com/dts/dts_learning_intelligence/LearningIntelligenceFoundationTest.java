package com.dts.dts_learning_intelligence;

import com.dts.dts_learning_intelligence.rag.controller.RAGChatController;
import com.dts.dts_learning_intelligence.rag.config.RAGDatabaseInitializer;
import com.dts.dts_learning_intelligence.consumer.LearningEventKafkaConsumer;
import com.dts.dts_learning_intelligence.client.MockPracticeSessionClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import jakarta.persistence.EntityManagerFactory;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.*;
import java.time.*;
import java.util.*;
import javax.crypto.SecretKey;
import static org.junit.jupiter.api.Assertions.*;

/** Local/CI fixture only; never touches the main development DB. */
class LearningIntelligenceFoundationTest {
    private static final String BASE = "/api/learning-intelligence/v1";
    private static final String ISSUER = "dts-identity-service";
    private static final UUID A = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final UUID B = UUID.fromString("00000000-0000-4000-8000-000000000002");
    private static final UUID SKILL = UUID.fromString("00000000-0000-4000-8000-000000000003");
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final byte[] keyBytes = new byte[48];
    private final String secret;
    private final SecretKey key;
    LearningIntelligenceFoundationTest() {
        new SecureRandom().nextBytes(keyBytes);
        secret = Base64.getEncoder().encodeToString(keyBytes);
        key = Keys.hmacShaKeyFor(keyBytes);
    }
    private String password() {
        String password = System.getenv("DTS_AI_TEST_DB_PASSWORD");
        assertNotNull(password, "Local/CI fixture DB password required");
        assertFalse(password.isBlank());
        return password;
    }
    private String url(String db) {
        assertTrue(db.equals("postgres") || db.matches("dts_learning_intelligence_foundation_test_(fresh|legacy)_[0-9a-f]{12}"));
        return "jdbc:postgresql://127.0.0.1:5439/" + db;
    }
    private Connection connection(String db) throws SQLException {
        return DriverManager.getConnection(url(db), "dts_ai", password());
    }
    private Flyway flyway(String db) {
        return Flyway.configure().dataSource(url(db), "dts_ai", password())
                .locations("classpath:db/migration").schemas("public").defaultSchema("public")
                .baselineVersion("1").baselineOnMigrate(false).cleanDisabled(true)
                .validateMigrationNaming(true).load();
    }
    private ConfigurableApplicationContext start(String db) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove("systemEnvironment");
        env.getPropertySources().remove("systemProperties");
        env.getPropertySources().addFirst(new MapPropertySource("fixture", Map.of(
                "DTS_AI_LOCAL_DB_PASSWORD", password(), "JWT_ACCESS_SECRET", secret,
                "spring.datasource.url", url(db))));
        SpringApplication app = new SpringApplication(DtsLearningIntelligenceApplication.class);
        app.setEnvironment(env);
        app.setWebApplicationType(WebApplicationType.SERVLET);
        return app.run("--spring.profiles.active=local", "--spring.config.location=classpath:/application.yaml",
                "--server.port=0", "--spring.main.banner-mode=off");
    }
    private int port(ConfigurableApplicationContext ctx) {
        return ((WebServerApplicationContext)ctx).getWebServer().getPort();
    }
    private void exec(String db, String sql) throws SQLException {
        try (var c = connection(db); var s = c.createStatement()) { s.execute(sql); }
    }
    private long count(String db, String sql) throws SQLException {
        try (var c = connection(db); var s = c.createStatement(); var rs = s.executeQuery(sql)) {
            assertTrue(rs.next()); return rs.getLong(1);
        }
    }
    private String token(SecretKey signingKey, String issuer, UUID id, Instant expires, String type) {
        var builder = Jwts.builder().issuer(issuer).subject(id.toString())
                .issuedAt(java.util.Date.from(Instant.now().minusSeconds(60)))
                .claim("username", "fixture").claim("roles", List.of("ROLE_USER"))
                .claim("permissions", List.of());
        if (expires != null) builder.expiration(java.util.Date.from(expires));
        if (type != null) builder.claim("type", type);
        return builder.signWith(signingKey).compact();
    }
    private HttpResponse<String> request(int port, String path, String token, UUID spoof, String method) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(15));
        if (token != null) b.header("Authorization", "Bearer " + token);
        if (spoof != null) b.header("X-User-Id", spoof.toString());
        b.method(method, HttpRequest.BodyPublishers.noBody());
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
    private void seed(String db) throws SQLException {
        exec(db, "INSERT INTO public.skill_taxonomy(id,taxonomy_version,skill_code,skill_name,chapter_id,status) VALUES ('"+SKILL+"','tax-v1.0','FOUNDATION_TEST_SKILL','Synthetic test skill',1,'PUBLISHED')");
        try (var c = connection(db); var s = c.prepareStatement("""
            INSERT INTO public.learner_skill_profile
              (id,user_id,license_class,bank_version,taxonomy_version,skill_code,mastery_score,
               distinct_questions_count,distinct_sessions_count,total_attempts_count,correct_attempts_count,
               proficiency_status,confidence_score,review_interval_days,consecutive_correct_reviews,
               algorithm_version,explanation_reason,updated_at)
            VALUES (?,?,'B','dts-2026-600-v1','tax-v1.0','FOUNDATION_TEST_SKILL',?,1,1,1,1,
               'INSUFFICIENT_DATA',0,1,0,'fixture',?,now())
            """)) {
            for (UUID id : List.of(A,B)) {
                s.setObject(1, UUID.randomUUID()); s.setObject(2,id);
                s.setBigDecimal(3,new java.math.BigDecimal(id.equals(A)?"0.2000":"0.9000"));
                s.setString(4,id.equals(A)?"fixture-A":"fixture-B"); s.executeUpdate();
            }
        }
    }
    private void checkStartup(ConfigurableApplicationContext ctx) {
        assertEquals(7, ctx.getBean(EntityManagerFactory.class).getMetamodel().getEntities().size());
        assertEquals(0, ctx.getBeanNamesForType(RAGChatController.class).length);
        assertEquals(0, ctx.getBeanNamesForType(RAGDatabaseInitializer.class).length);
        assertEquals(0, ctx.getBeanNamesForType(LearningEventKafkaConsumer.class).length);
        assertEquals(0, ctx.getBeanNamesForType(MockPracticeSessionClient.class).length);
        ctx.getBean(Flyway.class).validate();
        assertEquals(0,ctx.getBean(Flyway.class).info().pending().length);
    }
    private void checkSecurity(int port) throws Exception {
        String path=BASE+"/me/profile?licenseClass=B";
        Instant future=Instant.now().plusSeconds(300);
        String good=token(key,ISSUER,A,future,null);
        byte[] wrongBytes = new byte[48]; new SecureRandom().nextBytes(wrongBytes);
        assertEquals(401,request(port,path,null,B,"GET").statusCode());
        assertEquals(401,request(port,path,token(Keys.hmacShaKeyFor(wrongBytes),ISSUER,A,future,null),null,"GET").statusCode());
        assertEquals(401,request(port,path,token(key,ISSUER,A,Instant.now().minusSeconds(5),null),null,"GET").statusCode());
        assertEquals(401,request(port,path,token(key,"wrong-issuer",A,future,null),null,"GET").statusCode());
        assertEquals(401,request(port,path,token(key,ISSUER,A,future,"refresh"),null,"GET").statusCode());
        assertEquals(401,request(port,path,token(key,ISSUER,A,null,null),null,"GET").statusCode());
        var profile=request(port,path,good,B,"GET");
        assertEquals(200,profile.statusCode());
        assertEquals(A.toString(),mapper.readTree(profile.body()).path("userId").asText());
        assertTrue(profile.body().contains("fixture-A")); assertFalse(profile.body().contains("fixture-B"));
        assertTrue(profile.headers().firstValue("X-Correlation-Id").isPresent());
        assertEquals(403,request(port,BASE+"/internal/mock/events",good,null,"POST").statusCode());
        assertEquals(403,request(port,BASE+"/internal/mock/batch-events",good,null,"POST").statusCode());
        assertEquals(403,request(port,BASE+"/me/plans",good,null,"POST").statusCode());
        assertEquals(403,request(port,BASE+"/admin/policies",good,null,"GET").statusCode());
        assertEquals(200,request(port,"/actuator/health/liveness",null,null,"GET").statusCode());
        assertEquals(200,request(port,"/actuator/health/foundation",null,null,"GET").statusCode());
        assertEquals(503,request(port,"/actuator/health/readiness",null,null,"GET").statusCode());
    }
    private void checkPolicy(String db) throws SQLException {
        String first = UUID.randomUUID().toString();
        String prefix = "INSERT INTO learning_intelligence.learning_policy(id,domain,policy_type,version,parameters,checksum,status,created_by,approved_by,approved_at,activated_at) VALUES (";
        String suffix = ",'{}'::jsonb,repeat('a',64),'ACTIVE','"+A+"','"+B+"',now(),now())";
        exec(db,prefix+"'"+first+"','THEORY','ASSESSMENT','fixture-1'"+suffix);
        assertThrows(SQLException.class,()->exec(db,prefix+"'"+UUID.randomUUID()+"','THEORY','ASSESSMENT','fixture-2'"+suffix));
        assertThrows(SQLException.class,()->exec(db,"UPDATE learning_intelligence.learning_policy SET parameters='{\"changed\":true}'::jsonb WHERE id='"+first+"'"));
        assertThrows(SQLException.class,()->exec(db,"DELETE FROM learning_intelligence.learning_policy WHERE id='"+first+"'"));
        exec(db,"UPDATE learning_intelligence.learning_policy SET status='ARCHIVED' WHERE id='"+first+"'");
        assertThrows(SQLException.class,()->exec(db,"UPDATE learning_intelligence.learning_policy SET status='ACTIVE' WHERE id='"+first+"'"));
    }
    @Test void freshAndLegacyMigrationAndJwt() throws Exception {
        String suffix=UUID.randomUUID().toString().replace("-","").substring(0,12);
        String fresh="dts_learning_intelligence_foundation_test_fresh_"+suffix;
        String legacy="dts_learning_intelligence_foundation_test_legacy_"+suffix;
        List<String> created=new ArrayList<>();
        try {
            assertEquals(15,count("postgres","SELECT current_setting('server_version_num')::int / 10000"));
            for (String db : List.of(fresh,legacy)) {
                exec("postgres","CREATE DATABASE "+db+" TEMPLATE template0"); created.add(db);
            }
            assertEquals(0,count(fresh,"SELECT count(*) FROM pg_tables WHERE schemaname='public'"));
            try (var ctx=start(fresh)) { checkStartup(ctx); seed(fresh); checkSecurity(port(ctx)); checkPolicy(fresh); }
            try (var ctx=start(fresh)) { checkStartup(ctx); }
            assertEquals(2,count(fresh,"SELECT count(*) FROM public.flyway_schema_history WHERE success AND type='SQL'"));
            assertEquals(9,count(fresh,"SELECT count(*) FROM pg_tables WHERE schemaname='public' AND tablename <> 'flyway_schema_history'"));
            assertEquals(1,count(fresh,"SELECT count(*) FROM pg_tables WHERE schemaname='learning_intelligence'"));
            // Restore V1 before recording a baseline; include synthetic legacy data.
            try (var stream=getClass().getResourceAsStream("/db/migration/V1__initial_baseline.sql")) {
                assertNotNull(stream); exec(legacy,new String(stream.readAllBytes(),StandardCharsets.UTF_8));
            }
            seed(legacy); flyway(legacy).baseline();
            try (var ctx=start(legacy)) { checkStartup(ctx); checkSecurity(port(ctx)); }
            try (var ctx=start(legacy)) { checkStartup(ctx); }
            assertEquals(2,count(legacy,"SELECT count(*) FROM public.flyway_schema_history WHERE success"));
            assertEquals(1,count(legacy,"SELECT count(*) FROM public.flyway_schema_history WHERE type='BASELINE' AND version='1'"));
            assertEquals(2,count(legacy,"SELECT count(*) FROM public.learner_skill_profile"));
            assertEquals(9,count(legacy,"SELECT count(*) FROM pg_tables WHERE schemaname='public' AND tablename <> 'flyway_schema_history'"));
            assertEquals(0,count(legacy,"SELECT count(*) FROM learning_intelligence.learning_policy"));
            System.out.println("FOUNDATION_MIGRATION_AUTH_HEALTH_TESTS_PASSED");
        } finally {
            for (String db : created) exec("postgres","DROP DATABASE "+db+" WITH (FORCE)");
        }
    }
}
