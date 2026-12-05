package com.dts.dts_learning_intelligence.planner;

import java.util.UUID;

public interface StudyPlannerAccess {
    boolean canPlan(UUID learner,String license,String authorization);
    boolean simulationReady(UUID learner,String license,String authorization);
}
