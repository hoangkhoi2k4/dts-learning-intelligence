package com.dts.dts_learning_intelligence.rag.entity;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.OffsetDateTime;
import java.util.UUID;

@Entity
@Table(
        name = "rag_evaluation_run",
        indexes = {
                @Index(name = "idx_rag_eval_run_created", columnList = "created_at DESC")
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class RagEvaluationRun {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "mode", length = 30, nullable = false)
    private String mode;

    @Column(name = "total_cases", nullable = false)
    private Integer totalCases;

    @Column(name = "passed_cases", nullable = false)
    private Integer passedCases;

    @Column(name = "hit_rate_at_k", nullable = false)
    private Double hitRateAtK;

    @Column(name = "mean_reciprocal_rank", nullable = false)
    private Double meanReciprocalRank;

    @Column(name = "guardrail_accuracy", nullable = false)
    private Double guardrailAccuracy;

    @Column(name = "citation_valid_rate")
    private Double citationValidRate;

    @Column(name = "fallback_rate")
    private Double fallbackRate;

    @Column(name = "avg_latency_ms", nullable = false)
    private Long avgLatencyMs;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "details_json", columnDefinition = "jsonb")
    private String detailsJson;

    @Column(name = "triggered_by")
    private UUID triggeredBy;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private OffsetDateTime createdAt;
}
