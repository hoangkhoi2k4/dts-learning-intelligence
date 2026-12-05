package com.dts.dts_learning_intelligence.ingestion;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

record LearningEventEnvelope(String source, UUID eventId, String eventType, int schemaVersion,
                              Instant occurredAt, String canonicalPayload, String payloadHash) {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private static final Pattern CODE = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,63}");
    private static final int MAX_ENVELOPE_LENGTH = 1_048_576;

    static LearningEventEnvelope parse(String message, String expectedSource) throws IOException {
        require(message != null && message.length() <= MAX_ENVELOPE_LENGTH, "INVALID_ENVELOPE_SIZE");
        JsonNode tree = JSON.readTree(message);
        require(tree != null && tree.isObject(), "INVALID_ENVELOPE");
        ObjectNode root = (ObjectNode) tree;
        String source = requiredText(root, "sourceService", 64);
        require(CODE.matcher(source).matches() && expectedSource.equals(source), "UNEXPECTED_SOURCE");
        UUID eventId = requiredUuid(root, "eventId");
        requiredUuid(root, "userId");
        requiredUuid(root, "sourceSessionId");
        String type = requiredText(root, "eventType", 64);
        require(CODE.matcher(type).matches(), "INVALID_EVENT_TYPE");
        JsonNode version = root.path("schemaVersion");
        require(version.isIntegralNumber() && version.canConvertToInt() && version.intValue() == 2,
                "UNSUPPORTED_SCHEMA_VERSION");
        Instant occurredAt = timestamp(root, "occurredAt");
        root.put("occurredAt", occurredAt.toString());
        requiredText(root, "licenseClass", 16);
        String domain = requiredText(root, "domain", 16);
        require("THEORY".equals(domain) || "SIMULATION".equals(domain), "INVALID_DOMAIN");
        requiredText(root, "bankVersion", 64);
        requiredText(root, "resultKey", 255);
        requiredText(root, "sourceType", 40);
        JsonNode items = root.path("items");
        require(items.isArray() && !items.isEmpty(), "INVALID_ITEMS");
        require(root.path("manifest").isObject(), "MISSING_MANIFEST");
        for (JsonNode item : items) {
            require(item.isObject(), "INVALID_ITEM");
            requiredText(item, "sourceOutcomeKey", 255);
            JsonNode revision = item.path("sourceRevision");
            require(revision.isIntegralNumber() && revision.canConvertToLong() && revision.longValue() > 0,
                    "INVALID_SOURCE_REVISION");
            ((ObjectNode) item).put("finalizedAt", timestamp(item, "finalizedAt").toString());
        }
        String canonical = JSON.writeValueAsString(canonicalize(root));
        return new LearningEventEnvelope(source, eventId, type, version.intValue(), occurredAt, canonical,
                fingerprint(canonical));
    }

    private static JsonNode canonicalize(JsonNode node) {
        if (node.isObject()) {
            var sorted = new TreeMap<String, JsonNode>();
            node.fields().forEachRemaining(field -> sorted.put(field.getKey(), field.getValue()));
            ObjectNode result = JSON.createObjectNode();
            sorted.forEach((key, value) -> {
                validateString(key);
                result.set(key, canonicalize(value));
            });
            return result;
        }
        if (node.isArray()) {
            ArrayNode result = JSON.createArrayNode();
            node.forEach(child -> result.add(canonicalize(child)));
            return result;
        }
        if (node.isFloatingPointNumber()) {
            var number = node.decimalValue().stripTrailingZeros();
            require(Math.abs((long) number.scale()) <= 100 && number.precision() <= 100,
                    "INVALID_NUMBER_PRECISION");
            return number.scale() <= 0 ? JSON.getNodeFactory().numberNode(number.toBigIntegerExact())
                    : JSON.getNodeFactory().numberNode(number);
        }
        if (node.isTextual()) validateString(node.textValue());
        return node;
    }

    private static void validateString(String value) {
        require(value.indexOf(0) < 0 && StandardCharsets.UTF_8.newEncoder().canEncode(value), "INVALID_TEXT_ENCODING");
    }

    private static String requiredText(JsonNode node, String field, int max) {
        JsonNode value = node.path(field);
        require(value.isTextual() && !value.textValue().isBlank() && value.textValue().length() <= max
                && value.textValue().equals(value.textValue().strip()), "INVALID_FIELD:" + field);
        return value.textValue();
    }

    private static UUID requiredUuid(JsonNode node, String field) {
        String text = requiredText(node, field, 36);
        try {
            UUID value = UUID.fromString(text);
            require(value.toString().equals(text) && !new UUID(0, 0).equals(value), "INVALID_FIELD:" + field);
            return value;
        } catch (IllegalArgumentException error) {
            throw new Rejected("INVALID_FIELD:" + field);
        }
    }

    private static Instant timestamp(JsonNode node, String field) {
        try {
            String value = requiredText(node, field, 64);
            // PostgreSQL timestamptz accepts a wider range; the envelope uses four-digit years.
            require(value.length() >= 20 && value.charAt(4) == '-', "INVALID_FIELD:" + field);
            return Instant.parse(value);
        } catch (DateTimeParseException error) {
            throw new Rejected("INVALID_FIELD:" + field);
        }
    }

    static String fingerprint(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    private static void require(boolean valid, String reason) {
        if (!valid) throw new Rejected(reason);
    }

    static final class Rejected extends IllegalArgumentException {
        Rejected(String reason) {
            super(reason);
        }
    }
}
