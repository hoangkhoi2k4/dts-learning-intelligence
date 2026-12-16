package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.dto.QuestionDetailDto;
import com.dts.dts_learning_intelligence.rag.dto.RAGChatRequestDto;
import com.dts.dts_learning_intelligence.rag.util.EmbeddingClientSupport;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tải và kiểm tra hợp lệ hình ảnh đính kèm từ người dùng (base64) hoặc từ ảnh câu hỏi lý thuyết (imageUrl).
 */
@Service
@Slf4j
public class ImageContextLoader {

    public static final int MAX_IMAGE_BYTES = 4 * 1024 * 1024;
    private static final long CACHE_TTL_MS = 5 * 60 * 1000L;
    private static final int MAX_CACHE_ENTRIES = 200;
    private static final Set<String> ALLOWED_MIME_TYPES = Set.of("image/jpeg", "image/jpg", "image/png", "image/webp");

    public record LoadedImage(byte[] bytes, String mimeType, boolean fromUserUpload) {}

    private record CachedImage(byte[] bytes, String mimeType, long expiresAtMs) {}

    private final RestClient httpClient;
    private final Map<String, CachedImage> urlCache = new ConcurrentHashMap<>();

    public ImageContextLoader() {
        this.httpClient = EmbeddingClientSupport.buildTimedRestClient("", 4000);
    }

    ImageContextLoader(RestClient httpClient) {
        this.httpClient = httpClient;
    }

    public Optional<LoadedImage> loadImage(RAGChatRequestDto request, QuestionDetailDto questionDetail) {
        if (request != null && request.getImageBase64() != null && !request.getImageBase64().isBlank()) {
            return decodeBase64Image(request.getImageBase64(), request.getImageMimeType());
        }
        if (questionDetail != null && questionDetail.getImageUrl() != null && !questionDetail.getImageUrl().isBlank()) {
            return fetchQuestionImage(questionDetail.getImageUrl().trim());
        }
        return Optional.empty();
    }

    Optional<LoadedImage> decodeBase64Image(String rawBase64, String declaredMimeType) {
        String payload = rawBase64.trim();
        String resolvedMime = normalizeMimeType(declaredMimeType);

        if (payload.startsWith("data:") && payload.contains(",")) {
            int commaIdx = payload.indexOf(',');
            String header = payload.substring(5, commaIdx);
            int semiIdx = header.indexOf(';');
            String extractedMime = semiIdx > 0 ? header.substring(0, semiIdx) : header;
            if (resolvedMime == null) {
                resolvedMime = normalizeMimeType(extractedMime);
            }
            payload = payload.substring(commaIdx + 1).trim();
        }

        if (resolvedMime == null) {
            resolvedMime = "image/jpeg";
        }
        if (!ALLOWED_MIME_TYPES.contains(resolvedMime)) {
            log.warn("Rejected unsupported uploaded image mimeType: {}", resolvedMime);
            return Optional.empty();
        }

        try {
            byte[] decoded = Base64.getDecoder().decode(payload.replaceAll("\\s+", ""));
            if (decoded.length == 0 || decoded.length > MAX_IMAGE_BYTES) {
                log.warn("Rejected uploaded image due to invalid size: {} bytes", decoded.length);
                return Optional.empty();
            }
            return Optional.of(new LoadedImage(decoded, "image/jpg".equals(resolvedMime) ? "image/jpeg" : resolvedMime, true));
        } catch (IllegalArgumentException ex) {
            log.warn("Failed to decode uploaded image base64: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    Optional<LoadedImage> fetchQuestionImage(String imageUrl) {
        String lower = imageUrl.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return Optional.empty();
        }

        long now = Instant.now().toEpochMilli();
        CachedImage cached = urlCache.get(imageUrl);
        if (cached != null) {
            if (cached.expiresAtMs() > now) {
                return Optional.of(new LoadedImage(cached.bytes(), cached.mimeType(), false));
            }
            urlCache.remove(imageUrl);
        }

        try {
            byte[] bytes = httpClient.get()
                    .uri(imageUrl)
                    .retrieve()
                    .body(byte[].class);
            if (bytes == null || bytes.length == 0 || bytes.length > MAX_IMAGE_BYTES) {
                log.warn("Skipped question image {} due to empty or oversized payload", imageUrl);
                return Optional.empty();
            }
            String mimeType = inferMimeTypeFromUrl(lower);
            putCache(imageUrl, bytes, mimeType, now);
            return Optional.of(new LoadedImage(bytes, mimeType, false));
        } catch (Exception ex) {
            log.warn("Could not fetch question image {}: {}", imageUrl, ex.getMessage());
            return Optional.empty();
        }
    }

    private String normalizeMimeType(String mime) {
        if (mime == null || mime.isBlank()) {
            return null;
        }
        String normalized = mime.trim().toLowerCase(Locale.ROOT);
        if ("image/jpg".equals(normalized)) {
            return "image/jpeg";
        }
        return normalized;
    }

    private String inferMimeTypeFromUrl(String lowerUrl) {
        if (lowerUrl.contains(".png")) {
            return "image/png";
        }
        if (lowerUrl.contains(".webp")) {
            return "image/webp";
        }
        return "image/jpeg";
    }

    private void putCache(String url, byte[] bytes, String mimeType, long nowMs) {
        if (urlCache.size() >= MAX_CACHE_ENTRIES) {
            urlCache.entrySet().removeIf(entry -> entry.getValue().expiresAtMs() <= nowMs);
            if (urlCache.size() >= MAX_CACHE_ENTRIES) {
                urlCache.clear();
            }
        }
        urlCache.put(url, new CachedImage(bytes, mimeType, nowMs + CACHE_TTL_MS));
    }
}
