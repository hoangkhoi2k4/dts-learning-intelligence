package com.dts.dts_learning_intelligence.planner;

import com.dts.dts_learning_intelligence.review.ReviewEngine;
import com.dts.dts_learning_intelligence.review.ReviewPolicy;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static com.dts.dts_learning_intelligence.planner.StudyPlanBudget.*;
import static org.junit.jupiter.api.Assertions.*;

class StudyPlanBudgetTest {
    @Test
    void allocatesBothDomainsAndPreservesReservedMinutes() {
        var due = new Target(Domain.SIMULATION, UUID.randomUUID(), Goal.REVIEW_DUE, Set.of("HAZARD_LEAD"));
        var reinforcement = new Target(Domain.THEORY, UUID.randomUUID(), Goal.REINFORCEMENT, Set.of("DRIVING_OPERATION"));
        var explore = new Target(Domain.THEORY, reinforcement.releaseId(), Goal.EXPLORE, Set.of());
        var requests = List.of(request(explore, 8, 0), request(reinforcement, 14, 0), request(due, 2, 91_000));
        var planner = new StudyPlanBudget();
        var plan = planner.allocate(30, 5, true, requests);
        assertEquals(List.of(due, reinforcement), plan.allocations().stream().map(Allocation::target).toList());
        assertEquals(List.of(5, 14), plan.allocations().stream().map(Allocation::minutes).toList());
        assertEquals(24, plan.usedMinutes());
        assertEquals(List.of(new Shortfall(explore, Reason.BUDGET_EXCEEDED)), plan.shortfalls());

        var unavailable = planner.allocate(30, 5, false, requests);
        assertEquals(List.of(reinforcement, explore), unavailable.allocations().stream().map(Allocation::target).toList());
        assertEquals(List.of(new Shortfall(due, Reason.SOURCE_NOT_READY)), unavailable.shortfalls());
        assertThrows(IllegalArgumentException.class, () -> new Request(due, requests.get(1).proposal()));
    }

    @Test
    void avoidsSelectingTheSameContentAndKeepsMissingTarget() {
        var target = new Target(Domain.THEORY, UUID.randomUUID(), Goal.REINFORCEMENT, Set.of("DRIVING_OPERATION"));
        var one = request(target, 1, 0);
        var replay = new Request(target, new Proposal(UUID.randomUUID(), target, one.proposal().contents()));
        var plan = new StudyPlanBudget().allocate(30, 3, true, List.of(one, replay, new Request(target, null)));
        assertEquals(4, plan.usedMinutes());
        assertEquals(1, plan.allocations().size());
        assertEquals(List.of(new Shortfall(target, Reason.REPEATED_CONTENT), new Shortfall(target, Reason.NO_PROPOSAL)),
                plan.shortfalls());
    }

    @Test
    void simulationReviewRequiresDistinctContentAndIndependentDays() {
        var engine = new ReviewEngine();
        var policy = ReviewPolicy.fixtureV21();
        var zone = ZoneId.of("Asia/Ho_Chi_Minh");
        var firstDay = Instant.parse("2026-12-04T06:00:00Z");
        var secondDay = Instant.parse("2026-12-05T06:00:00Z");
        var initial = engine.initial(firstDay, zone, policy);
        assertEquals(Instant.parse("2026-12-04T17:00:00Z"), initial.schedule().due());
        UUID one = UUID.randomUUID();
        UUID two = UUID.randomUUID();
        var historical = new ReviewEngine.SimulationFact(one, "prior", firstDay, true, 5, true);
        var first = new ReviewEngine.SimulationFact(one, "one", secondDay, true, 5, true);
        var second = new ReviewEngine.SimulationFact(two, "two", secondDay, true, 4, true);
        assertEquals(ReviewEngine.Decision.INSUFFICIENT, engine.simulation(initial.schedule(), secondDay,
                zone, policy, List.of(first, first), List.of(historical)).decision());
        assertEquals(ReviewEngine.Decision.INSUFFICIENT, engine.simulation(initial.schedule(), secondDay,
                zone, policy, List.of(first, second), List.of()).decision());
        var completed = engine.simulation(initial.schedule(), secondDay, zone, policy,
                List.of(first, second), List.of(historical));
        assertEquals(ReviewEngine.Decision.PASS, completed.decision());
        assertEquals(2, completed.schedule().level());
        assertEquals(Instant.parse("2026-12-07T17:00:00Z"), completed.schedule().due());
        var late = new ReviewEngine.SimulationFact(two, "two", secondDay, true, 0, false);
        assertEquals(ReviewEngine.Decision.FAIL, engine.simulation(initial.schedule(), secondDay, zone, policy,
                List.of(first, late), List.of(historical)).decision());
    }

    private static Request request(Target target, int count, int durationMs) {
        var items = IntStream.range(0, count).mapToObj(i -> new Content(UUID.randomUUID(), durationMs)).toList();
        return new Request(target, new Proposal(UUID.randomUUID(), target, items));
    }
}
