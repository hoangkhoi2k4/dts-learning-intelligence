package com.dts.dts_learning_intelligence.assessment;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.UUID;

@Service
public class LearnerProfileSnapshots {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private final JdbcTemplate jdbc;

    public LearnerProfileSnapshots(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Snapshot(UUID id, String checksum) {}

    /** Capture a ready revision explicitly when a proposal or audit milestone needs it. */
    @Transactional
    public Snapshot capture(UUID userId, UUID profileId, long revision) {
        var profile = jdbc.query("""
                SELECT revision,source_watermark,as_of_at,projection_status
                FROM learning_intelligence.learner_profile
                WHERE id=? AND user_id=? FOR SHARE
                """, (rs,n) -> new Profile(rs.getLong("revision"),rs.getLong("source_watermark"),
                rs.getObject("as_of_at",OffsetDateTime.class),rs.getString("projection_status")),
                profileId,userId).stream().findFirst().orElseThrow(
                        () -> new IllegalArgumentException("Unknown learner profile"));
        var existing = jdbc.query("""
                SELECT id,checksum FROM learning_intelligence.profile_snapshot WHERE profile_id=? AND revision=?
                """,(rs,n) -> new Snapshot(rs.getObject("id",UUID.class),rs.getString("checksum")),
                profileId,revision).stream().findFirst().orElse(null);
        if (existing != null) return existing;
        if (profile.revision() != revision || !"READY".equals(profile.status())) {
            throw new IllegalStateException("Requested profile revision is not ready");
        }
        jdbc.execute("SET LOCAL TIME ZONE 'UTC'");
        String dto = jdbc.queryForObject("""
                SELECT jsonb_build_object(
                    'schemaVersion',1,'profileId',p.id,'releaseId',p.release_id,
                    'assessmentPolicyId',p.assessment_policy_id,'scopeType',p.scope_type,
                    'licenseClass',p.license_class,'revision',p.revision,'sourceWatermark',p.source_watermark,
                    'asOf',p.as_of_at,'projectionStatus',p.projection_status,
                    'skills',coalesce((SELECT jsonb_agg(to_jsonb(s) - 'profile_id' - 'release_id' ORDER BY s.skill_id)
                        FROM learning_intelligence.learner_skill_profile s WHERE s.profile_id=p.id),'[]'::jsonb)
                )::text
                FROM learning_intelligence.learner_profile p WHERE p.id=?
                """,String.class,profileId);
        String checksum = checksum(dto);
        jdbc.update("""
                INSERT INTO learning_intelligence.profile_snapshot
                    (id,profile_id,revision,source_watermark,as_of_at,metrics,checksum)
                VALUES (?,?,?,?,?,?::jsonb,?) ON CONFLICT (profile_id,revision) DO NOTHING
                """,UUID.randomUUID(),profileId,revision,profile.watermark(),profile.asOf(),dto,checksum);
        var stored = jdbc.queryForObject("""
                SELECT id,checksum FROM learning_intelligence.profile_snapshot WHERE profile_id=? AND revision=?
                """,(rs,n) -> new Snapshot(rs.getObject("id",UUID.class),rs.getString("checksum")),
                profileId,revision);
        if (!checksum.equals(stored.checksum())) {
            throw new IllegalStateException("Snapshot checksum differs for the same revision");
        }
        return stored;
    }

    private static String checksum(String json) {
        try {
            return AssessmentPolicyChecksum.digest(JSON.readValue(json,Object.class));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not parse profile snapshot",e);
        }
    }

    private record Profile(long revision, long watermark, OffsetDateTime asOf, String status) {}
}
