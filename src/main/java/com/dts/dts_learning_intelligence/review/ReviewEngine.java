package com.dts.dts_learning_intelligence.review;

import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

public final class ReviewEngine {
    public enum Decision { INITIAL, PASS, FAIL, EARLY, INSUFFICIENT }
    public enum Outcome { CORRECT, INCORRECT, UNANSWERED }

    public record Schedule(int level, Instant due) {
        public Schedule {
            if (level < 1 || level > 4 || due == null) throw new IllegalArgumentException("Invalid Review schedule");
        }
    }

    public record Change(Decision decision, Schedule schedule) {}
    public record TheoryFact(UUID contentId, boolean independent, Outcome outcome) {}
    public record SimulationFact(UUID contentId, String independentKey, Instant completion,
                                 boolean independent, Integer score, Boolean inWindow) {}

    public Change initial(Instant sourceCompletion, ZoneId zone, ReviewPolicy policy) {
        return new Change(Decision.INITIAL,next(1,sourceCompletion,zone,policy));
    }

    public Change theory(Schedule current, Instant completion, ZoneId zone, ReviewPolicy policy,
                         List<TheoryFact> lockedTarget) {
        if (completion.isBefore(current.due())) return new Change(Decision.EARLY,current);
        long different = lockedTarget.stream().filter(e -> e.independent() && e.outcome()!=null && e.outcome()!=Outcome.UNANSWERED)
                .map(TheoryFact::contentId).distinct().count();
        if (different < policy.theoryMinimumDistinct()
                || lockedTarget.stream().anyMatch(e -> !e.independent() || e.outcome()==null || e.outcome()==Outcome.UNANSWERED)) {
            return new Change(Decision.INSUFFICIENT,current);
        }
        return evaluated(current,completion,zone,policy,
                lockedTarget.stream().allMatch(e -> e.outcome()==Outcome.CORRECT));
    }

    public Change simulation(Schedule current, Instant completion, ZoneId zone, ReviewPolicy policy,
                              List<SimulationFact> lockedTarget, List<SimulationFact> earlier) {
        if (completion.isBefore(current.due())) return new Change(Decision.EARLY,current);
        if (lockedTarget.stream().map(SimulationFact::contentId).distinct().count() < policy.simulationMinimumDistinct()
                || lockedTarget.stream().anyMatch(e -> !e.independent() || e.independentKey()==null
                        || e.score()==null || e.score()<0 || e.score()>5 || e.inWindow()==null || e.completion().isAfter(completion))) {
            return new Change(Decision.INSUFFICIENT,current);
        }
        var from = completion.minus(policy.simulationWindowDays(),ChronoUnit.DAYS);
        var keys = new HashSet<String>();
        var days = new HashSet<java.time.LocalDate>();
        java.util.stream.Stream.concat(lockedTarget.stream(),earlier.stream())
                .filter(e -> e.independent() && e.independentKey()!=null && e.score()!=null
                        && e.score()>=0 && e.score()<=5 && !e.completion().isBefore(from)
                        && !e.completion().isAfter(completion))
                .sorted(java.util.Comparator.comparing(SimulationFact::completion)
                        .thenComparing(SimulationFact::independentKey))
                .forEach(e -> {
                    if (keys.add(e.independentKey())) days.add(e.completion().atZone(zone).toLocalDate());
                });
        if (keys.size() < 2 || days.size() < policy.simulationMinimumDays()) {
            return new Change(Decision.INSUFFICIENT,current);
        }
        return evaluated(current,completion,zone,policy,
                lockedTarget.stream().allMatch(e -> e.inWindow() && e.score()>=policy.simulationMinimumScore()));
    }

    private static Change evaluated(Schedule current, Instant at, ZoneId zone, ReviewPolicy policy, boolean passed) {
        int level = passed ? Math.min(current.level()+1,policy.intervalDays().size()) : 1;
        return new Change(passed ? Decision.PASS : Decision.FAIL,next(level,at,zone,policy));
    }

    private static Schedule next(int level, Instant completion, ZoneId zone, ReviewPolicy policy) {
        var due = completion.atZone(zone).toLocalDate().plusDays(policy.intervalDays().get(level-1))
                .atStartOfDay(zone).toInstant();
        return new Schedule(level,due);
    }
}
