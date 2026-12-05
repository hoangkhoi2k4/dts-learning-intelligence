package com.dts.dts_learning_intelligence.recommendation;

import com.dts.dts_learning_intelligence.ingestion.ApprovedTheorySourceHashes;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
@ConditionalOnProperty(name={"dts.theory-source-hashes.enabled","dts.practice.catalog-proof.enabled"},havingValue="true")
public class LockedTheoryPracticePreflight {
    private static final String PRACTICE_SCHEMA="PRACTICE_QUESTION_SNAPSHOT_V1";
    private final JdbcTemplate jdbc;
    private final ApprovedTheorySourceHashes approved;
    private final PracticeTheoryCatalogClient practice;

    public LockedTheoryPracticePreflight(JdbcTemplate jdbc,ApprovedTheorySourceHashes approved,
                                          PracticeTheoryCatalogClient practice) {
        this.jdbc=jdbc;
        this.approved=approved;
        this.practice=practice;
    }

    public record Item(int position,UUID contentId,int practiceId,int sourceNumber,
                       int contentVersion,String practiceHash) {}
    public record VerifiedOrder(UUID proposalId,UUID releaseId,String bankVersion,String licenseClass,
                                List<Item> items) {}

    /** The caller supplies the authenticated learner and a license confirmed by Practice or Identity. */
    public VerifiedOrder verify(UUID learner,UUID proposalId,String confirmedLicense,String catalogServiceToken) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Practice preflight requires no database transaction");
        }
        if (learner==null || proposalId==null || confirmedLicense==null || confirmedLicense.isBlank()) {
            throw new IllegalArgumentException("Missing recommendation scope");
        }
        var locked=load(learner,proposalId,confirmedLicense);
        if (locked.isEmpty()) throw new IllegalStateException("THEORY_PROPOSAL_NOT_STARTABLE");
        var first=locked.get(0);
        if (locked.size()!=first.itemCount()) throw new IllegalStateException("THEORY_PROPOSAL_INCOMPLETE");
        var expected=new ArrayList<PracticeTheoryCatalogClient.Expected>();
        for (int i=0;i<locked.size();i++) {
            var item=locked.get(i);
            if (item.position()!=i+1) throw new IllegalStateException("THEORY_PROPOSAL_INCOMPLETE");
            var source=approved.expectedPracticeContent(first.releaseId(),first.releaseHash(),first.bank(),
                    confirmedLicense,item.contentId(),item.practiceId(),item.sourceNumber(),item.version(),item.catalogHash())
                    .orElseThrow(() -> new IllegalStateException("LOCKED_CONTENT_UNVERIFIED"));
            expected.add(new PracticeTheoryCatalogClient.Expected(item.contentId(),item.practiceId(),
                    item.sourceNumber(),Integer.parseInt(source.contentVersion()),source.practiceHash()));
        }
        var sourceProof=practice.read(first.bank(),confirmedLicense,catalogServiceToken);
        var verified=practice.verifyOrdered(sourceProof,first.bank(),confirmedLicense,PRACTICE_SCHEMA,expected);
        if (!locked.equals(load(learner,proposalId,confirmedLicense))) {
            throw new IllegalStateException("THEORY_PROPOSAL_CHANGED");
        }
        var items=new ArrayList<Item>();
        for (int i=0;i<verified.size();i++) {
            var source=verified.get(i);
            items.add(new Item(i+1,source.contentId(),source.practiceId(),source.sourceNumber(),source.contentVersion(),source.sourceHash()));
        }
        return new VerifiedOrder(proposalId,first.releaseId(),first.bank(),confirmedLicense,List.copyOf(items));
    }

    private List<LockedItem> load(UUID learner,UUID proposalId,String license) {
        return jdbc.query("""
                SELECT r.id AS release_id,r.source_hash,r.bank_version,p.item_count,i.position,
                       m.source_content_id,m.practice_question_id,m.source_number,m.content_version,m.source_content_hash
                FROM learning_intelligence.recommendation p
                JOIN learning_intelligence.recommendation_item i ON i.recommendation_id=p.id
                JOIN learning_intelligence.profile_snapshot s ON s.id=p.profile_snapshot_id
                JOIN learning_intelligence.learner_profile profile ON profile.id=s.profile_id
                JOIN learning_intelligence.knowledge_release r ON r.id=profile.release_id
                JOIN learning_intelligence.content_mapping m ON m.id=i.mapping_id AND m.release_id=r.id
                JOIN learning_intelligence.skill skill ON skill.id=m.primary_skill_id AND skill.release_id=r.id
                JOIN learning_intelligence.learning_policy rp ON rp.id=p.policy_id
                JOIN learning_intelligence.learning_policy ap ON ap.id=profile.assessment_policy_id
                WHERE profile.user_id=? AND p.id=? AND p.license_class=?
                  AND profile.license_class=p.license_class AND profile.scope_type='LICENSE'
                  AND p.status='READY' AND p.expires_at>statement_timestamp()
                  AND r.domain='THEORY' AND r.status='PUBLISHED'
                  AND rp.domain=r.domain AND rp.policy_type='RECOMMENDATION' AND rp.status='ACTIVE'
                  AND ap.domain=r.domain AND ap.policy_type='ASSESSMENT' AND ap.status='ACTIVE'
                  AND profile.projection_status='READY' AND s.revision=profile.revision
                  AND s.source_watermark=profile.source_watermark
                  AND (profile.as_of_at AT TIME ZONE 'UTC')::date=(statement_timestamp() AT TIME ZONE 'UTC')::date
                  AND NOT EXISTS (SELECT 1 FROM learning_intelligence.learning_result_sync a
                                  WHERE a.user_id=profile.user_id AND a.status='APPLIED'
                                    AND a.domain='THEORY' AND a.license_class=profile.license_class
                                    AND a.bank_version=r.bank_version AND a.applied_seq>profile.source_watermark)
                  AND m.practice_question_id IS NOT NULL AND jsonb_exists(m.applicable_licenses,p.license_class)
                  AND skill.is_active AND NOT EXISTS (
                      SELECT 1 FROM learning_intelligence.skill child WHERE child.release_id=r.id AND child.parent_id=skill.id)
                ORDER BY i.position
                """,(row,n) -> new LockedItem(row.getObject("release_id",UUID.class),row.getString("source_hash"),
                row.getString("bank_version"),row.getInt("item_count"),row.getInt("position"),
                row.getObject("source_content_id",UUID.class),row.getInt("practice_question_id"),
                row.getInt("source_number"),row.getString("content_version"),row.getString("source_content_hash")),
                learner,proposalId,license);
    }

    record LockedItem(UUID releaseId,String releaseHash,String bank,int itemCount,int position,UUID contentId,
                      int practiceId,int sourceNumber,String version,String catalogHash) {}
}
