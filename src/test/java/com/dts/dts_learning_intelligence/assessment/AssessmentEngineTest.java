package com.dts.dts_learning_intelligence.assessment;

import com.dts.dts_learning_intelligence.assessment.policy.AssessmentPolicy;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static com.dts.dts_learning_intelligence.assessment.AssessmentEngine.*;
import static org.junit.jupiter.api.Assertions.*;

class AssessmentEngineTest {
    private static final Instant NOW = Instant.parse("2026-12-04T12:00:00Z");
    private static final AssessmentPolicy POLICY = AssessmentPolicy.fixtureV21();
    private static final double EPS = 1e-9;
    private final AssessmentEngine engine = new AssessmentEngine();

    @Test
    void theoryMatchesSevenCorrectFixture() {
        var rows = IntStream.rangeClosed(1,10)
                .mapToObj(i -> theory(i,i,1,NOW,i<=7?Outcome.CORRECT:Outcome.INCORRECT)).toList();
        var m = engine.assess(Domain.THEORY,eligible(20),rows,NOW,POLICY);
        assertEquals(9.0/14,m.performance(),EPS);
        assertEquals(0.5,m.coverage(),EPS);
        assertEquals(10,m.effectiveWeight(),EPS);
        assertEquals(new TheoryOutcomes(7,3,0),m.theory());
        assertEquals(Confidence.LOW,m.confidence());
        assertEquals(Status.INSUFFICIENT_DATA,m.status());
    }

    @Test
    void simulationUsesScoreAndSeparateHighProbability() {
        var rows = List.of(sim(1,5,Reaction.IN_WINDOW),sim(2,3,Reaction.IN_WINDOW),sim(3,0,Reaction.NO_RESPONSE));
        var m = engine.assess(Domain.SIMULATION,eligible(6),rows,NOW,POLICY);
        assertEquals(3.6/7,m.performance(),EPS);
        assertEquals(3.0/7,m.simulation().highScoreEstimate(),EPS);
        assertEquals(8.0/3,m.simulation().averageScore(),EPS);
        assertEquals(1.0/3,m.simulation().highScoreRate(),EPS);
        assertEquals(1,m.simulation().reactions().get(Reaction.NO_RESPONSE).intValue());
        assertEquals(Confidence.LOW,m.confidence());
        assertThrows(IllegalArgumentException.class,() -> engine.assess(Domain.SIMULATION,eligible(6),
                List.of(sim(1,3,Reaction.NO_RESPONSE)),NOW,POLICY));
    }

    @Test
    void decayAndPerContentCapMatchTheSpecifiedWindows() {
        var decay = engine.assess(Domain.THEORY,eligible(20),List.of(
                theory(1,1,1,NOW.minus(Duration.ofDays(60)),Outcome.INCORRECT),
                theory(1,2,2,NOW,Outcome.CORRECT)),NOW,POLICY);
        assertEquals(1.25,decay.effectiveWeight(),EPS);
        assertEquals(3.0/5.25,decay.performance(),EPS);

        var repeat = engine.assess(Domain.THEORY,eligible(20),List.of(
                theory(1,1,1,NOW.minus(Duration.ofHours(2)),Outcome.CORRECT),
                theory(1,2,2,NOW.minus(Duration.ofHours(1)),Outcome.CORRECT),
                theory(1,3,3,NOW,Outcome.CORRECT)),NOW,POLICY);
        assertEquals(1.75,repeat.effectiveWeight(),EPS);
        assertEquals(2.0/3,repeat.repeatShare(),EPS);
        var capped = engine.assess(Domain.THEORY,eligible(20),List.of(
                theory(1,1,1,NOW.minus(Duration.ofDays(2)),Outcome.CORRECT),
                theory(1,2,2,NOW.minus(Duration.ofDays(1)),Outcome.CORRECT),
                theory(1,3,3,NOW,Outcome.INCORRECT)),NOW,POLICY);
        assertEquals(2.0,capped.effectiveWeight(),EPS);
        assertEquals(Confidence.LOW,capped.confidence());
    }

    @Test
    void noScoreForColdUnansweredUnverifiedOldOrFutureEvidence() {
        var empty = engine.assess(Domain.THEORY,Set.of(),List.of(),NOW,POLICY);
        assertNull(empty.coverage());
        assertEquals(Status.NOT_STARTED,empty.status());
        var m = engine.assess(Domain.THEORY,eligible(20),List.of(
                theory(1,1,1,NOW.minus(Duration.ofDays(91)),Outcome.CORRECT),
                theory(2,2,1,NOW,Outcome.UNANSWERED),
                theory(3,3,1,NOW.plusSeconds(1),Outcome.CORRECT),
                new Evidence(id(4),"practice","unverified",null,null,NOW,false,Outcome.CORRECT,null,null)),NOW,POLICY);
        assertNull(m.performance());
        assertEquals(1.0/20,m.coverage(),EPS);
        assertEquals(1,m.theory().unanswered());
        assertEquals(Status.INSUFFICIENT_DATA,m.status());
        var unknown = engine.assess(Domain.SIMULATION,eligible(3),
                List.of(sim(1,0,Reaction.UNKNOWN)),NOW,POLICY);
        assertNull(unknown.performance());
        assertEquals(1.0/3,unknown.coverage(),EPS);
        assertNull(unknown.simulation().averageScore());
        assertEquals(1,unknown.simulation().reactions().get(Reaction.UNKNOWN).intValue());
    }

    @Test
    void confidenceSmallPoolsAndAdjacentTrendWindows() {
        var wide = IntStream.rangeClosed(1,6).mapToObj(i -> theory(i,i,1+i%3,
                NOW.minus(Duration.ofDays(i%2)),Outcome.CORRECT)).toList();
        assertEquals(Confidence.HIGH,engine.assess(Domain.THEORY,eligible(20),wide,NOW,POLICY).confidence());
        var small = engine.assess(Domain.THEORY,eligible(2),wide,NOW,POLICY);
        assertEquals(Reason.SMALL_SKILL_POOL,small.reason());
        assertEquals(Status.INSUFFICIENT_DATA,small.status());
        var improving = List.of(
                theory(1,1,1,NOW.minus(Duration.ofDays(15)),Outcome.INCORRECT),
                theory(2,2,2,NOW.minus(Duration.ofDays(14)),Outcome.INCORRECT),
                theory(3,3,3,NOW.minus(Duration.ofDays(14)),Outcome.INCORRECT),
                theory(1,4,4,NOW,Outcome.CORRECT),theory(2,5,5,NOW,Outcome.CORRECT),
                theory(3,6,6,NOW.minus(Duration.ofDays(1)),Outcome.CORRECT));
        assertEquals(Trend.IMPROVING,engine.assess(Domain.THEORY,eligible(10),improving,NOW,POLICY).trend());
    }

    private static Evidence theory(int content,int event,int session,Instant at,Outcome outcome) {
        return new Evidence(id(content),"practice","event-"+event,id(100+session),"session-"+session,
                at,true,outcome,null,null);
    }

    private static Evidence sim(int i,int score,Reaction reaction) {
        return new Evidence(id(i),"practice","sim-"+i,id(100+i),"sim-session-"+i,NOW,true,null,score,reaction);
    }

    private static UUID id(int i) { return new UUID(0,i); }

    private static Set<UUID> eligible(int size) {
        var set = new HashSet<UUID>();
        IntStream.rangeClosed(1,size).mapToObj(AssessmentEngineTest::id).forEach(set::add);
        return set;
    }
}
