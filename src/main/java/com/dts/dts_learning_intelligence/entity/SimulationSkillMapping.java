package com.dts.dts_learning_intelligence.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.OffsetDateTime;
import java.util.UUID;

@Entity
@Table(
        name = "simulation_skill_mapping",
        uniqueConstraints = {
                @UniqueConstraint(
                        name = "uq_sim_mapping_scenario",
                        columnNames = {
                                "bank_version",
                                "taxonomy_version",
                                "scenario_number"
                        }
                )
        }
)
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class SimulationSkillMapping {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "bank_version", length = 255, nullable = false)
    private String bankVersion;

    @Column(name = "taxonomy_version", length = 255, nullable = false)
    private String taxonomyVersion;

    @Column(name = "scenario_id", nullable = false)
    private UUID scenarioId;

    @Column(name = "scenario_number", nullable = false)
    private Integer scenarioNumber;

    @Column(name = "chapter_id", nullable = false)
    private Integer chapterId;

    @Column(name = "primary_skill_code", length = 255, nullable = false)
    private String primarySkillCode;

    @Column(name = "title", length = 255)
    private String title;

    @Column(name = "status", length = 255, nullable = false)
    private String status;

    @Column(
            name = "created_at",
            nullable = false,
            insertable = false,
            updatable = false
    )
    private OffsetDateTime createdAt;
}
