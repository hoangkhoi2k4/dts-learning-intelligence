package com.dts.dts_learning_intelligence.config;

import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import java.util.Arrays;
import java.util.Set;

/** Fail before creation of a datasource or Kafka consumer. */
public final class LocalStartupGuard implements ApplicationContextInitializer<ConfigurableApplicationContext> {
    @Override
    public void initialize(ConfigurableApplicationContext context) {
        Environment env = context.getEnvironment();
        var profiles = Arrays.asList(env.getActiveProfiles());
        if (!profiles.contains("local")) return;
        if (profiles.size() != 1) throw new IllegalStateException("Local profile must be exclusive");
        boolean container = "true".equals(env.getProperty("dts.ai.local.container", "false"));
        String url = env.getProperty("spring.datasource.url", "");
        if (container) {
            require(env, "spring.datasource.url", "jdbc:postgresql://ai-db:5432/dts_learning_intelligence");
            require(env, "server.address", "0.0.0.0");
        } else {
            if (!url.matches("jdbc:postgresql://127\\.0\\.0\\.1:5439/dts_learning_intelligence(?:_foundation_test_(?:fresh|legacy)_[0-9a-f]{12})?"))
                throw new IllegalStateException("Local database URL is not allowlisted");
            require(env, "server.address", "127.0.0.1");
        }
        require(env, "spring.datasource.username", "dts_ai");
        require(env, "spring.jpa.hibernate.ddl-auto", "validate");
        require(env, "spring.flyway.enabled", "true");
        require(env, "spring.flyway.default-schema", "public");
        require(env, "spring.flyway.locations", "classpath:db/migration");
        require(env, "spring.flyway.table", "flyway_schema_history");
        require(env, "spring.flyway.baseline-on-migrate", "false");
        require(env, "spring.flyway.clean-disabled", "true");
        require(env, "spring.flyway.validate-on-migrate", "true");
        require(env, "spring.sql.init.mode", "never");
        require(env, "dts.kafka.enabled", "false");
        require(env, "dts.rag.enabled", "false");
        require(env, "dts.practice.mock-enabled", "false");
        require(env, "dts.practice.base-url", "http://127.0.0.1:8082");
        for (String key : Set.of("spring.flyway.url", "spring.flyway.user", "spring.flyway.password",
                "spring.datasource.hikari.jdbc-url", "spring.datasource.hikari.data-source-class-name",
                "spring.datasource.jndi-name", "spring.jpa.properties.hibernate.hbm2ddl.auto",
                "spring.jpa.properties.jakarta.persistence.schema-generation.database.action")) {
            if (env.getProperty(key) != null) throw new IllegalStateException("Local override forbidden: " + key);
        }
    }
    private static void require(Environment env, String key, String expected) {
        if (!expected.equals(env.getProperty(key))) throw new IllegalStateException("Unsafe Local setting: " + key);
    }
}
