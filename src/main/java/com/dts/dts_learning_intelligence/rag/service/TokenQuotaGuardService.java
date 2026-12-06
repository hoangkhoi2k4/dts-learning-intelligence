package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.config.RAGProperties;
import com.dts.dts_learning_intelligence.rag.dto.AdminUserRagUsageDto;
import com.dts.dts_learning_intelligence.rag.entity.UserRagUsage;
import com.dts.dts_learning_intelligence.rag.exception.DailyQuotaExceededException;
import com.dts.dts_learning_intelligence.rag.exception.RateLimitExceededException;
import com.dts.dts_learning_intelligence.rag.repository.UserRagUsageRepository;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.Refill;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Service
@RequiredArgsConstructor
@Slf4j
public class TokenQuotaGuardService {

    private static final int TOKENS_PER_BONUS_QUERY = 1500;

    private final UserRagUsageRepository usageRepository;
    private final RAGProperties ragProperties;

    // Rate Limiting in-memory theo UserId bằng Bucket4j
    private final Map<UUID, Bucket> userBuckets = new ConcurrentHashMap<>();

    /**
     * 1. Kiểm tra Rate Limit: Tối đa số câu hỏi / phút (mặc định 5 câu/phút)
     */
    public void checkRateLimit(UUID userId) {
        int ratePerMinute = Math.max(1, ragProperties.getTokenLimits().getRateLimitPerMinute());
        Bucket bucket = userBuckets.computeIfAbsent(userId, k -> {
            Bandwidth limit = Bandwidth.classic(ratePerMinute, Refill.intervally(ratePerMinute, Duration.ofMinutes(1)));
            return Bucket.builder().addLimit(limit).build();
        });

        if (!bucket.tryConsume(1)) {
            log.warn("User {} exceeded rate limit ({} requests/min)", userId, ratePerMinute);
            throw new RateLimitExceededException("Bạn đang gửi câu hỏi quá nhanh. Vui lòng đợi 1 phút trước khi hỏi tiếp.");
        }
    }

    /**
     * 2. Kiểm tra Daily Quota: Tối đa số câu hỏi / ngày (+ bonus admin gia hạn) và trần token / ngày
     */
    @Transactional(readOnly = true)
    public UserRagUsage validateDailyQuota(UUID userId) {
        LocalDate today = LocalDate.now();
        int baseMaxQueries = ragProperties.getTokenLimits().getDailyMaxQueries();
        int baseMaxTokens = ragProperties.getTokenLimits().getDailyMaxTokens();

        UserRagUsage usage = usageRepository.findByUserIdAndUsageDate(userId, today)
                .orElse(null);

        int bonus = safeBonus(usage);
        int effectiveMaxQueries = Math.max(0, baseMaxQueries + bonus);
        int effectiveMaxTokens = baseMaxTokens > 0 ? baseMaxTokens + (bonus * TOKENS_PER_BONUS_QUERY) : 0;

        if (usage != null && usage.getQueryCount() >= effectiveMaxQueries) {
            log.warn("User {} exceeded daily RAG quota ({}/{} queries, bonus={})",
                    userId, usage.getQueryCount(), effectiveMaxQueries, bonus);
            throw new DailyQuotaExceededException("Bạn đã dùng hết hạn mức " + effectiveMaxQueries + " câu hỏi trợ lý AI trong ngày hôm nay. Vui lòng quay lại vào ngày mai!");
        }

        if (usage != null && effectiveMaxTokens > 0 && usage.getTotalTokensConsumed() >= effectiveMaxTokens) {
            log.warn("User {} exceeded daily RAG token budget ({}/{} tokens)",
                    userId, usage.getTotalTokensConsumed(), effectiveMaxTokens);
            throw new DailyQuotaExceededException(
                    "Bạn đã sử dụng hết hạn mức " + effectiveMaxTokens + " token trợ lý AI trong ngày hôm nay. Vui lòng quay lại vào ngày mai!");
        }

        return usage;
    }

