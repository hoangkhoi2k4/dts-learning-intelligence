package com.dts.dts_learning_intelligence.recommendation;

import java.util.List;

public record RecommendationPolicy(int minimumCount, int maximumCount, boolean allowShortfall,
                                   int theorySecondsPerQuestion, int expiresMinutes,
                                   List<Integer> mixedQuota, List<Integer> coldQuota) {
    public RecommendationPolicy {
        mixedQuota = quota(mixedQuota);
        coldQuota = quota(coldQuota);
        if (minimumCount < 1 || maximumCount < minimumCount || maximumCount > 50
                || theorySecondsPerQuestion < 1 || theorySecondsPerQuestion > 300
                || expiresMinutes < 1 || expiresMinutes > 1440) {
            throw new IllegalArgumentException("Invalid Recommendation policy");
        }
    }

    public static RecommendationPolicy fixtureV21() {
        return new RecommendationPolicy(2,30,true,60,30,List.of(40,30,20,10),List.of(0,0,70,30));
    }

    private static List<Integer> quota(List<Integer> weights) {
        var copy = List.copyOf(weights);
        if (copy.size()!=4 || copy.stream().anyMatch(w -> w<0 || w>100)
                || copy.stream().mapToInt(Integer::intValue).sum()!=100) {
            throw new IllegalArgumentException("Invalid Recommendation quota");
        }
        return copy;
    }
}
