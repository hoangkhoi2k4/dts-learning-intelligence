package com.dts.dts_learning_intelligence.rag.controller;

import com.dts.dts_learning_intelligence.rag.config.RAGProperties;
import com.dts.dts_learning_intelligence.rag.dto.AdminKnowledgeChunkDto;
import com.dts.dts_learning_intelligence.rag.dto.AdminUserRagUsageDto;
import com.dts.dts_learning_intelligence.rag.dto.BackfillEmbeddingResultDto;
import com.dts.dts_learning_intelligence.rag.dto.GrantBonusQueriesRequestDto;
import com.dts.dts_learning_intelligence.rag.dto.LockUserAiRequestDto;
import com.dts.dts_learning_intelligence.rag.entity.UserAiRestriction;
import com.dts.dts_learning_intelligence.rag.service.RagAdminKnowledgeService;
import com.dts.dts_learning_intelligence.rag.service.RagEvaluationService;
import com.dts.dts_learning_intelligence.rag.service.TokenQuotaGuardService;
import com.dts.dts_learning_intelligence.rag.service.UserAiRestrictionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RAGAdminControllerTest {

    @Mock
    private TokenQuotaGuardService quotaGuardService;
    @Mock
    private UserAiRestrictionService restrictionService;
    @Mock
    private RagAdminKnowledgeService knowledgeService;
    @Mock
    private RagEvaluationService evaluationService;

    private RAGProperties ragProperties;
    private RAGAdminController controller;

    @BeforeEach
    void setUp() {
        ragProperties = new RAGProperties();
        controller = new RAGAdminController(
                quotaGuardService, restrictionService, knowledgeService, evaluationService, ragProperties);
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
        when(restrictionService.getActiveRestrictionsByUserId()).thenReturn(Map.of());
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

    @Test
    @DisplayName("ROLE_ADMIN khóa AI theo ngày/vĩnh viễn và mở khóa thành công")
    void allowsAdminToLockAndUnlockUserAi() {
        UUID userId = UUID.randomUUID();
        UUID adminId = UUID.randomUUID();
        OffsetDateTime expires = OffsetDateTime.now().plusDays(7);

        UserAiRestriction locked = UserAiRestriction.builder()
                .userId(userId)
                .restrictionType(UserAiRestriction.TYPE_TEMPORARY)
                .expiresAt(expires)
                .reason("Spam hệ thống")
                .active(true)
                .build();
        when(restrictionService.lockUser(userId, adminId, 7, false, "Spam hệ thống")).thenReturn(locked);

        var lockResp = controller.lockUserAi(
                "ROLE_ADMIN",
                adminId,
                userId,
                LockUserAiRequestDto.builder().durationDays(7).permanent(false).reason("Spam hệ thống").build()
        );
        assertEquals(200, lockResp.getStatusCode().value());
        assertEquals(true, lockResp.getBody().get("aiLocked"));
        assertEquals(false, lockResp.getBody().get("aiLockPermanent"));

        locked.setActive(false);
        when(restrictionService.unlockUser(userId, adminId)).thenReturn(Optional.of(locked));
        var unlockResp = controller.unlockUserAi("ROLE_ADMIN", adminId, userId);
        assertEquals(200, unlockResp.getStatusCode().value());
        assertEquals(false, unlockResp.getBody().get("aiLocked"));
    }

    @Test
    @DisplayName("ROLE_ADMIN tạo lại vector, chạy backfill và xóa chunk EXPIRED thành công")
    void allowsAdminToRepairVectorsAndDeleteExpiredChunk() {
        UUID chunkId = UUID.randomUUID();
        AdminKnowledgeChunkDto dto = AdminKnowledgeChunkDto.builder()
                .id(chunkId)
                .documentNumber("168/2024/NĐ-CP")
                .hasGeminiEmbedding(true)
                .validityStatus("EXPIRED")
                .build();
        when(knowledgeService.reembedChunk(chunkId)).thenReturn(dto);
        var reembedResp = controller.reembedKnowledgeChunk("ROLE_ADMIN", chunkId);
        assertEquals(200, reembedResp.getStatusCode().value());
        assertTrue(reembedResp.getBody().isHasGeminiEmbedding());

        BackfillEmbeddingResultDto backfillDto = BackfillEmbeddingResultDto.builder()
                .processed(2)
                .succeeded(2)
                .failed(0)
                .remainingMissing(0)
                .build();
        when(knowledgeService.backfillMissingEmbeddings("168/2024/NĐ-CP", false, 25)).thenReturn(backfillDto);
        var backfillResp = controller.backfillMissingEmbeddings("ROLE_ADMIN", "168/2024/NĐ-CP", false, 25);
        assertEquals(200, backfillResp.getStatusCode().value());
        assertEquals(2, backfillResp.getBody().getSucceeded());

        var deleteResp = controller.deleteKnowledgeChunk("ROLE_ADMIN", chunkId);
        assertEquals(204, deleteResp.getStatusCode().value());
        verify(knowledgeService).deleteChunk(chunkId);
    }
}
