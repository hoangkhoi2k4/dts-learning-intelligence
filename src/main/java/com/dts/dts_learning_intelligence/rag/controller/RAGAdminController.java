package com.dts.dts_learning_intelligence.rag.controller;

import com.dts.dts_learning_intelligence.rag.config.RAGProperties;
import com.dts.dts_learning_intelligence.rag.dto.*;
import com.dts.dts_learning_intelligence.rag.entity.UserAiRestriction;
import com.dts.dts_learning_intelligence.rag.service.RagAdminKnowledgeService;
import com.dts.dts_learning_intelligence.rag.service.RagEvaluationService;
import com.dts.dts_learning_intelligence.rag.service.TokenQuotaGuardService;
import com.dts.dts_learning_intelligence.rag.service.UserAiRestrictionService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.*;

@RestController
@RequestMapping("/api/learning-intelligence/v1/rag/admin")
@RequiredArgsConstructor
public class RAGAdminController {

    private final TokenQuotaGuardService quotaGuardService;
    private final UserAiRestrictionService restrictionService;
    private final RagAdminKnowledgeService knowledgeService;
    private final RagEvaluationService evaluationService;
    private final RAGProperties ragProperties;

    @GetMapping("/users-usage")
    public ResponseEntity<Map<String, Object>> getDailyUsersUsage(
            @RequestHeader(value = "X-User-Roles", required = false) String rolesHeader,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        assertAdminRole(rolesHeader);
        LocalDate resolvedDate = date != null ? date : LocalDate.now();
        List<AdminUserRagUsageDto> baseItems = quotaGuardService.getDailyUsageForAdmin(resolvedDate);
        Map<UUID, UserAiRestriction> restrictions = restrictionService.getActiveRestrictionsByUserId();

        List<AdminUserRagUsageDto> items = new ArrayList<>();
        Set<UUID> seenUsers = new HashSet<>();
        for (AdminUserRagUsageDto item : baseItems) {
            seenUsers.add(item.getUserId());
            items.add(applyRestriction(item, restrictions.get(item.getUserId())));
        }

        int baseLimit = ragProperties.getTokenLimits().getDailyMaxQueries();
        for (Map.Entry<UUID, UserAiRestriction> entry : restrictions.entrySet()) {
            if (!seenUsers.contains(entry.getKey())) {
                AdminUserRagUsageDto synthetic = AdminUserRagUsageDto.builder()
                        .userId(entry.getKey())
                        .usageDate(resolvedDate)
                        .queryCount(0)
                        .baseDailyLimit(baseLimit)
                        .bonusQueries(0)
                        .effectiveDailyLimit(baseLimit)
                        .remainingQueries(baseLimit)
                        .totalTokensConsumed(0)
                        .build();
                items.add(applyRestriction(synthetic, entry.getValue()));
            }
        }

        return ResponseEntity.ok(Map.of(
                "date", resolvedDate,
                "baseDailyLimit", baseLimit,
                "baseDailyTokenLimit", ragProperties.getTokenLimits().getDailyMaxTokens(),
                "items", items
        ));
    }

    @PostMapping("/users-usage/{userId}/grant-bonus")
    public ResponseEntity<AdminUserRagUsageDto> grantBonusQueries(
            @RequestHeader(value = "X-User-Roles", required = false) String rolesHeader,
            @PathVariable UUID userId,
            @Valid @RequestBody GrantBonusQueriesRequestDto request) {
        assertAdminRole(rolesHeader);
        AdminUserRagUsageDto updated = quotaGuardService.grantBonusQueries(
                userId,
                request.getDate(),
                request.getAddQueries(),
                request.getReason()
        );
        UserAiRestriction restriction = restrictionService.getActiveRestriction(userId).orElse(null);
        return ResponseEntity.ok(applyRestriction(updated, restriction));
    }

