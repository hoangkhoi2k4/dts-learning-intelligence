package com.dts.dts_learning_intelligence.recommendation;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static com.dts.dts_learning_intelligence.recommendation.TheoryRecommendationEngine.Goal.*;
import static org.junit.jupiter.api.Assertions.*;

class TheoryRecommendationEngineTest {
    private final TheoryRecommendationEngine engine=new TheoryRecommendationEngine();
    private final RecommendationPolicy policy=RecommendationPolicy.fixtureV21();

    @Test
    void mixedSelectionUsesQuotasAndSeedWithNoDuplicateItems() {
        var candidates=new ArrayList<TheoryRecommendationEngine.Candidate>();
        for (int i=1;i<=6;i++) candidates.add(candidate(i,101,true,false,false,true,0.7,0,0));
        for (int i=7;i<=12;i++) candidates.add(candidate(i,102,false,false,true,false,0,0.7,1));
        for (int i=13;i<=18;i++) candidates.add(candidate(i,103,false,true,false,true,0,0,0));
        var picked=engine.select(candidates,MIXED_CHECK,10,10,42,false,policy);
        assertEquals(10,picked.items().size());
        assertEquals(List.of(REINFORCEMENT,REVIEW,EXPLORATION,MIXED_CHECK),
                picked.items().stream().map(TheoryRecommendationEngine.Pick::goal).distinct().toList());
        assertEquals(4L,picked.items().stream().filter(p -> p.goal()==REINFORCEMENT).count());
        assertEquals(3L,picked.items().stream().filter(p -> p.goal()==REVIEW).count());
        assertEquals(2L,picked.items().stream().filter(p -> p.goal()==EXPLORATION).count());
        Collections.reverse(candidates);
        assertEquals(picked,engine.select(candidates,MIXED_CHECK,10,10,42,false,policy));
        assertEquals(10L,picked.items().stream().map(p -> p.item().contentId()).distinct().count());
    }

    @Test
    void coldStartRespectsBudgetAndDoesNotFallbackForDueReview() {
        var items=List.of(candidate(1,101,false,true,false,true,0,0,0),
                candidate(2,101,false,true,false,true,0,0,1),candidate(3,102,false,true,false,true,0,0,0),
                candidate(4,103,false,true,false,true,0,0,0));
        var picked=engine.select(items,MIXED_CHECK,4,2,42,true,policy);
        assertEquals(2,picked.items().size());
        assertEquals(120000L,picked.durationMs());
        assertEquals(2,picked.shortfall());
        assertNotEquals(picked.items().get(0).item().skillId(),picked.items().get(1).item().skillId());
        assertTrue(engine.select(items,REVIEW_DUE,3,10,42,false,policy).items().isEmpty());
        assertTrue(picked.items().stream().noneMatch(p -> p.reasons().contains(
                TheoryRecommendationEngine.Reason.REINFORCEMENT)));
    }

    private static TheoryRecommendationEngine.Candidate candidate(int id,int skill,boolean reinforce,boolean explore,
            boolean learned,boolean unseen,double weakness,double due,int recent) {
        return new TheoryRecommendationEngine.Candidate(new UUID(1,id),new UUID(2,id),new UUID(3,skill),id,
                reinforce,explore,learned,false,unseen,weakness,due,unseen ? 1 : 0.1,recent);
    }
}
