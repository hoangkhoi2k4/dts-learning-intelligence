package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.entity.UserAiRestriction;
import com.dts.dts_learning_intelligence.rag.exception.UserAiBlockedException;
import com.dts.dts_learning_intelligence.rag.repository.UserAiRestrictionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Quản lý trạng thái khóa/mở khóa quyền sử dụng Trợ lý AI của học viên
 * theo mốc thời gian (mặc định 1 ngày, 7 ngày, tùy chỉnh) hoặc vĩnh viễn.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class UserAiRestrictionService {

    public static final int DEFAULT_LOCK_DAYS = 1;
    private static final DateTimeFormatter DISPLAY_FORMAT = DateTimeFormatter.ofPattern("HH:mm dd/MM/yyyy");
    private static final ZoneId DISPLAY_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    private final UserAiRestrictionRepository restrictionRepository;

    @Transactional
    public Optional<UserAiRestriction> getActiveRestriction(UUID userId) {
        if (userId == null) {
            return Optional.empty();
        }
        Optional<UserAiRestriction> opt = restrictionRepository.findByUserId(userId);
        if (opt.isEmpty()) {
            return Optional.empty();
        }
        UserAiRestriction restriction = opt.get();
        if (!Boolean.TRUE.equals(restriction.getActive())) {
            return Optional.empty();
        }
        OffsetDateTime now = OffsetDateTime.now();
        if (!restriction.isPermanent() && restriction.getExpiresAt() != null && !restriction.getExpiresAt().isAfter(now)) {
            restriction.setActive(false);
            restriction.setUnlockedAt(now);
            restrictionRepository.save(restriction);
            log.info("Auto-expired temporary AI restriction for user {}", userId);
            return Optional.empty();
        }
        return Optional.of(restriction);
    }

    @Transactional
    public void assertUserNotBlocked(UUID userId) {
        Optional<UserAiRestriction> activeOpt = getActiveRestriction(userId);
        if (activeOpt.isEmpty()) {
            return;
        }
        UserAiRestriction r = activeOpt.get();
        boolean permanent = r.isPermanent();
        String reason = r.getReason();
        StringBuilder msg = new StringBuilder(
                permanent
                        ? "Tài khoản của bạn đã bị quản trị viên khóa quyền sử dụng Trợ lý AI vĩnh viễn."
                        : String.format("Tài khoản của bạn đang bị tạm khóa quyền sử dụng Trợ lý AI đến %s.",
                                r.getExpiresAt().atZoneSameInstant(DISPLAY_ZONE).format(DISPLAY_FORMAT))
        );
        if (reason != null && !reason.isBlank()) {
            msg.append(" Lý do: ").append(reason.trim());
        }
        throw new UserAiBlockedException(msg.toString(), permanent, r.getExpiresAt(), reason);
    }

    @Transactional
    public UserAiRestriction lockUser(UUID userId, UUID adminId, Integer durationDays, boolean permanent, String reason) {
        OffsetDateTime now = OffsetDateTime.now();
        int resolvedDays = (durationDays != null && durationDays >= 1) ? durationDays : DEFAULT_LOCK_DAYS;

        UserAiRestriction restriction = restrictionRepository.findByUserId(userId)
                .orElseGet(() -> UserAiRestriction.builder().userId(userId).build());

        restriction.setRestrictionType(permanent ? UserAiRestriction.TYPE_PERMANENT : UserAiRestriction.TYPE_TEMPORARY);
        restriction.setExpiresAt(permanent ? null : now.plusDays(resolvedDays));
        restriction.setReason(reason != null && !reason.isBlank() ? reason.trim() : null);
        restriction.setLockedBy(adminId);
        restriction.setLockedAt(now);
        restriction.setUnlockedAt(null);
        restriction.setUnlockedBy(null);
        restriction.setActive(true);

        UserAiRestriction saved = restrictionRepository.save(restriction);
        log.info("Admin {} locked AI access for user {} (permanent={}, days={}, expiresAt={})",
                adminId, userId, permanent, permanent ? null : resolvedDays, saved.getExpiresAt());
        return saved;
    }

    @Transactional
    public Optional<UserAiRestriction> unlockUser(UUID userId, UUID adminId) {
        Optional<UserAiRestriction> existing = restrictionRepository.findByUserId(userId);
        if (existing.isEmpty()) {
            return Optional.empty();
        }
        OffsetDateTime now = OffsetDateTime.now();
        UserAiRestriction restriction = existing.get();
        restriction.setActive(false);
        restriction.setUnlockedAt(now);
        restriction.setUnlockedBy(adminId);
        UserAiRestriction saved = restrictionRepository.save(restriction);
        log.info("Admin {} unlocked AI access for user {}", adminId, userId);
        return Optional.of(saved);
    }

    @Transactional(readOnly = true)
    public Map<UUID, UserAiRestriction> getActiveRestrictionsByUserId() {
        OffsetDateTime now = OffsetDateTime.now();
        Map<UUID, UserAiRestriction> map = new LinkedHashMap<>();
        for (UserAiRestriction restriction : restrictionRepository.findByActiveTrue()) {
            if (restriction.isCurrentlyEffective(now)) {
                map.put(restriction.getUserId(), restriction);
            }
        }
        return map;
    }
}
