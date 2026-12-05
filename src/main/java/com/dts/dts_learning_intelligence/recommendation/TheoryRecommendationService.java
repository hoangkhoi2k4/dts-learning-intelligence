package com.dts.dts_learning_intelligence.recommendation;

import com.dts.dts_learning_intelligence.assessment.LearnerProfileSnapshots;
import com.dts.dts_learning_intelligence.assessment.LearnerProfileRebuildService;
import com.dts.dts_learning_intelligence.ingestion.LearningEvidenceHistory;
import com.dts.dts_learning_intelligence.recommendation.TheoryRecommendationEngine.Candidate;
import com.dts.dts_learning_intelligence.recommendation.TheoryRecommendationEngine.Goal;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Service
@ConditionalOnProperty(prefix="dts.theory-recommendations",name="enabled",havingValue="true")
public class TheoryRecommendationService {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private final JdbcTemplate jdbc;
    private final LearningEvidenceHistory evidence;
    private final LearnerProfileSnapshots snapshots;
    private final List<TheoryRecommendationCatalog> authorities;
    private final String bank;
    private LearnerProfileRebuildService profiles;
    private final TransactionTemplate read;
    private final TransactionTemplate write;
    private final TheoryRecommendationEngine engine = new TheoryRecommendationEngine();

    public TheoryRecommendationService(JdbcTemplate jdbc,LearningEvidenceHistory evidence,LearnerProfileSnapshots snapshots,
                                       List<TheoryRecommendationCatalog> authorities,PlatformTransactionManager manager,
                                       @Value("${dts.learner-profile.theory-bank}") String bank) {
        if (bank.isBlank() || bank.length()>64) throw new IllegalArgumentException("Invalid Theory bank");
        this.jdbc=jdbc;
        this.evidence=evidence;
        this.snapshots=snapshots;
        this.authorities=List.copyOf(authorities);
        this.bank=bank;
        this.read=new TransactionTemplate(manager);
        this.read.setReadOnly(true);
        this.read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.write=new TransactionTemplate(manager);
    }

    @Autowired(required=false)
    void profiles(LearnerProfileRebuildService profiles) {
        this.profiles=profiles;
    }

    public void offerForPlan(UUID user,String license,int minutes,String authorization) {
        if (minutes>0) recommend(user,new Request("THEORY",license,Goal.MIXED_CHECK,0,minutes,null),true,authorization,true);
    }

    public record Request(String domain,String licenseClass,Goal goal,int count,int budgetMinutes,UUID targetSkillId) {}
    public record Item(int position,Integer practiceQuestionId,UUID contentId,UUID skillId,Goal goal,
                       double priorityScore,List<TheoryRecommendationEngine.Reason> reasons) {}
    public record Result(String status,UUID proposalId,UUID snapshotId,UUID releaseId,UUID policyId,
                         long estimatedDurationMs,int shortfall,String expiresAt,List<Item> items) {}

    public Result recommend(UUID user, Request request, boolean persist) {
        return recommend(user,request,persist,null);
    }

    public Result recommend(UUID user, Request request, boolean persist,String authorization) {
        return recommend(user,request,persist,authorization,false);
    }

    private Result recommend(UUID user, Request request, boolean persist,String authorization,boolean planner) {
        Objects.requireNonNull(user);
        if (!"THEORY".equals(request.domain())) return unavailable("SIMULATION_SCOPE_UNVERIFIED");
        if (authorities.size()!=1) return unavailable("SOURCE_CATALOG_UNVERIFIED");
        // Network-backed providers run before taking a database transaction or learner lock.
        var source=authorities.get(0).verify(user,request.licenseClass(),bank,authorization);
        if (source==null || !source.canStart() || !user.equals(source.userId()) ||
                !request.licenseClass().equals(source.licenseClass()) || !bank.equals(source.bankVersion())) {
            return unavailable("SOURCE_CATALOG_UNVERIFIED");
        }
        if (persist && profiles!=null && profile(user,request.licenseClass(),Instant.now(),false)==null) {
            profiles.rebuild(new LearningEvidenceHistory.Scope(user,LearningEvidenceHistory.Domain.THEORY,
                    request.licenseClass(),bank,null),Instant.now());
        }
        return (persist ? write : read).execute(status -> build(user,request,source,persist,planner));
    }

