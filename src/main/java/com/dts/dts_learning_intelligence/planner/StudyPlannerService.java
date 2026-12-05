package com.dts.dts_learning_intelligence.planner;

import com.dts.dts_learning_intelligence.recommendation.SimulationRecommendationService;
import com.dts.dts_learning_intelligence.recommendation.TheoryRecommendationService;
import org.springframework.beans.factory.annotation.Autowired;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
@ConditionalOnProperty(prefix="dts.study-planner",name="enabled",havingValue="true")
public class StudyPlannerService {
    private static final Set<String> LICENSES=Set.of("A1","A","B1","B","C1","C","D1","D2","D","BE","C1E","CE","D1E","D2E","DE");
    private static final Set<String> GOALS=Set.of("DAILY_PRACTICE","EXAM_PREPARATION");
    private static final ObjectMapper JSON=new ObjectMapper();
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final StudyPlannerAccess access;
    private SimulationRecommendationService simulationRecommendations;
    private TheoryRecommendationService theoryRecommendations;

    public StudyPlannerService(JdbcTemplate jdbc,PlatformTransactionManager manager,StudyPlannerAccess access) {
        this.jdbc=jdbc;
        this.tx=new TransactionTemplate(manager);
        this.access=access;
    }

    @Autowired(required=false)
    public void setSimulationRecommendations(SimulationRecommendationService simulation) {
        simulationRecommendations=simulation;
    }

    @Autowired(required=false)
    void theoryRecommendations(TheoryRecommendationService theoryRecommendations) {
        this.theoryRecommendations=theoryRecommendations;
    }

    public record GoalInput(String licenseClass,String goalType,int dailyMinutes,String timezone,long expectedRevision) {}
    public record Generate(String licenseClass,Boolean replan,long expectedRevision) {
        public Generate {
            replan=Boolean.TRUE.equals(replan);
        }
    }
    public record Goal(UUID id,String licenseClass,String goalType,int dailyMinutes,String timezone,long revision) {}
    public record Item(UUID id,int position,String domain,String goal,List<String> targetSkillCodes,UUID releaseId,
                       int estimatedMinutes,int requestedCount,String status,UUID proposalId,UUID executionId,List<String> reasons) {}
    public record Plan(UUID id,UUID goalId,LocalDate planDate,String timezone,int dailyMinutes,long revision,String status,
                       List<Item> items,List<String> reasons) {}

    public Goal setGoal(UUID user,GoalInput input,String authorization) {
        verify(user,input.licenseClass(),authorization);
        String zone=input.timezone()==null || input.timezone().isBlank() ? "Asia/Ho_Chi_Minh" : input.timezone();
        if (input.goalType()==null || !GOALS.contains(input.goalType()) || !ZoneId.getAvailableZoneIds().contains(zone)) {
            throw new IllegalArgumentException("INVALID_STUDY_GOAL");
        }
        return tx.execute(status -> {
            lockLearner(user);
            var policy=activePolicy();
            if (input.dailyMinutes()<policy.settings().minimumDailyMinutes() ||
                    input.dailyMinutes()>policy.settings().maximumDailyMinutes()) {
                throw new IllegalArgumentException("INVALID_STUDY_BUDGET");
            }
            var current=goal(user,input.licenseClass(),true);
            if (current==null) {
                if (input.expectedRevision()!=0) throw conflict("STUDY_GOAL_REVISION_CHANGED");
                one(jdbc.update("""
                        INSERT INTO learning_intelligence.study_goal
                            (id,user_id,license_class,goal_type,daily_minutes,timezone,status,revision)
                        VALUES (?,?,?,?,?,?,'ACTIVE',1)
                        """,UUID.randomUUID(),user,input.licenseClass(),input.goalType(),input.dailyMinutes(),zone));
            } else {
                if (current.goalType().equals(input.goalType()) && current.dailyMinutes()==input.dailyMinutes()
                        && current.timezone().equals(zone)) return current;
                if (current.revision()!=input.expectedRevision()) throw conflict("STUDY_GOAL_REVISION_CHANGED");
                one(jdbc.update("""
                        UPDATE learning_intelligence.study_goal SET goal_type=?,daily_minutes=?,timezone=?,
                            revision=revision+1,updated_at=clock_timestamp()
                        WHERE id=? AND revision=?
                        """,input.goalType(),input.dailyMinutes(),zone,current.id(),current.revision()));
            }
            return goal(user,input.licenseClass(),false);
        });
    }

