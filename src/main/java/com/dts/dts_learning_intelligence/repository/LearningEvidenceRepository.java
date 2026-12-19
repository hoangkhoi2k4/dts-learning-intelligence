package com.dts.dts_learning_intelligence.repository;

import com.dts.dts_learning_intelligence.entity.LearningEvidence;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface LearningEvidenceRepository extends JpaRepository<LearningEvidence, UUID> {

    boolean existsByEventId(UUID eventId);

    boolean existsBySourceOutcomeKey(String sourceOutcomeKey);

    Optional<LearningEvidence> findByEventId(UUID eventId);

    Optional<LearningEvidence> findBySourceOutcomeKey(String sourceOutcomeKey);

    long countBySessionId(UUID sessionId);

    boolean existsByUserIdAndBankVersionAndSessionIdAndScenarioNumberAndActivityType(
            UUID userId, String bankVersion, UUID sessionId, Integer scenarioNumber, String activityType);

    long countByUserIdAndLicenseClassAndBankVersionAndPracticeQuestionId(
            UUID userId, String licenseClass, String bankVersion, Integer practiceQuestionId);

    long countByUserIdAndLicenseClassAndBankVersionAndScenarioNumber(
            UUID userId, String licenseClass, String bankVersion, Integer scenarioNumber);

    @Query("select count(e) from LearningEvidence e where e.userId=:user and e.licenseClass=:lic " +
           "and e.bankVersion=:bank and e.scenarioNumber=:num and e.activityType='SIMULATION' " +
           "and e.outcome in ('CORRECT','INCORRECT') and e.firstResponseMs is not null and e.score is not null")
    long countedReactions(@Param("user") UUID user, @Param("lic") String lic,
                          @Param("bank") String bank, @Param("num") Integer num);

    List<LearningEvidence> findByUserIdAndLicenseClassAndBankVersionOrderByOccurredAtDesc(
            UUID userId, String licenseClass, String bankVersion);

    List<LearningEvidence> findByUserIdAndLicenseClassAndBankVersionAndPracticeQuestionIdOrderByOccurredAtAsc(
            UUID userId, String licenseClass, String bankVersion, Integer practiceQuestionId);

    @Query(value = "SELECT e.* FROM learning_evidence e " +
            "JOIN question_skill_mapping m ON ( " +
            "    (e.content_builder_question_id IS NOT NULL AND e.content_builder_question_id = m.content_builder_question_id) " +
            "    OR (e.practice_question_id IS NOT NULL AND e.practice_question_id = m.practice_question_id) " +
            ") AND e.bank_version = m.bank_version " +
            "WHERE e.user_id = :userId " +
            "AND e.license_class = :licenseClass " +
            "AND e.bank_version = :bankVersion " +
            "AND m.taxonomy_version = :taxonomyVersion " +
            "AND m.primary_skill_code = :skillCode " +
            "AND e.outcome IN ('CORRECT', 'INCORRECT') " +
            "UNION " +
            "SELECT e.* FROM learning_evidence e " +
            "JOIN simulation_skill_mapping sm ON ( " +
            "    (e.scenario_id IS NOT NULL AND e.scenario_id = sm.scenario_id) " +
            "    OR (e.scenario_number IS NOT NULL AND e.scenario_number = sm.scenario_number) " +
            ") AND e.bank_version = sm.bank_version " +
            "WHERE e.user_id = :userId " +
            "AND e.license_class = :licenseClass " +
            "AND e.bank_version = :bankVersion " +
            "AND sm.taxonomy_version = :taxonomyVersion " +
            "AND (e.bank_version <> 'dts-simulation-120-mp4-v2' OR (sm.status='PUBLISHED' " +
            "AND e.activity_type='SIMULATION' AND e.first_response_ms IS NOT NULL AND e.score IS NOT NULL " +
            "AND sm.scenario_number=e.scenario_number)) " +
            "AND sm.primary_skill_code = :skillCode " +
            "AND e.outcome IN ('CORRECT', 'INCORRECT')", nativeQuery = true)
    List<LearningEvidence> findValidEvidencesBySkill(
            @Param("userId") UUID userId,
            @Param("licenseClass") String licenseClass,
            @Param("bankVersion") String bankVersion,
            @Param("taxonomyVersion") String taxonomyVersion,
            @Param("skillCode") String skillCode);

    @Query(value = "SELECT practice_question_id, MAX(occurred_at) FROM learning_evidence " +
            "WHERE user_id = :userId AND license_class = :licenseClass AND bank_version = :bankVersion " +
            "GROUP BY practice_question_id", nativeQuery = true)
    List<Object[]> findRawLastAttemptedTimePerQuestion(
            @Param("userId") UUID userId,
            @Param("licenseClass") String licenseClass,
            @Param("bankVersion") String bankVersion);

    @Query(value = "SELECT scenario_number, MAX(occurred_at), AVG(COALESCE(earned_score, 0.0)) FROM learning_evidence " +
            "WHERE user_id = :userId AND license_class = :licenseClass " +
            "AND bank_version = :bankVersion AND activity_type='SIMULATION' " +
            "AND outcome IN ('CORRECT','INCORRECT') AND first_response_ms IS NOT NULL " +
            "AND score IS NOT NULL AND scenario_number IS NOT NULL " +
            "GROUP BY scenario_number", nativeQuery = true)
    List<Object[]> findRawSimulationStatsPerScenario(
            @Param("userId") UUID userId,
            @Param("licenseClass") String licenseClass,
            @Param("bankVersion") String bankVersion);
}