    @PostMapping("/users-usage/{userId}/lock")
    public ResponseEntity<Map<String, Object>> lockUserAi(
            @RequestHeader(value = "X-User-Roles", required = false) String rolesHeader,
            @RequestHeader(value = "X-User-Id", required = false) UUID adminId,
            @PathVariable UUID userId,
            @Valid @RequestBody(required = false) LockUserAiRequestDto request) {
        assertAdminRole(rolesHeader);
        LockUserAiRequestDto body = request != null ? request : new LockUserAiRequestDto();
        UserAiRestriction saved = restrictionService.lockUser(
                userId,
                adminId,
                body.getDurationDays(),
                body.isPermanent(),
                body.getReason()
        );
        return ResponseEntity.ok(toRestrictionPayload(saved));
    }

    @PostMapping("/users-usage/{userId}/unlock")
    public ResponseEntity<Map<String, Object>> unlockUserAi(
            @RequestHeader(value = "X-User-Roles", required = false) String rolesHeader,
            @RequestHeader(value = "X-User-Id", required = false) UUID adminId,
            @PathVariable UUID userId) {
        assertAdminRole(rolesHeader);
        Optional<UserAiRestriction> unlocked = restrictionService.unlockUser(userId, adminId);
        return ResponseEntity.ok(unlocked.map(this::toRestrictionPayload)
                .orElseGet(() -> Map.of(
                        "userId", userId,
                        "aiLocked", false,
                        "aiLockPermanent", false
                )));
    }

    @GetMapping("/knowledge/documents")
    public ResponseEntity<List<LegalDocumentSummaryDto>> listKnowledgeDocuments(
            @RequestHeader(value = "X-User-Roles", required = false) String rolesHeader) {
        assertAdminRole(rolesHeader);
        return ResponseEntity.ok(knowledgeService.listDocumentSummaries());
    }

