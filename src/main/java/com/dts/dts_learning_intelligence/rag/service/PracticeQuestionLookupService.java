package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.dto.QuestionDetailDto;
import com.dts.dts_learning_intelligence.rag.util.EmbeddingClientSupport;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tra cứu thông tin chi tiết câu hỏi lý thuyết từ dts-practice qua Internal REST API
 * (kèm cache TTL ngắn để giảm tải các lượt hỏi bồi, và fallback JDBC tùy chọn).
 */
@Service
@Slf4j
public class PracticeQuestionLookupService {

    static final String INTERNAL_KEY_HEADER = "X-Internal-Key";
    private static final long CACHE_TTL_MS = 5 * 60 * 1000L;
    private static final int MAX_CACHE_ENTRIES = 500;

    private record CachedQuestion(QuestionDetailDto detail, long expiresAtMs) {}

    private final RestClient practiceRestClient;
    private final ObjectMapper objectMapper;
    private final String internalKey;
    private final boolean jdbcFallbackEnabled;
    private final HikariDataSource practiceDataSource;
    private final JdbcTemplate practiceJdbcTemplate;
    private final Map<Integer, CachedQuestion> cache = new ConcurrentHashMap<>();

    @Autowired
    public PracticeQuestionLookupService(
            @Value("${dts.practice.base-url:http://dts-practice-service:8087}") String practiceBaseUrl,
            @Value("${dts.practice.internal-key:${EXAM_PROGRESS_INTERNAL_KEY:dts-internal-secret-progress-2024}}") String internalKey,
            @Value("${dts.practice.jdbc-fallback-enabled:false}") boolean jdbcFallbackEnabled,
            @Value("${DB_HOST:103.20.96.85}") String host,
            @Value("${DB_PORT:5434}") String port,
            @Value("${DB_USERNAME:postgres}") String username,
            @Value("${DB_PASSWORD:}") String password,
            ObjectMapper objectMapper
    ) {
        this.objectMapper = objectMapper;
        this.internalKey = internalKey != null ? internalKey.trim() : "";
        this.jdbcFallbackEnabled = jdbcFallbackEnabled;
        String resolvedUrl = (practiceBaseUrl != null && !practiceBaseUrl.isBlank())
                ? practiceBaseUrl.trim().replaceAll("/+$", "")
                : "http://dts-practice-service:8087";
        this.practiceRestClient = EmbeddingClientSupport.buildTimedRestClient(resolvedUrl, 3000);

        if (jdbcFallbackEnabled) {
            HikariDataSource dataSource = new HikariDataSource();
            dataSource.setDriverClassName("org.postgresql.Driver");
            dataSource.setJdbcUrl(String.format("jdbc:postgresql://%s:%s/dts_practice", host, port));
            dataSource.setUsername(username);
            dataSource.setPassword(password);
            dataSource.setMaximumPoolSize(3);
            dataSource.setMinimumIdle(0);
            dataSource.setConnectionTimeout(3000);
            dataSource.setIdleTimeout(60000);
            dataSource.setPoolName("dts-practice-lookup-pool");
            this.practiceDataSource = dataSource;
            this.practiceJdbcTemplate = new JdbcTemplate(dataSource);
        } else {
            this.practiceDataSource = null;
            this.practiceJdbcTemplate = null;
        }
    }

    PracticeQuestionLookupService(
            RestClient practiceRestClient,
            ObjectMapper objectMapper,
            String internalKey,
            boolean jdbcFallbackEnabled,
            JdbcTemplate practiceJdbcTemplate
    ) {
        this.practiceRestClient = practiceRestClient;
        this.objectMapper = objectMapper;
        this.internalKey = internalKey != null ? internalKey.trim() : "";
        this.jdbcFallbackEnabled = jdbcFallbackEnabled;
        this.practiceDataSource = null;
        this.practiceJdbcTemplate = practiceJdbcTemplate;
    }

    @PreDestroy
    public void closePool() {
        if (practiceDataSource != null && !practiceDataSource.isClosed()) {
            practiceDataSource.close();
        }
    }

    public Optional<QuestionDetailDto> findQuestionDetail(Integer questionId) {
        if (questionId == null) {
            return Optional.empty();
        }

        long now = Instant.now().toEpochMilli();
        CachedQuestion cached = cache.get(questionId);
        if (cached != null) {
            if (cached.expiresAtMs() > now) {
                return Optional.of(cached.detail());
            }
            cache.remove(questionId);
        }

        Optional<QuestionDetailDto> fromHttp = fetchViaInternalHttp(questionId);
        if (fromHttp.isPresent()) {
            putCache(questionId, fromHttp.get(), now);
            return fromHttp;
        }

        if (jdbcFallbackEnabled && practiceJdbcTemplate != null) {
            Optional<QuestionDetailDto> fromJdbc = fetchViaJdbcFallback(questionId);
            fromJdbc.ifPresent(detail -> putCache(questionId, detail, now));
            return fromJdbc;
        }

        return Optional.empty();
    }

