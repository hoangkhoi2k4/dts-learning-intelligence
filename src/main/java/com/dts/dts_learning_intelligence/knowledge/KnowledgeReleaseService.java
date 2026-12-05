package com.dts.dts_learning_intelligence.knowledge;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.dts.dts_learning_intelligence.knowledge.KnowledgeCatalogValidator.Content;
import com.dts.dts_learning_intelligence.knowledge.KnowledgeCatalogValidator.Draft;
import com.dts.dts_learning_intelligence.knowledge.KnowledgeCatalogValidator.License;
import com.dts.dts_learning_intelligence.knowledge.KnowledgeCatalogValidator.Manifest;
import com.dts.dts_learning_intelligence.knowledge.KnowledgeCatalogValidator.Mapping;
import com.dts.dts_learning_intelligence.knowledge.KnowledgeCatalogValidator.Skill;

@Service
public class KnowledgeReleaseService {
    private final JdbcTemplate jdbc;
    private final KnowledgeCatalogValidator validator = new KnowledgeCatalogValidator();

    public KnowledgeReleaseService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record SkillDetails(
            Skill skill, String name, int sortOrder, String description, String inclusion, String exclusion) {}

    public record ReleaseImport(
            Draft draft, String taxonomyVersion, String mappingVersion, List<SkillDetails> taxonomy) {
        public ReleaseImport { taxonomy = List.copyOf(taxonomy); }
    }

    public record ReviewReceipt(
            UUID releaseId, long revision, String sourceHash, String taxonomyHash, String mappingHash) {}

    public List<String> validate(ReleaseImport input, Manifest source) {
        return validateDetails(input, validator.validate(input.draft(), source));
    }

    public List<String> validateProposal(ReleaseImport input, Manifest source) {
        return validateDetails(input, validator.validateProposal(input.draft(), source));
    }

    private List<String> validateDetails(ReleaseImport input, List<String> catalogErrors) {
        List<String> errors = new java.util.ArrayList<>(catalogErrors);
        if (!validVersion(input.taxonomyVersion()) || !validVersion(input.mappingVersion())) {
            errors.add("INVALID_RELEASE_VERSION");
        }
        if (input.taxonomy().size() != input.draft().skills().size()
                || !Set.copyOf(input.taxonomy().stream().map(SkillDetails::skill).toList())
                    .equals(Set.copyOf(input.draft().skills()))) {
            errors.add("TAXONOMY_DETAILS_MISMATCH");
        }
        for (SkillDetails item : input.taxonomy()) {
            if (item.name() == null || item.name().isBlank() || item.name().length() > 255
                    || blank(item.description()) || blank(item.inclusion()) || blank(item.exclusion())) {
                errors.add("INVALID_SKILL_DETAILS:" + item.skill().code());
            }
        }
        return List.copyOf(errors);
    }

    @Transactional
    public ReviewReceipt importDraft(ReleaseImport input, Manifest source, UUID operator) {
        requireAuthor(input.draft(), operator);
        requireValid(validate(input, source));
        return insertDraft(input, true);
    }

    @Transactional
    public ReviewReceipt stageDraft(ReleaseImport input, Manifest source, UUID operator) {
        requireAuthor(input.draft(), operator);
        requireValid(validateProposal(input, source));
        return insertDraft(input, false);
    }

