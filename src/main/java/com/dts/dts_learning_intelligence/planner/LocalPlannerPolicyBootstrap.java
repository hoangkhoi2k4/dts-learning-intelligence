package com.dts.dts_learning_intelligence.planner;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@Profile("local")
@ConditionalOnProperty(name = {"dts.study-planner.enabled", "dts.study-planner.seed-local-policy"}, havingValue = "true")
public class LocalPlannerPolicyBootstrap implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(LocalPlannerPolicyBootstrap.class);
    private static final UUID POLICY_ID = UUID.fromString("284f5548-106f-4024-87de-3bec31a2c748");
    private static final UUID LOCAL_BOOTSTRAP_ACTOR = UUID.fromString("b1f798be-e89d-4c81-9175-7eaaa6fbc3c4");
    private static final String VERSION = "local-planner-v1";
    private static final String PARAMETERS = """
            {"maximumDailyMinutes":120,"maximumItems":6,"minimumDailyMinutes":5}
            """.strip();
    private static final String CHECKSUM = "36a7e7ffaafe4ccd528a1b46508f48a5ab51fdb59cba11cbba0425469893b125";

    private final JdbcTemplate jdbc;

    public LocalPlannerPolicyBootstrap(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        StudyPlannerPolicy.read(PARAMETERS, CHECKSUM);
        int inserted = jdbc.update("""
                INSERT INTO learning_intelligence.learning_policy
                    (id,domain,policy_type,version,parameters,checksum,status,created_by,approved_by,approved_at,activated_at)
                SELECT ?, 'COMMON', 'PLANNER', ?, ?::jsonb, ?, 'ACTIVE', ?, ?, now(), now()
                WHERE NOT EXISTS (
                    SELECT 1 FROM learning_intelligence.learning_policy
                    WHERE domain='COMMON' AND policy_type='PLANNER' AND status='ACTIVE'
                )
                ON CONFLICT DO NOTHING
                """, POLICY_ID, VERSION, PARAMETERS, CHECKSUM, LOCAL_BOOTSTRAP_ACTOR, LOCAL_BOOTSTRAP_ACTOR);

        var active = jdbc.query("""
                SELECT version, parameters::text, checksum
                FROM learning_intelligence.learning_policy
                WHERE domain='COMMON' AND policy_type='PLANNER' AND status='ACTIVE'
                """, (rs, row) -> new Policy(rs.getString(1), rs.getString(2), rs.getString(3)));
        if (active.size() != 1) {
            LOG.warn("No active local study planner policy. An archived local policy may need operator review.");
            return;
        }
        var policy = active.get(0);
        StudyPlannerPolicy.read(policy.parameters(), policy.checksum());
        LOG.info("Local study planner policy ready: {} ({})", policy.version(), inserted > 0 ? "created" : "existing");
    }

    private record Policy(String version, String parameters, String checksum) {}
}
