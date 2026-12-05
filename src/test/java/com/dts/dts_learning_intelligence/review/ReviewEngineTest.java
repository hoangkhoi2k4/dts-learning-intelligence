package com.dts.dts_learning_intelligence.review;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import static com.dts.dts_learning_intelligence.review.ReviewEngine.Decision.*;
import static com.dts.dts_learning_intelligence.review.ReviewEngine.Outcome.*;
import static org.junit.jupiter.api.Assertions.*;

class ReviewEngineTest {
    private final ReviewEngine engine = new ReviewEngine();
    private final ReviewPolicy policy = ReviewPolicy.fixtureV21();
    private final ZoneId hcm = ZoneId.of("Asia/Ho_Chi_Minh");
    private final Instant completed = Instant.parse("2026-11-30T18:00:00Z");

    @Test
    void dueTheoryAdvancesOnceAndFailureResets() {
        var initial = engine.initial(completed,hcm,policy);
        assertEquals(INITIAL,initial.decision());
        assertEquals(Instant.parse("2026-12-01T17:00:00Z"),initial.schedule().due());
        var correct = List.of(fact(CORRECT),fact(CORRECT),fact(CORRECT),fact(CORRECT));
        assertEquals(EARLY,engine.theory(initial.schedule(),completed,hcm,policy,correct).decision());
        var due = initial.schedule().due();
        var pass = engine.theory(initial.schedule(),due,hcm,policy,correct);
        assertEquals(PASS,pass.decision());
        assertEquals(2,pass.schedule().level());
        assertEquals(Instant.parse("2026-12-04T17:00:00Z"),pass.schedule().due());
        var fail = engine.theory(pass.schedule(),pass.schedule().due(),hcm,policy,List.of(fact(CORRECT),fact(INCORRECT)));
        assertEquals(FAIL,fail.decision());
        assertEquals(1,fail.schedule().level());
        var one = fact(CORRECT);
        assertEquals(INSUFFICIENT,engine.theory(initial.schedule(),due,hcm,policy,List.of(one,one)).decision());
        assertEquals(initial.schedule(),engine.theory(initial.schedule(),due,hcm,policy,
                List.of(fact(CORRECT),fact(CORRECT),fact(UNANSWERED))).schedule());
    }

    @Test
    void simulationRequiresDifferentVideosAndIndependentDays() {
        var current = engine.initial(completed,hcm,policy).schedule();
        Instant due = current.due();
        var old = new ReviewEngine.SimulationFact(UUID.randomUUID(),"previous",completed,true,5,true);
        var first = new ReviewEngine.SimulationFact(UUID.randomUUID(),"first",due,true,4,true);
        var second = new ReviewEngine.SimulationFact(UUID.randomUUID(),"second",due,true,5,true);
        assertEquals(INSUFFICIENT,engine.simulation(current,due,hcm,policy,List.of(first,first),List.of(old)).decision());
        assertEquals(INSUFFICIENT,engine.simulation(current,due,hcm,policy,List.of(first,second),List.of()).decision());
        assertEquals(PASS,engine.simulation(current,due,hcm,policy,List.of(first,second),List.of(old)).decision());
        var unknown = new ReviewEngine.SimulationFact(second.contentId(),"second",due,true,5,null);
        assertEquals(INSUFFICIENT,engine.simulation(current,due,hcm,policy,List.of(first,unknown),List.of(old)).decision());
        var late = new ReviewEngine.SimulationFact(second.contentId(),"second",due,true,5,false);
        assertEquals(FAIL,engine.simulation(current,due,hcm,policy,List.of(first,late),List.of(old)).decision());
    }

    private static ReviewEngine.TheoryFact fact(ReviewEngine.Outcome outcome) {
        return new ReviewEngine.TheoryFact(UUID.randomUUID(),true,outcome);
    }
}
