package com.dts.dts_learning_intelligence.assessment;

import com.dts.dts_learning_intelligence.ingestion.LearningEvidenceHistory;
import com.dts.dts_learning_intelligence.ingestion.LearningEvidenceHistory.AppliedEvidence;
import com.dts.dts_learning_intelligence.ingestion.LearningEvidenceHistory.Scope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class LearnerProfileRebuildService {
    private static final String CONFIG = """
            SELECT r.id AS release_id,p.id AS policy_id,p.parameters::text AS parameters,p.checksum
            FROM learning_intelligence.knowledge_release r
            JOIN learning_intelligence.learning_policy p ON p.domain=r.domain AND p.policy_type='ASSESSMENT'
            WHERE r.status='PUBLISHED' AND p.status='ACTIVE' AND r.domain=?
              AND r.bank_version=? AND r.scoring_version IS NOT DISTINCT FROM CAST(? AS varchar)
            """;

    private final JdbcTemplate jdbc;
    private final LearningEvidenceHistory history;
    private final TransactionTemplate read;
    private final TransactionTemplate write;
    private final AssessmentEngine engine = new AssessmentEngine();

    public LearnerProfileRebuildService(JdbcTemplate jdbc, LearningEvidenceHistory history,
                                        PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.history = history;
        this.read = new TransactionTemplate(manager);
        this.read.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.read.setReadOnly(true);
        this.write = new TransactionTemplate(manager);
        this.write.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.write.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public enum Status { WRITTEN, UNCHANGED, STALE, NO_ACTIVE_CONFIGURATION }
    public record Result(Status status, UUID profileId, Long revision) {}

    /** Rebuild for a licensed catalog scope verified by the calling service. */
    public Result rebuild(Scope scope, Instant asOf) {
        return rebuild(scope,asOf,null);
    }

    Result rebuildClaimed(Scope scope, Instant asOf, UUID claimToken) {
        return rebuild(scope,asOf,java.util.Objects.requireNonNull(claimToken));
    }

    private Result rebuild(Scope scope, Instant asOf, UUID claimToken) {
        if (asOf.isAfter(Instant.now())) {
            throw new IllegalArgumentException("Assessment time is in the future");
        }
        Instant effectiveAt = asOf.truncatedTo(ChronoUnit.MICROS);
        Candidate candidate = read.execute(status -> calculate(scope,effectiveAt));
        if (candidate == null) {
            return new Result(Status.NO_ACTIVE_CONFIGURATION,null,null);
        }
        return write.execute(status -> save(scope,candidate,claimToken,false));
    }

    /** Recompute against the new cutoff inside the same transaction as the result apply. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Result projectAppliedResult(Scope scope, Instant asOf) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Result projection requires an apply transaction");
        }
        var candidate = calculate(scope,asOf.truncatedTo(ChronoUnit.MICROS));
        return candidate == null ? new Result(Status.NO_ACTIVE_CONFIGURATION,null,null)
                : save(scope,candidate,null,true);
    }

    private Candidate calculate(Scope scope, Instant asOf) {
        var config = config(scope,false);
        if (config == null) return null;
        var policy = AssessmentPolicyChecksum.read(config.parameters(),config.checksum());
        long watermark = watermark(scope.userId());
        var evidenceByMapping = history.readAtCutoff(scope,watermark,asOf).stream()
                .collect(java.util.stream.Collectors.groupingBy(AppliedEvidence::mappingId));
        var domain = AssessmentEngine.Domain.valueOf(scope.domain().name());
        var skills = new ArrayList<SkillResult>();
        catalog(config.releaseId(),scope).forEach((id,mappings) -> {
            var matching = mappings.entrySet().stream()
                    .flatMap(mapping -> evidenceByMapping.getOrDefault(mapping.getKey(),List.of()).stream()
                            .filter(row -> mapping.getValue().equals(row.sourceContentId())))
                    .toList();
            var metrics = engine.assess(domain,Set.copyOf(mappings.values()),
                    matching.stream().map(LearnerProfileRebuildService::sample).toList(),asOf,policy);
            var lastPracticedAt = matching.stream().map(AppliedEvidence::occurredAt).max(Instant::compareTo).orElse(null);
            skills.add(new SkillResult(id,metrics,lastPracticedAt));
        });
        var lastEvidenceAt = skills.stream().map(SkillResult::lastPracticedAt)
                .filter(java.util.Objects::nonNull).max(Instant::compareTo).orElse(null);
        return new Candidate(config,watermark,asOf,lastEvidenceAt,List.copyOf(skills));
    }

    private Map<UUID,Map<UUID,UUID>> catalog(UUID release, Scope scope) {
        var ids = new LinkedHashMap<UUID,Map<UUID,UUID>>();
        jdbc.query("""
                WITH RECURSIVE descendants(ancestor_id,skill_id) AS (
                    SELECT id,id FROM learning_intelligence.skill WHERE release_id=? AND is_active
                    UNION
                    SELECT d.ancestor_id,s.id FROM descendants d
                    JOIN learning_intelligence.skill s ON s.parent_id=d.skill_id
                    WHERE s.release_id=? AND s.is_active
                )
                SELECT d.ancestor_id,m.id AS mapping_id,m.source_content_id
                FROM descendants d
                LEFT JOIN learning_intelligence.content_mapping m ON m.release_id=? AND m.primary_skill_id=d.skill_id
                  AND (CASE WHEN ? THEN jsonb_exists(m.applicable_licenses,?)
                            ELSE m.applicable_licenses IS NULL END)
                  AND NOT EXISTS (SELECT 1 FROM learning_intelligence.skill child
                                   WHERE child.release_id=m.release_id AND child.parent_id=m.primary_skill_id)
                ORDER BY d.ancestor_id,m.id
                """, rs -> {
            UUID skillId = rs.getObject("ancestor_id",UUID.class);
            var mappings = ids.computeIfAbsent(skillId,id -> new LinkedHashMap<>());
            UUID mappingId = rs.getObject("mapping_id",UUID.class);
            if (mappingId != null) {
                mappings.put(mappingId,rs.getObject("source_content_id",UUID.class));
            }
        },release,release,release,scope.domain()==LearningEvidenceHistory.Domain.THEORY,scope.license());
        return ids;
    }

    private Result save(Scope scope, Candidate candidate, UUID claimToken, boolean resultApply) {
        // Serialize profile commits for the same learner, including first creation.
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?,0))",
                rs -> {},scope.userId().toString());
        var config = candidate.config();
        if (!config.equals(config(scope,true)) || watermark(scope.userId()) != candidate.watermark()) {
            return new Result(Status.STALE,null,null);
        }
        var existing = jdbc.query("""
                SELECT id,revision,source_watermark,projection_status,as_of_at,claim_token,
                       lease_until>clock_timestamp() AS lease_active
                FROM learning_intelligence.learner_profile
                WHERE user_id=? AND release_id=? AND assessment_policy_id=?
                  AND scope_type='LICENSE' AND license_class=? FOR UPDATE
                """, (rs,n) -> new Stored(rs.getObject("id",UUID.class),rs.getLong("revision"),
                rs.getLong("source_watermark"),rs.getString("projection_status"),
                rs.getObject("as_of_at",OffsetDateTime.class),rs.getObject("claim_token",UUID.class),
                rs.getBoolean("lease_active")),scope.userId(),config.releaseId(),
                config.policyId(),scope.license()).stream().findFirst().orElse(null);
        var asOf = utc(candidate.asOf());
        UUID id;
        long revision;
        if (existing == null) {
            if (claimToken != null) return new Result(Status.STALE,null,null);
            id = UUID.randomUUID();
            revision = 1;
            int created = jdbc.update("""
                    INSERT INTO learning_intelligence.learner_profile
                        (id,user_id,release_id,assessment_policy_id,scope_type,license_class,revision,
                         source_watermark,projection_status,as_of_at,last_evidence_at,evaluated_at)
                    VALUES (?,?,?,?,'LICENSE',?,1,?,'READY',?,?,transaction_timestamp())
                    ON CONFLICT (user_id,release_id,assessment_policy_id,scope_type,license_class) DO NOTHING
                    """,id,scope.userId(),config.releaseId(),config.policyId(),scope.license(),
                    candidate.watermark(),asOf,utc(candidate.lastEvidenceAt()));
            if (created != 1) return new Result(Status.STALE,null,null);
        } else {
            id = existing.id();
            revision = existing.revision();
            boolean claimed = claimToken != null && claimToken.equals(existing.claimToken())
                    && existing.leaseActive() && "REBUILDING".equals(existing.status());
            if ((claimToken != null && !claimed)
                    || (claimToken == null && !resultApply && !"READY".equals(existing.status()))) {
                return new Result(Status.STALE,id,revision);
            }
            if (existing.watermark() > candidate.watermark()
                    || (existing.asOf() != null && existing.asOf().isAfter(asOf))) {
                return new Result(Status.STALE,id,revision);
            }
            if (existing.watermark() == candidate.watermark() && asOf.equals(existing.asOf())
                    && "READY".equals(existing.status())) {
                return new Result(Status.UNCHANGED,id,revision);
            }
            int changed = jdbc.update("""
                    UPDATE learning_intelligence.learner_profile SET revision=revision+1,
                        source_watermark=?,projection_status='READY',as_of_at=?,last_evidence_at=?,
                        evaluated_at=transaction_timestamp(),updated_at=transaction_timestamp(),
                        rebuild_attempts=0,next_rebuild_at=NULL,lease_until=NULL,claim_token=NULL,last_error_code=NULL
                    WHERE id=? AND revision=? AND (? OR (
                        claim_token IS NOT DISTINCT FROM CAST(? AS uuid)
                        AND (claim_token IS NULL OR lease_until>clock_timestamp())))
                    """,candidate.watermark(),asOf,utc(candidate.lastEvidenceAt()),id,revision,resultApply,claimToken);
            if (changed != 1) return new Result(Status.STALE,id,revision);
            revision++;
        }
        writeSkills(id,config.releaseId(),candidate.skills());
        return new Result(Status.WRITTEN,id,revision);
    }

    private void writeSkills(UUID profileId, UUID releaseId, List<SkillResult> skills) {
        if (skills.isEmpty()) return;
        jdbc.batchUpdate("""
                INSERT INTO learning_intelligence.learner_skill_profile
                    (profile_id,skill_id,release_id,attempt_count,distinct_count,independent_count,independent_days,
                     eligible_count,recent_attempt_count,recent_distinct_count,recent_independent_count,
                     recent_independent_days,repeat_share,coverage_rate,performance_estimate,effective_weight,
                     correct_count,incorrect_count,unanswered_count,average_score,high_score_rate,high_score_estimate,
                     reaction_counts,score_histogram,confidence_level,assessment_status,trend_status,reason_codes,
                     last_practiced_at,evaluated_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?::jsonb,?,?,?,?::jsonb,?,transaction_timestamp())
                ON CONFLICT (profile_id,skill_id) DO UPDATE SET
                    attempt_count=excluded.attempt_count,distinct_count=excluded.distinct_count,
                    independent_count=excluded.independent_count,independent_days=excluded.independent_days,
                    eligible_count=excluded.eligible_count,recent_attempt_count=excluded.recent_attempt_count,
                    recent_distinct_count=excluded.recent_distinct_count,recent_independent_count=excluded.recent_independent_count,
                    recent_independent_days=excluded.recent_independent_days,repeat_share=excluded.repeat_share,
                    coverage_rate=excluded.coverage_rate,performance_estimate=excluded.performance_estimate,
                    effective_weight=excluded.effective_weight,correct_count=excluded.correct_count,
                    incorrect_count=excluded.incorrect_count,unanswered_count=excluded.unanswered_count,
                    average_score=excluded.average_score,high_score_rate=excluded.high_score_rate,
                    high_score_estimate=excluded.high_score_estimate,reaction_counts=excluded.reaction_counts,
                    score_histogram=excluded.score_histogram,confidence_level=excluded.confidence_level,
                    assessment_status=excluded.assessment_status,
                    trend_status=excluded.trend_status,reason_codes=excluded.reason_codes,
                    last_practiced_at=excluded.last_practiced_at,evaluated_at=excluded.evaluated_at
                """,skills.stream().map(skill -> {
            var m = skill.metrics();
            var h = m.history();
            var r = m.recent();
            var theory = m.theory();
            var simulation = m.simulation();
            return new Object[] {profileId,skill.id(),releaseId,h.attempts(),h.distinct(),h.independentSessions(),
                    h.independentDays(),m.eligibleCount(),r.attempts(),r.distinct(),r.independentSessions(),
                    r.independentDays(),m.repeatShare(),m.coverage(),m.performance(),m.effectiveWeight(),
                    theory == null ? null : theory.correct(),theory == null ? null : theory.incorrect(),
                    theory == null ? null : theory.unanswered(),simulation == null ? null : simulation.averageScore(),
                    simulation == null ? null : simulation.highScoreRate(),simulation == null ? null : simulation.highScoreEstimate(),
                    simulation == null ? null : jsonCounts(simulation.reactions()),
                    simulation == null ? null : jsonCounts(simulation.histogram()),m.confidence().name(),m.status().name(),
                    m.trend().name(),m.reason() == null ? "[]" : "[\"" + m.reason().name() + "\"]",
                    utc(skill.lastPracticedAt())};
        }).toList());
    }

    private Config config(Scope scope, boolean lock) {
        return jdbc.query(CONFIG + (lock ? " FOR SHARE OF r,p" : ""),
                (rs,n) -> new Config(rs.getObject("release_id",UUID.class),rs.getObject("policy_id",UUID.class),
                        rs.getString("parameters"),rs.getString("checksum")),
                scope.domain().name(),scope.bankVersion(),scope.scoringVersion()).stream().findFirst().orElse(null);
    }

    private long watermark(UUID user) {
        return jdbc.queryForObject("""
                SELECT coalesce(max(applied_seq),0) FROM learning_intelligence.learning_result_sync
                WHERE user_id=? AND status='APPLIED'
                """,Long.class,user);
    }

    private static AssessmentEngine.Evidence sample(AppliedEvidence row) {
        return new AssessmentEngine.Evidence(row.sourceContentId(),row.source(),row.outcomeKey(),row.sourceSessionId(),
                row.independentKey(),row.occurredAt(),"VERIFIED".equals(row.independenceStatus()),
                row.outcome() == null ? null : AssessmentEngine.Outcome.valueOf(row.outcome()),
                row.score(),row.reactionClass() == null ? null : AssessmentEngine.Reaction.valueOf(row.reactionClass()));
    }

    private static String jsonCounts(Map<?,Integer> counts) {
        return counts.entrySet().stream()
                .map(entry -> "\"" + entry.getKey() + "\":" + entry.getValue())
                .sorted()
                .collect(java.util.stream.Collectors.joining(",","{","}"));
    }

    private static OffsetDateTime utc(Instant time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }

    private record Config(UUID releaseId, UUID policyId, String parameters, String checksum) {}
    private record Candidate(Config config, long watermark, Instant asOf, Instant lastEvidenceAt,
                             List<SkillResult> skills) {}
    private record SkillResult(UUID id, AssessmentEngine.Metrics metrics, Instant lastPracticedAt) {}
    private record Stored(UUID id, long revision, long watermark, String status, OffsetDateTime asOf,
                          UUID claimToken, boolean leaseActive) {}
}
