package com.dts.dts_learning_intelligence.rag.controller;

import com.dts.dts_learning_intelligence.rag.config.RAGProperties;
import com.dts.dts_learning_intelligence.rag.dto.AdminUserRagUsageDto;
import com.dts.dts_learning_intelligence.rag.dto.GrantBonusQueriesRequestDto;
import com.dts.dts_learning_intelligence.rag.service.TokenQuotaGuardService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RAGAdminControllerTest {

    @Mock
    private TokenQuotaGuardService quotaGuardService;

    private RAGProperties ragProperties;
    private RAGAdminController controller;

    @BeforeEach
    void setUp() {
        ragProperties = new RAGProperties();
        controller = new RAGAdminController(quotaGuardService, ragProperties);
    }

    @Test
    @DisplayName("Chặn 403 Forbidden nếu thiếu hoặc không có ROLE_ADMIN")
    void rejectsNonAdminRoles() {
        assertThrows(ResponseStatusException.class,
                () -> controller.getDailyUsersUsage(null, LocalDate.now()));
        assertThrows(ResponseStatusException.class,
                () -> controller.getDailyUsersUsage("ROLE_USER", LocalDate.now()));
    }

    @Test
    @DisplayName("ROLE_ADMIN lấy danh sách lượt hỏi theo ngày và gia hạn lượt thành công")
    void allowsAdminToInspectAndGrantBonus() {
        LocalDate date = LocalDate.of(2026, 12, 6);
        UUID userId = UUID.randomUUID();
        AdminUserRagUsageDto usageDto = AdminUserRagUsageDto.builder()
                .userId(userId)
                .usageDate(date)
                .queryCount(5)
                .baseDailyLimit(30)
                .bonusQueries(20)
                .effectiveDailyLimit(50)
                .remainingQueries(45)
                .totalTokensConsumed(6200)
                .build();

        when(quotaGuardService.getDailyUsageForAdmin(date)).thenReturn(List.of(usageDto));
        when(quotaGuardService.grantBonusQueries(userId, date, 20, "Hỗ trợ học viên")).thenReturn(usageDto);

        var listResponse = controller.getDailyUsersUsage("ROLE_USER,ROLE_ADMIN", date);
        assertEquals(200, listResponse.getStatusCode().value());
        assertEquals(date, listResponse.getBody().get("date"));

        GrantBonusQueriesRequestDto req = GrantBonusQueriesRequestDto.builder()
                .date(date)
                .addQueries(20)
                .reason("Hỗ trợ học viên")
                .build();
        var grantResponse = controller.grantBonusQueries("ROLE_ADMIN", userId, req);
        assertEquals(200, grantResponse.getStatusCode().value());
        assertEquals(50, grantResponse.getBody().getEffectiveDailyLimit());
    }
}
