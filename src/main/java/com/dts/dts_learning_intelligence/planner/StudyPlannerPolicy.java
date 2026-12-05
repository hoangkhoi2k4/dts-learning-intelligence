package com.dts.dts_learning_intelligence.planner;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

record StudyPlannerPolicy(int minimumDailyMinutes,int maximumDailyMinutes,int maximumItems) {
    private static final ObjectMapper JSON=new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    StudyPlannerPolicy {
        if (minimumDailyMinutes<1 || maximumDailyMinutes<minimumDailyMinutes || maximumDailyMinutes>240
                || maximumItems<1 || maximumItems>20) {
            throw new IllegalArgumentException("Invalid Planner policy");
        }
    }

    static StudyPlannerPolicy read(String raw,String expected) {
        try {
            var policy=JSON.readValue(raw,StudyPlannerPolicy.class);
            var canonical=JSON.writeValueAsBytes(JSON.convertValue(policy,Object.class));
            if (!HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical)).equals(expected)) {
                throw new IllegalStateException("PLANNER_POLICY_INVALID");
            }
            return policy;
        } catch (JsonProcessingException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("PLANNER_POLICY_INVALID",ex);
        }
    }
}
