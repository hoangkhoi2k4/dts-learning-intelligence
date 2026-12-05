package com.dts.dts_learning_intelligence.knowledge;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import com.dts.dts_learning_intelligence.knowledge.KnowledgeCatalogValidator.Content;
import com.dts.dts_learning_intelligence.knowledge.KnowledgeCatalogValidator.Scope;

/** Evaluates mapping-only changes using the compatibility recorded on the approved target release. */
public final class KnowledgeCompatibility {
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    public record ApprovedContent(UUID sourceId, String contentHash) {}

    public record Approval(UUID predecessorReleaseId, Set<ApprovedContent> contents) {
        public Approval { contents = Set.copyOf(contents); }
    }

    public enum Decision {
        REUSE, MISSING_APPROVAL, SCOPE_CHANGED, CONTENT_CHANGED, ELIGIBILITY_CHANGED
    }

    public Decision evaluate(UUID predecessorReleaseId, Scope beforeScope, Content before,
            Scope targetScope, Content target, Approval approval) {
        if (beforeScope == null || beforeScope.domain() == null || beforeScope.bankVersion() == null
                || !beforeScope.equals(targetScope)) {
            return Decision.SCOPE_CHANGED;
        }
        if (before == null || target == null || before.id() == null || before.hash() == null
                || !SHA256.matcher(before.hash()).matches() || !before.id().equals(target.id())
                || before.number() != target.number()
                || !before.hash().equals(target.hash()) || !Objects.equals(before.version(), target.version())
                || !Objects.equals(before.theoryChapterId(), target.theoryChapterId())
                || !Objects.equals(before.simulationChapterId(), target.simulationChapterId())) {
            return Decision.CONTENT_CHANGED;
        }
        if (!Objects.equals(before.applicable(), target.applicable())
                || !Objects.equals(before.critical(), target.critical())
                || !Objects.equals(before.practiceId(), target.practiceId())
                || !Objects.equals(before.isCritical(), target.isCritical())) {
            return Decision.ELIGIBILITY_CHANGED;
        }
        if (predecessorReleaseId == null || approval == null
                || !predecessorReleaseId.equals(approval.predecessorReleaseId())
                || !approval.contents().contains(new ApprovedContent(before.id(), before.hash()))) {
            return Decision.MISSING_APPROVAL;
        }
        return Decision.REUSE;
    }
}
