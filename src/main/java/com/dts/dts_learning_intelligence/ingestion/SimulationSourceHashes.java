package com.dts.dts_learning_intelligence.ingestion;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Component
@ConditionalOnProperty(prefix = "dts.simulation-source-hashes", name = "enabled", havingValue = "true")
public final class SimulationSourceHashes implements LearningContentHashVerifier {
    private static final String RESOURCE = "/knowledge/simulation-source-hashes.tsv";
    private static final String RESOURCE_HASH = "17b7287b3d821802b033ab8703f9ef0ed0797d8035e0b53dd80020d0f141bed7";
    private static final UUID RELEASE_ID = UUID.fromString("058743b8-3adf-51b5-8118-a1b6af9cf62c");
    private static final String RELEASE_HASH = "e36be5588bbad1ee2d1e49e5999c8222cbf09d67384d34fb661269cf61b77733";
    private static final String BANK = "dts-simulation-120-card01-v1";
    private static final String SCORING = "scoring-d8eada9126437bf16a624cbe7c27ccf95b69498d2c0838a9239bca622b78b658";
    private static final String MANIFEST = "5955014f0270fb44f3835b70d462dec8bed29789b608c78f8f68a53af0ccccca";
    private static final String PRACTICE_SCHEMA = "PRACTICE_SIMULATION_SNAPSHOT_V1";
    private static final String CATALOG_SCHEMA = "DTS_CATALOG_SNAPSHOT_SHA256_V1_CANDIDATE";
    private static final Set<String> VERIFIED_SOURCE_LICENSES = Set.of("B", "C1");

    private final Map<UUID, Row> rows;

    public SimulationSourceHashes() throws IOException {
        try (var input = SimulationSourceHashes.class.getResourceAsStream(RESOURCE)) {
            if (input == null) throw new IOException("Simulation hash resource missing");
            byte[] bytes = input.readNBytes(32_769);
            byte[] canonical = new String(bytes, StandardCharsets.US_ASCII).replace("\r\n", "\n")
                    .getBytes(StandardCharsets.US_ASCII);
            if (bytes.length > 32_768 || !RESOURCE_HASH.equals(sha256(canonical))) {
                throw new IOException("Simulation hash resource checksum differs");
            }
            rows = parse(canonical);
        }
    }

    /** Scope approved for the packaged source comparison. The caller checks the release state. */
    public static Optional<String> manifestFor(UUID release,String releaseHash,String bank,String scoring) {
        return RELEASE_ID.equals(release) && RELEASE_HASH.equals(releaseHash) && BANK.equals(bank) && SCORING.equals(scoring)
                ? Optional.of(MANIFEST) : Optional.empty();
    }

    public boolean catalogMatches(UUID release,UUID content,String catalogHash) {
        var row=content==null ? null : rows.get(content);
        return RELEASE_ID.equals(release) && row!=null && row.catalogHash().equals(catalogHash);
    }

    @Override
    public boolean supports(String domain) {
        return "SIMULATION".equals(domain);
    }

    @Override
    public boolean matches(SourceContent source, CatalogContent catalog) {
        if (source == null || source.contentId() == null || catalog == null || source.simulationProof() == null
                || !RELEASE_ID.equals(catalog.releaseId()) || !BANK.equals(source.bank())
                || source.practiceId() != null || source.license() == null
                || !VERIFIED_SOURCE_LICENSES.contains(source.license()) || !PRACTICE_SCHEMA.equals(source.hashSchema())) {
            return false;
        }
        var proof = source.simulationProof();
        var row = rows.get(source.contentId());
        return row != null && row.number() == source.sourceNumber()
                && SCORING.equals(proof.scoringVersion()) && MANIFEST.equals(proof.manifestSha256())
                && CATALOG_SCHEMA.equals(proof.catalogHashSchema()) && RELEASE_HASH.equals(proof.catalogReleaseSourceHash())
                && row.practiceHash().equals(source.hash()) && row.catalogHash().equals(proof.catalogContentHash())
                && row.catalogHash().equals(catalog.hash()) && catalog.mappingId() != null;
    }

    private static Map<UUID, Row> parse(byte[] bytes) throws IOException {
        var parsed = new HashMap<UUID, Row>();
        var numbers = new HashSet<Integer>();
        try {
            for (String line : new String(bytes, StandardCharsets.US_ASCII).lines().toList()) {
                String[] columns = line.split("\t", -1);
                int number = Integer.parseInt(columns[0]);
                UUID id = UUID.fromString(columns[1]);
                if (columns.length != 4 || number < 1 || number > 120 || !numbers.add(number)
                        || !columns[2].matches("[0-9a-f]{64}") || !columns[3].matches("[0-9a-f]{64}")
                        || parsed.putIfAbsent(id, new Row(number, columns[2], columns[3])) != null) {
                    throw new IOException("Invalid simulation source hash entry");
                }
            }
        } catch (IllegalArgumentException | IndexOutOfBoundsException error) {
            throw new IOException("Invalid simulation source hash entry", error);
        }
        if (parsed.size() != 120) throw new IOException("Simulation hash resource must cover all scenarios");
        return Map.copyOf(parsed);
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    private record Row(int number, String catalogHash, String practiceHash) {}
}
