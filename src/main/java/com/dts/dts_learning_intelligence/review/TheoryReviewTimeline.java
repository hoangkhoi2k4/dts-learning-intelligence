package com.dts.dts_learning_intelligence.review;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** Builds current state from source facts; callers retain previously issued receipts. */
public final class TheoryReviewTimeline {
    private final ReviewEngine engine=new ReviewEngine();

    public record Event(String key, UUID sync,UUID execution,Instant completion,ZoneId zone,
                        List<ReviewEngine.TheoryFact> facts) {}
    public record Step(Event event,ReviewEngine.Change change) {}
    public record Result(ReviewEngine.Schedule schedule,ZoneId zone,Instant lastReview,List<Step> steps) {}

    public Result replay(Instant seed,ZoneId seedZone,ReviewPolicy policy,List<Event> events) {
        var schedule=engine.initial(seed,seedZone,policy).schedule();
        ZoneId zone=seedZone;
        Instant last=null;
        var steps=new ArrayList<Step>();
        for (var event : events.stream().sorted(Comparator.comparing(Event::completion).thenComparing(Event::key)).toList()) {
            if (event.completion().isBefore(seed)) continue;
            var change=engine.theory(schedule,event.completion(),event.zone(),policy,event.facts());
            steps.add(new Step(event,change));
            if (change.decision()==ReviewEngine.Decision.PASS || change.decision()==ReviewEngine.Decision.FAIL) {
                schedule=change.schedule();
                zone=event.zone();
                last=event.completion();
            }
        }
        return new Result(schedule,zone,last,List.copyOf(steps));
    }
}
