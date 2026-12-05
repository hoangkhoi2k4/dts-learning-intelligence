package com.dts.dts_learning_intelligence.config;

import com.dts.dts_learning_intelligence.security.AiJwtAuthenticationFilter;
import com.dts.dts_learning_intelligence.security.JwtAccessVerifier;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.NegatedRequestMatcher;

import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;

@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
@ConditionalOnWebApplication(
        type = ConditionalOnWebApplication.Type.SERVLET
)
public class AiSecurityConfig {

    private static final String BASE =
            "/api/learning-intelligence/v1";

    @Bean
    public JwtAccessVerifier jwtAccessVerifier(
            @Value("${jwt.access-secret}") String secret,
            @Value("${jwt.issuer}") String issuer
    ) {
        return new JwtAccessVerifier(secret, issuer);
    }

    @Bean
    public SecurityFilterChain aiSecurityFilterChain(
            HttpSecurity http,
            JwtAccessVerifier verifier
    ) throws Exception {

        var paths = PathPatternRequestMatcher.withDefaults();

        // RAG keeps its existing authentication behavior.
        http.securityMatcher(new NegatedRequestMatcher(paths.matcher(BASE + "/rag/**")));

        http
            .csrf(AbstractHttpConfigurer::disable)
            .formLogin(AbstractHttpConfigurer::disable)
            .httpBasic(AbstractHttpConfigurer::disable)
            .logout(AbstractHttpConfigurer::disable)
            .requestCache(AbstractHttpConfigurer::disable)
            .sessionManagement(session ->
                session.sessionCreationPolicy(
                        SessionCreationPolicy.STATELESS))
            .exceptionHandling(errors -> errors
                .authenticationEntryPoint((req, res, ex) ->
                    writeError(res, 401,
                            "AUTHENTICATION_REQUIRED"))
                .accessDeniedHandler((req, res, ex) ->
                    writeError(res, 403, "ACCESS_DENIED"))
            )
            .authorizeHttpRequests(auth -> auth
                .requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
                .requestMatchers(BASE + "/internal/**", BASE + "/admin/**").denyAll()
                .requestMatchers(HttpMethod.OPTIONS, BASE + "/me/**").permitAll()
                .requestMatchers(HttpMethod.GET, BASE + "/me/profile", BASE + "/me/reviews/due", BASE + "/me/recommendations").authenticated()
                .requestMatchers(HttpMethod.PUT, BASE + "/me/study-goal").authenticated()
                .requestMatchers(HttpMethod.GET, BASE + "/me/plans/today", BASE + "/me/study-goal").authenticated()
                .requestMatchers(HttpMethod.POST, BASE + "/me/plans/today/generate", BASE + "/me/plans/*/items/*/skip").authenticated()
                .requestMatchers(HttpMethod.POST, BASE + "/me/recommendations").authenticated()
                .requestMatchers(HttpMethod.POST, BASE + "/me/recommendations/*/start").authenticated()
                .requestMatchers(HttpMethod.GET, BASE + "/me/executions/*", BASE + "/me/executions/*/sync").authenticated()
                .requestMatchers(HttpMethod.POST, BASE + "/me/executions/*/reconcile",
                        BASE + "/me/executions/*/items/*/start", BASE + "/me/executions/*/items/*/reconcile").authenticated()
                .anyRequest().denyAll()
            )
            .addFilterBefore(
                    new AiJwtAuthenticationFilter(verifier),
                    UsernamePasswordAuthenticationFilter.class
            );

        return http.build();
    }

    private static void writeError(
            HttpServletResponse response,
            int status,
            String code
    ) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");

        response.getWriter().write(
                "{\"success\":false,\"code\":\""
                + code + "\",\"data\":null}"
        );
    }
}
