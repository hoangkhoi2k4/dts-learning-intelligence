package com.dts.dts_learning_intelligence.review;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class TheoryReviewTimelineTest {
    @Test
    void replaysByCompletionThenKeyAndUsesEachLockedSourceTimezone() {
        var timeline=new TheoryReviewTimeline();
        var policy=ReviewPolicy.fixtureV21();
        var seed=Instant.parse("2026-12-01T00:00:00Z");
        ZoneId initialZone=ZoneId.of("Asia/Ho_Chi_Minh"), laterZone=ZoneId.of("America/New_York");
        var completion=Instant.parse("2026-12-03T03:00:00Z");
        UUID first=UUID.randomUUID(),second=UUID.randomUUID();
        var correct=List.of(new ReviewEngine.TheoryFact(first,true,ReviewEngine.Outcome.CORRECT),
                new ReviewEngine.TheoryFact(second,true,ReviewEngine.Outcome.CORRECT));
        var incorrect=List.of(new ReviewEngine.TheoryFact(first,true,ReviewEngine.Outcome.INCORRECT),correct.get(1));
        var a=new TheoryReviewTimeline.Event("REVIEW:a",UUID.randomUUID(),UUID.randomUUID(),completion,laterZone,correct);
        var b=new TheoryReviewTimeline.Event("REVIEW:b",UUID.randomUUID(),UUID.randomUUID(),completion,initialZone,correct);
        var projected=timeline.replay(seed,initialZone,policy,List.of(b,a));
        assertEquals(List.of(ReviewEngine.Decision.PASS,ReviewEngine.Decision.EARLY),
                projected.steps().stream().map(step -> step.change().decision()).toList());
        assertEquals(2,projected.schedule().level());
        assertEquals(laterZone,projected.zone());
        var corrected=new TheoryReviewTimeline.Event(a.key(),a.sync(),a.execution(),a.completion(),a.zone(),incorrect);
        var revised=timeline.replay(seed,initialZone,policy,List.of(b,corrected));
        assertEquals(1,revised.schedule().level());
        assertEquals(ReviewEngine.Decision.FAIL,revised.steps().get(0).change().decision());
        assertEquals(ReviewEngine.Decision.PASS,projected.steps().get(0).change().decision());
    }
}
