package com.dts.dts_learning_intelligence.config;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

import com.dts.dts_learning_intelligence.assessment.policy.AssessmentPolicy;
import com.dts.dts_learning_intelligence.ingestion.SimulationSourceHashes;
import com.dts.dts_learning_intelligence.recommendation.RecommendationPolicy;
import com.dts.dts_learning_intelligence.review.ReviewPolicy;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@Profile("local")
@ConditionalOnProperty(name = {"dts.simulation-recommendations.enabled", "dts.simulation-recommendations.seed-local-policies"}, havingValue = "true")
public class LocalSimulationPolicyBootstrap implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(LocalSimulationPolicyBootstrap.class);
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private static final String VERSION = "local-simulation-v21";
    private static final UUID CREATOR = UUID.fromString("02a694f7-e4a0-499e-9282-368c2a35f512");
    private static final UUID APPROVER = UUID.fromString("54e05883-e91d-4c77-b84a-47cf485fc1a6");
    private final JdbcTemplate jdbc;

    public LocalSimulationPolicyBootstrap(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void run(ApplicationArguments args) throws Exception {
        var releases = jdbc.query("""
                SELECT id,source_hash,bank_version,scoring_version
                FROM learning_intelligence.knowledge_release WHERE domain='SIMULATION' AND status='PUBLISHED'
                """, (rs, row) -> SimulationSourceHashes.manifestFor(
                rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4)).isPresent());
        if (releases.stream().noneMatch(Boolean::booleanValue)) {
            LOG.warn("Local simulation policies were not seeded: no verified published simulation release.");
            return;
        }

        var policies = Map.of("ASSESSMENT", AssessmentPolicy.fixtureV21(),
                "RECOMMENDATION", RecommendationPolicy.fixtureV21(), "REVIEW", ReviewPolicy.fixtureV21());
        for (var entry : policies.entrySet()) {
            String type = entry.getKey();
            byte[] canonical = JSON.writeValueAsBytes(JSON.convertValue(entry.getValue(), Object.class));
            String checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
            jdbc.update("""
                    INSERT INTO learning_intelligence.learning_policy
                        (id,domain,policy_type,version,parameters,checksum,status,created_by,approved_by,approved_at,activated_at)
                    SELECT ?, 'SIMULATION', ?, ?, ?::jsonb, ?, 'ACTIVE', ?, ?, now(), now()
                    WHERE NOT EXISTS (
                        SELECT 1 FROM learning_intelligence.learning_policy
                        WHERE domain='SIMULATION' AND policy_type=? AND status='ACTIVE'
                    )
                    ON CONFLICT DO NOTHING
                    """, UUID.nameUUIDFromBytes((VERSION + ":" + type).getBytes(StandardCharsets.UTF_8)), type, VERSION,
                    new String(canonical, StandardCharsets.UTF_8), checksum, CREATOR, APPROVER, type);
        }
        var active = jdbc.queryForList("""
                SELECT policy_type FROM learning_intelligence.learning_policy
                WHERE domain='SIMULATION' AND status='ACTIVE' ORDER BY policy_type
                """, String.class);
        if (active.containsAll(policies.keySet())) {
            LOG.info("Local simulation policies ready: {}", active);
        } else {
            LOG.warn("Local simulation policies are incomplete: {}", active);
        }
    }
}