    /**
     * 3. Ghi nhận số token tiêu thụ thực tế và lượt hỏi sau khi gọi LLM thành công
     */
    @Transactional
    public void recordUsage(UUID userId, int tokensConsumed) {
        LocalDate today = LocalDate.now();
        UserRagUsage usage = usageRepository.findByUserIdAndUsageDate(userId, today)
                .orElseGet(() -> UserRagUsage.builder()
                        .userId(userId)
                        .usageDate(today)
                        .queryCount(0)
                        .bonusQueries(0)
                        .totalTokensConsumed(0)
                        .lastRequestedAt(OffsetDateTime.now())
                        .build());

        usage.setQueryCount(usage.getQueryCount() + 1);
        usage.setTotalTokensConsumed(usage.getTotalTokensConsumed() + tokensConsumed);
        usage.setLastRequestedAt(OffsetDateTime.now());

        usageRepository.save(usage);
        log.info("Recorded RAG usage for user {}: queries={}, bonus={}, totalTokens={}",
                userId, usage.getQueryCount(), safeBonus(usage), usage.getTotalTokensConsumed());
    }

    /**
     * Lấy số lượt hỏi còn lại trong ngày của học viên (đã tính lượt gia hạn của Admin)
     */
    public int getRemainingQueries(UUID userId) {
        LocalDate today = LocalDate.now();
        int baseMaxQueries = ragProperties.getTokenLimits().getDailyMaxQueries();
        return usageRepository.findByUserIdAndUsageDate(userId, today)
                .map(u -> Math.max(0, (baseMaxQueries + safeBonus(u)) - u.getQueryCount()))
                .orElse(baseMaxQueries);
    }

    /**
     * Lấy tổng hạn mức lượt hỏi hiệu lực trong ngày của học viên (mặc định + bonus)
     */
    public int getEffectiveDailyMaxQueries(UUID userId) {
        LocalDate today = LocalDate.now();
        int baseMaxQueries = ragProperties.getTokenLimits().getDailyMaxQueries();
        return usageRepository.findByUserIdAndUsageDate(userId, today)
                .map(u -> Math.max(0, baseMaxQueries + safeBonus(u)))
                .orElse(baseMaxQueries);
    }

    @Transactional(readOnly = true)
    public List<AdminUserRagUsageDto> getDailyUsageForAdmin(LocalDate targetDate) {
        LocalDate date = targetDate != null ? targetDate : LocalDate.now();
        return usageRepository.findByUsageDateOrderByQueryCountDesc(date)
                .stream()
                .map(this::toAdminDto)
                .toList();
    }

    @Transactional
    public AdminUserRagUsageDto grantBonusQueries(UUID userId, LocalDate targetDate, int addQueries, String reason) {
        LocalDate date = targetDate != null ? targetDate : LocalDate.now();
        UserRagUsage usage = usageRepository.findByUserIdAndUsageDate(userId, date)
                .orElseGet(() -> UserRagUsage.builder()
                        .userId(userId)
                        .usageDate(date)
                        .queryCount(0)
                        .bonusQueries(0)
                        .totalTokensConsumed(0)
                        .lastRequestedAt(OffsetDateTime.now())
                        .build());

        usage.setBonusQueries(safeBonus(usage) + addQueries);
        if (reason != null && !reason.isBlank()) {
            usage.setBonusNote(reason.trim());
        }
        UserRagUsage saved = usageRepository.save(usage);
        log.info("Admin granted +{} RAG queries for user {} on {} (total bonus={})",
                addQueries, userId, date, saved.getBonusQueries());
        return toAdminDto(saved);
    }

    private int safeBonus(UserRagUsage usage) {
        return (usage != null && usage.getBonusQueries() != null) ? usage.getBonusQueries() : 0;
    }

    private AdminUserRagUsageDto toAdminDto(UserRagUsage usage) {
        int baseLimit = ragProperties.getTokenLimits().getDailyMaxQueries();
        int bonus = safeBonus(usage);
        int effectiveLimit = Math.max(0, baseLimit + bonus);
        int queryCount = usage.getQueryCount() != null ? usage.getQueryCount() : 0;
        int tokens = usage.getTotalTokensConsumed() != null ? usage.getTotalTokensConsumed() : 0;

        return AdminUserRagUsageDto.builder()
                .userId(usage.getUserId())
                .usageDate(usage.getUsageDate())
                .queryCount(queryCount)
                .baseDailyLimit(baseLimit)
                .bonusQueries(bonus)
                .effectiveDailyLimit(effectiveLimit)
                .remainingQueries(Math.max(0, effectiveLimit - queryCount))
                .totalTokensConsumed(tokens)
                .bonusNote(usage.getBonusNote())
                .lastRequestedAt(usage.getLastRequestedAt())
                .build();
    }
}
