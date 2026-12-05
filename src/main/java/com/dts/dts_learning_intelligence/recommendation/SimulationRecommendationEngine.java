package com.dts.dts_learning_intelligence.recommendation;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.dts.dts_learning_intelligence.recommendation.TheoryRecommendationEngine.Goal;

final class SimulationRecommendationEngine {
    record Candidate(UUID mapping,UUID content,UUID skill,int durationMs,boolean seen,boolean explore,
                     boolean reinforce,double weakness,double due,double loss,int repeats) {}
    record Pick(Candidate candidate,Goal goal,double score) {}
    record Result(List<Pick> picks,long durationMs,int shortfall) {}

    Result select(List<Candidate> candidates,Goal goal,int count,int minutes,long seed,RecommendationPolicy policy) {
        boolean cold=candidates.stream().noneMatch(Candidate::seen);
        var selection=new ArrayList<Pick>();
        var skills=new HashMap<UUID,Integer>();
        var used=new HashSet<UUID>();
        long remaining=60_000L*minutes;
        if (goal==Goal.MIXED_CHECK) {
            var quotas=TheoryRecommendationEngine.allocate(count,cold ? policy.coldQuota() : policy.mixedQuota());
            var order=List.of(Goal.REINFORCEMENT,Goal.REVIEW,Goal.EXPLORATION,Goal.MIXED_CHECK);
            for (int i=0;i<order.size();i++) remaining=add(candidates,order.get(i),quotas[i],seed,cold,remaining,selection,used,skills);
            for (var fallback : List.of(Goal.REVIEW_DUE,Goal.REINFORCEMENT,Goal.EXPLORATION,Goal.MIXED_CHECK)) {
                remaining=add(candidates,fallback,count-selection.size(),seed,cold,remaining,selection,used,skills);
            }
        } else {
            remaining=add(candidates,goal,count,seed,cold,remaining,selection,used,skills);
        }
        if (selection.size()<policy.minimumCount() || selection.size()<count && !policy.allowShortfall()) {
            return new Result(List.of(),0,count);
        }
        return new Result(List.copyOf(selection),60_000L*minutes-remaining,count-selection.size());
    }

    static long duration(Candidate candidate) {
        return (long)candidate.durationMs()+30_000;
    }

    private long add(List<Candidate> candidates,Goal goal,int limit,long seed,boolean cold,long remaining,
                     List<Pick> picks,Set<UUID> used,Map<UUID,Integer> selectedSkills) {
        for (int n=0;n<limit;n++) {
            long available=remaining;
            var order=Comparator.<Candidate>comparingInt(c -> goal==Goal.REVIEW && c.due()>0 ? 0 : 1);
            if (cold) order=order.thenComparingInt(c -> selectedSkills.getOrDefault(c.skill(),0)).thenComparing(Candidate::seen);
            order=order.thenComparing(Comparator.comparingDouble((Candidate c) -> score(c,selectedSkills)).reversed())
                    .thenComparing(c -> TheoryRecommendationEngine.tie(seed,c.content()));
            var candidate=candidates.stream().filter(c -> !used.contains(c.content()) && duration(c)<=available)
                    .filter(c -> matches(c,goal)).min(order).orElse(null);
            if (candidate==null) break;
            picks.add(new Pick(candidate,goal,score(candidate,selectedSkills)));
            remaining-=duration(candidate);
            used.add(candidate.content());
            selectedSkills.merge(candidate.skill(),1,Integer::sum);
        }
        return remaining;
    }

    private static boolean matches(Candidate c,Goal goal) {
        return switch (goal) {
            case EXPLORATION -> c.explore();
            case REINFORCEMENT -> c.reinforce();
            case REVIEW -> c.seen();
            case REVIEW_DUE -> c.due()>0;
            case MIXED_CHECK -> true;
        };
    }

    private static double score(Candidate candidate,Map<UUID,Integer> skills) {
        return 0.45*candidate.loss()+0.35*candidate.weakness()+0.20*candidate.due()
                -0.10*Math.min(1,candidate.repeats()/3.0)
                -0.10*Math.min(1,skills.getOrDefault(candidate.skill(),0)/3.0);
    }
}
