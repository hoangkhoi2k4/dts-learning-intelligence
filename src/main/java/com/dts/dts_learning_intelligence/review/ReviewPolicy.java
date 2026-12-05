package com.dts.dts_learning_intelligence.review;

import java.util.List;

public record ReviewPolicy(List<Integer> intervalDays, int theoryMinimumDistinct,
                           int simulationMinimumDistinct, int simulationMinimumDays,
                           int simulationWindowDays, int simulationMinimumScore) {
    public ReviewPolicy {
        intervalDays = List.copyOf(intervalDays);
        if (intervalDays.size()!=4 || intervalDays.stream().anyMatch(i -> i < 1)
                || theoryMinimumDistinct < 2 || simulationMinimumDistinct < 2
                || simulationMinimumDays < 2 || simulationWindowDays < 1
                || simulationMinimumScore < 1 || simulationMinimumScore > 5) {
            throw new IllegalArgumentException("Invalid Review policy parameters");
        }
    }

    public static ReviewPolicy fixtureV21() {
        return new ReviewPolicy(List.of(1,3,7,14),2,2,2,90,4);
    }
}
