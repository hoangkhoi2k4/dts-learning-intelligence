package com.dts.dts_learning_intelligence.controller;

import com.dts.dts_learning_intelligence.dto.ExamAttemptSubmittedEventDto;
import com.dts.dts_learning_intelligence.dto.LearningEventDto;
import com.dts.dts_learning_intelligence.repository.LearnerSkillProfileRepository;
import com.dts.dts_learning_intelligence.repository.SkillTaxonomyRepository;
import com.dts.dts_learning_intelligence.service.AdaptiveRecommendationService;
import com.dts.dts_learning_intelligence.service.EvidenceIngestionAndProfilingService;
import com.dts.dts_learning_intelligence.service.StudyPlanOrchestrationService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import com.dts.dts_learning_intelligence.service.SimulationV2;

@RestController
@RequestMapping("/api/learning-intelligence/v1")
@RequiredArgsConstructor
public class LearningIntelligenceController {

    private final LearnerSkillProfileRepository profileRepo;
    private final SkillTaxonomyRepository taxonomyRepo;
    private final StudyPlanOrchestrationService planService;
    private final AdaptiveRecommendationService recommendationService;
    private final EvidenceIngestionAndProfilingService ingestionService;

    private static final String DEFAULT_BANK_VERSION = "dts-2026-600-v1";
    private static final String DEFAULT_TAXONOMY_VERSION = "tax-v1.0";

    // 1. Xem hồ sơ năng lực theo kỹ năng (Mục 10.2)
    @GetMapping("/me/profile")
    public ResponseEntity<?> getMyProfile(
            @RequestHeader("X-User-Id") UUID userId,
            @RequestParam(defaultValue = "B") String licenseClass) {
        var existingProfiles = profileRepo.findByUserIdAndLicenseClassAndBankVersionAndTaxonomyVersion(
                userId, licenseClass, DEFAULT_BANK_VERSION, DEFAULT_TAXONOMY_VERSION);
        
        Map<String, com.dts.dts_learning_intelligence.entity.LearnerSkillProfile> profileMap = existingProfiles.stream()
                .collect(java.util.stream.Collectors.toMap(
                        com.dts.dts_learning_intelligence.entity.LearnerSkillProfile::getSkillCode,
                        p -> p,
                        (p1, p2) -> p1
                ));

        // Keep theory profiles in their own bank, never use a legacy simulation profile.
        profileMap.keySet().removeIf(code -> code.startsWith("SIM_"));
        boolean enabled = SimulationV2.supported(licenseClass);
        if (enabled) {
            profileRepo.findByUserIdAndLicenseClassAndBankVersionAndTaxonomyVersion(
                    userId, licenseClass, SimulationV2.BANK, DEFAULT_TAXONOMY_VERSION)
                    .stream().filter(p -> p.getSkillCode().startsWith("SIM_"))
                    .forEach(p -> profileMap.put(p.getSkillCode(), p));
        }
        // Lấy danh mục 14 kỹ năng đã ban hành
        var publishedTaxonomies = taxonomyRepo.findByTaxonomyVersionAndStatus(DEFAULT_TAXONOMY_VERSION, "PUBLISHED");
        if (publishedTaxonomies.isEmpty()) {
            publishedTaxonomies = taxonomyRepo.findByTaxonomyVersion(DEFAULT_TAXONOMY_VERSION);
        }

        // Tạo danh sách đầy đủ các kỹ năng (nếu chưa có thì bổ sung profile ảo mặc định INSUFFICIENT_DATA)
        List<com.dts.dts_learning_intelligence.entity.LearnerSkillProfile> fullProfiles = new java.util.ArrayList<>();
        for (var tax : publishedTaxonomies) {
            boolean simulation = tax.getSkillCode().startsWith("SIM_");
            if (simulation && !enabled) continue;
            var profile = profileMap.get(tax.getSkillCode());
            if (profile != null) {
                fullProfiles.add(profile);
            } else {
                fullProfiles.add(com.dts.dts_learning_intelligence.entity.LearnerSkillProfile.builder()
                        .userId(userId)
                        .licenseClass(licenseClass)
                        .bankVersion(simulation ? SimulationV2.BANK : DEFAULT_BANK_VERSION)
                        .taxonomyVersion(DEFAULT_TAXONOMY_VERSION)
                        .skillCode(tax.getSkillCode())
                        .masteryScore(new java.math.BigDecimal("0.5000"))
                        .distinctQuestionsCount(0)
                        .distinctSessionsCount(0)
                        .totalAttemptsCount(0)
                        .correctAttemptsCount(0)
                        .proficiencyStatus("INSUFFICIENT_DATA")
                        .confidenceScore(new java.math.BigDecimal("0.0000"))
                        .reviewIntervalDays(1)
                        .consecutiveCorrectReviews(0)
                        .algorithmVersion("bayes-v1.0")
                        .explanationReason("Chưa có dữ liệu làm bài cho kỹ năng này.")
                        .build());
            }
        }

        return ResponseEntity.ok(Map.of(
                "userId", userId,
                "licenseClass", licenseClass,
                "overallStatus", profileMap.isEmpty() ? "INSUFFICIENT_DATA" : "ACTIVE",
                "skills", fullProfiles
        ));
    }