    public record GoalState(String licenseClass, Goal goal, int minimumDailyMinutes, int maximumDailyMinutes) {}

    @Transactional
    public GoalState goalState(UUID user,String license) {
        validateLicense(license);
        var policy=activePolicy().settings();
        return new GoalState(license,goal(user,license,false),policy.minimumDailyMinutes(),policy.maximumDailyMinutes());
    }

    @Transactional(readOnly=true)
    public Plan today(UUID user,String license) {
        validateLicense(license);
        var goal=goal(user,license,false);
        if (goal==null) return null;
        var row=today(goal,false);
        return row==null ? null : view(row);
    }

    public Plan generate(UUID user,Generate input,String authorization) {
        verify(user,input.licenseClass(),authorization);
        var existing=today(user,input.licenseClass());
        if (existing!=null && !input.replan()) return existing;
        if (existing==null && input.expectedRevision()!=0 || existing!=null && input.expectedRevision()!=existing.revision()) {
            throw conflict("STUDY_PLAN_REVISION_CHANGED");
        }
        var savedGoal=goal(user,input.licenseClass(),false);
        if (savedGoal==null) throw conflict("STUDY_GOAL_REQUIRED");
        boolean simulation=access.simulationReady(user,input.licenseClass(),authorization);
        int alreadyUsed=existing==null ? 0 : existing.items().stream()
                .filter(item -> List.of("IN_PROGRESS","COMPLETED_SYNC_PENDING","COMPLETED","ABANDONED").contains(item.status()))
                .mapToInt(Item::estimatedMinutes).sum();
        int available=(existing==null ? savedGoal.dailyMinutes() : existing.dailyMinutes())-alreadyUsed;
        if (theoryRecommendations!=null) theoryRecommendations.offerForPlan(user,input.licenseClass(),available,authorization);
        if (simulation && simulationRecommendations!=null) {
            simulationRecommendations.offerForPlan(user,input.licenseClass(),available,authorization);
        }
        return tx.execute(status -> {
            lockLearner(user);
            var goal=goal(user,input.licenseClass(),true);
            if (goal==null) throw conflict("STUDY_GOAL_REQUIRED");
            var plan=today(goal,true);
            if (plan!=null && !input.replan()) return view(plan);
            if (plan==null && input.expectedRevision()!=0 || plan!=null && plan.revision()!=input.expectedRevision()) {
                throw conflict("STUDY_PLAN_REVISION_CHANGED");
            }
            var policy=activePolicy();
            if (plan!=null && !plan.policyId().equals(policy.id())) throw conflict("STUDY_PLAN_POLICY_CHANGED");
            if (plan==null) {
                if (goal.dailyMinutes()<policy.settings().minimumDailyMinutes()
                        || goal.dailyMinutes()>policy.settings().maximumDailyMinutes()) {
                    throw conflict("STUDY_GOAL_POLICY_CHANGED");
                }
                var id=UUID.randomUUID();
                one(jdbc.update("""
                        INSERT INTO learning_intelligence.study_plan
                            (id,goal_id,policy_id,plan_date,timezone,daily_minutes,revision)
                        VALUES (?,?,?,(clock_timestamp() AT TIME ZONE ?)::date,?,?,1)
                        """,id,goal.id(),policy.id(),goal.timezone(),goal.timezone(),goal.dailyMinutes()));
                plan=findPlan(user,id,true);
            } else {
                for (var item : items(plan.id())) {
                    if (!List.of("READY","PLANNED").contains(item.status())) continue;
                    skipUnstarted(plan.id(),item.id(),"REPLANNED",false);
                }
                increment(plan);
            }
            generateItems(user,goal,plan,policy.settings(),simulation);
            return view(findPlan(user,plan.id(),false));
        });
    }

