package com.dts.dts_learning_intelligence.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

record TheoryExamResultManifest(String source, String resultKey, UUID userId, UUID sessionId,
                                String bank, String license, String timezone, Instant finalizedAt,
                                String manifestHash, String expectedKeys, List<Item> items) {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Set<String> LICENSES = Set.of(
            "A1","A","B1","B","C1","C","D1","D2","D","BE","C1E","CE","D1E","D2E","DE");
    private static final Set<String> OUTCOMES = Set.of("CORRECT","INCORRECT","UNANSWERED");

    record Item(String key, String outcomeHash, UUID contentId, int sourceNumber, int practiceId,
                String sourceHash, String outcome) {}

    static TheoryExamResultManifest verify(LearningEventEnvelope envelope) throws IOException {
        JsonNode root = JSON.readTree(envelope.canonicalPayload());
        require("dts-practice".equals(envelope.source()) && "RESULT_FINALIZED".equals(envelope.eventType())
                && "THEORY".equals(root.path("domain").asText()) && "THEORY_EXAM".equals(root.path("sourceType").asText())
                && "FINALIZE".equals(root.path("operation").asText()), "RESULT_TYPE_UNSUPPORTED");
        UUID user = uuid(root, "userId"), session = uuid(root, "sourceSessionId");
        String key = root.path("resultKey").asText();
        require(("theory-exam:" + session).equals(key), "RESULT_KEY_MISMATCH");
        String bank = root.path("bankVersion").asText(), license = root.path("licenseClass").asText();
        require(LICENSES.contains(license), "RESULT_LICENSE_INVALID");
        String timezone = timezone(root.path("learningTimezone"));

        JsonNode manifest = root.path("manifest"), items = root.path("items"), keys = manifest.path("items");
        JsonNode count = manifest.path("expectedCount");
        require(items.isArray() && keys.isArray() && count.isIntegralNumber() && count.canConvertToInt()
                && items.size() == count.intValue() && items.size() == keys.size() && !items.isEmpty(),
                "MANIFEST_ITEM_COUNT_MISMATCH");
        String manifestHash = hash(manifest.path("checksum"), "MANIFEST_HASH_INVALID");
        var covered = JSON.createObjectNode();
        covered.put("expectedCount", count.intValue());
        covered.set("items", keys);
        require(hashOf(covered).equals(manifestHash), "MANIFEST_HASH_MISMATCH");

        var verified = new ArrayList<Item>();
        Set<Integer> practiceIds = new HashSet<>();
        Set<Integer> numbers = new HashSet<>();
        Set<UUID> contentIds = new HashSet<>();
        for (int index = 0; index < items.size(); index++) {
            JsonNode item = items.get(index), expected = keys.get(index);
            require(item.path("sourceRevision").asLong() == 1 && "UPSERT".equals(item.path("operation").asText())
                    && envelope.occurredAt().toString().equals(item.path("finalizedAt").asText()),
                    "INITIAL_RESULT_REVISION_INVALID");
            int practiceId = number(item, "practiceQuestionId"), sourceNumber = number(item, "sourceQuestionId");
            UUID id = uuid(item, "contentBuilderQuestionId");
            require(practiceIds.add(practiceId) && numbers.add(sourceNumber) && contentIds.add(id),
                    "MANIFEST_DUPLICATE_ITEM");
            String outcomeKey = item.path("sourceOutcomeKey").asText();
            require((key + ":question:" + practiceId).equals(outcomeKey)
                    && item.path("sourceOutcomeKey").equals(expected.path("sourceOutcomeKey"))
                    && item.path("sourceRevision").equals(expected.path("sourceRevision")), "MANIFEST_ITEM_KEY_MISMATCH");
            String outcomeHash = hashOf(item);
            require(outcomeHash.equals(hash(expected.path("itemHash"), "MANIFEST_ITEM_HASH_INVALID")),
                    "MANIFEST_ITEM_HASH_MISMATCH");
            String sourceHash = hash(item.path("sourceContentHash"), "SOURCE_CONTENT_HASH_INVALID");
            require("PRACTICE_QUESTION_SNAPSHOT_V1".equals(item.path("sourceContentHashSchema").asText()),
                    "SOURCE_CONTENT_HASH_SCHEMA_UNSUPPORTED");
            require(item.path("contentVersion").isTextual()
                    && item.path("contentVersion").asText().matches("[1-9][0-9]{0,9}"), "CONTENT_VERSION_INVALID");
            String outcome = item.path("outcome").asText();
            require(OUTCOMES.contains(outcome), "THEORY_OUTCOME_INVALID");
            require("UNKNOWN".equals(item.path("independence").asText()), "INDEPENDENCE_UNSUPPORTED");
            verified.add(new Item(outcomeKey, outcomeHash, id, sourceNumber, practiceId, sourceHash, outcome));
        }
        return new TheoryExamResultManifest(envelope.source(), key, user, session, bank, license, timezone,
                envelope.occurredAt(), manifestHash, JSON.writeValueAsString(keys), List.copyOf(verified));
    }

    private static String hashOf(JsonNode node) throws IOException {
        // The Inbox canonicalizer has already sorted keys and normalized timestamps on these nodes.
        return LearningEventEnvelope.fingerprint(JSON.writeValueAsString(node));
    }

    private static String hash(JsonNode field, String code) {
        require(field.isTextual() && SHA256.matcher(field.asText()).matches(), code);
        return field.asText();
    }

    private static int number(JsonNode item, String field) {
        JsonNode number = item.path(field);
        require(number.isIntegralNumber() && number.canConvertToInt() && number.intValue() > 0, "SOURCE_NUMBER_INVALID");
        return number.intValue();
    }

    private static UUID uuid(JsonNode item, String field) {
        try {
            String text = item.path(field).asText();
            UUID id = UUID.fromString(text);
            require(id.toString().equals(text) && !new UUID(0,0).equals(id), "SOURCE_UUID_INVALID");
            return id;
        } catch (IllegalArgumentException e) {
            throw new Rejected("SOURCE_UUID_INVALID");
        }
    }

    private static String timezone(JsonNode field) {
        if (field.isMissingNode() || field.isNull()) return "Asia/Ho_Chi_Minh";
        require(field.isTextual() && field.asText().length() <= 64, "LEARNING_TIMEZONE_INVALID");
        try {
            String zone = field.asText();
            require(ZoneId.getAvailableZoneIds().contains(zone), "LEARNING_TIMEZONE_INVALID");
            return zone;
        } catch (DateTimeException e) {
            throw new Rejected("LEARNING_TIMEZONE_INVALID");
        }
    }

    private static void require(boolean accepted, String code) {
        if (!accepted) throw new Rejected(code);
    }

    static final class Rejected extends IllegalArgumentException {
        Rejected(String code) { super(code); }
    }
}
