package com.dts.dts_learning_intelligence.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

import java.util.ArrayList;
import java.util.List;

@Configuration
public class CorsConfig {

    @Bean
    public CorsFilter corsFilter(@Value("${CORS_EXTRA_ORIGIN:}") String extraOrigin) {
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowCredentials(true);
        List<String> origins = new ArrayList<>(List.of(
                "http://localhost:3000",
                "http://103.20.96.85:3000",
                "http://103.20.96.56:8888",
                "http://hoangcn.com:3000"
        ));
        if (extraOrigin != null && !extraOrigin.isBlank()) {
            for (String item : extraOrigin.split(",")) {
                String trimmed = item.trim();
                if (!trimmed.isEmpty()) {
                    origins.add(trimmed);
                }
            }
        }
        config.setAllowedOriginPatterns(origins);
        config.setAllowedHeaders(List.of("*"));
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS", "PATCH"));
        config.setExposedHeaders(List.of("Authorization", "Content-Disposition", "X-User-Id"));
        source.registerCorsConfiguration("/**", config);
        return new CorsFilter(source);
    }
}