    public Plan skip(UUID user,UUID planId,UUID itemId,long expectedRevision) {
        return tx.execute(status -> {
            lockLearner(user);
            var plan=findPlan(user,planId,true);
            if (plan==null) throw conflict("STUDY_PLAN_NOT_FOUND");
            var item=items(plan.id()).stream().filter(i -> i.id().equals(itemId)).findFirst()
                    .orElseThrow(() -> conflict("STUDY_PLAN_NOT_FOUND"));
            if ("SKIPPED".equals(item.status())) return view(plan);
            if (plan.revision()!=expectedRevision) throw conflict("STUDY_PLAN_REVISION_CHANGED");
            skipUnstarted(planId,itemId,"LEARNER_SKIPPED",true);
            increment(plan);
            return view(findPlan(user,plan.id(),false));
        });
    }

    private void generateItems(UUID user,Goal goal,PlanRow plan,StudyPlannerPolicy policy,boolean simulation) {
        var saved=items(plan.id());
        var existing=saved.stream().filter(i -> !"SKIPPED".equals(i.status())).toList();
        int minutes=existing.stream().mapToInt(Item::estimatedMinutes).sum();
        int count=existing.size();
        int pos=saved.stream().mapToInt(Item::position).max().orElse(0);
        var used=new HashSet<UUID>(jdbc.query("""
                SELECT DISTINCT ri.mapping_id FROM learning_intelligence.study_plan_item i
                JOIN learning_intelligence.recommendation r ON r.plan_item_id=i.id AND r.status='CONSUMED'
                JOIN learning_intelligence.recommendation_item ri ON ri.recommendation_id=r.id
                WHERE i.plan_id=? AND i.status<>'SKIPPED'
                """,(r,n) -> r.getObject(1,UUID.class),plan.id()));
        int added=0;
        for (var proposal : candidates(user,goal.licenseClass(),simulation)) {
            long estimate=(proposal.duration()-1)/60_000+1;
            if (count>=policy.maximumItems() || estimate>plan.minutes()-minutes || proposal.mappings().stream().anyMatch(used::contains)) {
                continue;
            }
            UUID id=UUID.randomUUID();
            one(jdbc.update("""
                    INSERT INTO learning_intelligence.study_plan_item
                        (id,plan_id,position,domain,goal,target_skill_codes,release_id,estimated_minutes,requested_count,status)
                    VALUES (?,?,?,?,?,?::jsonb,?,?,?,'READY')
                    """,id,plan.id(),++pos,proposal.domain(),proposal.goal(),encode(proposal.skills()),proposal.release(),(int)estimate,
                    proposal.requested()));
            one(jdbc.update("""
                    UPDATE learning_intelligence.recommendation SET plan_item_id=?
                    WHERE id=? AND status='READY' AND plan_item_id IS NULL AND expires_at>clock_timestamp()
                    """,id,proposal.id()));
            used.addAll(proposal.mappings());
            count++;
            minutes+=(int)estimate;
            added++;
        }
        var reasons=new ArrayList<String>();
        if (!simulation) reasons.add("SIMULATION_SOURCE_UNAVAILABLE");
        if (added==0 && existing.isEmpty()) reasons.add("NO_ELIGIBLE_READY_PROPOSALS");
        if (minutes<plan.minutes()) reasons.add("BUDGET_UNALLOCATED");
        one(jdbc.update("""
                UPDATE learning_intelligence.study_plan SET reason_codes=?::jsonb,updated_at=clock_timestamp() WHERE id=?
                """,encode(reasons),plan.id()));
    }

