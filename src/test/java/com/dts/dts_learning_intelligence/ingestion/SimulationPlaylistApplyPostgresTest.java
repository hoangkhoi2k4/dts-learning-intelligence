package com.dts.dts_learning_intelligence.ingestion;

import com.dts.dts_learning_intelligence.assessment.policy.AssessmentPolicy;
import com.dts.dts_learning_intelligence.assessment.LearnerProfileRebuildService;
import com.dts.dts_learning_intelligence.execution.IdentityStudyPlannerAccess;
import com.dts.dts_learning_intelligence.execution.SimulationPlaylistService;
import com.dts.dts_learning_intelligence.execution.SimulationPracticeSource;
import com.dts.dts_learning_intelligence.execution.SimulationPlaylistReconciliation;
import com.dts.dts_learning_intelligence.security.JwtAccessVerifier;
import com.dts.dts_learning_intelligence.planner.StudyPlannerAccess;
import com.dts.dts_learning_intelligence.planner.StudyPlannerService;
import com.dts.dts_learning_intelligence.review.ReviewPolicy;
import com.dts.dts_learning_intelligence.recommendation.RecommendationPolicy;
import com.dts.dts_learning_intelligence.recommendation.TheoryRecommendationEngine.Goal;
import com.dts.dts_learning_intelligence.recommendation.TheoryRecommendationService;
import com.dts.dts_learning_intelligence.recommendation.SimulationRecommendationService;
import com.dts.dts_learning_intelligence.assessment.LearnerProfileSnapshots;
import com.dts.dts_learning_intelligence.review.SimulationReviewProjection;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;
import java.net.URI;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named="DTS_PLAYLIST_DB",matches="dts_ai_sim_playlist_test_[0-9a-f]{12}")
class SimulationPlaylistApplyPostgresTest {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private static final String BANK = "dts-simulation-120-card01-v1";
    private static final String HASH = "a".repeat(64);
    private static final UUID RELEASE = UUID.fromString("058743b8-3adf-51b5-8118-a1b6af9cf62c");
    private UUID learner = UUID.randomUUID();
    private UUID profile = UUID.randomUUID();
    private final UUID skill = UUID.randomUUID();
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private SimulationPlaylistResultApply service;
    private JsonNode source;
    private UUID recommendationPolicy;

    @Test
    void commitsEachVideoAndRequiresReviewBeforeCompletingReviewPlaylist() throws Exception {
        source = JSON.readTree(Path.of(System.getenv("DTS_PLAYLIST_FIXTURE")).toFile());
        var ds = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:5439/"+System.getenv("DTS_PLAYLIST_DB")
                +"?connectTimeout=5","dts_ai",System.getenv("DTS_PLAYLIST_SECRET"));
        Flyway.configure().dataSource(ds).defaultSchema("public").schemas("public").cleanDisabled(true).load().migrate();
        jdbc = new JdbcTemplate(ds);
        var manager = new DataSourceTransactionManager(ds);
        tx = new TransactionTemplate(manager);
        var profiles = new LearnerProfileRebuildService(jdbc,new LearningEvidenceHistory(jdbc),manager);
        service = new SimulationPlaylistResultApply(jdbc,profiles,manager);
        seedReleaseAndProfile();
        var first = result(0);
        var second = result(1);
        var playlist = playlist("REINFORCEMENT",first,second);
        assertEquals(SimulationPlaylistResultApply.Status.NOT_READY,
                service.apply(learner,playlist,second.item(),second.receipt()).status());
        assertEquals(SimulationPlaylistResultApply.Status.NOT_READY,
                service.apply(UUID.randomUUID(),playlist,first.item(),first.receipt()).status());
        var falseReceipt = new PracticeLearningResultRecovery.SourceReceipt(
                first.receipt().sessionId(),first.receipt().eventId(),"f".repeat(64));
        assertEquals(SimulationPlaylistResultApply.Status.NOT_READY,
                service.apply(learner,playlist,first.item(),falseReceipt).status());
        assertEquals(0,currentEvidence());
        var unavailableProfile = new LearnerProfileRebuildService(jdbc,new LearningEvidenceHistory(jdbc),manager) {
            @Override public Result projectAppliedResult(LearningEvidenceHistory.Scope scope, Instant time) {
                return new Result(Status.NO_ACTIVE_CONFIGURATION,null,null);
            }
        };
        var cannotProject = new SimulationPlaylistResultApply(jdbc,unavailableProfile,manager);
        assertEquals(SimulationPlaylistResultApply.Status.PROJECTION_UNAVAILABLE,
                cannotProject.apply(learner,playlist,first.item(),first.receipt()).status());
        assertEquals(0,currentEvidence());
        assertEquals("IN_PROGRESS",status(playlist));

        var partial = service.apply(learner,playlist,first.item(),first.receipt());
        assertEquals(SimulationPlaylistResultApply.Status.APPLIED,partial.status());
        assertFalse(partial.playlistCompleted());
        assertEquals("IN_PROGRESS",status(playlist));
        assertEquals(1,currentEvidence());
        assertEquals(1,attemptsInProfile());
        assertEquals(SimulationPlaylistResultApply.Status.ALREADY_APPLIED,
                service.apply(learner,playlist,first.item(),first.receipt()).status());
        assertEquals(1,attemptsInProfile());
        assertTrue(service.apply(learner,playlist,second.item(),second.receipt()).playlistCompleted());
        assertEquals("COMPLETED",status(playlist));
        assertEquals(2,attemptsInProfile());

