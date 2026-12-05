package com.dts.dts_learning_intelligence.assessment;

import com.dts.dts_learning_intelligence.assessment.policy.AssessmentPolicy;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** Pure assessment calculation for an already scoped, compatible and effective Evidence set. */
public final class AssessmentEngine {
    private static final Duration MIN_GROUP_GAP = Duration.ofHours(24);

    public enum Domain { THEORY, SIMULATION }
    public enum Outcome { CORRECT, INCORRECT, UNANSWERED }
    public enum Reaction { EARLY, IN_WINDOW, LATE, NO_RESPONSE, UNKNOWN }
    public enum Confidence { LOW, MEDIUM, HIGH }
    public enum Status { NOT_STARTED, INSUFFICIENT_DATA, NEEDS_REINFORCEMENT, ON_TRACK }
    public enum Trend { UNDETERMINED, IMPROVING, DECLINING, STABLE }
    public enum Reason { EMPTY_SKILL_POOL, SMALL_SKILL_POOL, NO_VALID_ACTIVITY, NO_RECENT_PERFORMANCE, LOW_CONFIDENCE }

    public record Evidence(UUID contentId, String source, String outcomeKey, UUID sourceSession,
                           String independentKey, Instant occurredAt, boolean independentVerified,
                           Outcome outcome, Integer score, Reaction reaction) {
        public Evidence {
            Objects.requireNonNull(contentId,"contentId");
            Objects.requireNonNull(source,"source");
            Objects.requireNonNull(outcomeKey,"outcomeKey");
            Objects.requireNonNull(occurredAt,"occurredAt");
            if (source.isBlank() || outcomeKey.isBlank()
                    || independentVerified && (sourceSession == null || independentKey == null || independentKey.isBlank())) {
                throw new IllegalArgumentException("Invalid assessment Evidence identity");
            }
        }
    }

    public record Summary(int attempts, int distinct, int independentSessions, int independentDays) {}
    public record TheoryOutcomes(int correct, int incorrect, int unanswered) {}
    public record SimulationOutcomes(Double averageScore, Double highScoreRate, Double highScoreEstimate,
                                     Map<Integer,Integer> histogram, Map<Reaction,Integer> reactions) {}
    public record Metrics(int eligibleCount, Summary history, Summary recent, Double coverage, Double recentCoverage,
                          Double repeatShare, Double performance, double effectiveWeight, Confidence confidence,
                          Status status, Reason reason, Trend trend, TheoryOutcomes theory, SimulationOutcomes simulation) {}

    public Metrics assess(Domain domain, Set<UUID> eligible, List<Evidence> evidence, Instant asOf,
                          AssessmentPolicy policy) {
        Objects.requireNonNull(domain,"domain");
        Objects.requireNonNull(asOf,"asOf");
        policy.validate();
        var scope = Set.copyOf(eligible);
        var seen = new HashSet<SourceOutcome>();
        var activity = new ArrayList<Evidence>();
        for (var item : evidence) {
            if (!scope.contains(item.contentId()) || item.occurredAt().isAfter(asOf)) continue;
            if (!seen.add(new SourceOutcome(item.source(),item.outcomeKey()))) {
                throw new IllegalArgumentException("Duplicate effective learning outcome");
            }
            validateFact(domain,item);
            activity.add(item);
        }
        var history = activity.stream().filter(item -> forPerformance(domain,item,policy)).toList();
        var recent = interval(history,asOf.minus(Duration.ofDays(policy.windowDays())),asOf);
        var allCounts = counts(history);
        var recentCounts = counts(recent);
        var estimate = estimate(domain,recent,asOf,policy);
        int pool = scope.size();
        int covered = domain == Domain.THEORY ? allCounts.distinct() :
                (int)activity.stream().filter(Evidence::independentVerified).map(Evidence::contentId).distinct().count();
        Double coverage = coverage(covered,pool);
        Double recentCoverage = coverage(recentCounts.distinct(),pool);
        Double repeat = recent.isEmpty() ? null : (double)(recent.size()-recentCounts.distinct())/recent.size();
        Confidence confidence = confidence(domain,pool,recentCounts,recentCoverage,repeat,estimate.weight(),policy);
        Status status = status(domain,activity.isEmpty(),estimate,confidence,policy);
        Reason reason = reason(pool,activity.isEmpty(),recent.isEmpty(),confidence,policy);
        var theory = domain == Domain.THEORY ? theoryOutcomes(history,activity) : null;
        var simulation = domain == Domain.SIMULATION ? simulationOutcomes(activity,estimate,policy) : null;
        return new Metrics(pool,allCounts,recentCounts,coverage,recentCoverage,repeat,estimate.performance(),
                estimate.weight(),confidence,status,reason,trend(domain,history,asOf,policy),theory,simulation);
    }

