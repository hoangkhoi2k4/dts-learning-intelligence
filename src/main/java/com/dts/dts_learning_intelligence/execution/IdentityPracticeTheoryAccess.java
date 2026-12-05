package com.dts.dts_learning_intelligence.execution;

import com.dts.dts_learning_intelligence.ingestion.ApprovedTheorySourceHashes;
import com.dts.dts_learning_intelligence.recommendation.PracticeAdaptiveTheoryClient;
import com.dts.dts_learning_intelligence.recommendation.PracticeTheoryCatalogClient;
import com.dts.dts_learning_intelligence.recommendation.TheoryRecommendationCatalog;
import com.dts.dts_learning_intelligence.security.JwtAccessVerifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClientException;

import java.net.URI;
import java.time.Instant;
import java.util.HashMap;
import java.util.UUID;

@Component
@ConditionalOnProperty(name={"dts.theory-access.enabled","dts.practice.adaptive-theory.enabled",
        "dts.practice.catalog-proof.enabled","dts.theory-source-hashes.enabled"},havingValue="true")
public class IdentityPracticeTheoryAccess implements TheoryExecutionAccess,TheoryRecommendationCatalog {
    private final IdentityLearningAccessClient identity;
    private final PracticeAdaptiveTheoryClient sessions;
    private final PracticeTheoryCatalogClient catalog;
    private final ApprovedTheorySourceHashes hashes;
    private final JdbcTemplate jdbc;
    private final String bank;

    public IdentityPracticeTheoryAccess(JwtAccessVerifier verifier,PracticeAdaptiveTheoryClient sessions,
            PracticeTheoryCatalogClient catalog,ApprovedTheorySourceHashes hashes,JdbcTemplate jdbc,
            @Value("${dts.theory-access.identity-origin}") URI origin,
            @Value("${dts.theory-access.service-username}") String username,
            @Value("${dts.theory-access.service-password}") String password,
            @Value("${dts.learner-profile.theory-bank}") String bank) {
        if (bank.isBlank() || bank.length()>64) throw new IllegalArgumentException("Invalid Theory bank");
        identity=new IdentityLearningAccessClient(origin,verifier,username,password);
        this.sessions=sessions;
        this.catalog=catalog;
        this.hashes=hashes;
        this.jdbc=jdbc;
        this.bank=bank;
    }

    @Override
    public Grant authorize(UUID learner,String license,String authorization) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Source access must be verified outside the database transaction");
        }
        if (learner==null || license==null || !license.matches("[A-Z0-9]{1,8}")) return null;
        String token=identity.authorize(learner,license,authorization);
        if (token==null) return null;
        try {
            return sessions.supports(bank,token) ? new Grant(learner,license,token,token) : null;
        } catch (RestClientException | IllegalStateException unavailable) {
            return null;
        }
    }

    @Override
    public Snapshot verify(UUID user,String license,String bankVersion) {
        return null; // This runtime adapter requires a signed learner token.
    }

    @Override
    public Snapshot verify(UUID user,String license,String bankVersion,String authorization) {
        if (!bank.equals(bankVersion)) return null;
        var grant=authorize(user,license,authorization);
        if (grant==null) return null;
        PracticeTheoryCatalogClient.Proof source;
        try {
            source=catalog.read(bank,license,grant.catalogToken());
        } catch (RestClientException | PracticeTheoryCatalogClient.Rejected unavailable) {
            return null;
        }
        var liveItems=new HashMap<UUID,PracticeTheoryCatalogClient.Item>();
        for (var item : source.items()) liveItems.put(item.contentId(),item);
        var verified=new HashMap<UUID,Content>();
        jdbc.query("""
                SELECT r.id AS release_id,r.source_hash,m.source_content_id,m.practice_question_id,
                       m.source_number,m.content_version,m.source_content_hash
                FROM learning_intelligence.knowledge_release r
                JOIN learning_intelligence.content_mapping m ON m.release_id=r.id
                WHERE r.domain='THEORY' AND r.status='PUBLISHED' AND r.bank_version=?
                  AND m.practice_question_id IS NOT NULL AND jsonb_exists(m.applicable_licenses,?)
                """,row -> {
            UUID id=row.getObject("source_content_id",UUID.class);
            var item=liveItems.get(id);
            if (item==null || row.getInt("practice_question_id")!=item.practiceId()
                    || row.getInt("source_number")!=item.sourceNumber()
                    || !Integer.toString(item.contentVersion()).equals(row.getString("content_version"))) return;
            var binding=hashes.expectedPracticeContent(row.getObject("release_id",UUID.class),row.getString("source_hash"),
                    bank,license,id,item.practiceId(),item.sourceNumber(),Integer.toString(item.contentVersion()),
                    row.getString("source_content_hash"));
            binding.filter(pair -> pair.practiceHash().equals(item.sourceHash()))
                    .ifPresent(pair -> verified.put(id,new Content(item.practiceId(),pair.catalogHash())));
        },bank,license);
        return new Snapshot(user,license,bank,true,Instant.parse(source.observedAt()),verified);
    }
}
