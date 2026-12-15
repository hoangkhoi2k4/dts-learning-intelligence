package com.dts.dts_learning_intelligence.rag.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.OffsetDateTime;
import java.util.UUID;

@Entity
@Table(
        name = "user_ai_restriction",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_user_ai_restriction_user", columnNames = {"user_id"})
        },
        indexes = {
                @Index(name = "idx_user_ai_restriction_active", columnList = "active, expires_at")
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserAiRestriction {

    public static final String TYPE_TEMPORARY = "TEMPORARY";
    public static final String TYPE_PERMANENT = "PERMANENT";

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "restriction_type", length = 20, nullable = false)
    private String restrictionType;

    @Column(name = "reason", length = 500)
    private String reason;

    @Column(name = "locked_by")
    private UUID lockedBy;

    @Builder.Default
    @Column(name = "locked_at", nullable = false)
    private OffsetDateTime lockedAt = OffsetDateTime.now();

    @Column(name = "expires_at")
    private OffsetDateTime expiresAt;

    @Column(name = "unlocked_at")
    private OffsetDateTime unlockedAt;

    @Column(name = "unlocked_by")
    private UUID unlockedBy;

    @Builder.Default
    @Column(name = "active", nullable = false)
    private Boolean active = true;

    public boolean isPermanent() {
        return TYPE_PERMANENT.equalsIgnoreCase(restrictionType) || expiresAt == null;
    }

    public boolean isCurrentlyEffective(OffsetDateTime now) {
        if (!Boolean.TRUE.equals(active)) {
            return false;
        }
        return isPermanent() || expiresAt.isAfter(now);
    }
}
