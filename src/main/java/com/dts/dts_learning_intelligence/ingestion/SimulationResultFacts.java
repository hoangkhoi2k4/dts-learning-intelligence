package com.dts.dts_learning_intelligence.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.UUID;

import static com.dts.dts_learning_intelligence.ingestion.LearningResultEnvelopeManifest.*;

record SimulationResultFacts(UUID scenario, int number, int score, boolean recorded, Integer response,
                             int duration, String reaction, String hash, String snapshot) {
    static SimulationResultFacts read(JsonNode root, JsonNode item, String sessionKey, int position, boolean exam) {
        String expected = sessionKey + (exam ? ":position:" + position : "");
        check(item.path("sourceOutcomeKey").asText().equals(expected) && integer(item,"position") == position
                && integer(item,"sourceRevision") == 1 && "UPSERT".equals(item.path("operation").asText())
                && "UNKNOWN".equals(item.path("independence").asText())
                && "PRACTICE_SIMULATION_SNAPSHOT_V1".equals(item.path("sourceContentHashSchema").asText())
                && root.path("occurredAt").equals(item.path("finalizedAt")), "SIMULATION_ITEM_IDENTITY_MISMATCH");
        String id = item.path("scenarioId").asText();
        UUID scenario;
        try {
            scenario = UUID.fromString(id);
        } catch (IllegalArgumentException invalid) {
            throw new TheoryExamResultManifest.Rejected("SIMULATION_SCENARIO_ID_INVALID");
        }
        int number = integer(item,"scenarioNumber"), score = integer(item,"score"), duration = integer(item,"durationMs");
        check(scenario.toString().equals(id) && !new UUID(0,0).equals(scenario)
                && number > 0 && score >= 0 && score <= 5 && duration > 0, "SIMULATION_SCORE_OR_ID_INVALID");
        check(item.path("responseRecorded").isBoolean(), "SIMULATION_RESPONSE_FLAG_REQUIRED");
        boolean recorded = item.path("responseRecorded").booleanValue();
        Integer response = item.path("responseMs").isNull() ? null : integer(item,"responseMs");
        check(recorded == (response != null) && (!recorded || response >= 0 && response <= duration),
                "SIMULATION_RESPONSE_CONFLICT");
        JsonNode timeline = item.path("scoringTimeline");
        int[] boundary = {integer(timeline,"t5StartMs"),integer(timeline,"t4StartMs"),
                integer(timeline,"t3StartMs"),integer(timeline,"t2StartMs"),
                integer(timeline,"t1StartMs"),integer(timeline,"t0EndMs")};
        check(boundary[0] >= 0 && boundary[5] <= duration, "SIMULATION_TIMELINE_INVALID");
        for (int n = 1; n < 6; n++) check(boundary[n] > boundary[n-1], "SIMULATION_TIMELINE_INVALID");
        String reaction = response == null ? "NO_RESPONSE" : response < boundary[0] ? "EARLY"
                : response > boundary[5] ? "LATE" : "IN_WINDOW";
        if ("IN_WINDOW".equals(reaction)) {
            // Check the source fact against its pinned interval. The source score is preserved.
            check(score > 0, "SIMULATION_SCORE_TIMELINE_CONFLICT");
            int index = 5 - score;
            check(response >= boundary[index] && (index == 4 ? response <= boundary[5] : response < boundary[index+1]),
                    "SIMULATION_SCORE_TIMELINE_CONFLICT");
        } else {
            check(score == 0, "SIMULATION_SCORE_TIMELINE_CONFLICT");
        }
        var scoringSnapshot = JSON.createObjectNode();
        scoringSnapshot.put("manifestSha256", sha(root,"manifestSha256"));
        scoringSnapshot.put("scoringVersion", root.path("scoringVersion").asText());
        scoringSnapshot.set("scoringTimeline", timeline);
        if (item.has("catalogHashSchema") || item.has("catalogContentHash")) {
            check("DTS_CATALOG_SNAPSHOT_SHA256_V1_CANDIDATE".equals(item.path("catalogHashSchema").asText()),
                    "SIMULATION_CATALOG_HASH_SCHEMA_UNSUPPORTED");
            scoringSnapshot.put("catalogHashSchema", item.path("catalogHashSchema").asText());
            scoringSnapshot.put("catalogContentHash", sha(item, "catalogContentHash"));
        }
        return new SimulationResultFacts(scenario,number,score,recorded,response,duration,reaction,
                sha(item,"sourceContentHash"),scoringSnapshot.toString());
    }
}