    private List<Candidate> candidates(UUID user,String license,boolean simulation) {
        return jdbc.query("""
                SELECT r.id,k.domain,r.goal,k.id,r.estimated_duration_ms,r.requested_count,
                    targets.codes::text AS skills,targets.mappings::text AS mappings
                FROM learning_intelligence.recommendation r
                JOIN learning_intelligence.profile_snapshot ps ON ps.id=r.profile_snapshot_id
                JOIN learning_intelligence.learner_profile p ON p.id=ps.profile_id
                JOIN learning_intelligence.knowledge_release k ON k.id=p.release_id
                JOIN learning_intelligence.learning_policy rec ON rec.id=r.policy_id AND rec.status='ACTIVE'
                JOIN learning_intelligence.learning_policy assessment ON assessment.id=p.assessment_policy_id AND assessment.status='ACTIVE'
                CROSS JOIN LATERAL (
                    SELECT jsonb_agg(DISTINCT leaf.skill_code ORDER BY leaf.skill_code) AS codes,
                        jsonb_agg(DISTINCT ri.mapping_id ORDER BY ri.mapping_id) AS mappings,
                        sum(ri.estimated_duration_ms) AS duration, count(*) AS item_count,
                        bool_and(EXISTS (SELECT 1 FROM learning_intelligence.review_schedule sched
                            JOIN learning_intelligence.learning_policy rp ON rp.id=sched.policy_id AND rp.status='ACTIVE'
                            WHERE sched.profile_id=p.id AND sched.skill_id=leaf.id AND sched.status='ACTIVE'
                              AND sched.next_review_at<=clock_timestamp())) AS all_due
                    FROM learning_intelligence.recommendation_item ri
                    JOIN learning_intelligence.content_mapping m ON m.id=ri.mapping_id AND m.release_id=p.release_id
                    JOIN learning_intelligence.skill leaf ON leaf.id=m.primary_skill_id AND leaf.is_active
                    WHERE ri.recommendation_id=r.id
                      AND (r.selection_input#>>'{request,targetSkillId}' IS NULL
                           OR r.selection_input#>>'{request,targetSkillId}'=leaf.id::text)
                ) targets
                WHERE p.user_id=? AND p.scope_type='LICENSE' AND p.license_class=? AND r.license_class=p.license_class
                  AND r.plan_item_id IS NULL AND r.status='READY' AND r.expires_at>clock_timestamp()
                  AND p.projection_status='READY' AND p.revision=ps.revision AND p.source_watermark=ps.source_watermark
                  AND k.status='PUBLISHED' AND (k.domain='THEORY' OR ?)
                  AND targets.item_count=r.item_count AND targets.duration=r.estimated_duration_ms
                  AND (r.goal NOT IN ('REVIEW','REVIEW_DUE') OR targets.all_due)
                ORDER BY CASE r.goal WHEN 'REVIEW_DUE' THEN 0 WHEN 'REVIEW' THEN 0
                    WHEN 'REINFORCEMENT' THEN 1 ELSE 2 END,r.created_at DESC,r.id
                LIMIT 32 FOR UPDATE OF r SKIP LOCKED
                """,(r,n) -> new Candidate(r.getObject(1,UUID.class),r.getString(2),r.getString(3),r.getObject(4,UUID.class),
                r.getLong(5),r.getInt(6),strings(r.getString(7)),strings(r.getString(8)).stream().map(UUID::fromString).toList()),
                user,license,simulation);
    }

