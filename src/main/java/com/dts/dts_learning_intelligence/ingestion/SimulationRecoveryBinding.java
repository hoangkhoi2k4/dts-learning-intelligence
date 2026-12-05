package com.dts.dts_learning_intelligence.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Objects;
import java.util.UUID;

/** Immutable Practice binding from a server-owned execution item. */
public record SimulationRecoveryBinding(UUID learner, UUID attempt, UUID scenario, String license, String bank,
                                 String scoring, String manifestHash, String catalogHash) {
    public SimulationRecoveryBinding {
        Objects.requireNonNull(learner);
        Objects.requireNonNull(attempt);
        Objects.requireNonNull(scenario);
        Objects.requireNonNull(license);
        Objects.requireNonNull(bank);
        Objects.requireNonNull(scoring);
        if (manifestHash == null || !manifestHash.matches("[0-9a-f]{64}")
                || catalogHash == null || !catalogHash.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Invalid simulation source hash");
        }
    }

    String resultKey() {
        return "simulation-attempt:" + attempt;
    }

    void verify(JsonNode result, String eventType) {
        var items = result.path("items");
        if (!"RESULT_FINALIZED".equals(eventType) || !"FINALIZE".equals(result.path("operation").asText())
                || !"SIMULATION".equals(result.path("domain").asText())
                || !"SIMULATION_ATTEMPT".equals(result.path("sourceType").asText())
                || !resultKey().equals(result.path("resultKey").asText())
                || !learner.toString().equals(result.path("userId").asText())
                || !attempt.toString().equals(result.path("sourceSessionId").asText())
                || !license.equals(result.path("licenseClass").asText())
                || !bank.equals(result.path("bankVersion").asText())
                || !scoring.equals(result.path("scoringVersion").asText())
                || !manifestHash.equals(result.path("manifestSha256").asText())
                || !items.isArray() || items.size()!=1) {
            throw new IllegalArgumentException("Simulation result source binding mismatch");
        }
        var item = items.get(0);
        var facts = SimulationResultFacts.read(result,item,resultKey(),1,false);
        if (!scenario.equals(facts.scenario())
                || !"DTS_CATALOG_SNAPSHOT_SHA256_V1_CANDIDATE".equals(item.path("catalogHashSchema").asText())
                || !catalogHash.equals(item.path("catalogContentHash").asText())) {
            throw new IllegalArgumentException("Simulation result scenario proof mismatch");
        }
    }
}