    // 2. Xem gợi ý câu hỏi và lý do (Mục 10.2)
    @GetMapping("/me/recommendations")
    public ResponseEntity<?> getRecommendations(
            @RequestHeader("X-User-Id") UUID userId,
            @RequestParam(defaultValue = "B") String licenseClass,
            @RequestParam(defaultValue = "5") int limit) {
        var items = recommendationService.selectTopQuestions(userId, licenseClass, DEFAULT_BANK_VERSION, DEFAULT_TAXONOMY_VERSION, limit);
        return ResponseEntity.ok(Map.of("licenseClass", licenseClass, "items", items));
    }

    // 3. Tạo kế hoạch học tập theo mục tiêu (Mục 10.2)
    @PostMapping("/me/plans")
    public ResponseEntity<?> createStudyPlan(
            @RequestHeader("X-User-Id") UUID userId,
            @RequestBody CreatePlanRequest req) {
        int count = (req.targetQuestionCount() != null && req.targetQuestionCount() > 0) ? req.targetQuestionCount() : 5;
        String license = (req.licenseClass() != null) ? req.licenseClass() : "B";
        return ResponseEntity.ok(planService.createPlan(userId, license, count));
    }

    // 4. Bắt đầu phiên luyện tập thực tế (Mục 10.2 - Hỗ trợ Idempotency)
    @PostMapping("/me/plans/{planId}/start")
    public ResponseEntity<?> startPlan(
            @RequestHeader("X-User-Id") UUID userId,
            @RequestHeader(value = "X-Idempotency-Key", required = false) String idempotencyKey,
            @PathVariable UUID planId) {
        return ResponseEntity.ok(planService.startPlanSession(userId, planId, idempotencyKey));
    }

    // 5. Danh sách kỹ năng đến hạn ôn chống quên (Mục 10.2)
    @GetMapping("/me/reviews/due")
    public ResponseEntity<?> getDueReviews(
            @RequestHeader("X-User-Id") UUID userId,
            @RequestParam(defaultValue = "B") String licenseClass) {
        var allProfiles = profileRepo.findByUserIdAndLicenseClassAndBankVersionAndTaxonomyVersion(
                userId, licenseClass, DEFAULT_BANK_VERSION, DEFAULT_TAXONOMY_VERSION);
        OffsetDateTime now = OffsetDateTime.now();
        var dueList = allProfiles.stream()
                .filter(p -> p.getNextReviewAt() != null && !p.getNextReviewAt().isAfter(now))
                .toList();
        return ResponseEntity.ok(Map.of("dueCount", dueList.size(), "dueSkills", dueList));
    }

