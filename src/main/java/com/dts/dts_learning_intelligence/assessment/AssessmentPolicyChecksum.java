package com.dts.dts_learning_intelligence.assessment;

import com.dts.dts_learning_intelligence.assessment.policy.AssessmentPolicy;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

final class AssessmentPolicyChecksum {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    private AssessmentPolicyChecksum() {}

    static AssessmentPolicy read(String parameters, String checksum) {
        try {
            AssessmentPolicy policy = JSON.readValue(parameters,AssessmentPolicy.class);
            if (!hash(policy).equals(checksum)) throw new IllegalStateException("Assessment policy checksum differs");
            return policy;
        } catch (JsonProcessingException | IllegalArgumentException e) {
            throw new IllegalStateException("Invalid Assessment policy",e);
        }
    }

    static String hash(AssessmentPolicy policy) {
        return digest(JSON.convertValue(policy,Object.class));
    }

    static String digest(Object value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(value)));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Could not checksum assessment data",e);
        }
    }
}