        var third = result(2);
        var fourth = result(3);
        var review = playlist("REVIEW_DUE",third,fourth);
        assertFalse(service.apply(learner,review,third.item(),third.receipt()).playlistCompleted());
        assertFalse(service.apply(learner,review,fourth.item(),fourth.receipt()).playlistCompleted());
        assertEquals("COMPLETED_SYNC_PENDING",status(review));
        assertEquals(4,currentEvidence());
        assertEquals(4,attemptsInProfile());
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM learning_intelligence.review_application",Integer.class).intValue());
        assertEquals(4,jdbc.queryForObject("""
                SELECT (reaction_counts->>'NO_RESPONSE')::integer FROM learning_intelligence.learner_skill_profile
                WHERE profile_id=? AND skill_id=? AND correct_count IS NULL
                  AND (score_histogram->>'0')::integer=4
                """,Integer.class,profile,skill).intValue());
        System.out.println("PASS Simulation playlist apply: order, owner, source proof, per-video profile, replay and Review gate");
        exercisePlaylistStart(manager);
        exerciseStudyPlanner(manager);
        exerciseAutomaticSimulationPlan(manager);
        exerciseSimulationReview(manager);
        if (System.getenv("DTS_PLAYLIST_LIVE_ACCESS")!=null) exerciseLivePlaylist(manager);
    }

    private void exercisePlaylistStart(DataSourceTransactionManager manager) {
        UUID recommendation = tx.execute(status -> {
            UUID snapshot=UUID.randomUUID(), proposal=UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO learning_intelligence.profile_snapshot(id,profile_id,revision,source_watermark,as_of_at,metrics,checksum)
                    SELECT ?,id,revision,source_watermark,now(),'{}',? FROM learning_intelligence.learner_profile WHERE id=?
                    """,snapshot,HASH,profile);
            jdbc.update("""
                    INSERT INTO learning_intelligence.recommendation
                        (id,profile_snapshot_id,policy_id,license_class,goal,requested_count,item_count,candidate_checksum,
                         selection_seed,selection_input,estimated_duration_ms,status,created_at,expires_at)
                    VALUES (?,?,?,'B','REINFORCEMENT',2,2,?,0,'{}',120000,'READY',now(),now()+interval '1 hour')
                    """,proposal,snapshot,recommendationPolicy,HASH);
            assertEquals(2,jdbc.update("""
                    INSERT INTO learning_intelligence.recommendation_item
                        (id,recommendation_id,mapping_id,position,goal,priority_score,estimated_duration_ms,reason_codes,reason_text)
                    SELECT gen_random_uuid(),?,m.id,m.source_number,'REINFORCEMENT',1,60000,'[]','fixture'
                    FROM learning_intelligence.content_mapping m WHERE m.release_id=? AND m.source_number IN (1,2)
                    """,proposal,RELEASE));
            return proposal;
        });
        var sourceClient=mock(SimulationPracticeSource.class);
        var playlists=new SimulationPlaylistService(jdbc,manager,sourceClient);
        String authorization="Bearer fixture-only";
        String scoring=source.path("scoringVersion").asText();
        String manifest=source.path("manifestSha256").asText();
        UUID firstScenario=UUID.fromString(source.path("items").get(0).path("scenarioId").asText());
        UUID secondScenario=UUID.fromString(source.path("items").get(1).path("scenarioId").asText());

        doThrow(new IllegalStateException("SIMULATION_SOURCE_UNAVAILABLE")).doNothing()
                .when(sourceClient).verify(learner,"B",authorization,BANK,scoring,manifest,Set.of(firstScenario,secondScenario));
        assertEquals("SIMULATION_SOURCE_UNAVAILABLE",assertThrows(IllegalStateException.class,
                () -> playlists.start(learner,recommendation,"playlist-key","B",null,authorization)).getMessage());
        assertEquals("READY",jdbc.queryForObject("SELECT status FROM learning_intelligence.recommendation WHERE id=?",
                String.class,recommendation));
        var view=playlists.start(learner,recommendation,"playlist-key","B",null,authorization);
        UUID execution=view.executionId();
        assertEquals(List.of(firstScenario,secondScenario),view.items().stream().map(SimulationPlaylistService.Item::scenarioId).toList());
        assertEquals(execution,playlists.start(learner,recommendation,"playlist-key","B",null,authorization).executionId());
        assertEquals("SIMULATION_START_CONFLICT",assertThrows(IllegalStateException.class,
                () -> playlists.start(learner,recommendation,"different-key","B",null,authorization)).getMessage());
        UUID other=UUID.randomUUID();
        assertNull(playlists.find(other,execution));
        UUID first=view.items().get(0).itemId(), second=view.items().get(1).itemId();
        assertEquals("SIMULATION_PLAYLIST_NOT_FOUND",assertThrows(IllegalStateException.class,
                () -> playlists.startItem(other,execution,first,"item-key",authorization)).getMessage());
        assertEquals("SIMULATION_ITEM_NOT_STARTABLE",assertThrows(IllegalStateException.class,
                () -> playlists.startItem(learner,execution,second,"item-key",authorization)).getMessage());
        UUID attempt=UUID.randomUUID();
        when(sourceClient.startOrResume(first,null,firstScenario,"B",BANK,scoring,authorization))
                .thenThrow(new IllegalStateException("SIMULATION_SOURCE_UNAVAILABLE"))
                .thenReturn(new SimulationPracticeSource.Attempt(attempt,SimulationPracticeSource.SourceStatus.CREATED));
        assertThrows(IllegalStateException.class,
                () -> playlists.startItem(learner,execution,first,"item-key",authorization));
        assertEquals("START_PENDING",playlists.find(learner,execution).items().get(0).status());
        var retry=playlists.startItem(learner,execution,first,"item-key",authorization);
        assertEquals(attempt,retry.item().attemptId());
        when(sourceClient.startOrResume(first,attempt,firstScenario,"B",BANK,scoring,authorization))
                .thenReturn(new SimulationPracticeSource.Attempt(attempt,SimulationPracticeSource.SourceStatus.INTERRUPTED));
        var resume=playlists.startItem(learner,execution,first,"another-client-key",authorization);
        assertEquals(attempt,resume.item().attemptId());
        assertEquals("INTERRUPTED",resume.sourceStatus());
        verify(sourceClient,times(2)).startOrResume(first,null,firstScenario,"B",BANK,scoring,authorization);
        verify(sourceClient).startOrResume(first,attempt,firstScenario,"B",BANK,scoring,authorization);
        assertEquals("PLANNED",playlists.find(learner,execution).items().get(1).status());
        System.out.println("PASS Simulation playlist start: capability, ordered owner scope, lost response and same attempt resume");
    }

    private void exerciseLivePlaylist(DataSourceTransactionManager manager) throws Exception {
        learner=UUID.fromString(System.getenv("DTS_PLAYLIST_LIVE_OWNER"));
        profile=UUID.randomUUID();
        String license=System.getenv("DTS_PLAYLIST_LIVE_LICENSE");
        assertTrue(Set.of("B","C1").contains(license));
        seedSimulationProfile(license);
        Instant earlier=Instant.now().minus(3,ChronoUnit.DAYS);
        var oldFirst=result(0,earlier,true,license);
        var oldSecond=result(1,earlier.plusSeconds(15),true,license);
        UUID earlierExecution=playlist("REINFORCEMENT",oldFirst,oldSecond);
        assertEquals(SimulationPlaylistResultApply.Status.APPLIED,
                service.apply(learner,earlierExecution,oldFirst.item(),oldFirst.receipt()).status());
        assertEquals(SimulationPlaylistResultApply.Status.APPLIED,
                service.apply(learner,earlierExecution,oldSecond.item(),oldSecond.receipt()).status());
        assertEquals(1,reviewLevel());
        int initialAttempts=attemptsInProfile();

        String access=System.getenv("DTS_PLAYLIST_LIVE_ACCESS");
        String authorization="Bearer "+access;
        var verifier=mock(JwtAccessVerifier.class);
        var rights=Set.of("simulations:read","simulations:learn","media:read");
        // The Local Identity and Practice services validate the real signed token.
        // Only the isolated test harness's local signature verifier is substituted here.
        when(verifier.hasPermissions(access,learner,rights)).thenReturn(true);
        when(verifier.hasPermissions(access,learner,Set.of("practice:read"))).thenReturn(true);
        var internalRights=Set.of("learning-results:reconcile","learning-executions:start");
        when(verifier.hasPermissions(argThat(token -> token!=null && !access.equals(token)),
                argThat(subject -> subject!=null && !learner.equals(subject)),eq(internalRights))).thenReturn(true);
        var serviceUser=System.getenv("DTS_PLAYLIST_SERVICE_USER");
        var identity=new MockEnvironment();
        identity.setActiveProfiles("local");
        var identityOrigin=URI.create("http://127.0.0.1:8081");
        var practiceOrigin=URI.create("http://127.0.0.1:8087");
        var practice=new SimulationPracticeSource(verifier,identityOrigin,practiceOrigin,serviceUser,
                System.getenv("DTS_PLAYLIST_SERVICE_SECRET"));
        var playlists=new SimulationPlaylistService(jdbc,manager,practice);
        var inbox=new LearningEventInbox(jdbc) {
            @Override public Receipt receive(LearningEventEnvelope event) {
                return tx.execute(status -> super.receive(event));
            }
        };
        var recovery=new PracticeLearningResultRecovery(inbox,identity,practiceOrigin);
        var reconciler=new SimulationPlaylistReconciliation(playlists,practice,recovery,new LearningResultIngestion(jdbc),
                new LearningEvidenceMappingBinder(jdbc,List.of(new SimulationSourceHashes())),service,manager);
        var history=new LearningEvidenceHistory(jdbc);
        var profiles=new LearnerProfileRebuildService(jdbc,history,manager);
        var beans=new StaticListableBeanFactory(Map.of("simulationPracticeSource",practice));
        var plannerAccess=new IdentityStudyPlannerAccess(verifier,jdbc,beans.getBeanProvider(SimulationPracticeSource.class),
                identityOrigin,serviceUser,System.getenv("DTS_PLAYLIST_SERVICE_SECRET"));
        var planner=new StudyPlannerService(jdbc,manager,plannerAccess);
        planner.setSimulationRecommendations(new SimulationRecommendationService(jdbc,practice,new SimulationSourceHashes(),
                profiles,new LearnerProfileSnapshots(jdbc),history,manager));
        assertNull(planner.today(learner,license));
        planner.setGoal(learner,new StudyPlannerService.GoalInput(
                license,"DAILY_PRACTICE",5,"Asia/Ho_Chi_Minh",0),authorization);
        assertNull(planner.today(learner,license));
        var generate=new StudyPlannerService.Generate(license,false,0);
        var plan=planner.generate(learner,generate,authorization);
        assertEquals("PLANNED",plan.status());
        assertEquals(plan,planner.generate(learner,generate,authorization));
        assertEquals(1,plan.items().size());
        var activity=plan.items().get(0);
        assertEquals("SIMULATION",activity.domain());
        assertEquals("REVIEW_DUE",activity.goal());
        assertNotNull(activity.proposalId());
        assertTrue(activity.estimatedMinutes()<=plan.dailyMinutes());
        System.out.println("PASS Local Planner: Identity scope, real Practice catalog and due Simulation proposal");

        var playback=new LocalSimulationPlaybackFixture(authorization);
        var execution=playlists.start(learner,activity.proposalId(),"live-review",license,plan.timezone(),authorization);
        int count=execution.items().size();
        assertTrue(count>=2);
        assertEquals(count,execution.items().stream().map(SimulationPlaylistService.Item::scenarioId).distinct().count());
        assertEquals(execution.executionId(),playlists.start(
                learner,activity.proposalId(),"live-review",license,plan.timezone(),authorization).executionId());
        var startedPlan=planner.today(learner,license);
        assertEquals("IN_PROGRESS",startedPlan.status());
        assertEquals(execution.executionId(),startedPlan.items().get(0).executionId());
        for (int index=0;index<count;index++) {
            var video=execution.items().get(index);
            UUID item=video.itemId();
            var started=playlists.startItem(learner,execution.executionId(),item,"live-item",authorization);
            var again=playlists.startItem(learner,execution.executionId(),item,"live-retry",authorization);
            assertEquals(started.item().attemptId(),again.item().attemptId());
            var pending=reconciler.reconcile(learner,execution.executionId(),item,authorization);
            assertEquals("PRACTICE_RESULT_NOT_FINALIZED",pending.reason());
            assertEquals("IN_PROGRESS",planner.today(learner,license).status());
            JsonNode timeline=null;
            for (var known : source.path("items")) {
                if (video.scenarioId().toString().equals(known.path("scenarioId").asText())) {
                    timeline=known.path("scoringTimeline");
                    break;
                }
            }
            assertNotNull(timeline);
            int responseAt=(timeline.path("t5StartMs").asInt()+timeline.path("t4StartMs").asInt())/2;
            playback.finishWithResponse(started.item().attemptId(),index==1,responseAt);
            var applied=reconciler.reconcile(learner,execution.executionId(),item,authorization);
            assertNull(applied.reason());
            assertEquals("APPLIED",applied.status());
            boolean last=index==count-1;
            assertEquals(last,applied.playlistCompleted());
            assertEquals(initialAttempts+index+1,attemptsInProfile());
            assertEquals(last ? 2 : 1,reviewLevel());
            assertEquals(last ? "COMPLETED" : "IN_PROGRESS",planner.today(learner,license).status());
            assertEquals(applied,reconciler.reconcile(learner,execution.executionId(),item,authorization));
            System.out.println("PASS Local review video "+(index+1)+": Practice score 5, AI applied once");
        }
        assertEquals("COMPLETED",playlists.find(learner,execution.executionId()).status());
        assertEquals(1,jdbc.queryForObject("""
                SELECT count(*) FROM learning_intelligence.review_application
                WHERE execution_id=? AND decision='PASS' AND jsonb_array_length(evidence_summary->'syncIds')=?
                """,Integer.class,execution.executionId(),count).intValue());
        assertEquals(1,jdbc.queryForObject("""
                SELECT count(*) FROM learning_intelligence.review_application WHERE execution_id=?
                """,Integer.class,execution.executionId()).intValue());
        assertEquals(2,reviewLevel());
        assertEquals(Boolean.TRUE,jdbc.queryForObject("""
                SELECT s.next_review_at=((r.completion_date+3)::timestamp AT TIME ZONE r.timezone)
                FROM learning_intelligence.review_application r
                JOIN learning_intelligence.review_schedule s ON s.id=r.schedule_id
                WHERE r.execution_id=?
                """,Boolean.class,execution.executionId()));
        System.out.println("PASS Local Planner Review: Practice video results, one receipt and completed plan");
    }

    private void exerciseStudyPlanner(DataSourceTransactionManager manager) throws Exception {
        learner=UUID.randomUUID();
        profile=UUID.randomUUID();
        seedSimulationProfile();
        UUID theoryProfile=seedTheoryPlannerProfile();
        UUID plannerPolicy=UUID.randomUUID();
        var params=Map.of("minimumDailyMinutes",5,"maximumDailyMinutes",120,"maximumItems",6);
        jdbc.update("""
                INSERT INTO learning_intelligence.learning_policy
                    (id,domain,policy_type,version,parameters,checksum,status,created_by,approved_by,approved_at)
                VALUES (?,'COMMON','PLANNER','fixture',?::jsonb,?,'APPROVED',?,?,now())
                """,plannerPolicy,JSON.writeValueAsString(params),hash(params),UUID.randomUUID(),UUID.randomUUID());
        jdbc.update("UPDATE learning_intelligence.learning_policy SET status='ACTIVE',activated_at=now() WHERE id=?",plannerPolicy);
        var access=mock(StudyPlannerAccess.class);
        when(access.canPlan(learner,"B","fixture")).thenReturn(true);
        when(access.simulationReady(learner,"B","fixture")).thenReturn(true);
        var planner=new StudyPlannerService(jdbc,manager,access);
        assertNull(planner.today(learner,"B"));
        var goal=planner.setGoal(learner,new StudyPlannerService.GoalInput("B","DAILY_PRACTICE",30,null,0),"fixture");
        assertEquals(30,goal.dailyMinutes());
        assertNull(planner.today(learner,"B"));
        UUID theory=readyProposal(theoryProfile,"EXPLORATION",1);
        readyProposal(profile,"REINFORCEMENT",2);
        int evidence=currentEvidence();
        var initial=planner.generate(learner,new StudyPlannerService.Generate("B",false,0),"fixture");
        assertEquals(30,initial.dailyMinutes());
        assertEquals(Set.of("THEORY","SIMULATION"),initial.items().stream().map(StudyPlannerService.Item::domain)
                .collect(java.util.stream.Collectors.toSet()));
        assertTrue(initial.items().stream().mapToInt(StudyPlannerService.Item::estimatedMinutes).sum()<=30);
        assertEquals(initial,planner.generate(learner,new StudyPlannerService.Generate("B",false,0),"fixture"));
        var locked=initial.items().stream().filter(i -> "THEORY".equals(i.domain())).findFirst().orElseThrow();
        jdbc.update("""
                UPDATE learning_intelligence.recommendation SET status='CONSUMED',consumed_at=now() WHERE id=?
                """,theory);
        jdbc.update("""
                INSERT INTO learning_intelligence.learning_execution
                    (id,recommendation_id,source_service,learning_timezone,idempotency_key,request_hash,status)
                VALUES (?,?,'dts-practice','Asia/Ho_Chi_Minh','fixture-start',?,'START_PENDING')
                """,UUID.randomUUID(),theory,HASH);
        readyProposal(profile,"REINFORCEMENT",2);
        var replanned=planner.generate(learner,new StudyPlannerService.Generate("B",true,initial.revision()),"fixture");
        assertTrue(replanned.items().stream().anyMatch(i -> i.id().equals(locked.id()) && "IN_PROGRESS".equals(i.status())));
        assertEquals("STUDY_PLAN_ITEM_ALREADY_STARTED",assertThrows(IllegalStateException.class,
                () -> planner.skip(learner,replanned.id(),locked.id(),replanned.revision())).getMessage());
        var unused=replanned.items().stream().filter(i -> "SIMULATION".equals(i.domain()) && "READY".equals(i.status()))
                .findFirst().orElseThrow();
        var skipped=planner.skip(learner,replanned.id(),unused.id(),replanned.revision());
        assertTrue(skipped.items().stream().anyMatch(i -> i.id().equals(unused.id()) && "SKIPPED".equals(i.status())));
        assertNull(planner.today(UUID.randomUUID(),"B"));
        assertEquals(evidence,currentEvidence());
        System.out.println("PASS Study Planner: mixed budget, read-only GET, retry, replan, started item and skip");
    }

    private void exerciseAutomaticSimulationPlan(DataSourceTransactionManager manager) throws Exception {
        UUID user=UUID.randomUUID();
        var practice=mock(SimulationPracticeSource.class);
        var scope=mock(StudyPlannerAccess.class);
        when(scope.canPlan(user,"B","fixture")).thenReturn(true);
        when(scope.simulationReady(user,"B","fixture")).thenReturn(true);
        var catalog=new java.util.HashMap<UUID,Integer>();
        for (var item : source.path("items")) {
            catalog.put(UUID.fromString(item.path("scenarioId").asText()),item.path("durationMs").asInt());
        }
        when(practice.catalog(user,"B","fixture",BANK,source.path("scoringVersion").asText(),
                source.path("manifestSha256").asText())).thenReturn(catalog);
        var history=new LearningEvidenceHistory(jdbc);
        var profiles=new LearnerProfileRebuildService(jdbc,history,manager);
        var generator=new SimulationRecommendationService(jdbc,practice,new SimulationSourceHashes(),profiles,
                new LearnerProfileSnapshots(jdbc),history,manager);
        var planner=new StudyPlannerService(jdbc,manager,scope);
        planner.setSimulationRecommendations(generator);
        planner.setGoal(user,new StudyPlannerService.GoalInput("B","DAILY_PRACTICE",15,null,0),"fixture");
        var plan=planner.generate(user,new StudyPlannerService.Generate("B",false,0),"fixture");
        assertEquals(1,plan.items().size());
        var item=plan.items().get(0);
        assertEquals("SIMULATION",item.domain());
        assertNotNull(item.proposalId());
        long expected=catalog.values().stream().mapToLong(duration -> duration+30_000L).sum();
        assertEquals(expected,jdbc.queryForObject("""
                SELECT estimated_duration_ms FROM learning_intelligence.recommendation WHERE id=?
                """,Long.class,item.proposalId()).longValue());
        assertTrue(item.estimatedMinutes()<=plan.dailyMinutes());
        assertEquals(plan,planner.generate(user,new StudyPlannerService.Generate("B",false,0),"fixture"));

        var request=new TheoryRecommendationService.Request("SIMULATION","B",Goal.EXPLORATION,5,15,skill);
        assertEquals("PREVIEW",generator.recommend(user,request,false,"fixture").status());
        insertAppliedResult(user,"THEORY","B","theory-fixture",null,1);
        var preview=generator.recommend(user,request,false,"fixture");
        assertEquals("PREVIEW",preview.status());
        assertFalse(preview.items().isEmpty());
        assertTrue(preview.items().stream().allMatch(itemPreview -> skill.equals(itemPreview.skillId())));
        var existing=generator.recommend(user,request,true,"fixture");
        assertEquals("READY",existing.status());
        var reviewPolicy=ReviewPolicy.fixtureV21();
        UUID reviewPolicyId=policy("REVIEW",JSON.writeValueAsString(reviewPolicy),hash(reviewPolicy));
        jdbc.update("""
                INSERT INTO learning_intelligence.review_schedule
                    (id,profile_id,skill_id,policy_id,level,next_review_at,timezone,status,revision,source_watermark)
                SELECT ?,p.id,?,?,1,now()-interval '1 day','UTC','ACTIVE',1,p.source_watermark
                FROM learning_intelligence.learner_profile p WHERE p.user_id=? AND p.release_id=?
                """,UUID.randomUUID(),skill,reviewPolicyId,user,RELEASE);
        generator.offerForPlan(user,"B",15,"fixture");
        generator.offerForPlan(user,"B",15,"fixture");
        assertEquals(1,jdbc.queryForObject("""
                SELECT count(*) FROM learning_intelligence.recommendation r
                JOIN learning_intelligence.profile_snapshot s ON s.id=r.profile_snapshot_id
                JOIN learning_intelligence.learner_profile p ON p.id=s.profile_id
                WHERE p.user_id=? AND r.goal='REVIEW_DUE' AND r.status='READY'
                  AND r.selection_input#>>'{request,targetSkillId}'=?
                """,Integer.class,user,skill.toString()).intValue());
        assertEquals(1,jdbc.queryForObject("""
                SELECT count(*) FROM learning_intelligence.recommendation WHERE id=? AND status='READY'
                """,Integer.class,existing.proposalId()).intValue());
        insertAppliedResult(user,"SIMULATION","B",BANK,source.path("scoringVersion").asText(),2);
        assertEquals("PROFILE_OR_POLICY_UNAVAILABLE",generator.recommend(user,request,false,"fixture").status());
        System.out.println("PASS Planner automatic Simulation proposal and Simulation skill preview scope");
    }

    private void insertAppliedResult(UUID user,String domain,String license,String bank,String scoring,long sequence) {
        jdbc.update("""
                INSERT INTO learning_intelligence.learning_result_sync
                    (id,source_service,result_key,source_type,operation,user_id,domain,license_class,bank_version,
                     scoring_version,expected_count,expected_keys,manifest_hash,learning_timezone,status,
                     finalized_at,applied_at,applied_seq)
                VALUES (?,'practice',?,?,'FINALIZE',?,?,?,?,?,1,'["fixture"]'::jsonb,?,'UTC','APPLIED',
                    now(),now(),?)
                """,UUID.randomUUID(),"fixture:"+UUID.randomUUID(),
                "SIMULATION".equals(domain) ? "SIMULATION_ATTEMPT" : "THEORY_SESSION",
                user,domain,license,bank,scoring,HASH,sequence);
    }

    private void exerciseSimulationReview(DataSourceTransactionManager manager) throws Exception {
        learner=UUID.randomUUID();
        profile=UUID.randomUUID();
        seedSimulationProfile();
        service.setReviewProjection(new SimulationReviewProjection(jdbc,new LearningEvidenceHistory(jdbc)));
        Instant earlier=Instant.now().minus(3,ChronoUnit.DAYS);
        var oldFirst=result(0,earlier,true);
        var oldSecond=result(1,earlier.plusSeconds(15),true);
        UUID practice=playlist("REINFORCEMENT",oldFirst,oldSecond);
        service.apply(learner,practice,oldFirst.item(),oldFirst.receipt());
        service.apply(learner,practice,oldSecond.item(),oldSecond.receipt());
        assertEquals(1,reviewLevel());
        UUID ready=readyProposal(profile,"REVIEW_DUE",2);
        var proposal=new SimulationPlaylistService(jdbc,manager,mock(SimulationPracticeSource.class))
                .start(learner,ready,"review-fixture","B",null,"fixture");
        var first=result(0,Instant.now().minusSeconds(120),true);
        var second=result(1,Instant.now().minusSeconds(60),true);
        for (int n=0;n<2;n++) {
            var fake=List.of(first,second).get(n);
            jdbc.update("""
                    UPDATE learning_intelligence.execution_item SET source_attempt_id=?,status='COMPLETED_SYNC_PENDING' WHERE id=?
                    """,fake.receipt().sessionId(),proposal.items().get(n).itemId());
        }
        UUID firstItem=proposal.items().get(0).itemId(), secondItem=proposal.items().get(1).itemId();
        assertFalse(service.apply(learner,proposal.executionId(),firstItem,first.receipt()).playlistCompleted());
        assertEquals(1,reviewLevel());
        assertTrue(service.apply(learner,proposal.executionId(),secondItem,second.receipt()).playlistCompleted());
        assertEquals(2,reviewLevel());
        assertEquals(1,jdbc.queryForObject("""
                SELECT count(*) FROM learning_intelligence.review_application
                WHERE execution_id=? AND decision='PASS' AND jsonb_array_length(evidence_summary->'syncIds')=2
                """,Integer.class,proposal.executionId()).intValue());
        assertEquals(SimulationPlaylistResultApply.Status.ALREADY_APPLIED,
                service.apply(learner,proposal.executionId(),secondItem,second.receipt()).status());
        assertEquals(2,reviewLevel());
        System.out.println("PASS Simulation Review: source-day spacing, locked schedule, single receipt and atomic completion");
    }

    private int reviewLevel() {
        return jdbc.queryForObject("""
                SELECT level FROM learning_intelligence.review_schedule WHERE profile_id=? AND skill_id=? AND status='ACTIVE'
                """,Integer.class,profile,skill);
    }

    private void seedSimulationProfile() {
        seedSimulationProfile("B");
    }

    private void seedSimulationProfile(String license) {
        UUID assessment=jdbc.queryForObject("""
                SELECT id FROM learning_intelligence.learning_policy WHERE status='ACTIVE' AND domain='SIMULATION'
                    AND policy_type='ASSESSMENT'
                """,UUID.class);
        jdbc.update("""
                INSERT INTO learning_intelligence.learner_profile
                   (id,user_id,release_id,assessment_policy_id,scope_type,license_class,revision,
                    source_watermark,projection_status,as_of_at,evaluated_at)
                VALUES (?,?,?,?,'LICENSE',?,1,0,'READY',now()-interval '1 minute',now())
                """,profile,learner,RELEASE,assessment,license);
    }

    private UUID seedTheoryPlannerProfile() throws Exception {
        UUID release=UUID.randomUUID(), theorySkill=UUID.randomUUID(), theoryProfile=UUID.randomUUID();
        jdbc.update("""
                INSERT INTO learning_intelligence.knowledge_release
                    (id,domain,bank_version,taxonomy_version,mapping_version,taxonomy_hash,mapping_hash,source_hash,status,
                     revision,created_by,updated_at)
                VALUES (?,'THEORY','planner-theory-fixture','fixture','fixture',?,?,?,'DRAFT',1,?,now())
                """,release,HASH,HASH,HASH,UUID.randomUUID());
        jdbc.update("""
                INSERT INTO learning_intelligence.skill
                    (id,release_id,skill_code,skill_name,sort_order,is_active,description,inclusion_criteria,exclusion_criteria)
                VALUES (?,?,'LAW','Law',0,true,'fixture','fixture','fixture')
                """,theorySkill,release);
        jdbc.update("""
                INSERT INTO learning_intelligence.content_mapping
                    (id,release_id,primary_skill_id,source_content_id,source_number,practice_question_id,content_version,
                     source_content_hash,applicable_licenses,critical_licenses,reviewed_by,reviewed_at)
                VALUES (?,?,?,?,1,1,'1',?,'["B"]','[]',?,now())
                """,UUID.randomUUID(),release,theorySkill,UUID.randomUUID(),HASH,UUID.randomUUID());
        jdbc.update("UPDATE learning_intelligence.knowledge_release SET validated_revision=revision WHERE id=?",release);
        jdbc.update("""
                UPDATE learning_intelligence.knowledge_release SET status='APPROVED',approved_by=?,approved_at=now() WHERE id=?
                """,UUID.randomUUID(),release);
        jdbc.update("""
                UPDATE learning_intelligence.knowledge_release SET status='PUBLISHED',published_by=?,published_at=now() WHERE id=?
                """,UUID.randomUUID(),release);
        UUID assessment=UUID.randomUUID(), recommendation=UUID.randomUUID();
        for (var entry : Map.of("ASSESSMENT",assessment,"RECOMMENDATION",recommendation).entrySet()) {
            jdbc.update("""
                    INSERT INTO learning_intelligence.learning_policy
                        (id,domain,policy_type,version,parameters,checksum,status,created_by,approved_by,approved_at)
                    VALUES (?,'THEORY',?,'planner-fixture','{}',?,'APPROVED',?,?,now())
                    """,entry.getValue(),entry.getKey(),hash(Map.of()),UUID.randomUUID(),UUID.randomUUID());
            jdbc.update("UPDATE learning_intelligence.learning_policy SET status='ACTIVE',activated_at=now() WHERE id=?",entry.getValue());
        }
        jdbc.update("""
                INSERT INTO learning_intelligence.learner_profile
                   (id,user_id,release_id,assessment_policy_id,scope_type,license_class,revision,
                    source_watermark,projection_status,as_of_at,evaluated_at)
                VALUES (?,?,?,?,'LICENSE','B',1,0,'READY',now()-interval '1 minute',now())
                """,theoryProfile,learner,release,assessment);
        return theoryProfile;
    }

    private UUID readyProposal(UUID scopeProfile,String goal,int count) {
        return tx.execute(status -> {
            UUID proposal=UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO learning_intelligence.profile_snapshot(id,profile_id,revision,source_watermark,as_of_at,metrics,checksum)
                    SELECT gen_random_uuid(),id,revision,source_watermark,now(),'{}',? FROM learning_intelligence.learner_profile WHERE id=?
                    ON CONFLICT (profile_id,revision) DO NOTHING
                    """,HASH,scopeProfile);
            assertEquals(1,jdbc.update("""
                    INSERT INTO learning_intelligence.recommendation
                        (id,profile_snapshot_id,policy_id,license_class,goal,requested_count,item_count,candidate_checksum,
                         selection_seed,selection_input,estimated_duration_ms,status,created_at,expires_at)
                    SELECT ?,s.id,policy.id,p.license_class,?,?,?, ?,0,'{}',?,'READY',now(),now()+interval '1 hour'
                    FROM learning_intelligence.learner_profile p
                    JOIN learning_intelligence.knowledge_release kr ON kr.id=p.release_id
                    JOIN learning_intelligence.profile_snapshot s ON s.profile_id=p.id AND s.revision=p.revision
                    JOIN learning_intelligence.learning_policy policy
                         ON policy.domain=kr.domain AND policy.policy_type='RECOMMENDATION' AND policy.status='ACTIVE'
                    WHERE p.id=?
                    """,proposal,goal,count,count,HASH,count*60_000,scopeProfile));
            assertEquals(count,jdbc.update("""
                    INSERT INTO learning_intelligence.recommendation_item
                        (id,recommendation_id,mapping_id,position,goal,priority_score,estimated_duration_ms,reason_codes,reason_text)
                    SELECT gen_random_uuid(),?,m.id,m.source_number,?,1,60000,'[]','fixture'
                    FROM learning_intelligence.content_mapping m JOIN learning_intelligence.learner_profile p ON p.release_id=m.release_id
                    WHERE p.id=? AND m.source_number<=?
                    """,proposal,goal,scopeProfile,count));
            return proposal;
        });
    }

    private void seedReleaseAndProfile() throws Exception {
        jdbc.update("""
                INSERT INTO learning_intelligence.knowledge_release
                   (id,domain,bank_version,scoring_version,taxonomy_version,mapping_version,taxonomy_hash,mapping_hash,
                    source_hash,status,revision,created_by,updated_at)
                VALUES (?,'SIMULATION',?,?,'fixture-taxonomy','fixture-mapping',?,?,
                  'e36be5588bbad1ee2d1e49e5999c8222cbf09d67384d34fb661269cf61b77733','DRAFT',1,?,now())
                """,RELEASE,BANK,source.path("scoringVersion").asText(),HASH,HASH,UUID.randomUUID());
        jdbc.update("""
                INSERT INTO learning_intelligence.skill
                    (id,release_id,skill_code,skill_name,sort_order,is_active,description,inclusion_criteria,exclusion_criteria)
                VALUES (?,?,'SIM','Simulation',0,true,'fixture','fixture','fixture')
                """,skill,RELEASE);
        for (var scenario : source.path("items")) {
            jdbc.update("""
                    INSERT INTO learning_intelligence.content_mapping
                        (id,release_id,primary_skill_id,source_content_id,source_number,simulation_chapter_id,
                         source_content_hash,reviewed_by,reviewed_at)
                    VALUES (?,?,?,?,?,?,?,?,now())
                    """,UUID.randomUUID(),RELEASE,skill,UUID.fromString(scenario.path("scenarioId").asText()),
                    scenario.path("scenarioNumber").asInt(),scenario.path("chapterId").asInt(),
                    scenario.path("expectedCatalogHash").asText(),UUID.randomUUID());
        }
        jdbc.update("UPDATE learning_intelligence.knowledge_release SET validated_revision=revision WHERE id=?",RELEASE);
        jdbc.update("""
                UPDATE learning_intelligence.knowledge_release SET status='APPROVED',approved_by=?,approved_at=now() WHERE id=?
                """,UUID.randomUUID(),RELEASE);
        jdbc.update("""
                UPDATE learning_intelligence.knowledge_release SET status='PUBLISHED',published_by=?,published_at=now() WHERE id=?
                """,UUID.randomUUID(),RELEASE);
        var policy = AssessmentPolicy.fixtureV21();
        UUID assessment = policy("ASSESSMENT",JSON.writeValueAsString(policy),hash(policy));
        var recommendations=RecommendationPolicy.fixtureV21();
        recommendationPolicy = policy("RECOMMENDATION",JSON.writeValueAsString(recommendations),hash(recommendations));
        jdbc.update("""
                INSERT INTO learning_intelligence.learner_profile
                   (id,user_id,release_id,assessment_policy_id,scope_type,license_class,revision,source_watermark,projection_status,as_of_at,evaluated_at)
                VALUES (?,?,?,?,'LICENSE','B',1,0,'READY',now()-interval '1 minute',now())
                """,profile,learner,RELEASE,assessment);
    }

    private UUID policy(String type,String parameters,String checksum) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO learning_intelligence.learning_policy
                    (id,domain,policy_type,version,parameters,checksum,status,created_by,approved_by,approved_at)
                VALUES (?,'SIMULATION',?,'fixture',?::jsonb,?,'APPROVED',?,?,now())
                """,id,type,parameters,checksum,UUID.randomUUID(),UUID.randomUUID());
        jdbc.update("UPDATE learning_intelligence.learning_policy SET status='ACTIVE',activated_at=now() WHERE id=?",id);
        return id;
    }

    private FixtureResult result(int index) throws Exception {
        return result(index,Instant.now().minusSeconds(60),false);
    }

    private FixtureResult result(int index,Instant observedAt,boolean goodReaction) throws Exception {
        return result(index,observedAt,goodReaction,"B");
    }

    private FixtureResult result(int index,Instant observedAt,boolean goodReaction,String license) throws Exception {
        var scenario = source.path("items").get(index);
        UUID attempt = UUID.randomUUID(), eventId = UUID.randomUUID();
        var now = observedAt.truncatedTo(ChronoUnit.SECONDS).toString();
        var key = "simulation-attempt:"+attempt;
        var root = JSON.createObjectNode().put("schemaVersion",2).put("eventType","RESULT_FINALIZED")
                .put("sourceService","dts-practice").put("occurredAt",now).put("eventId",eventId.toString())
                .put("userId",learner.toString()).put("sourceSessionId",attempt.toString()).put("resultKey",key)
                .put("bankVersion",BANK).put("scoringVersion",source.path("scoringVersion").asText())
                .put("manifestSha256",source.path("manifestSha256").asText()).put("sourceType","SIMULATION_ATTEMPT")
                .put("domain","SIMULATION").put("operation","FINALIZE").put("licenseClass",license);
        var item = root.putArray("items").addObject().put("sourceOutcomeKey",key).put("sourceRevision",1)
                .put("operation","UPSERT").put("position",1).put("finalizedAt",now)
                .put("score",0).put("responseRecorded",false).putNull("responseMs").put("independence","UNKNOWN")
                .put("sourceContentHashSchema","PRACTICE_SIMULATION_SNAPSHOT_V1")
                .put("catalogHashSchema","DTS_CATALOG_SNAPSHOT_SHA256_V1_CANDIDATE")
                .put("scenarioId",scenario.path("scenarioId").asText()).put("scenarioNumber",scenario.path("scenarioNumber").asInt())
                .put("durationMs",scenario.path("durationMs").asInt()).put("sourceContentHash",scenario.path("practiceHash").asText())
                .put("catalogContentHash",scenario.path("expectedCatalogHash").asText());
        item.set("scoringTimeline",scenario.path("scoringTimeline"));
        if (goodReaction) item.put("score",5).put("responseRecorded",true)
                .put("responseMs",scenario.path("scoringTimeline").path("t5StartMs").asInt());
        var entry = Map.of("itemHash",hash(item),"sourceOutcomeKey",key,"sourceRevision",1);
        var covered = Map.of("expectedCount",1,"items",List.of(entry));
        root.set("manifest",JSON.valueToTree(Map.of("expectedCount",1,"items",List.of(entry),"checksum",hash(covered))));
        var event = LearningEventEnvelope.parse(root.toString(),"dts-practice");
        var inbox = new LearningEventInbox(jdbc);
        var ingestion = new LearningResultIngestion(jdbc);
        var binder = new LearningEvidenceMappingBinder(jdbc,List.of(new SimulationSourceHashes()));
        tx.executeWithoutResult(status -> {
            inbox.receive(event);
            assertTrue(ingestion.processNext());
            assertTrue(binder.bindNext());
        });
        UUID mapping = jdbc.queryForObject("SELECT mapping_id FROM learning_intelligence.learning_evidence WHERE source_outcome_key=?",
                UUID.class,key);
        assertNotNull(mapping);
        return new FixtureResult(UUID.randomUUID(),mapping,new PracticeLearningResultRecovery.SourceReceipt(attempt,eventId,event.payloadHash()));
    }

    private UUID playlist(String goal,FixtureResult first,FixtureResult second) {
        UUID snapshot = UUID.randomUUID(), recommendation = UUID.randomUUID(), execution = UUID.randomUUID();
        tx.executeWithoutResult(txStatus -> {
            jdbc.update("""
                    INSERT INTO learning_intelligence.profile_snapshot(id,profile_id,revision,source_watermark,as_of_at,metrics,checksum)
                    SELECT ?,id,revision,source_watermark,now(),'{}',? FROM learning_intelligence.learner_profile WHERE id=?
                    """,snapshot,HASH,profile);
            jdbc.update("""
                    INSERT INTO learning_intelligence.recommendation
                        (id,profile_snapshot_id,policy_id,license_class,goal,requested_count,item_count,candidate_checksum,
                         selection_seed,selection_input,estimated_duration_ms,status,created_at,expires_at)
                    SELECT ?,?,?,license_class,?,2,2,?,0,'{}',120000,'READY',now(),now()+interval '1 hour'
                        FROM learning_intelligence.learner_profile WHERE id=?
                    """,recommendation,snapshot,recommendationPolicy,goal,HASH,profile);
            jdbc.update("""
                    INSERT INTO learning_intelligence.learning_execution
                        (id,recommendation_id,source_service,learning_timezone,idempotency_key,request_hash,status)
                    VALUES (?,?,'dts-practice','Asia/Ho_Chi_Minh',?,?,'IN_PROGRESS')
                    """,execution,recommendation,execution.toString(),HASH);
            int position = 0;
            for (var result : List.of(first,second)) {
                UUID recommendationItem = UUID.randomUUID();
                jdbc.update("""
                        INSERT INTO learning_intelligence.recommendation_item
                            (id,recommendation_id,mapping_id,position,goal,priority_score,estimated_duration_ms,reason_codes,reason_text)
                        VALUES (?,?,?,?,?,1,60000,'[]','fixture')
                        """,recommendationItem,recommendation,result.mapping(),++position,goal);
                jdbc.update("""
                        INSERT INTO learning_intelligence.execution_item
                            (id,execution_id,recommendation_item_id,source_attempt_id,status)
                        VALUES (?,?,?,?,'COMPLETED_SYNC_PENDING')
                        """,result.item(),execution,recommendationItem,result.receipt().sessionId());
            }
            jdbc.update("""
                    UPDATE learning_intelligence.recommendation SET status='CONSUMED',consumed_at=now() WHERE id=?
                    """,recommendation);
        });
        return execution;
    }

    private String hash(Object value) throws Exception {
        byte[] canonical = JSON.writeValueAsBytes(JSON.convertValue(value,Object.class));
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
    }

    private int currentEvidence() {
        return jdbc.queryForObject("SELECT count(*) FROM learning_intelligence.learning_evidence WHERE is_current",Integer.class);
    }

    private int attemptsInProfile() {
        return jdbc.queryForObject("""
                SELECT attempt_count FROM learning_intelligence.learner_skill_profile WHERE profile_id=? AND skill_id=?
                """,Integer.class,profile,skill);
    }

    private String status(UUID id) {
        return jdbc.queryForObject("SELECT status FROM learning_intelligence.learning_execution WHERE id=?",String.class,id);
    }

    private record FixtureResult(UUID item,UUID mapping,PracticeLearningResultRecovery.SourceReceipt receipt) {}
}
