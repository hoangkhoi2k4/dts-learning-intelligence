package com.dts.dts_learning_intelligence.knowledge;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** Validates a draft against an independently obtained source manifest. */
public final class KnowledgeCatalogValidator {
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    public enum Domain { THEORY, SIMULATION }

    public enum License {
        A1, A, B1, B, C1, C, D1, D2, D, BE, C1E, CE, D1E, D2E, DE
    }

    public record Scope(Domain domain, String bankVersion, String scoringVersion) {}

    public record Content(
            UUID id, int number, Integer practiceId, String hash, String version,
            Set<License> applicable, Set<License> critical,
            UUID theoryChapterId, Integer simulationChapterId, Boolean isCritical) {
        public Content(UUID id, int number, Integer practiceId, String hash, String version,
                Set<License> applicable, Set<License> critical) {
            this(id, number, practiceId, hash, version, applicable, critical, null, null, null);
        }

        public Content {
            applicable = applicable == null ? null : Set.copyOf(applicable);
            critical = critical == null ? null : Set.copyOf(critical);
        }
    }

    public record Manifest(Scope scope, String hash, List<Content> contents) {
        public Manifest { contents = List.copyOf(contents); }
    }

    public record Skill(UUID id, UUID releaseId, String code, UUID parentId, boolean active) {}

    public record Mapping(
            UUID releaseId, Content content, UUID primary, List<UUID> secondary, UUID reviewedBy) {
        public Mapping { secondary = List.copyOf(secondary); }
    }

    public record Draft(
            UUID id, UUID author, Scope scope, long revision, String sourceHash,
            List<Skill> skills, List<Mapping> mappings) {
        public Draft {
            skills = List.copyOf(skills);
            mappings = List.copyOf(mappings);
        }
    }

    public List<String> validate(Draft draft, Manifest manifest) {
        return validate(draft, manifest, true);
    }

    public List<String> validateProposal(Draft draft, Manifest manifest) {
        return validate(draft, manifest, false);
    }

