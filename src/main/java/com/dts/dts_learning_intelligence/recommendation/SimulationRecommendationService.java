package com.dts.dts_learning_intelligence.recommendation;

import com.dts.dts_learning_intelligence.assessment.LearnerProfileRebuildService;
import com.dts.dts_learning_intelligence.assessment.LearnerProfileSnapshots;
import com.dts.dts_learning_intelligence.execution.SimulationPracticeSource;
import com.dts.dts_learning_intelligence.ingestion.LearningEvidenceHistory;
import com.dts.dts_learning_intelligence.ingestion.SimulationSourceHashes;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.dts.dts_learning_intelligence.recommendation.TheoryRecommendationEngine.Goal;

@Service
@ConditionalOnProperty(name={"dts.simulation-recommendations.enabled","dts.simulation-playlist.enabled",
        "dts.simulation-source-hashes.enabled"},havingValue="true")
public class SimulationRecommendationService {
    private static final ObjectMapper JSON=new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private final JdbcTemplate jdbc;
    private final SimulationPracticeSource practice;
    private final SimulationSourceHashes proof;
    private final LearnerProfileRebuildService profiles;
    private final LearnerProfileSnapshots snapshots;
    private final LearningEvidenceHistory history;
    private final TransactionTemplate read;
    private final TransactionTemplate write;
    private final SimulationRecommendationEngine engine=new SimulationRecommendationEngine();

    public SimulationRecommendationService(JdbcTemplate jdbc,SimulationPracticeSource practice,SimulationSourceHashes proof,
            LearnerProfileRebuildService profiles,LearnerProfileSnapshots snapshots,LearningEvidenceHistory history,
            PlatformTransactionManager manager) {
        this.jdbc=jdbc;
        this.practice=practice;
        this.proof=proof;
        this.profiles=profiles;
        this.snapshots=snapshots;
        this.history=history;
        read=new TransactionTemplate(manager);
        read.setReadOnly(true);
        write=new TransactionTemplate(manager);
    }

    public TheoryRecommendationService.Result recommend(UUID user,TheoryRecommendationService.Request request,
                                                        boolean persist,String authorization) {
        return recommend(user,request,persist,authorization,false);
    }

    public void offerForPlan(UUID user,String license,int minutes,String authorization) {
        if (minutes<1) return;
        UUID due=jdbc.query("""
                SELECT rs.skill_id FROM learning_intelligence.review_schedule rs
                JOIN learning_intelligence.learner_profile p ON p.id=rs.profile_id
                JOIN learning_intelligence.knowledge_release kr ON kr.id=p.release_id
                JOIN learning_intelligence.learning_policy rp ON rp.id=rs.policy_id AND rp.status='ACTIVE'
                WHERE p.user_id=? AND p.license_class=? AND p.scope_type='LICENSE' AND p.projection_status='READY'
                  AND kr.domain='SIMULATION' AND kr.status='PUBLISHED' AND rs.status='ACTIVE'
                  AND rs.next_review_at<=clock_timestamp()
                ORDER BY rs.next_review_at,rs.skill_id LIMIT 1
                """,(r,n) -> r.getObject(1,UUID.class),user,license).stream().findFirst().orElse(null);
        recommend(user,new TheoryRecommendationService.Request("SIMULATION",license,
                due==null ? Goal.MIXED_CHECK : Goal.REVIEW_DUE,0,minutes,due),true,authorization,true);
    }