    private static boolean forPerformance(Domain domain, Evidence item, AssessmentPolicy policy) {
        if (!item.independentVerified()) return false;
        return domain == Domain.THEORY ? item.outcome() != Outcome.UNANSWERED
                : item.reaction() != Reaction.UNKNOWN || policy.scoreUnknownReaction();
    }

    private static void validateFact(Domain domain, Evidence item) {
        if (domain == Domain.THEORY) {
            if (item.outcome() == null || item.score() != null || item.reaction() != null) {
                throw new IllegalArgumentException("Invalid theory Evidence facts");
            }
        } else if (item.outcome() != null || item.reaction() == null || item.score() == null
                || item.score() < 0 || item.score() > 5
                || item.reaction() == Reaction.IN_WINDOW && item.score() == 0
                || item.reaction() != Reaction.IN_WINDOW && item.reaction() != Reaction.UNKNOWN && item.score() != 0) {
            throw new IllegalArgumentException("Invalid simulation Evidence facts");
        }
    }

    private static List<Evidence> interval(List<Evidence> history, Instant start, Instant end) {
        return history.stream().filter(e -> e.occurredAt().isAfter(start) && !e.occurredAt().isAfter(end)).toList();
    }

    private static Summary counts(List<Evidence> rows) {
        return new Summary(rows.size(),(int)rows.stream().map(Evidence::contentId).distinct().count(),
                (int)rows.stream().map(e -> new SourceSession(e.source(),e.sourceSession())).distinct().count(),
                (int)rows.stream().map(e -> e.occurredAt().atOffset(ZoneOffset.UTC).toLocalDate()).distinct().count());
    }

    private static Estimate estimate(Domain domain, List<Evidence> rows, Instant at, AssessmentPolicy policy) {
        if (rows.isEmpty()) return new Estimate(null,null,0);
        var content = new TreeMap<UUID,List<Evidence>>();
        for (var row : rows) content.computeIfAbsent(row.contentId(),id -> new ArrayList<>()).add(row);
        double mass = 0, correct = 0, high = 0;
        for (var list : content.values()) {
            list.sort(Comparator.comparing(Evidence::occurredAt)
                    .thenComparing(Evidence::outcomeKey).thenComparing(Evidence::source));
            Instant opened = null;
            GroupKey openKey = null;
            int ordinal = 0;
            double weight = 0, quality = 0, highCount = 0;
            for (var item : list) {
                var key = new GroupKey(item.source(),item.independentKey());
                if (opened == null || (!key.equals(openKey)
                        && Duration.between(opened,item.occurredAt()).compareTo(MIN_GROUP_GAP) >= 0)) {
                    opened = item.occurredAt();
                    openKey = key;
                    ordinal = 0;
                }
                long age = Duration.between(item.occurredAt(),at).toDays();
                double raw = Math.scalb(1.0,-ordinal++) * StrictMath.pow(2.0,-(double)age/policy.halfLifeDays());
                weight += raw;
                if (domain == Domain.THEORY) {
                    if (item.outcome() == Outcome.CORRECT) quality += raw;
                } else {
                    quality += raw * item.score()/5.0;
                    if (item.score() >= policy.highScoreTarget()) highCount += raw;
                }
            }
            double scale = Math.min(1.0,policy.contentWeightCap()/weight);
            mass += scale*weight;
            correct += scale*quality;
            high += scale*highCount;
        }
        double total = policy.priorSuccess()+policy.priorFailure()+mass;
        return new Estimate((policy.priorSuccess()+correct)/total,
                domain == Domain.SIMULATION ? (policy.priorSuccess()+high)/total : null,mass);
    }

    private static Double coverage(int distinct, int pool) {
        return pool == 0 ? null : (double)distinct/pool;
    }

