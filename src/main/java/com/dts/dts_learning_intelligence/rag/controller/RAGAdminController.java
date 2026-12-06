package com.dts.dts_learning_intelligence.rag.controller;

import com.dts.dts_learning_intelligence.rag.config.RAGProperties;
import com.dts.dts_learning_intelligence.rag.dto.AdminUserRagUsageDto;
import com.dts.dts_learning_intelligence.rag.dto.GrantBonusQueriesRequestDto;
import com.dts.dts_learning_intelligence.rag.service.TokenQuotaGuardService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/learning-intelligence/v1/rag/admin")
@RequiredArgsConstructor
public class RAGAdminController {

    private final TokenQuotaGuardService quotaGuardService;
    private final RAGProperties ragProperties;

    @GetMapping("/users-usage")
    public ResponseEntity<Map<String, Object>> getDailyUsersUsage(
            @RequestHeader(value = "X-User-Roles", required = false) String rolesHeader,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        assertAdminRole(rolesHeader);
        LocalDate resolvedDate = date != null ? date : LocalDate.now();
        List<AdminUserRagUsageDto> items = quotaGuardService.getDailyUsageForAdmin(resolvedDate);
        return ResponseEntity.ok(Map.of(
                "date", resolvedDate,
                "baseDailyLimit", ragProperties.getTokenLimits().getDailyMaxQueries(),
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
        return ResponseEntity.ok(updated);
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