    // 6. [MOCK ENDPOINT] Giả lập dts-practice bắn Learning Event sang để test
    @PostMapping("/internal/mock/events")
    public ResponseEntity<?> ingestMockEvent(@RequestBody LearningEventDto event) {
        ingestionService.processLearningEvent(event);
        return ResponseEntity.ok(Map.of("status", "PROCESSED", "eventId", event.getEventId()));
    }

    @PostMapping("/internal/mock/batch-events")
    public ResponseEntity<?> ingestMockBatchEvent(@RequestBody ExamAttemptSubmittedEventDto batchEvent) {
        if (batchEvent.getItems() != null) {
            for (var item : batchEvent.getItems()) {
                UUID itemEventId = UUID.nameUUIDFromBytes(item.getSourceOutcomeKey().getBytes(StandardCharsets.UTF_8));
                java.time.Instant occurredInstant = item.getAnsweredAt() != null ? item.getAnsweredAt() : batchEvent.getOccurredAt();
                java.time.OffsetDateTime occurredAt = occurredInstant != null ? occurredInstant.atOffset(java.time.ZoneOffset.UTC) : null;

                LearningEventDto singleEvent = LearningEventDto.builder()
                        .eventId(itemEventId)
                        .sourceOutcomeKey(item.getSourceOutcomeKey())
                        .userId(batchEvent.getUserId())
                        .licenseClass(batchEvent.getLicenseClass())
                        .bankVersion(batchEvent.getBankVersion())
                        .activityType(batchEvent.getActivityType())
                        .sessionId(batchEvent.getSessionId())
                        .practiceQuestionId(item.getPracticeQuestionId())
                        .contentBuilderQuestionId(item.getContentBuilderQuestionId())
                        .scenarioId(item.getScenarioId())
                        .scenarioNumber(item.getScenarioNumber())
                        .score(item.getScore())
                        .firstResponseMs(item.getFirstResponseMs())
                        .durationMs(item.getDurationMs())
                        .outcome(item.getOutcome())
                        .occurredAt(occurredAt)
                        .build();
                ingestionService.processLearningEvent(singleEvent);
            }
        }
        return ResponseEntity.ok(Map.of(
                "status", "BATCH_PROCESSED",
                "sessionId", batchEvent.getSessionId(),
                "processedCount", batchEvent.getItems() != null ? batchEvent.getItems().size() : 0
        ));
    }

    @PostMapping("/me/plans/{planId}/skip")
    public ResponseEntity<?> skipPlan(
            @RequestHeader("X-User-Id") UUID userId,
            @PathVariable UUID planId) {
        return ResponseEntity.ok(planService.skipPlan(userId, planId));
    }

    // 7. Tạo danh sách phát tình huống mô phỏng rèn luyện các điểm yếu nhất
    @PostMapping("/me/simulation-playlists")
    public ResponseEntity<?> createSimulationPlaylist(
            @RequestHeader("X-User-Id") UUID userId,
            @RequestBody(required = false) CreateSimulationPlaylistRequest req) {
        String license = (req != null && req.licenseClass() != null) ? req.licenseClass() : "B";
        int limit = (req != null && req.limit() != null && req.limit() > 0) ? req.limit() : 10;
        String bankVersion = SimulationV2.BANK;
        if (req != null && req.bankVersion() != null && !req.bankVersion().isBlank()
                && !bankVersion.equals(req.bankVersion())) {
            return ResponseEntity.badRequest().body(Map.of("message", "Phiên bản mô phỏng không còn hoạt động."));
        }
        var items = SimulationV2.supported(license)
                ? recommendationService.selectWeakestScenarios(userId, license, bankVersion,
                        DEFAULT_TAXONOMY_VERSION, Math.max(1, Math.min(limit, 120)))
                : List.of();

        return ResponseEntity.ok(Map.of(
                "userId", userId,
                "licenseClass", license,
                "bankVersion", bankVersion,
                "playlistSize", items.size(),
                "items", items
        ));
    }

    public record CreatePlanRequest(String licenseClass, Integer targetQuestionCount) {}
    public record CreateSimulationPlaylistRequest(String licenseClass, Integer limit, String bankVersion) {}
}