    private void skipUnstarted(UUID plan,UUID item,String reason,boolean strict) {
        var statuses=jdbc.query("""
                SELECT r.id,r.status,EXISTS (SELECT 1 FROM learning_intelligence.learning_execution x
                                               WHERE x.recommendation_id=r.id) AS started
                FROM learning_intelligence.recommendation r WHERE r.plan_item_id=?
                ORDER BY r.id FOR UPDATE OF r
                """,(r,n) -> new ProposalState(r.getObject(1,UUID.class),r.getString(2),r.getBoolean(3)),item);
        if (statuses.stream().anyMatch(s -> s.started() || "CONSUMED".equals(s.status()))) {
            if (strict) throw conflict("STUDY_PLAN_ITEM_ALREADY_STARTED");
            return;
        }
        for (var r : statuses) {
            if ("READY".equals(r.status())) one(jdbc.update("""
                    UPDATE learning_intelligence.recommendation SET status='CANCELLED' WHERE id=? AND status='READY'
                    """,r.id()));
        }
        one(jdbc.update("""
                UPDATE learning_intelligence.study_plan_item
                SET status='SKIPPED',reason_codes=?::jsonb,updated_at=clock_timestamp()
                WHERE plan_id=? AND id=? AND status='READY'
                """,encode(List.of(reason)),plan,item));
    }

    private Plan view(PlanRow row) {
        var items=items(row.id());
        boolean allCompleted=!items.isEmpty() && items.stream().allMatch(i -> "COMPLETED".equals(i.status()));
        boolean allTerminal=!items.isEmpty() && items.stream().allMatch(i -> List.of("COMPLETED","SKIPPED","ABANDONED").contains(i.status()));
        boolean anyProgress=items.stream().anyMatch(i -> List.of("COMPLETED","COMPLETED_SYNC_PENDING","IN_PROGRESS","ABANDONED").contains(i.status()));
        String status=allCompleted ? "COMPLETED" : allTerminal ? anyProgress ? "PARTIAL" : "ABANDONED"
                : anyProgress ? "IN_PROGRESS" : "PLANNED";
        return new Plan(row.id(),row.goalId(),row.date(),row.zone(),row.minutes(),row.revision(),status,items,row.reasons());
    }

    private List<Item> items(UUID id) {
        return jdbc.query("""
                SELECT i.id,i.position,i.domain,i.goal,i.target_skill_codes::text,i.release_id,i.estimated_minutes,
                       i.requested_count,
                       CASE WHEN i.status='SKIPPED' THEN 'SKIPPED'
                            WHEN x.status='START_PENDING' THEN 'IN_PROGRESS'
                            WHEN x.status='RECONCILIATION_REQUIRED' THEN 'COMPLETED_SYNC_PENDING'
                            WHEN x.id IS NOT NULL THEN x.status
                            WHEN link.status='READY' AND link.expires_at>clock_timestamp() THEN 'READY' ELSE 'PLANNED'
                       END AS effective_status,
                       CASE WHEN link.status='READY' AND link.expires_at<=clock_timestamp() THEN NULL ELSE link.id END,
                       x.id AS execution_id,i.reason_codes::text
                FROM learning_intelligence.study_plan_item i
                LEFT JOIN LATERAL (
                    SELECT r.id,r.status,r.expires_at FROM learning_intelligence.recommendation r
                    WHERE r.plan_item_id=i.id AND r.status IN ('CONSUMED','READY')
                    ORDER BY CASE WHEN r.status='CONSUMED' THEN 0 ELSE 1 END,r.id LIMIT 1
                ) link ON true
                LEFT JOIN learning_intelligence.learning_execution x ON x.recommendation_id=link.id
                WHERE i.plan_id=? ORDER BY i.position
                """,(r,n) -> new Item(r.getObject(1,UUID.class),r.getInt(2),r.getString(3),r.getString(4),strings(r.getString(5)),
                r.getObject(6,UUID.class),r.getInt(7),r.getInt(8),r.getString(9),r.getObject(10,UUID.class),
                r.getObject(11,UUID.class),strings(r.getString(12))),id);
    }

    private Goal goal(UUID user,String license,boolean lock) {
        return jdbc.query("""
                SELECT id,license_class,goal_type,daily_minutes,timezone,revision
                FROM learning_intelligence.study_goal WHERE user_id=? AND license_class=? AND status='ACTIVE'
                """+(lock ? " FOR UPDATE" : ""),(r,n) -> new Goal(r.getObject(1,UUID.class),r.getString(2),r.getString(3),r.getInt(4),
                r.getString(5),r.getLong(6)),user,license).stream().findFirst().orElse(null);
    }