    private List<String> validate(Draft draft, Manifest manifest, boolean requireReview) {
        List<String> errors = new ArrayList<>();
        if (draft.id() == null || draft.author() == null || draft.revision() < 1) {
            errors.add("INVALID_DRAFT_IDENTITY");
        }
        if (!validScope(manifest.scope()) || !Objects.equals(draft.scope(), manifest.scope())) {
            errors.add("SOURCE_SCOPE_MISMATCH");
        }
        if (!hash(manifest.hash()) || !Objects.equals(draft.sourceHash(), manifest.hash())) {
            errors.add("SOURCE_MANIFEST_HASH_MISMATCH");
        }
        Domain domain = manifest.scope() == null ? null : manifest.scope().domain();
        Map<UUID, Content> source = new HashMap<>();
        Set<Integer> numbers = new HashSet<>();
        Set<Integer> practiceIds = new HashSet<>();
        for (Content content : manifest.contents()) {
            if (!validContent(domain, content) || source.putIfAbsent(content.id(), content) != null
                    || !numbers.add(content.number())
                    || (content.practiceId() != null && !practiceIds.add(content.practiceId()))) {
                errors.add("INVALID_OR_DUPLICATE_SOURCE:" + content.id());
            }
        }
        int expectedSize = domain == Domain.THEORY ? 600 : 120;
        if (domain == null || source.size() != expectedSize || manifest.contents().size() != expectedSize) {
            errors.add("SOURCE_COUNT_MISMATCH");
        }

        Map<UUID, Skill> skills = new HashMap<>();
        Set<String> codes = new HashSet<>();
        Set<UUID> parents = new HashSet<>();
        for (Skill skill : draft.skills()) {
            if (skill.id() == null || !Objects.equals(draft.id(), skill.releaseId())
                    || !version(skill.code()) || !codes.add(skill.code())
                    || skills.putIfAbsent(skill.id(), skill) != null) {
                errors.add("INVALID_OR_DUPLICATE_SKILL:" + skill.id());
            }
            if (skill.parentId() != null) {
                parents.add(skill.parentId());
            }
        }
        for (UUID parent : parents) {
            if (!skills.containsKey(parent)) {
                errors.add("MISSING_PARENT:" + parent);
            }
        }
        validateCycles(skills, errors);

        Set<UUID> mapped = new HashSet<>();
        for (Mapping mapping : draft.mappings()) {
            Content content = mapping.content();
            UUID sourceId = content == null ? null : content.id();
            if (!Objects.equals(draft.id(), mapping.releaseId()) || sourceId == null
                    || !mapped.add(sourceId) || !Objects.equals(content, source.get(sourceId))) {
                errors.add("INVALID_OR_DUPLICATE_MAPPING:" + sourceId);
            }
            if (requireReview) {
                if (mapping.reviewedBy() == null || mapping.reviewedBy().equals(draft.author())) {
                    errors.add("INDEPENDENT_MAPPING_REVIEW_REQUIRED:" + sourceId);
                }
            } else if (mapping.reviewedBy() != null) {
                errors.add("PROPOSAL_MUST_NOT_ATTRIBUTE_REVIEW:" + sourceId);
            }
            Skill primary = skills.get(mapping.primary());
            if (primary == null || !primary.active() || parents.contains(primary.id())) {
                errors.add("INVALID_PRIMARY_SKILL:" + sourceId);
            }
            Set<UUID> secondaryIds = new HashSet<>();
            for (UUID id : mapping.secondary()) {
                Skill secondary = skills.get(id);
                if (secondary == null || !secondary.active() || Objects.equals(id, mapping.primary())
                        || !secondaryIds.add(id)) {
                    errors.add("INVALID_SECONDARY_SKILL:" + sourceId);
                }
            }
        }
        if (!source.keySet().equals(mapped)) {
            errors.add("MANIFEST_COVERAGE_MISMATCH");
        }
        return List.copyOf(errors);
    }

    private static void validateCycles(Map<UUID, Skill> skills, List<String> errors) {
        Set<UUID> checked = new HashSet<>();
        for (UUID id : skills.keySet()) {
            Set<UUID> path = new HashSet<>();
            UUID cursor = id;
            while (skills.containsKey(cursor) && !checked.contains(cursor)) {
                if (!path.add(cursor)) {
                    errors.add("SKILL_CYCLE:" + cursor);
                    break;
                }
                cursor = skills.get(cursor).parentId();
            }
            checked.addAll(path);
        }
    }

    private static boolean validScope(Scope scope) {
        return scope != null && scope.domain() != null && version(scope.bankVersion())
                && (scope.domain() == Domain.THEORY
                    ? scope.scoringVersion() == null : scoringVersion(scope.scoringVersion()));
    }

    private static boolean validContent(Domain domain, Content content) {
        if (content.id() == null || content.number() < 1 || !hash(content.hash())
                || (content.version() != null && !version(content.version()))) {
            return false;
        }
        if (domain == Domain.SIMULATION) {
            return content.practiceId() == null && content.applicable() == null && content.critical() == null
                    && content.theoryChapterId() == null && content.isCritical() == null
                    && (content.simulationChapterId() == null || content.simulationChapterId() > 0);
        }
        return domain == Domain.THEORY && content.simulationChapterId() == null && content.practiceId() != null && content.practiceId() > 0
                && content.applicable() != null && !content.applicable().isEmpty()
                && content.critical() != null && content.applicable().containsAll(content.critical());
    }

    private static boolean version(String value) {
        return value != null && !value.isBlank() && value.length() <= 64;
    }

    private static boolean scoringVersion(String value) {
        return value != null && !value.isBlank() && value.length() <= 128;
    }

    private static boolean hash(String value) {
        return value != null && SHA256.matcher(value).matches();
    }
}