    private ReviewReceipt insertDraft(ReleaseImport input, boolean reviewed) {
        Draft draft = input.draft();
        String taxonomyHash = taxonomyHash(input.taxonomy());
        String mappingHash = mappingHash(draft.mappings());
        jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?), hashtext(?))",
                rs -> { }, draft.scope().domain().name(), input.taxonomyVersion());
        Integer conflicts = jdbc.queryForObject("""
                SELECT count(*) FROM learning_intelligence.knowledge_release
                WHERE domain = ? AND taxonomy_version = ? AND taxonomy_hash <> ?
                """, Integer.class, draft.scope().domain().name(), input.taxonomyVersion(), taxonomyHash);
        if (conflicts != null && conflicts > 0) {
            throw new IllegalStateException("Taxonomy version already has a different checksum");
        }
        jdbc.update("""
                INSERT INTO learning_intelligence.knowledge_release
                  (id, domain, bank_version, scoring_version, taxonomy_version, mapping_version,
                   taxonomy_hash, mapping_hash, source_hash, status, revision, created_by, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'DRAFT', ?, ?, now())
                """, draft.id(), draft.scope().domain().name(), draft.scope().bankVersion(),
                draft.scope().scoringVersion(), input.taxonomyVersion(), input.mappingVersion(),
                taxonomyHash, mappingHash, draft.sourceHash(), draft.revision(), draft.author());

        insertCatalog(input);
        if (reviewed) {
            jdbc.update("""
                    UPDATE learning_intelligence.knowledge_release SET validated_revision = revision WHERE id = ?
                    """, draft.id());
        }
        return new ReviewReceipt(draft.id(), draft.revision(), draft.sourceHash(), taxonomyHash, mappingHash);
    }

    private void insertCatalog(ReleaseImport input) {
        Draft draft = input.draft();
        jdbc.batchUpdate("""
                INSERT INTO learning_intelligence.skill
                  (id, release_id, skill_code, skill_name, sort_order, is_active,
                   description, inclusion_criteria, exclusion_criteria)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, input.taxonomy().stream().map(s -> new Object[]{
                    s.skill().id(), draft.id(), s.skill().code(), s.name(), s.sortOrder(), s.skill().active(),
                    s.description(), s.inclusion(), s.exclusion()
                }).toList());
        jdbc.batchUpdate("""
                UPDATE learning_intelligence.skill SET parent_id = ? WHERE release_id = ? AND id = ?
                """, input.taxonomy().stream().filter(s -> s.skill().parentId() != null)
                       .map(s -> new Object[]{s.skill().parentId(), draft.id(), s.skill().id()}).toList());

        for (Mapping mapping : draft.mappings()) {
            Content content = mapping.content();
            UUID mappingId = UUID.nameUUIDFromBytes(
                    (draft.id() + ":" + content.id()).getBytes(StandardCharsets.UTF_8));
            jdbc.update("""
                    INSERT INTO learning_intelligence.content_mapping
                      (id, release_id, primary_skill_id, source_content_id, source_number, practice_question_id,
                       theory_chapter_id, simulation_chapter_id, applicable_licenses, critical_licenses, is_critical, content_version,
                       source_content_hash, reviewed_by, reviewed_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), ?, ?, ?, ?,
                            CASE WHEN CAST(? AS uuid) IS NULL THEN NULL ELSE now() END)
                    """, mappingId, draft.id(), mapping.primary(), content.id(), content.number(),
                    content.practiceId(), content.theoryChapterId(), content.simulationChapterId(),
                    licenses(content.applicable()), licenses(content.critical()), content.isCritical(), content.version(),
                    content.hash(), mapping.reviewedBy(), mapping.reviewedBy());
            jdbc.batchUpdate("""
                    INSERT INTO learning_intelligence.mapping_secondary (release_id, mapping_id, skill_id)
                    VALUES (?, ?, ?)
                    """, mapping.secondary().stream().map(id -> new Object[]{draft.id(), mappingId, id}).toList());
        }
    }

    @Transactional
    public ReviewReceipt reviewStagedDraft(ReviewReceipt staged, ReleaseImport input, Manifest source, UUID reviewer) {
        Draft draft = input.draft();
        requireValid(validate(input, source));
        if (reviewer == null || reviewer.equals(draft.author())
                || draft.mappings().stream().anyMatch(m -> !reviewer.equals(m.reviewedBy()))) {
            throw new IllegalArgumentException("An independent reviewer must attest to each mapping in the batch");
        }
        String taxonomyHash = taxonomyHash(input.taxonomy());
        List<Mapping> proposedMappings = draft.mappings().stream().map(m ->
                new Mapping(m.releaseId(), m.content(), m.primary(), m.secondary(), null)).toList();
        String proposedHash = mappingHash(proposedMappings);
        if (!staged.equals(new ReviewReceipt(draft.id(), draft.revision(), draft.sourceHash(),
                taxonomyHash, proposedHash))) {
            throw new IllegalArgumentException("Review must match the staged revision and checksums");
        }

        // Lock the staged revision. Replace only its pending rows with the fully
        // validated payload while retaining the release, skill and mapping identities.
        int locked = jdbc.update("""
                UPDATE learning_intelligence.knowledge_release SET updated_at = now()
                WHERE id = ? AND status = 'DRAFT' AND validated_revision IS NULL AND revision = ?
                  AND source_hash = ? AND taxonomy_hash = ? AND mapping_hash = ? AND created_by = ?
                  AND domain = ? AND bank_version = ? AND scoring_version IS NOT DISTINCT FROM ?
                  AND taxonomy_version = ? AND mapping_version = ?
                """, draft.id(), draft.revision(), draft.sourceHash(), taxonomyHash, proposedHash,
                draft.author(), draft.scope().domain().name(), draft.scope().bankVersion(),
                draft.scope().scoringVersion(), input.taxonomyVersion(), input.mappingVersion());
        requireChanged(locked);
        jdbc.update("DELETE FROM learning_intelligence.mapping_secondary WHERE release_id = ?", draft.id());
        jdbc.update("DELETE FROM learning_intelligence.content_mapping WHERE release_id = ?", draft.id());
        jdbc.update("DELETE FROM learning_intelligence.skill WHERE release_id = ?", draft.id());
        insertCatalog(input);
        String reviewedHash = mappingHash(draft.mappings());
        requireChanged(jdbc.update("""
                UPDATE learning_intelligence.knowledge_release
                SET mapping_hash = ?, revision = revision + 1, validated_revision = revision + 1, updated_at = now()
                WHERE id = ? AND status = 'DRAFT' AND validated_revision IS NULL AND revision = ?
                """, reviewedHash, draft.id(), draft.revision()));
        return new ReviewReceipt(draft.id(), draft.revision() + 1, draft.sourceHash(), taxonomyHash, reviewedHash);
    }

    private static void requireAuthor(Draft draft, UUID operator) {
        if (operator == null || !operator.equals(draft.author())) {
            throw new IllegalArgumentException("Draft author must be the import operator");
        }
    }

    private static void requireValid(List<String> errors) {
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(String.join(", ", errors));
        }
    }

    @Transactional
    public void approve(ReviewReceipt receipt, UUID reviewer) {
        Objects.requireNonNull(reviewer, "Reviewer is required");
        int changed = jdbc.update("""
                UPDATE learning_intelligence.knowledge_release
                SET status = 'APPROVED', approved_by = ?, approved_at = now(), updated_at = now()
                WHERE id = ? AND status = 'DRAFT' AND revision = ? AND validated_revision = revision
                  AND source_hash = ? AND taxonomy_hash = ? AND mapping_hash = ? AND created_by <> ?
                """, reviewer, receipt.releaseId(), receipt.revision(), receipt.sourceHash(),
                receipt.taxonomyHash(), receipt.mappingHash(), reviewer);
        requireChanged(changed);
    }

    @Transactional
    public void publish(ReviewReceipt receipt, UUID operator) {
        Objects.requireNonNull(operator, "Publisher is required");
        int changed = jdbc.update("""
                UPDATE learning_intelligence.knowledge_release
                SET status = 'PUBLISHED', published_by = ?, published_at = now(), updated_at = now()
                WHERE id = ? AND status = 'APPROVED' AND revision = ? AND validated_revision = revision
                  AND source_hash = ? AND taxonomy_hash = ? AND mapping_hash = ?
                """, operator, receipt.releaseId(), receipt.revision(), receipt.sourceHash(),
                receipt.taxonomyHash(), receipt.mappingHash());
        requireChanged(changed);
    }

    @Transactional
    public void retire(ReviewReceipt receipt) {
        int changed = jdbc.update("""
                UPDATE learning_intelligence.knowledge_release SET status = 'RETIRED', updated_at = now()
                WHERE id = ? AND status = 'PUBLISHED' AND revision = ?
                  AND source_hash = ? AND taxonomy_hash = ? AND mapping_hash = ?
                """, receipt.releaseId(), receipt.revision(), receipt.sourceHash(),
                receipt.taxonomyHash(), receipt.mappingHash());
        requireChanged(changed);
    }

    private static void requireChanged(int count) {
        if (count != 1) {
            throw new IllegalStateException("Release state, reviewer or receipt does not match");
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static boolean validVersion(String value) {
        return value != null && !value.isBlank() && value.length() <= 64;
    }

    private static String licenses(Set<License> values) {
        return values == null ? null : values.stream().sorted().map(value -> "\"" + value.name() + "\"")
                .collect(Collectors.joining(",", "[", "]"));
    }

    private static String taxonomyHash(List<SkillDetails> skills) {
        var codesById = skills.stream().collect(Collectors.toMap(s -> s.skill().id(), s -> s.skill().code()));
        StringBuilder canonical = new StringBuilder();
        skills.stream().sorted(Comparator.comparing(s -> s.skill().code())).forEach(s ->
                append(canonical, s.skill().code(), s.name(), codesById.get(s.skill().parentId()),
                        s.sortOrder(), s.skill().active(), s.description(), s.inclusion(), s.exclusion()));
        return sha256(canonical);
    }

    private static String mappingHash(List<Mapping> mappings) {
        StringBuilder canonical = new StringBuilder();
        mappings.stream().sorted(Comparator.comparing(m -> m.content().id())).forEach(mapping -> {
            Content c = mapping.content();
            append(canonical, c.id(), c.number(), c.practiceId(), c.hash(), c.version(), licenses(c.applicable()),
                    licenses(c.critical()), c.theoryChapterId(), c.simulationChapterId(), c.isCritical(),
                    mapping.primary(), mapping.reviewedBy(), mapping.secondary().size());
            mapping.secondary().stream().sorted().forEach(id -> append(canonical, id));
        });
        return sha256(canonical);
    }

    private static void append(StringBuilder output, Object... values) {
        for (Object value : values) {
            if (value == null) {
                output.append("-1:");
            } else {
                String text = value.toString();
                output.append(text.length()).append(':').append(text);
            }
        }
    }

    private static String sha256(StringBuilder canonical) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