    @GetMapping("/knowledge/chunks")
    public ResponseEntity<Map<String, Object>> searchKnowledgeChunks(
            @RequestHeader(value = "X-User-Roles", required = false) String rolesHeader,
            @RequestParam(required = false) String documentNumber,
            @RequestParam(required = false) String validityStatus,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) Boolean missingEmbedding,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        assertAdminRole(rolesHeader);
        return ResponseEntity.ok(knowledgeService.searchChunks(documentNumber, validityStatus, q, missingEmbedding, page, size));
    }

    @PostMapping("/knowledge/chunks")
    public ResponseEntity<AdminKnowledgeChunkDto> createKnowledgeChunk(
            @RequestHeader(value = "X-User-Roles", required = false) String rolesHeader,
            @Valid @RequestBody CreateKnowledgeChunkRequestDto request) {
        assertAdminRole(rolesHeader);
        return ResponseEntity.status(HttpStatus.CREATED).body(knowledgeService.createChunk(request));
    }

    @PostMapping("/knowledge/chunks/{chunkId}/embed")
    public ResponseEntity<AdminKnowledgeChunkDto> reembedKnowledgeChunk(
            @RequestHeader(value = "X-User-Roles", required = false) String rolesHeader,
            @PathVariable UUID chunkId) {
        assertAdminRole(rolesHeader);
        return ResponseEntity.ok(knowledgeService.reembedChunk(chunkId));
    }

    @PostMapping("/knowledge/chunks/backfill-embeddings")
    public ResponseEntity<BackfillEmbeddingResultDto> backfillMissingEmbeddings(
            @RequestHeader(value = "X-User-Roles", required = false) String rolesHeader,
            @RequestParam(required = false) String documentNumber,
            @RequestParam(defaultValue = "true") boolean onlyValid,
            @RequestParam(defaultValue = "25") int limit) {
        assertAdminRole(rolesHeader);
        return ResponseEntity.ok(knowledgeService.backfillMissingEmbeddings(documentNumber, onlyValid, limit));
    }

    @DeleteMapping("/knowledge/chunks/{chunkId}")
    public ResponseEntity<Void> deleteKnowledgeChunk(
            @RequestHeader(value = "X-User-Roles", required = false) String rolesHeader,
            @PathVariable UUID chunkId) {
        assertAdminRole(rolesHeader);
        knowledgeService.deleteChunk(chunkId);
        return ResponseEntity.noContent().build();
    }

    @PatchMapping("/knowledge/chunks/{chunkId}/status")
    public ResponseEntity<AdminKnowledgeChunkDto> updateChunkStatus(
            @RequestHeader(value = "X-User-Roles", required = false) String rolesHeader,
            @PathVariable UUID chunkId,
            @Valid @RequestBody UpdateChunkStatusRequestDto request) {
        assertAdminRole(rolesHeader);
        return ResponseEntity.ok(knowledgeService.updateChunkStatus(chunkId, request.getValidityStatus()));
    }

    @PatchMapping("/knowledge/documents/status")
    public ResponseEntity<Map<String, Object>> updateDocumentStatus(
            @RequestHeader(value = "X-User-Roles", required = false) String rolesHeader,
            @RequestParam String documentNumber,
            @Valid @RequestBody UpdateChunkStatusRequestDto request) {
        assertAdminRole(rolesHeader);
        int affected = knowledgeService.updateDocumentStatus(documentNumber, request.getValidityStatus());
        return ResponseEntity.ok(Map.of(
                "documentNumber", documentNumber,
                "validityStatus", request.getValidityStatus().trim().toUpperCase(Locale.ROOT),
                "updatedCount", affected
        ));
    }

    @PostMapping("/evaluation/run")
    public ResponseEntity<RagEvaluationService.EvalRunSummaryDto> runEvaluation(
            @RequestHeader(value = "X-User-Roles", required = false) String rolesHeader,
            @RequestHeader(value = "X-User-Id", required = false) UUID adminId,
            @RequestParam(defaultValue = "RETRIEVAL_ONLY") String mode,
            @RequestParam(required = false) Integer maxCases) {
        assertAdminRole(rolesHeader);
        return ResponseEntity.ok(evaluationService.runEvaluation(adminId, mode, maxCases));
    }

    @GetMapping("/evaluation/runs")
    public ResponseEntity<List<RagEvaluationService.EvalRunSummaryDto>> listEvaluationRuns(
            @RequestHeader(value = "X-User-Roles", required = false) String rolesHeader) {
        assertAdminRole(rolesHeader);
        return ResponseEntity.ok(evaluationService.listHistory());
    }

    private AdminUserRagUsageDto applyRestriction(AdminUserRagUsageDto dto, UserAiRestriction restriction) {
        if (restriction == null) {
            return dto;
        }
        dto.setAiLocked(true);
        dto.setAiLockPermanent(restriction.isPermanent());
        dto.setAiLockExpiresAt(restriction.getExpiresAt());
        dto.setAiLockReason(restriction.getReason());
        return dto;
    }

    private Map<String, Object> toRestrictionPayload(UserAiRestriction restriction) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("userId", restriction.getUserId());
        payload.put("aiLocked", Boolean.TRUE.equals(restriction.getActive()));
        payload.put("aiLockPermanent", restriction.isPermanent());
        payload.put("aiLockExpiresAt", restriction.getExpiresAt());
        payload.put("aiLockReason", restriction.getReason());
        return payload;
    }

    private void assertAdminRole(String rolesHeader) {
        if (rolesHeader == null || rolesHeader.isBlank()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Yêu cầu quyền Quản trị viên (ROLE_ADMIN).");
        }
        boolean isAdmin = Arrays.stream(rolesHeader.split(","))
                .map(String::trim)
                .anyMatch(role -> "ROLE_ADMIN".equalsIgnoreCase(role) || "ADMIN".equalsIgnoreCase(role));
        if (!isAdmin) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Tài khoản không có quyền Quản trị viên.");
        }
    }
}