    private static Confidence confidence(Domain domain, int pool, Summary s, Double coverage, Double repeat,
                                         double weight, AssessmentPolicy p) {
        if (pool < p.smallPoolLimit() || coverage == null || repeat == null
                || !meets(s,coverage,repeat,weight,p.medium())
                || (domain == Domain.SIMULATION && s.independentDays() < p.simulationMediumDays())) return Confidence.LOW;
        return meets(s,coverage,repeat,weight,p.high()) ? Confidence.HIGH : Confidence.MEDIUM;
    }

    private static boolean meets(Summary s, double coverage, double repeat, double weight,
                                 AssessmentPolicy.ConfidenceThreshold t) {
        return s.distinct() >= t.distinct() && s.independentSessions() >= t.sessions() && s.independentDays() >= t.days()
                && weight >= t.weight() && coverage >= t.coverage() && repeat <= t.maxRepeatShare();
    }

    private static Status status(Domain domain, boolean empty, Estimate e, Confidence confidence, AssessmentPolicy p) {
        if (empty) return Status.NOT_STARTED;
        if (e.performance() == null || confidence == Confidence.LOW) return Status.INSUFFICIENT_DATA;
        boolean onTrack = domain == Domain.THEORY ? e.performance() >= p.theoryThreshold()
                : e.performance() >= p.simulationQualityThreshold() && e.highScore() >= p.simulationHighThreshold();
        return onTrack ? Status.ON_TRACK : Status.NEEDS_REINFORCEMENT;
    }

    private static Reason reason(int pool, boolean noActivity, boolean noRecent, Confidence c, AssessmentPolicy p) {
        if (pool == 0) return Reason.EMPTY_SKILL_POOL;
        if (noActivity) return Reason.NO_VALID_ACTIVITY;
        if (pool < p.smallPoolLimit()) return Reason.SMALL_SKILL_POOL;
        if (noRecent) return Reason.NO_RECENT_PERFORMANCE;
        return c == Confidence.LOW ? Reason.LOW_CONFIDENCE : null;
    }

    private static Trend trend(Domain domain, List<Evidence> history, Instant now, AssessmentPolicy p) {
        var days = Duration.ofDays(p.trendDays());
        var boundary = now.minus(days);
        var prior = interval(history,boundary.minus(days),boundary);
        var recent = interval(history,boundary,now);
        if (!trendEligible(counts(prior),p) || !trendEligible(counts(recent),p)) return Trend.UNDETERMINED;
        double delta = estimate(domain,recent,now,p).performance() - estimate(domain,prior,boundary,p).performance();
        if (delta >= p.trendThreshold()) return Trend.IMPROVING;
        if (delta <= -p.trendThreshold()) return Trend.DECLINING;
        return Trend.STABLE;
    }

    private static boolean trendEligible(Summary s, AssessmentPolicy p) {
        return s.distinct() >= p.trendDistinct() && s.independentSessions() >= p.trendSessions();
    }

    private static TheoryOutcomes theoryOutcomes(List<Evidence> history, List<Evidence> activity) {
        int correct = (int)history.stream().filter(row -> row.outcome() == Outcome.CORRECT).count();
        int unanswered = (int)activity.stream().filter(row -> row.outcome() == Outcome.UNANSWERED).count();
        return new TheoryOutcomes(correct,history.size()-correct,unanswered);
    }

    private static SimulationOutcomes simulationOutcomes(List<Evidence> activity, Estimate estimate, AssessmentPolicy policy) {
        var histogram = new TreeMap<Integer,Integer>();
        var reactions = new EnumMap<Reaction,Integer>(Reaction.class);
        double sum = 0;
        int high = 0, observed = 0;
        for (var row : activity) {
            reactions.merge(row.reaction(),1,Integer::sum);
            if (row.reaction() == Reaction.UNKNOWN && !policy.scoreUnknownReaction()) continue;
            histogram.merge(row.score(),1,Integer::sum);
            sum += row.score();
            observed++;
            if (row.score() >= policy.highScoreTarget()) high++;
        }
        return new SimulationOutcomes(observed == 0 ? null : sum/observed,
                observed == 0 ? null : (double)high/observed,estimate.highScore(),
                Map.copyOf(histogram),Map.copyOf(reactions));
    }

    private record Estimate(Double performance, Double highScore, double weight) {}
    private record SourceOutcome(String source, String key) {}
    private record SourceSession(String source, UUID id) {}
    private record GroupKey(String source, String key) {}
}
