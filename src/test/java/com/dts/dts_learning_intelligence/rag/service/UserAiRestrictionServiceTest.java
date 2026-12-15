package com.dts.dts_learning_intelligence.rag.service;

import com.dts.dts_learning_intelligence.rag.entity.UserAiRestriction;
import com.dts.dts_learning_intelligence.rag.exception.UserAiBlockedException;
import com.dts.dts_learning_intelligence.rag.repository.UserAiRestrictionRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class UserAiRestrictionServiceTest {

    @Mock
    private UserAiRestrictionRepository restrictionRepository;

    @InjectMocks
    private UserAiRestrictionService restrictionService;

    @Test
    @DisplayName("Mặc định khóa 1 ngày nếu không truyền durationDays và permanent=false")
    void locksDefaultOneDay() {
        UUID userId = UUID.randomUUID();
        UUID adminId = UUID.randomUUID();
        when(restrictionRepository.findByUserId(userId)).thenReturn(Optional.empty());
        when(restrictionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        UserAiRestriction saved = restrictionService.lockUser(userId, adminId, null, false, "Spam");

        assertTrue(Boolean.TRUE.equals(saved.getActive()));
        assertFalse(saved.isPermanent());
        assertNotNull(saved.getExpiresAt());
        assertTrue(saved.getExpiresAt().isAfter(OffsetDateTime.now().plusHours(23)));
        assertEquals("Spam", saved.getReason());
    }

    @Test
    @DisplayName("Ném UserAiBlockedException khi tài khoản đang bị khóa vĩnh viễn và giải phóng khi tự hết hạn")
    void throwsOnPermanentLockAndAutoExpiresPassedLock() {
        UUID userId = UUID.randomUUID();
        UserAiRestriction permanentLock = UserAiRestriction.builder()
                .userId(userId)
                .restrictionType(UserAiRestriction.TYPE_PERMANENT)
                .reason("Vi phạm nghiêm trọng")
                .active(true)
                .build();
        when(restrictionRepository.findByUserId(userId)).thenReturn(Optional.of(permanentLock));

        UserAiBlockedException ex = assertThrows(UserAiBlockedException.class,
                () -> restrictionService.assertUserNotBlocked(userId));
        assertTrue(ex.isPermanent());
        assertTrue(ex.getMessage().contains("vĩnh viễn"));

        UserAiRestriction expiredLock = UserAiRestriction.builder()
                .userId(userId)
                .restrictionType(UserAiRestriction.TYPE_TEMPORARY)
                .expiresAt(OffsetDateTime.now().minusMinutes(5))
                .active(true)
                .build();
        when(restrictionRepository.findByUserId(userId)).thenReturn(Optional.of(expiredLock));
        when(restrictionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        assertDoesNotThrow(() -> restrictionService.assertUserNotBlocked(userId));
        assertFalse(Boolean.TRUE.equals(expiredLock.getActive()));
        verify(restrictionRepository).save(expiredLock);
    }
}
