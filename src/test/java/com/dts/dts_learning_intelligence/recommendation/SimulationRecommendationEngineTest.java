package com.dts.dts_learning_intelligence.recommendation;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.UUID;
import static com.dts.dts_learning_intelligence.recommendation.TheoryRecommendationEngine.Goal;
import static org.junit.jupiter.api.Assertions.*;

class SimulationRecommendationEngineTest {
    @Test
    void usesSimulationWeightsAndCountsVideoOverheadInBudget() {
        var engine=new SimulationRecommendationEngine();
        var policy=RecommendationPolicy.fixtureV21();
        UUID skill=UUID.randomUUID();
        var weak=new SimulationRecommendationEngine.Candidate(UUID.randomUUID(),UUID.randomUUID(),skill,
                30_000,true,false,true,1,0,0,0);
        var lowScore=new SimulationRecommendationEngine.Candidate(UUID.randomUUID(),UUID.randomUUID(),skill,
                30_000,true,false,true,0,0,1,0);
        var tooLong=new SimulationRecommendationEngine.Candidate(UUID.randomUUID(),UUID.randomUUID(),skill,
                120_000,true,false,true,1,1,1,0);
        var selection=engine.select(List.of(weak,lowScore,tooLong),Goal.REINFORCEMENT,3,2,7,policy);
        assertEquals(List.of(lowScore,weak),selection.picks().stream().map(SimulationRecommendationEngine.Pick::candidate).toList());
        assertEquals(120_000L,selection.durationMs());
        assertEquals(1,selection.shortfall());
        assertTrue(engine.select(List.of(weak,lowScore),Goal.REVIEW_DUE,2,2,7,policy).picks().isEmpty());
    }
}