    private Result build(UUID user, Request request,TheoryRecommendationCatalog.Snapshot source,boolean persist,boolean planner) {
        if (persist) {
            jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?,0))",rs -> {},user.toString());
        }
        Instant now=Instant.now().truncatedTo(ChronoUnit.MICROS);
        if (source.observedAt()==null || source.observedAt().isBefore(now.minusSeconds(60))
                || source.observedAt().isAfter(now.plusSeconds(5)) || source.availableContent().size()>1000) {
            return unavailable("SOURCE_CATALOG_UNVERIFIED");
        }
        var profile=profile(user,request.licenseClass(),now,persist);
        if (profile==null) return unavailable("PROFILE_OR_POLICY_UNAVAILABLE");
        var policy=policy(profile);
        int count=planner ? Math.min(policy.maximumCount(),Math.max(policy.minimumCount(),
                60*request.budgetMinutes()/policy.theorySecondsPerQuestion())) : request.count();
        if (count<policy.minimumCount() || count>policy.maximumCount()) {
            throw new IllegalArgumentException("Requested count is outside active policy");
        }
        var scope=new LearningEvidenceHistory.Scope(user,LearningEvidenceHistory.Domain.THEORY,
                request.licenseClass(),bank,null);
        var history=evidence.readAtCutoff(scope,profile.watermark(),profile.asOf());
        var recentStart=profile.asOf().minus(7,ChronoUnit.DAYS);
        var seen=new HashSet<UUID>();
        var repeats=new HashMap<UUID,Integer>();
        for (var row : history) {
            if (!"VERIFIED".equals(row.independenceStatus()) || row.outcome()==null
                    || "UNANSWERED".equals(row.outcome())) continue;
            boolean firstAttempt=seen.add(row.mappingId());
            if (!firstAttempt && !row.occurredAt().isBefore(recentStart)) {
                repeats.merge(row.mappingId(),1,Integer::sum);
            }
        }

        var candidates=new ArrayList<Candidate>();
        var hashes=new HashMap<String,String>();
        var eligible = eligible(user,profile,request).stream().filter(row -> {
            var verified=source.availableContent().get(row.content());
            return verified!=null && row.practiceId()==verified.practiceId() && row.hash().equals(verified.sourceHash());
        }).toList();
        for (var row : eligible) {
            boolean unseen=!seen.contains(row.mapping());
            boolean reinforce="NEEDS_REINFORCEMENT".equals(row.status())
                    && ("MEDIUM".equals(row.confidence()) || "HIGH".equals(row.confidence()))
                    && row.performance()!=null;
            boolean explore="NOT_STARTED".equals(row.status()) || "INSUFFICIENT_DATA".equals(row.status());
            double novelty=unseen ? 1 : row.coverage()==null ? 0 : 0.5*(1-row.coverage());
            candidates.add(new Candidate(row.mapping(),row.content(),row.skill(),row.practiceId(),reinforce,explore,
                    row.learned(),row.critical(),unseen,reinforce ? 1-row.performance() : 0,
                    dueWeight(row.due(),row.zone(),now),novelty,repeats.getOrDefault(row.mapping(),0)));
            hashes.put(row.content().toString(),row.hash());
        }
        long seed=profile.id().getMostSignificantBits() ^ profile.revision();
        var selected=engine.select(candidates,request.goal(),count,request.budgetMinutes(),seed,
                !profile.hasAttempts(),policy);
        if (planner) {
            var dueSkill=eligible.stream().filter(row -> row.due()!=null && !row.due().toInstant().isAfter(now))
                    .min(java.util.Comparator.comparing((Mapping row) -> row.due().toInstant())
                            .thenComparing(Mapping::skill)).map(Mapping::skill).orElse(null);
            if (dueSkill!=null) {
                var review=new Request(request.domain(),request.licenseClass(),Goal.REVIEW_DUE,count,
                        request.budgetMinutes(),dueSkill);
                if (hasReadyPlanCandidate(profile,review)) return unavailable("READY_PROPOSAL_EXISTS");
                var reviewCandidates=candidates.stream().filter(candidate -> dueSkill.equals(candidate.skillId())).toList();
                var reviewSelection=engine.select(reviewCandidates,review.goal(),count,review.budgetMinutes(),
                        seed,!profile.hasAttempts(),policy);
                if (!reviewSelection.items().isEmpty()) {
                    request=review;
                    candidates=new ArrayList<>(reviewCandidates);
                    hashes.keySet().retainAll(reviewCandidates.stream().map(candidate -> candidate.contentId().toString())
                            .collect(java.util.stream.Collectors.toSet()));
                    selected=reviewSelection;
                }
            }
            if (request.goal()!=Goal.REVIEW_DUE && hasReadyPlanCandidate(profile,request)) {
                return unavailable("READY_PROPOSAL_EXISTS");
            }
        }
        if (selected.items().isEmpty()) {
            return new Result("INSUFFICIENT_ELIGIBLE_CONTENT",null,null,profile.release(),profile.policyId(),0,
                    selected.shortfall(),null,List.of());
        }
        var items=new ArrayList<Item>();
        for (var pick : selected.items()) {
            var c=pick.item();
            items.add(new Item(items.size()+1,c.practiceId(),c.contentId(),c.skillId(),pick.goal(),pick.score(),pick.reasons()));
        }
        if (!persist) {
            return new Result("PREVIEW",null,null,profile.release(),profile.policyId(),
                    selected.durationMs(),selected.shortfall(),null,List.copyOf(items));
        }
        var snapshot=snapshots.capture(user,profile.id(),profile.revision());
        UUID proposal=UUID.randomUUID();
        var expires=now.plus(policy.expiresMinutes(),ChronoUnit.MINUTES);
        var candidateJson=encode(Map.of("features",candidates,"sourceHashes",hashes));
        var trace=new HashMap<String,Object>();
        trace.put("schemaVersion",1);
        trace.put("request",planner ? new Request(request.domain(),request.licenseClass(),request.goal(),count,request.budgetMinutes(),request.targetSkillId()) : request);
        trace.put("evaluatedAt",now.toString());
        trace.put("catalogObservedAt",source.observedAt().toString());
        trace.put("profileChecksum",snapshot.checksum());
        trace.put("shortfall",selected.shortfall());
        trace.put("candidates",candidates);
        trace.put("sourceHashes",hashes);
        jdbc.update("""
                INSERT INTO learning_intelligence.recommendation
                    (id,profile_snapshot_id,policy_id,license_class,goal,requested_count,item_count,
                     candidate_checksum,selection_seed,selection_input,estimated_duration_ms,status,created_at,expires_at)
                VALUES (?,?,?,?,?,?,?,?,?,?::jsonb,?,'READY',?,?)
                """,proposal,snapshot.id(),profile.policyId(),request.licenseClass(),request.goal().name(),
                count,items.size(),digest(candidateJson),seed,encode(trace),selected.durationMs(),
                now.atOffset(ZoneOffset.UTC),expires.atOffset(ZoneOffset.UTC));
        var proposalRows=new ArrayList<Object[]>();
        for (int i=0;i<selected.items().size();i++) {
            var pick=selected.items().get(i);
            proposalRows.add(new Object[]{UUID.randomUUID(),proposal,pick.item().mappingId(),i+1,pick.goal().name(),
                    pick.score(),1000L*policy.theorySecondsPerQuestion(),encode(pick.reasons()),reasonText(pick.goal())});
        }
        jdbc.batchUpdate("""
                INSERT INTO learning_intelligence.recommendation_item
                    (id,recommendation_id,mapping_id,position,goal,priority_score,estimated_duration_ms,reason_codes,reason_text)
                VALUES (?,?,?,?,?,?,?,?::jsonb,?)
                """,proposalRows);
        return new Result("READY",proposal,snapshot.id(),profile.release(),profile.policyId(),
                selected.durationMs(),selected.shortfall(),expires.toString(),List.copyOf(items));
    }

    private boolean hasReadyPlanCandidate(Profile profile,Request request) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM learning_intelligence.recommendation r
                JOIN learning_intelligence.profile_snapshot ps ON ps.id=r.profile_snapshot_id
                WHERE ps.profile_id=? AND ps.revision=? AND r.license_class=? AND r.status='READY'
                  AND r.plan_item_id IS NULL AND r.expires_at>clock_timestamp() AND r.estimated_duration_ms<=?
                  AND r.policy_id=?
                  AND (CAST(? AS text) <> 'REVIEW_DUE' OR (r.goal='REVIEW_DUE'
                       AND r.selection_input#>>'{request,targetSkillId}'=CAST(? AS text))))
                """,Boolean.class,profile.id(),profile.revision(),request.licenseClass(),60_000L*request.budgetMinutes(),
                profile.policyId(),request.goal().name(),request.targetSkillId()));
    }

    private Profile profile(UUID user,String license,Instant now,boolean lock) {
        return jdbc.query("""
                SELECT p.id,p.revision,p.source_watermark,p.as_of_at,r.id AS release_id,
                       rp.id AS policy_id,rp.parameters::text AS parameters,rp.checksum,
                       EXISTS (SELECT 1 FROM learning_intelligence.learner_skill_profile sp
                               WHERE sp.profile_id=p.id AND sp.attempt_count>0) AS has_attempts
                FROM learning_intelligence.learner_profile p
                JOIN learning_intelligence.knowledge_release r ON r.id=p.release_id
                JOIN learning_intelligence.learning_policy ap ON ap.id=p.assessment_policy_id
                JOIN learning_intelligence.learning_policy rp ON rp.domain=r.domain
                     AND rp.policy_type='RECOMMENDATION' AND rp.status='ACTIVE'
                WHERE p.user_id=? AND p.license_class=? AND p.scope_type='LICENSE'
                  AND p.projection_status='READY' AND p.as_of_at<=?
                  AND (p.as_of_at AT TIME ZONE 'UTC')::date=(?::timestamptz AT TIME ZONE 'UTC')::date
                  AND r.bank_version=? AND r.domain='THEORY' AND r.status='PUBLISHED'
                  AND ap.policy_type='ASSESSMENT' AND ap.status='ACTIVE'
                  AND NOT EXISTS (SELECT 1 FROM learning_intelligence.learning_result_sync s
                                  WHERE s.user_id=p.user_id AND s.status='APPLIED'
                                    AND s.domain='THEORY' AND s.license_class=p.license_class
                                    AND s.bank_version=r.bank_version AND s.applied_seq>p.source_watermark)
                """+(lock ? " FOR SHARE OF p,r,ap,rp" : ""), (r,n) -> new Profile(r.getObject("id",UUID.class),
                r.getLong("revision"),r.getLong("source_watermark"),r.getObject("as_of_at",OffsetDateTime.class).toInstant(),
                r.getObject("release_id",UUID.class),r.getObject("policy_id",UUID.class),
                r.getString("parameters"),r.getString("checksum"),r.getBoolean("has_attempts")),
                user,license,now.atOffset(ZoneOffset.UTC),now.atOffset(ZoneOffset.UTC),bank).stream().findFirst().orElse(null);
    }

    private List<Mapping> eligible(UUID user,Profile profile,Request request) {
        return jdbc.query("""
                WITH RECURSIVE target_tree(id) AS (
                    SELECT id FROM learning_intelligence.skill WHERE release_id=? AND id=?::uuid AND is_active
                    UNION
                    SELECT k.id FROM learning_intelligence.skill k JOIN target_tree t ON t.id=k.parent_id
                    WHERE k.release_id=? AND k.is_active
                )
                SELECT m.id,m.source_content_id,m.primary_skill_id,m.practice_question_id,m.source_content_hash,
                       coalesce(jsonb_exists(m.critical_licenses,?),false) AS critical,
                       sp.coverage_rate,sp.performance_estimate,sp.assessment_status,sp.confidence_level,
                       sp.attempt_count>0 AS learned,due.next_review_at,due.timezone
                FROM learning_intelligence.content_mapping m
                JOIN learning_intelligence.learner_skill_profile sp ON sp.profile_id=? AND sp.skill_id=m.primary_skill_id
                     AND sp.release_id=m.release_id
                JOIN learning_intelligence.skill k ON k.id=m.primary_skill_id AND k.release_id=m.release_id AND k.is_active
                LEFT JOIN learning_intelligence.review_schedule due ON due.profile_id=sp.profile_id AND due.skill_id=sp.skill_id
                     AND due.status='ACTIVE' AND due.source_watermark<=?
                     AND NOT EXISTS (SELECT 1 FROM learning_intelligence.learning_result_sync applied
                         WHERE applied.user_id=? AND applied.status='APPLIED' AND applied.domain='THEORY'
                           AND applied.license_class=? AND applied.bank_version=?
                           AND applied.applied_seq>due.source_watermark)
                     AND EXISTS (SELECT 1 FROM learning_intelligence.learning_policy a WHERE a.id=due.policy_id
                                 AND a.domain='THEORY' AND a.policy_type='REVIEW' AND a.status='ACTIVE')
                WHERE m.release_id=? AND m.practice_question_id IS NOT NULL
                  AND jsonb_exists(m.applicable_licenses,?)
                  AND (?::uuid IS NULL OR EXISTS (SELECT 1 FROM target_tree t WHERE t.id=k.id))
                  AND NOT EXISTS (SELECT 1 FROM learning_intelligence.skill child
                                  WHERE child.release_id=m.release_id AND child.parent_id=k.id)
                ORDER BY m.source_content_id
                """,(r,n) -> new Mapping(r.getObject("id",UUID.class),r.getObject("source_content_id",UUID.class),
                r.getObject("primary_skill_id",UUID.class),r.getInt("practice_question_id"),r.getString("source_content_hash"),
                r.getBoolean("critical"),decimal(r.getBigDecimal("coverage_rate")),
                decimal(r.getBigDecimal("performance_estimate")),r.getString("assessment_status"),
                r.getString("confidence_level"),r.getBoolean("learned"),
                r.getObject("next_review_at",OffsetDateTime.class),r.getString("timezone")),
                profile.release(),request.targetSkillId(),profile.release(),request.licenseClass(),profile.id(),
                profile.watermark(),user,request.licenseClass(),bank,profile.release(),request.licenseClass(),request.targetSkillId());
    }

    private static Double decimal(java.math.BigDecimal value) {
        return value==null ? null : value.doubleValue();
    }

    private static double dueWeight(OffsetDateTime due,String timezone,Instant now) {
        if (due==null || due.toInstant().isAfter(now)) return 0;
        var zone=ZoneId.of(timezone);
        long overdue=ChronoUnit.DAYS.between(due.atZoneSameInstant(zone).toLocalDate(),now.atZone(zone).toLocalDate());
        return Math.min(1,(1+Math.max(0,overdue))/7.0);
    }

    private static RecommendationPolicy policy(Profile profile) {
        try {
            var policy=JSON.readValue(profile.parameters(),RecommendationPolicy.class);
            if (!digest(encode(JSON.convertValue(policy,Object.class))).equals(profile.checksum())) {
                throw new IllegalStateException("Recommendation policy checksum mismatch");
            }
            return policy;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid Recommendation policy",e);
        }
    }

    static Result unavailable(String code) {
        return new Result(code,null,null,null,null,0,0,null,List.of());
    }

    private static String encode(Object value) {
        try {
            return JSON.writeValueAsString(JSON.convertValue(value,Object.class));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to encode Recommendation data",e);
        }
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String reasonText(Goal goal) {
        return switch (goal) {
            case REINFORCEMENT -> "Củng cố kỹ năng";
            case EXPLORATION -> "Khám phá nội dung";
            case REVIEW -> "Ôn kỹ năng đã học";
            case REVIEW_DUE -> "Ôn kỹ năng đến hạn";
            case MIXED_CHECK -> "Luyện tổng hợp";
        };
    }

    private record Profile(UUID id,long revision,long watermark,Instant asOf,UUID release,UUID policyId,
                           String parameters,String checksum,boolean hasAttempts) {}
    private record Mapping(UUID mapping,UUID content,UUID skill,int practiceId,String hash,boolean critical,
                           Double coverage,Double performance,String status,String confidence,boolean learned,
                           OffsetDateTime due,String zone) {}
}
