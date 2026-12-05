package com.dts.dts_learning_intelligence.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.HashSet;

final class LearningResultEnvelopeManifest {
    static final ObjectMapper JSON = new ObjectMapper();

    private LearningResultEnvelopeManifest() {}

    static String verify(JsonNode root) throws IOException {
        var manifest = root.path("manifest");
        var items = root.path("items");
        var keys = manifest.path("items");
        var count = manifest.path("expectedCount");
        check(items.isArray() && keys.isArray() && !items.isEmpty() && items.size() == keys.size()
                && count.isIntegralNumber() && count.canConvertToInt() && count.intValue() == items.size(),
                "MANIFEST_ITEM_COUNT_MISMATCH");
        var canonical = JSON.createObjectNode();
        canonical.put("expectedCount", items.size());
        canonical.set("items", keys);
        String digest = hash(canonical);
        check(digest.equals(manifest.path("checksum").asText()), "MANIFEST_HASH_MISMATCH");
        var seen = new HashSet<String>();
        for (int index = 0; index < items.size(); index++) {
            var item = items.get(index);
            var key = keys.get(index);
            check(seen.add(item.path("sourceOutcomeKey").asText())
                    && item.path("sourceOutcomeKey").equals(key.path("sourceOutcomeKey"))
                    && item.path("sourceRevision").equals(key.path("sourceRevision"))
                    && hash(item).equals(key.path("itemHash").asText()), "MANIFEST_ITEM_HASH_MISMATCH");
        }
        return digest;
    }

    static String hash(JsonNode node) throws IOException {
        return LearningEventEnvelope.fingerprint(JSON.writeValueAsString(node));
    }

    static int integer(JsonNode root, String name) {
        JsonNode n = root.path(name);
        check(n.isIntegralNumber() && n.canConvertToInt(), "INVALID_" + name);
        return n.intValue();
    }

    static String sha(JsonNode root, String name) {
        String s = root.path(name).asText();
        check(s.matches("[0-9a-f]{64}"), "INVALID_" + name);
        return s;
    }

    static void check(boolean valid, String code) {
        if (!valid) throw new TheoryExamResultManifest.Rejected(code);
    }
}
