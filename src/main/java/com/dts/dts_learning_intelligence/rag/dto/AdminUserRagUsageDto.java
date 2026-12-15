package com.dts.dts_learning_intelligence.rag.dto;

import lombok.*;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AdminUserRagUsageDto {

    private UUID userId;
    private LocalDate usageDate;
    private int queryCount;
    private int baseDailyLimit;
    private int bonusQueries;
    private int effectiveDailyLimit;
    private int remainingQueries;
    private int totalTokensConsumed;
    private String bonusNote;
    private OffsetDateTime lastRequestedAt;
    private boolean aiLocked;
    private boolean aiLockPermanent;
    private OffsetDateTime aiLockExpiresAt;
    private String aiLockReason;
}