    private static final String PLAN_COLUMNS="""
            SELECT plan.id,plan.goal_id,plan.policy_id,plan.plan_date,plan.timezone,plan.daily_minutes,
                plan.revision,plan.reason_codes::text
            FROM learning_intelligence.study_plan plan
            """;

    private PlanRow today(Goal goal,boolean lock) {
        return jdbc.query(PLAN_COLUMNS+"""
                WHERE goal_id=? AND (plan_date=(clock_timestamp() AT TIME ZONE plan.timezone)::date
                    OR plan_date=(clock_timestamp() AT TIME ZONE ?)::date)
                ORDER BY created_at DESC LIMIT 1
                """+(lock ? " FOR UPDATE OF plan" : ""),StudyPlannerService::readPlan,goal.id(),goal.timezone())
                .stream().findFirst().orElse(null);
    }

    private PlanRow findPlan(UUID user,UUID id,boolean lock) {
        return jdbc.query(PLAN_COLUMNS+"""
                JOIN learning_intelligence.study_goal g ON g.id=plan.goal_id WHERE plan.id=? AND g.user_id=?
                """+(lock ? " FOR UPDATE OF plan" : ""),StudyPlannerService::readPlan,id,user)
                .stream().findFirst().orElse(null);
    }

    private static PlanRow readPlan(java.sql.ResultSet r,int n) throws java.sql.SQLException {
        return new PlanRow(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getObject(3,UUID.class),
                r.getObject(4,LocalDate.class),r.getString(5),r.getInt(6),r.getLong(7),strings(r.getString(8)));
    }

    private ActivePolicy activePolicy() {
        var policy=jdbc.query("""
                SELECT id,parameters::text,checksum FROM learning_intelligence.learning_policy
                WHERE domain='COMMON' AND policy_type='PLANNER' AND status='ACTIVE' FOR SHARE
                """,(r,n) -> new ActivePolicy(r.getObject(1,UUID.class),StudyPlannerPolicy.read(r.getString(2),r.getString(3))));
        if (policy.size()!=1) throw conflict("ACTIVE_PLANNER_POLICY_REQUIRED");
        return policy.get(0);
    }

    private void increment(PlanRow plan) {
        one(jdbc.update("""
                UPDATE learning_intelligence.study_plan SET revision=revision+1,updated_at=clock_timestamp()
                WHERE id=? AND revision=?
                """,plan.id(),plan.revision()));
    }

    private void lockLearner(UUID user) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?,0))",r -> {},user.toString());
    }

    private void verify(UUID user,String license,String authorization) {
        validateLicense(license);
        if (!access.canPlan(user,license,authorization)) throw conflict("STUDY_GOAL_SCOPE_UNVERIFIED");
    }

    private static void validateLicense(String license) {
        if (license==null || !LICENSES.contains(license)) throw new IllegalArgumentException("INVALID_STUDY_LICENSE");
    }

    private static void one(int affected) {
        if (affected!=1) throw conflict("STUDY_PLAN_REVISION_CHANGED");
    }

    private static IllegalStateException conflict(String code) {
        return new IllegalStateException(code);
    }

    private static String encode(List<String> values) {
        try { return JSON.writeValueAsString(values); }
        catch (JsonProcessingException ex) { throw new IllegalStateException(ex); }
    }

    private static List<String> strings(String value) {
        try { return JSON.readValue(value,new TypeReference<List<String>>() {}); }
        catch (JsonProcessingException ex) { throw new IllegalStateException(ex); }
    }

    private record PlanRow(UUID id,UUID goalId,UUID policyId,LocalDate date,String zone,int minutes,long revision,List<String> reasons) {}
    private record Candidate(UUID id,String domain,String goal,UUID release,long duration,int requested,List<String> skills,List<UUID> mappings) {}
    private record ActivePolicy(UUID id,StudyPlannerPolicy settings) {}
    private record ProposalState(UUID id,String status,boolean started) {}
}
