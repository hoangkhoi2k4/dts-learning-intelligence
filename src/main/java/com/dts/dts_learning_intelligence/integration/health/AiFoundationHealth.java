package com.dts.dts_learning_intelligence.integration.health;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.flywaydb.core.Flyway;
import javax.sql.DataSource;

@Configuration(proxyBeanMethods = false)
@Profile("local")
public class AiFoundationHealth {
    @Bean
    HealthIndicator aiSchema(Flyway flyway, DataSource dataSource) {
        return () -> {
            try (var c = dataSource.getConnection(); var s = c.createStatement();
                 var rs = s.executeQuery("SELECT to_regclass('learning_intelligence.learning_policy') IS NOT NULL")) {
                if (!rs.next() || !rs.getBoolean(1) || flyway.info().pending().length != 0) {
                    return Health.down().withDetail("code", "AI_SCHEMA_NOT_READY").build();
                }
                return Health.up().build();
            } catch (Exception e) {
                return Health.down().withDetail("code", "AI_SCHEMA_UNAVAILABLE").build();
            }
        };
    }
    @Bean
    HealthIndicator aiSource() {
        // No verified catalog / event / execution adapter yet. Never fake readiness.
        return () -> Health.outOfService().withDetail("code", "SOURCE_CONTRACT_NOT_VERIFIED").build();
    }
}
