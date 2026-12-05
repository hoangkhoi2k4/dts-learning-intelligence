package com.dts.dts_learning_intelligence.recommendation;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class TheoryRecommendationEngine {
    public enum Goal { REINFORCEMENT, EXPLORATION, REVIEW, REVIEW_DUE, MIXED_CHECK }
    public enum Reason { REINFORCEMENT, REVIEW_DUE, PREVIOUSLY_PRACTICED, EXPLORATION,
                         UNSEEN_CONTENT, CRITICAL_FOR_LICENSE, MIXED_CHECK }

    public record Candidate(UUID mappingId, UUID contentId, UUID skillId, int practiceId,
                            boolean reinforce, boolean explore, boolean learned, boolean critical,
                            boolean unseen, double weakness, double due, double novelty, int recentRepeats) {}
    public record Pick(Candidate item, Goal goal, double score, List<Reason> reasons) {}
    public record Selection(List<Pick> items, long durationMs, int shortfall) {}

    private static final List<Goal> QUOTA_ORDER =
            List.of(Goal.REINFORCEMENT,Goal.REVIEW,Goal.EXPLORATION,Goal.MIXED_CHECK);
    private static final List<Goal> FALLBACK_ORDER =
            List.of(Goal.REVIEW_DUE,Goal.REINFORCEMENT,Goal.EXPLORATION,Goal.MIXED_CHECK);

    public Selection select(List<Candidate> candidates, Goal goal, int count, int budgetMinutes, long seed,
                            boolean cold, RecommendationPolicy policy) {
        if (count<policy.minimumCount() || count>policy.maximumCount() || budgetMinutes<1 || budgetMinutes>240) {
            throw new IllegalArgumentException("Recommendation count or budget is outside policy");
        }
        var rankedCandidates = candidates.stream().map(c -> new Ranked(c,tie(seed,c.contentId()))).toList();
        if (rankedCandidates.stream().map(c -> c.item().contentId()).distinct().count()!=rankedCandidates.size()) {
            throw new IllegalArgumentException("Duplicate source content in Recommendation candidates");
        }
        long duration = 1000L*policy.theorySecondsPerQuestion();
        int limit = Math.min(count,(int)(60000L*budgetMinutes/duration));
        var picks = new ArrayList<Pick>();
        var used = new HashSet<UUID>();
        var perSkill = new HashMap<UUID,Integer>();
        if (goal == Goal.MIXED_CHECK) {
            var allocation = allocate(limit,cold ? policy.coldQuota() : policy.mixedQuota());
            for (int i=0;i<QUOTA_ORDER.size();i++) {
                add(rankedCandidates,QUOTA_ORDER.get(i),allocation[i],cold,picks,used,perSkill);
            }
            for (var fallback : FALLBACK_ORDER) {
                add(rankedCandidates,fallback,limit-picks.size(),cold,picks,used,perSkill);
            }
        } else {
            add(rankedCandidates,goal,limit,cold,picks,used,perSkill);
        }
        if (picks.size()<policy.minimumCount()
                || (picks.size()<count && !policy.allowShortfall())) {
            return new Selection(List.of(),0,count);
        }
        return new Selection(List.copyOf(picks),duration*picks.size(),count-picks.size());
    }

    private static void add(List<Ranked> candidates,Goal goal,int count,boolean cold,List<Pick> picks,
                            Set<UUID> used,Map<UUID,Integer> perSkill) {
        for (int n=0;n<count;n++) {
            var order = Comparator.<Ranked>comparingInt(r -> goal==Goal.REVIEW && r.item().due()>0 ? 0 : 1);
            if (cold) {
                order = order.thenComparingInt(r -> perSkill.getOrDefault(r.item().skillId(),0))
                        .thenComparing(r -> !r.item().unseen());
            }
            order = order.thenComparing(Comparator.comparingDouble((Ranked r) -> score(r.item(),perSkill)).reversed())
                    .thenComparing(Ranked::tie);
            Candidate chosen = candidates.stream().filter(r -> !used.contains(r.item().contentId()))
                    .filter(r -> matches(r.item(),goal)).min(order).map(Ranked::item).orElse(null);
            if (chosen==null) return;
            picks.add(new Pick(chosen,goal,score(chosen,perSkill),reasons(chosen,goal)));
            used.add(chosen.contentId());
            perSkill.merge(chosen.skillId(),1,Integer::sum);
        }
    }

    private static boolean matches(Candidate c,Goal goal) {
        return switch (goal) {
            case REINFORCEMENT -> c.reinforce();
            case EXPLORATION -> c.explore();
            case REVIEW -> c.learned();
            case REVIEW_DUE -> c.due()>0;
            case MIXED_CHECK -> true;
        };
    }

    private static double score(Candidate c,Map<UUID,Integer> perSkill) {
        double repeat = 0.10*Math.min(1,c.recentRepeats()/3.0);
        double concentration = 0.10*Math.min(1,perSkill.getOrDefault(c.skillId(),0)/3.0);
        return 0.35*c.weakness()+0.25*c.due()+0.25*c.novelty()+(c.critical() ? 0.15 : 0)-repeat-concentration;
    }

    private static List<Reason> reasons(Candidate candidate,Goal goal) {
        var reasons = EnumSet.of(switch (goal) {
            case REINFORCEMENT -> Reason.REINFORCEMENT;
            case EXPLORATION -> Reason.EXPLORATION;
            case REVIEW -> Reason.PREVIOUSLY_PRACTICED;
            case REVIEW_DUE -> Reason.REVIEW_DUE;
            case MIXED_CHECK -> Reason.MIXED_CHECK;
        });
        if (candidate.due()>0) reasons.add(Reason.REVIEW_DUE);
        if (candidate.unseen()) reasons.add(Reason.UNSEEN_CONTENT);
        if (candidate.critical()) reasons.add(Reason.CRITICAL_FOR_LICENSE);
        return List.copyOf(reasons);
    }

    static int[] allocate(int limit,List<Integer> weights) {
        int[] result = new int[weights.size()];
        var indices = new ArrayList<Integer>();
        int remaining = limit;
        for (int i=0;i<weights.size();i++) {
            result[i]=limit*weights.get(i)/100;
            remaining-=result[i];
            indices.add(i);
        }
        indices.sort(Comparator.<Integer>comparingInt(i -> limit*weights.get(i)%100).reversed()
                .thenComparingInt(Integer::intValue));
        for (int i=0;i<remaining;i++) result[indices.get(i)]++;
        return result;
    }

    static String tie(long seed,UUID content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
                    ByteBuffer.allocate(24).putLong(seed).putLong(content.getMostSignificantBits())
                            .putLong(content.getLeastSignificantBits()).array()));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private record Ranked(Candidate item,String tie) {}
}