    private Optional<QuestionDetailDto> fetchViaInternalHttp(Integer questionId) {
        if (practiceRestClient == null) {
            return Optional.empty();
        }
        try {
            byte[] rawBytes = practiceRestClient.get()
                    .uri("/api/v1/questions/internal/{questionId}", questionId)
                    .header(INTERNAL_KEY_HEADER, internalKey)
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(byte[].class);

            if (rawBytes == null || rawBytes.length == 0) {
                return Optional.empty();
            }

            JsonNode root = objectMapper.readTree(new String(rawBytes, StandardCharsets.UTF_8));
            JsonNode data = root.path("data");
            if (data.isMissingNode() || data.isNull()) {
                return Optional.empty();
            }

            List<Map<String, Object>> optionsList = List.of();
            JsonNode optionsNode = data.get("options");
            if (optionsNode != null && optionsNode.isArray()) {
                optionsList = objectMapper.convertValue(optionsNode, new TypeReference<>() {});
            }

            QuestionDetailDto detail = QuestionDetailDto.builder()
                    .questionId(data.path("questionId").asInt(questionId))
                    .sourceQuestionId(data.path("sourceQuestionId").isNumber() ? data.path("sourceQuestionId").asInt() : null)
                    .bankVersion(data.path("bankVersion").asText(null))
                    .chapter(data.path("chapter").isNumber() ? data.path("chapter").asInt() : null)
                    .questionText(data.path("questionText").asText(null))
                    .options(optionsList)
                    .correctAnswer(data.path("correctAnswer").asText(null))
                    .isCritical(data.path("isCritical").asBoolean(false))
                    .explanation(data.path("explanation").asText(null))
                    .imageUrl(data.path("imageUrl").asText(null))
                    .build();

            return detail.getQuestionText() != null ? Optional.of(detail) : Optional.empty();
        } catch (Exception ex) {
            log.warn("Internal HTTP question lookup failed for ID {}: {}", questionId, ex.getMessage());
            return Optional.empty();
        }
    }

    private Optional<QuestionDetailDto> fetchViaJdbcFallback(Integer questionId) {
        try {
            String sql = """
                    SELECT id, chapter, question_text, options::text as options_json, correct_answer, is_critical, explanation, image_url, source_question_id, bank_version
                    FROM questions
                    WHERE id = ? OR source_question_id = ?
                    LIMIT 1
                    """;
            return practiceJdbcTemplate.query(sql, rs -> {
                if (rs.next()) {
                    List<Map<String, Object>> optionsList = List.of();
                    String optionsJson = rs.getString("options_json");
                    if (optionsJson != null && !optionsJson.isBlank()) {
                        try {
                            optionsList = objectMapper.readValue(optionsJson, new TypeReference<>() {});
                        } catch (Exception ex) {
                            log.warn("Failed to parse question options json: {}", ex.getMessage());
                        }
                    }

                    return Optional.of(QuestionDetailDto.builder()
                            .questionId(rs.getInt("id"))
                            .sourceQuestionId(rs.getInt("source_question_id"))
                            .bankVersion(rs.getString("bank_version"))
                            .chapter(rs.getInt("chapter"))
                            .questionText(rs.getString("question_text"))
                            .options(optionsList)
                            .correctAnswer(rs.getString("correct_answer"))
                            .isCritical(rs.getBoolean("is_critical"))
                            .explanation(rs.getString("explanation"))
                            .imageUrl(rs.getString("image_url"))
                            .build());
                }
                return Optional.empty();
            }, questionId, questionId);
        } catch (Exception e) {
            log.warn("Fallback JDBC lookup dts_practice.questions failed for ID {}: {}", questionId, e.getMessage());
            return Optional.empty();
        }
    }

    private void putCache(Integer questionId, QuestionDetailDto detail, long nowMs) {
        if (cache.size() >= MAX_CACHE_ENTRIES) {
            cache.entrySet().removeIf(entry -> entry.getValue().expiresAtMs() <= nowMs);
            if (cache.size() >= MAX_CACHE_ENTRIES) {
                cache.clear();
            }
        }
        cache.put(questionId, new CachedQuestion(detail, nowMs + CACHE_TTL_MS));
    }
}
