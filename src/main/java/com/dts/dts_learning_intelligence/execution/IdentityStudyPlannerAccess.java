package com.dts.dts_learning_intelligence.execution;

import com.dts.dts_learning_intelligence.ingestion.SimulationSourceHashes;
import com.dts.dts_learning_intelligence.planner.StudyPlannerAccess;
import com.dts.dts_learning_intelligence.security.JwtAccessVerifier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Set;
import java.util.UUID;

@Component
@ConditionalOnProperty(prefix="dts.study-planner",name="enabled",havingValue="true")
public class IdentityStudyPlannerAccess implements StudyPlannerAccess {
    private final IdentityLearningAccessClient identity;
    private final JdbcTemplate jdbc;
    private final ObjectProvider<SimulationPracticeSource> sources;

    public IdentityStudyPlannerAccess(JwtAccessVerifier verifier,JdbcTemplate jdbc,ObjectProvider<SimulationPracticeSource> sources,
            @Value("${dts.theory-access.identity-origin}") URI identityOrigin,
            @Value("${dts.theory-access.service-username}") String serviceUsername,
            @Value("${dts.theory-access.service-password}") String servicePassword) {
        this.identity=new IdentityLearningAccessClient(identityOrigin,verifier,serviceUsername,servicePassword);
        this.jdbc=jdbc;
        this.sources=sources;
    }

    @Override
    public boolean canPlan(UUID learner,String license,String authorization) {
        return identity.authorizedLearner(learner,license,authorization,Set.of("practice:read"));
    }

    @Override
    public boolean simulationReady(UUID learner,String license,String authorization) {
        var source=sources.getIfAvailable();
        if (source==null) return false;
        var rows=jdbc.query("""
                SELECT kr.id,kr.source_hash,kr.bank_version,kr.scoring_version
                FROM learning_intelligence.knowledge_release kr
                WHERE kr.status='PUBLISHED' AND kr.domain='SIMULATION'
                ORDER BY kr.id
                """,(r,n) -> new Scope(r.getObject(1,UUID.class),r.getString(2),r.getString(3),r.getString(4))).stream()
                .filter(row -> SimulationSourceHashes.manifestFor(row.release(),row.hash(),row.bank(),row.scoring()).isPresent())
                .toList();
        if (rows.size()!=1) return false;
        var scope=rows.get(0);
        var manifest=SimulationSourceHashes.manifestFor(scope.release(),scope.hash(),scope.bank(),scope.scoring());
        if (manifest.isEmpty()) return false;
        try {
            source.verify(learner,license,authorization,scope.bank(),scope.scoring(),manifest.get(),Set.of());
            return true;
        } catch (IllegalStateException unavailable) {
            if (!"SIMULATION_SOURCE_UNAVAILABLE".equals(unavailable.getMessage())) throw unavailable;
            return false;
        }
    }

    private record Scope(UUID release,String hash,String bank,String scoring) {}
}
