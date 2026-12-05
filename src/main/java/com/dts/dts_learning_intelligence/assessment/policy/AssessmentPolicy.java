package com.dts.dts_learning_intelligence.assessment.policy;

import java.util.Objects;

/** Parameters are immutable. Creating a fixture does not activate a learning_policy row. */
public record AssessmentPolicy(int windowDays, int halfLifeDays, double contentWeightCap,
        double priorSuccess, double priorFailure, int smallPoolLimit,
        ConfidenceThreshold medium, ConfidenceThreshold high, int simulationMediumDays,
        double theoryThreshold, double simulationQualityThreshold, double simulationHighThreshold,
        int highScoreTarget, int trendDays, int trendDistinct, int trendSessions, double trendThreshold,
        boolean scoreUnknownReaction) implements PolicyParameters {
    public record ConfidenceThreshold(int distinct, int sessions, int days, double weight,
                                      double coverage, double maxRepeatShare) {
        public ConfidenceThreshold {
            if (distinct < 1 || sessions < 1 || days < 1 || !positive(weight)
                    || !fraction(coverage) || !fraction(maxRepeatShare)) {
                throw new IllegalArgumentException("Invalid assessment confidence threshold");
            }
        }
    }

    public AssessmentPolicy {
        verify(windowDays,halfLifeDays,contentWeightCap,priorSuccess,priorFailure,smallPoolLimit,
                medium,high,simulationMediumDays,theoryThreshold,simulationQualityThreshold,
                simulationHighThreshold,highScoreTarget,trendDays,trendDistinct,trendSessions,trendThreshold);
    }

    public static AssessmentPolicy fixtureV21() {
        return new AssessmentPolicy(90,30,2,2,2,3,
                new ConfidenceThreshold(3,2,1,2.5,0.15,0.7),
                new ConfidenceThreshold(5,3,2,4,0.30,0.5),
                2,0.70,0.65,0.60,4,14,3,2,0.10,false);
    }

    @Override public PolicyType type() { return PolicyType.ASSESSMENT; }

    @Override public void validate() {
        verify(windowDays,halfLifeDays,contentWeightCap,priorSuccess,priorFailure,smallPoolLimit,
                medium,high,simulationMediumDays,theoryThreshold,simulationQualityThreshold,
                simulationHighThreshold,highScoreTarget,trendDays,trendDistinct,trendSessions,trendThreshold);
    }

    private static void verify(int window,int halfLife,double cap,double priorYes,double priorNo,int minPool,
            ConfidenceThreshold medium,ConfidenceThreshold high,int simDays,double theory,double quality,double highScore,
            int target,int trendDays,int trendDistinct,int trendSessions,double trend) {
        Objects.requireNonNull(medium,"medium");
        Objects.requireNonNull(high,"high");
        if (window < 1 || halfLife < 1 || !positive(cap) || !positive(priorYes) || !positive(priorNo)
                || minPool < 1 || simDays < 1 || target < 1 || target > 5
                || trendDays < 1 || trendDistinct < 1 || trendSessions < 1
                || !fraction(theory) || !fraction(quality) || !fraction(highScore) || !positive(trend) || trend > 1
                || high.distinct < medium.distinct || high.sessions < medium.sessions || high.days < medium.days
                || high.weight < medium.weight || high.coverage < medium.coverage
                || high.maxRepeatShare > medium.maxRepeatShare) {
            throw new IllegalArgumentException("Invalid assessment policy");
        }
    }

    private static boolean positive(double x) { return Double.isFinite(x) && x > 0; }
    private static boolean fraction(double x) { return Double.isFinite(x) && x >= 0 && x <= 1; }
}
