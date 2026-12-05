package com.dts.dts_learning_intelligence.planner;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Allocates time for proposals already resolved by Recommendation for one learner and license. */
public final class StudyPlanBudget {
    private static final long MINUTE_MS = 60_000L;
    private static final long VIDEO_OVERHEAD_MS = 30_000L;

    public enum Domain { THEORY, SIMULATION }
    public enum Goal { REVIEW_DUE, REINFORCEMENT, EXPLORE }

    public record Target(Domain domain, UUID releaseId, Goal goal, Set<String> skillCodes) {
        public Target {
            Objects.requireNonNull(domain);
            Objects.requireNonNull(releaseId);
            Objects.requireNonNull(goal);
            skillCodes = Set.copyOf(skillCodes);
            if (goal != Goal.EXPLORE && skillCodes.isEmpty()) {
                throw new IllegalArgumentException("Targeted activity needs a skill");
            }
        }
    }

    public record Proposal(UUID id, Target target, List<Content> contents) {
        public Proposal {
            Objects.requireNonNull(id);
            Objects.requireNonNull(target);
            contents = List.copyOf(contents);
            if (contents.isEmpty() || contents.stream().map(Content::id).distinct().count() != contents.size()) {
                throw new IllegalArgumentException("Proposal must contain distinct content");
            }
        }

        long estimatedMs() {
            return contents.stream().mapToLong(content -> switch (target.domain()) {
                case THEORY -> MINUTE_MS;
                case SIMULATION -> (long) content.videoDurationMs() + VIDEO_OVERHEAD_MS;
            }).sum();
        }
    }

    public record Content(UUID id, int videoDurationMs) {
        public Content {
            Objects.requireNonNull(id);
            if (videoDurationMs < 0) throw new IllegalArgumentException("Invalid duration");
        }
    }

    public record Request(Target target, Proposal proposal) {
        public Request {
            Objects.requireNonNull(target);
            if (proposal != null && !target.equals(proposal.target())) {
                throw new IllegalArgumentException("Proposal scope differs from plan target");
            }
            if (proposal != null && target.domain() == Domain.SIMULATION
                    && proposal.contents().stream().anyMatch(content -> content.videoDurationMs() == 0)) {
                throw new IllegalArgumentException("Simulation needs source durations");
            }
        }
    }

    public enum Reason { SOURCE_NOT_READY, NO_PROPOSAL, BUDGET_EXCEEDED, REPEATED_CONTENT }
    public record Allocation(UUID proposalId, Target target, int minutes, int count) {}
    public record Shortfall(Target target, Reason reason) {}
    public record Result(int usedMinutes, List<Allocation> allocations, List<Shortfall> shortfalls) {}

    public Result allocate(int dailyMinutes, int reservedMinutes, boolean simulationReady, List<Request> requests) {
        if (dailyMinutes <= 0 || reservedMinutes < 0 || reservedMinutes > dailyMinutes) {
            throw new IllegalArgumentException("Invalid daily budget");
        }
        int usedMinutes = reservedMinutes;
        var allocations = new ArrayList<Allocation>();
        var shortfalls = new ArrayList<Shortfall>();
        var selected = new HashSet<ContentKey>();
        for (var request : requests.stream().sorted(Comparator.comparing(r -> r.target().goal())).toList()) {
            var target = request.target();
            var proposal = request.proposal();
            if (target.domain() == Domain.SIMULATION && !simulationReady) {
                shortfalls.add(new Shortfall(target, Reason.SOURCE_NOT_READY));
                continue;
            }
            if (proposal == null) {
                shortfalls.add(new Shortfall(target, Reason.NO_PROPOSAL));
                continue;
            }
            long minutes = (proposal.estimatedMs() + MINUTE_MS - 1) / MINUTE_MS;
            if (minutes > dailyMinutes - usedMinutes) {
                shortfalls.add(new Shortfall(target, Reason.BUDGET_EXCEEDED));
                continue;
            }
            var keys = proposal.contents().stream()
                    .map(content -> new ContentKey(target.domain(), content.id())).toList();
            if (keys.stream().anyMatch(selected::contains)) {
                shortfalls.add(new Shortfall(target, Reason.REPEATED_CONTENT));
                continue;
            }
            selected.addAll(keys);
            usedMinutes += (int) minutes;
            allocations.add(new Allocation(proposal.id(), target, (int) minutes, keys.size()));
        }
        return new Result(usedMinutes, List.copyOf(allocations), List.copyOf(shortfalls));
    }

    private record ContentKey(Domain domain, UUID id) {}
}