    private TheoryRecommendationService.Result recommend(UUID user,TheoryRecommendationService.Request request,
            boolean persist,String authorization,boolean planner) {
        var release=published();
        if (release==null) return unavailable("SIMULATION_SCOPE_UNVERIFIED");
        var manifest=SimulationSourceHashes.manifestFor(release.id(),release.hash(),release.bank(),release.scoring());
        if (manifest.isEmpty()) return unavailable("SIMULATION_SCOPE_UNVERIFIED");
        Map<UUID,Integer> catalog;
        try {
            catalog=practice.catalog(user,request.licenseClass(),authorization,release.bank(),release.scoring(),manifest.get());
        } catch (IllegalStateException error) {
            if (!"SIMULATION_SOURCE_UNAVAILABLE".equals(error.getMessage())) throw error;
            return unavailable("SIMULATION_SOURCE_UNAVAILABLE");
        }
        Instant observed=Instant.now();
        var scope=new LearningEvidenceHistory.Scope(user,LearningEvidenceHistory.Domain.SIMULATION,
                request.licenseClass(),release.bank(),release.scoring());
        if (persist && current(scope,release)==null) profiles.rebuild(scope,observed);
        return (persist ? write : read).execute(status -> {
            if (persist) jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?,0))",rows -> {},user.toString());
            if (Duration.between(observed,Instant.now()).compareTo(Duration.ofSeconds(60))>0
                    || !release.equals(published())) return unavailable("SIMULATION_SCOPE_UNVERIFIED");
            var profile=current(scope,release);
            if (profile==null) return unavailable("PROFILE_OR_POLICY_UNAVAILABLE");
            var policy=policy(profile.parameters(),profile.checksum());
            if (planner && hasReadyPlanCandidate(profile,request)) return unavailable("READY_PROPOSAL_EXISTS");
            int count=planner ? Math.min(policy.maximumCount(),Math.max(policy.minimumCount(),request.budgetMinutes())) : request.count();
            if (count<policy.minimumCount() || count>policy.maximumCount()
                    || request.budgetMinutes()<1 || request.budgetMinutes()>240) {
                throw new IllegalArgumentException("Simulation recommendation outside policy");
            }
            var candidates=candidates(profile,scope,release,catalog,request.targetSkillId(),observed);
            long seed=profile.id().getMostSignificantBits()^profile.revision();
            var proposal=engine.select(candidates,request.goal(),count,request.budgetMinutes(),seed,policy);
            if (proposal.picks().isEmpty()) return new TheoryRecommendationService.Result("INSUFFICIENT_ELIGIBLE_CONTENT",
                    null,null,release.id(),profile.policy(),0,count,null,List.of());
            return emit(user,request,profile,release,proposal,candidates,seed,observed,count,policy,persist);
        });
    }

    private TheoryRecommendationService.Result emit(UUID user,TheoryRecommendationService.Request request,Profile profile,
            Release release,SimulationRecommendationEngine.Result selected,List<SimulationRecommendationEngine.Candidate> candidates,
            long seed,Instant now,int count,RecommendationPolicy policy,boolean persist) {
        var items=new ArrayList<TheoryRecommendationService.Item>();
        for (var pick : selected.picks()) {
            var candidate=pick.candidate();
            var reason=switch (pick.goal()) {
                case REVIEW -> TheoryRecommendationEngine.Reason.PREVIOUSLY_PRACTICED;
                case REVIEW_DUE -> TheoryRecommendationEngine.Reason.REVIEW_DUE;
                case REINFORCEMENT -> TheoryRecommendationEngine.Reason.REINFORCEMENT;
                case EXPLORATION -> TheoryRecommendationEngine.Reason.EXPLORATION;
                case MIXED_CHECK -> TheoryRecommendationEngine.Reason.MIXED_CHECK;
            };
            items.add(new TheoryRecommendationService.Item(items.size()+1,null,candidate.content(),candidate.skill(),pick.goal(),
                    pick.score(),List.of(reason)));
        }
        if (!persist) return new TheoryRecommendationService.Result("PREVIEW",null,null,release.id(),profile.policy(),
                selected.durationMs(),selected.shortfall(),null,List.copyOf(items));
        var snapshot=snapshots.capture(user,profile.id(),profile.revision());
        var expires=now.plus(policy.expiresMinutes(),ChronoUnit.MINUTES);
        UUID proposal=UUID.randomUUID();
        String trace=encode(Map.of("schemaVersion",1,"request",request,"catalogObservedAt",now.toString(),
                "profileChecksum",snapshot.checksum(),"shortfall",selected.shortfall(),"candidates",candidates));
        jdbc.update("""
                INSERT INTO learning_intelligence.recommendation
                    (id,profile_snapshot_id,policy_id,license_class,goal,requested_count,item_count,candidate_checksum,
                     selection_seed,selection_input,estimated_duration_ms,status,created_at,expires_at)
                VALUES (?,?,?,?,?,?,?,?,?,?::jsonb,?,'READY',?,?)
                """,proposal,snapshot.id(),profile.policy(),request.licenseClass(),request.goal().name(),count,items.size(),
                hash(encode(candidates)),seed,trace,selected.durationMs(),now.atOffset(ZoneOffset.UTC),expires.atOffset(ZoneOffset.UTC));
        var rows=new ArrayList<Object[]>();
        for (int i=0;i<items.size();i++) {
            var item=items.get(i);
            var picked=selected.picks().get(i).candidate();
            rows.add(new Object[]{UUID.randomUUID(),proposal,picked.mapping(),item.position(),item.goal().name(),
                    item.priorityScore(),SimulationRecommendationEngine.duration(picked),encode(item.reasons()),item.goal().name()});
        }
        jdbc.batchUpdate("""
                INSERT INTO learning_intelligence.recommendation_item
                    (id,recommendation_id,mapping_id,position,goal,priority_score,estimated_duration_ms,reason_codes,reason_text)
                VALUES (?,?,?,?,?,?,?,?::jsonb,?)
                """,rows);
        return new TheoryRecommendationService.Result("READY",proposal,snapshot.id(),release.id(),profile.policy(),
                selected.durationMs(),selected.shortfall(),expires.toString(),List.copyOf(items));
    }

    private List<SimulationRecommendationEngine.Candidate> candidates(Profile profile,LearningEvidenceHistory.Scope scope,
            Release release,Map<UUID,Integer> catalog,UUID skill,Instant now) {
        var evidence=history.readAtCutoff(scope,profile.watermark(),profile.asOf()).stream()
                .filter(e -> "VERIFIED".equals(e.independenceStatus()) && e.score()!=null)
                .collect(Collectors.groupingBy(LearningEvidenceHistory.AppliedEvidence::sourceContentId));
        var rows=jdbc.query("""
                WITH RECURSIVE target(id) AS (
                    SELECT id FROM learning_intelligence.skill WHERE id=? AND release_id=? AND is_active
                    UNION
                    SELECT child.id FROM learning_intelligence.skill child JOIN target t ON child.parent_id=t.id
                    WHERE child.release_id=? AND child.is_active
                )
                SELECT m.id,m.source_content_id,m.source_content_hash,k.id,p.assessment_status,p.confidence_level,
                    p.performance_estimate::float8,rs.next_review_at,rs.timezone
                FROM learning_intelligence.content_mapping m
                JOIN learning_intelligence.skill k ON k.id=m.primary_skill_id AND k.is_active
                JOIN learning_intelligence.learner_skill_profile p ON p.profile_id=? AND p.skill_id=k.id AND p.release_id=m.release_id
                LEFT JOIN learning_intelligence.learning_policy review ON review.policy_type='REVIEW'
                    AND review.domain='SIMULATION' AND review.status='ACTIVE'
                LEFT JOIN learning_intelligence.review_schedule rs ON rs.profile_id=p.profile_id AND rs.skill_id=k.id
                    AND rs.policy_id=review.id AND rs.status='ACTIVE'
                WHERE m.release_id=? AND (CAST(? AS uuid) IS NULL OR k.id IN (SELECT id FROM target))
                    AND NOT EXISTS (SELECT 1 FROM learning_intelligence.skill child WHERE child.release_id=m.release_id
                                    AND child.parent_id=k.id)
                ORDER BY m.source_number
                """,(r,n) -> new Mapping(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getString(3),
                r.getObject(4,UUID.class),r.getString(5),r.getString(6),r.getObject(7,Double.class),
                r.getObject(8,OffsetDateTime.class),r.getString(9)),skill,release.id(),release.id(),profile.id(),release.id(),skill);
        Instant window=profile.asOf().minus(profile.windowDays(),ChronoUnit.DAYS);
        Instant week=profile.asOf().minus(7,ChronoUnit.DAYS);
        return rows.stream().filter(row -> catalog.containsKey(row.content())
                    && proof.catalogMatches(release.id(),row.content(),row.hash())).map(row -> {
            var past=evidence.getOrDefault(row.content(),List.of());
            var recent=past.stream().filter(e -> !e.occurredAt().isBefore(window)).toList();
            int repetitions=(int)Math.max(0,past.stream().filter(e -> !e.occurredAt().isBefore(week)).count()
                    -(past.stream().anyMatch(e -> e.occurredAt().isBefore(week)) ? 0 : 1));
            boolean reinforce="NEEDS_REINFORCEMENT".equals(row.status()) && row.estimate()!=null
                    && List.of("MEDIUM","HIGH").contains(row.confidence());
            boolean explore="NOT_STARTED".equals(row.status()) || "INSUFFICIENT_DATA".equals(row.status());
            return new SimulationRecommendationEngine.Candidate(row.id(),row.content(),row.skill(),catalog.get(row.content()),
                    !past.isEmpty(),explore,reinforce,reinforce ? 1-row.estimate() : 0,due(row,now),loss(recent),repetitions);
        }).toList();
    }

    private static double due(Mapping row,Instant now) {
        if (row.due()==null || row.due().toInstant().isAfter(now) || row.timezone()==null) return 0;
        ZoneId zone=ZoneId.of(row.timezone());
        long days=ChronoUnit.DAYS.between(row.due().atZoneSameInstant(zone).toLocalDate(),now.atZone(zone).toLocalDate());
        return Math.min(1,(1+Math.max(0,days))/7.0);
    }

    private static double loss(List<LearningEvidenceHistory.AppliedEvidence> rows) {
        if (rows.isEmpty()) return 0;
        double score=rows.stream().mapToInt(LearningEvidenceHistory.AppliedEvidence::score).average().orElseThrow();
        var verified=rows.stream().map(LearningEvidenceHistory.AppliedEvidence::reactionClass)
                .filter(r -> r!=null && !"UNKNOWN".equals(r)).toList();
        if (verified.isEmpty()) return 1-score/5;
        long missed=verified.stream().filter(r -> !"IN_WINDOW".equals(r)).count();
        return 0.7*(1-score/5)+0.3*missed/verified.size();
    }

    private Release published() {
        var values=jdbc.query("""
                SELECT id,source_hash,bank_version,scoring_version FROM learning_intelligence.knowledge_release
                WHERE domain='SIMULATION' AND status='PUBLISHED' ORDER BY id
                """,(r,n) -> new Release(r.getObject(1,UUID.class),r.getString(2),r.getString(3),r.getString(4)));
        return values.stream().filter(r -> SimulationSourceHashes.manifestFor(r.id(),r.hash(),r.bank(),r.scoring()).isPresent())
                .findFirst().orElse(null);
    }

    private Profile current(LearningEvidenceHistory.Scope scope,Release release) {
        return jdbc.query("""
                SELECT p.id,p.revision,p.source_watermark,p.as_of_at,r.id,r.parameters::text,r.checksum,
                       (a.parameters->>'windowDays')::integer
                FROM learning_intelligence.learner_profile p
                JOIN learning_intelligence.learning_policy a ON a.id=p.assessment_policy_id AND a.status='ACTIVE'
                JOIN learning_intelligence.learning_policy r ON r.domain='SIMULATION' AND r.policy_type='RECOMMENDATION' AND r.status='ACTIVE'
                WHERE p.user_id=? AND p.scope_type='LICENSE' AND p.license_class=? AND p.release_id=?
                  AND p.projection_status='READY'
                  AND (p.as_of_at AT TIME ZONE 'UTC')::date=(clock_timestamp() AT TIME ZONE 'UTC')::date
                  AND NOT EXISTS (SELECT 1 FROM learning_intelligence.learning_result_sync s
                       WHERE s.user_id=p.user_id AND s.domain='SIMULATION' AND s.license_class=p.license_class
                         AND s.bank_version=? AND s.scoring_version=?
                         AND s.status='APPLIED' AND s.applied_seq>p.source_watermark)
                """,(r,n) -> new Profile(r.getObject(1,UUID.class),r.getLong(2),r.getLong(3),
                r.getObject(4,OffsetDateTime.class).toInstant(),r.getObject(5,UUID.class),r.getString(6),r.getString(7),r.getInt(8)),
                scope.userId(),scope.license(),release.id(),scope.bankVersion(),scope.scoringVersion())
                .stream().findFirst().orElse(null);
    }

    private boolean hasReadyPlanCandidate(Profile profile,TheoryRecommendationService.Request request) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM learning_intelligence.recommendation r
                JOIN learning_intelligence.profile_snapshot ps ON ps.id=r.profile_snapshot_id
                WHERE ps.profile_id=? AND ps.revision=? AND r.license_class=? AND r.status='READY'
                  AND r.plan_item_id IS NULL AND r.expires_at>clock_timestamp() AND r.estimated_duration_ms<=?
                  AND r.policy_id=?
                  AND (CAST(? AS text) <> 'REVIEW_DUE' OR (r.goal='REVIEW_DUE'
                       AND r.selection_input#>>'{request,targetSkillId}'=CAST(? AS text))))
                """,Boolean.class,profile.id(),profile.revision(),request.licenseClass(),60_000L*request.budgetMinutes(),
                profile.policy(),request.goal().name(),request.targetSkillId()));
    }

    private static RecommendationPolicy policy(String raw,String checksum) {
        try {
            var policy=JSON.readValue(raw,RecommendationPolicy.class);
            if (!hash(encode(JSON.convertValue(policy,Object.class))).equals(checksum)) {
                throw new IllegalStateException("SIMULATION_RECOMMENDATION_POLICY_INVALID");
            }
            return policy;
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("SIMULATION_RECOMMENDATION_POLICY_INVALID",ex);
        }
    }

    private static String encode(Object value) {
        try { return JSON.writeValueAsString(value); }
        catch (JsonProcessingException ex) { throw new IllegalStateException(ex); }
    }

    private static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static TheoryRecommendationService.Result unavailable(String status) {
        return TheoryRecommendationService.unavailable(status);
    }

    private record Profile(UUID id,long revision,long watermark,Instant asOf,UUID policy,String parameters,String checksum,int windowDays) {}
    private record Release(UUID id,String hash,String bank,String scoring) {}
    private record Mapping(UUID id,UUID content,String hash,UUID skill,String status,String confidence,Double estimate,
                           OffsetDateTime due,String timezone) {}
}
