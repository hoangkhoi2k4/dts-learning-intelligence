package com.dts.dts_learning_intelligence.execution;

import com.dts.dts_learning_intelligence.security.JwtAccessVerifier;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Component
@ConditionalOnProperty(prefix="dts.simulation-playlist",name="enabled",havingValue="true")
public class SimulationPracticeSource {
    private static final Logger LOG = LoggerFactory.getLogger(SimulationPracticeSource.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> RIGHTS = Set.of("simulations:read","simulations:learn","media:read");
    private static final int MAX_RESPONSE_BYTES = 256_000;
    private final RestClient practice;
    private final IdentityLearningAccessClient identity;
    private final String identityEndpoint;
    private final String practiceEndpoint;

    public SimulationPracticeSource(JwtAccessVerifier verifier,
            @Value("${dts.theory-access.identity-origin}") URI identityOrigin,
            @Value("${dts.simulation-playlist.practice-origin}") URI practiceOrigin,
            @Value("${dts.theory-access.service-username}") String serviceUsername,
            @Value("${dts.theory-access.service-password}") String servicePassword) {
        identity = new IdentityLearningAccessClient(identityOrigin,verifier,serviceUsername,servicePassword);
        String host=practiceOrigin.getHost();
        boolean local=host!=null && List.of("localhost","127.0.0.1","[::1]").contains(host);
        if (host==null || !("https".equals(practiceOrigin.getScheme()) || (local && "http".equals(practiceOrigin.getScheme())))
                || practiceOrigin.getUserInfo()!=null || practiceOrigin.getQuery()!=null || practiceOrigin.getFragment()!=null
                || !List.of("","/").contains(practiceOrigin.getPath())) {
            throw new IllegalArgumentException("Invalid simulation Practice origin");
        }
        var client=HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(3)).build();
        var factory=new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(8));
        identityEndpoint=endpointLabel(identityOrigin);
        practiceEndpoint=endpointLabel(practiceOrigin);
        LOG.info("Simulation source endpoints: identity={} practice={}",identityEndpoint,practiceEndpoint);
        practice=RestClient.builder().baseUrl(practiceOrigin.toString()).requestFactory(factory).build();
    }

    public enum SourceStatus { CREATED, PLAYING, INTERRUPTED, COMPLETED, CANCELLED }
    public record Attempt(UUID id,SourceStatus status) {}

    public void verify(UUID learner,String license,String authorization,String bank,String scoring,String manifest,Set<UUID> scenarios) {
        if (!catalog(learner,license,authorization,bank,scoring,manifest).keySet().containsAll(scenarios)) {
            throw unavailable();
        }
    }

    public Map<UUID,Integer> catalog(UUID learner,String license,String authorization,String bank,String scoring,String manifest) {
        String rejection=identity.learnerAccessFailure(learner,license,authorization,RIGHTS);
        if (rejection!=null) throw catalogFailure(rejection,identityEndpoint);
        try {
            var data=practice.get().uri(uri -> uri.path("/api/v1/simulations/catalog").queryParam("licenseClass",license).build())
                    .header("Authorization",authorization).exchange((req,res) -> {
                        int status=res.getStatusCode().value();
                        if (status<200 || status>=300) throw catalogFailure("PRACTICE_CATALOG_HTTP_"+status,practiceEndpoint);
                        try {
                            return read(status,res.getBody());
                        } catch (IOException | IllegalStateException ex) {
                            throw catalogFailure("PRACTICE_CATALOG_RESPONSE_INVALID",practiceEndpoint);
                        }
                    });
            if (!learner.toString().equals(data.path("userId").asText())) throw catalogFailure("PRACTICE_CATALOG_USER_MISMATCH",practiceEndpoint);
            if (!license.equals(data.path("licenseClass").asText())) throw catalogFailure("PRACTICE_CATALOG_LICENSE_MISMATCH",practiceEndpoint);
            if (!data.path("bankReady").asBoolean()) throw catalogFailure("PRACTICE_BANK_NOT_READY",practiceEndpoint);
            if (!bank.equals(data.path("bankVersion").asText())) throw catalogFailure("PRACTICE_BANK_VERSION_MISMATCH",practiceEndpoint);
            if (!scoring.equals(data.path("scoringVersion").asText())) throw catalogFailure("PRACTICE_SCORING_VERSION_MISMATCH",practiceEndpoint);
            if (!manifest.equals(data.path("manifestSha256").asText())) throw catalogFailure("PRACTICE_MANIFEST_MISMATCH",practiceEndpoint);
            var catalog=data.path("scenarios");
            if (!catalog.isArray()) throw catalogFailure("PRACTICE_SCENARIOS_FORMAT_INVALID",practiceEndpoint);
            var available=new java.util.HashMap<UUID,Integer>();
            for (var row : catalog) {
                int duration=row.path("durationMs").asInt();
                UUID scenario;
                try {
                    scenario=uuid(row,"scenarioId");
                } catch (IllegalArgumentException | IllegalStateException ex) {
                    throw catalogFailure("PRACTICE_SCENARIO_ID_INVALID",practiceEndpoint);
                }
                if (duration<=0 || duration>1_800_000 || available.putIfAbsent(scenario,duration)!=null) {
                    throw catalogFailure("PRACTICE_SCENARIO_ENTRY_INVALID",practiceEndpoint);
                }
            }
            if (available.size()!=120) throw catalogFailure("PRACTICE_SCENARIO_COUNT_MISMATCH",practiceEndpoint);
            return Map.copyOf(available);
        } catch (RestClientException ex) {
            throw catalogFailure("PRACTICE_CATALOG_TRANSPORT_FAILURE",practiceEndpoint);
        }
    }

    private static String endpointLabel(URI origin) {
        return origin.getHost()+(origin.getPort()<0 ? "" : ":"+origin.getPort());
    }

    private static IllegalStateException catalogFailure(String reason,String endpoint) {
        LOG.warn("Simulation source check failed: reason={} endpoint={}",reason,endpoint);
        return unavailable();
    }

    public Attempt startOrResume(UUID event,UUID knownAttempt,UUID scenario,String license,String bank,String scoring,String authorization) {
        try {
            JsonNode result;
            if (knownAttempt == null) {
                result=practice.post().uri("/api/v1/simulations/attempts").header("Authorization",authorization)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("eventId",event,"scenarioId",scenario,"licenseClass",license,"bankVersion",bank))
                        .exchange((req,res) -> read(res.getStatusCode().value(),res.getBody()));
            } else {
                result=practice.get().uri("/api/v1/simulations/attempts/{id}",knownAttempt).header("Authorization",authorization)
                        .exchange((req,res) -> read(res.getStatusCode().value(),res.getBody()));
            }
            var id=uuid(result,"attemptId");
            if ((knownAttempt!=null && !knownAttempt.equals(id)) || !scenario.equals(uuid(result,"scenarioId"))
                    || !bank.equals(result.path("bankVersion").asText()) || !scoring.equals(result.path("scoringVersion").asText())) {
                throw unavailable();
            }
            return new Attempt(id,SourceStatus.valueOf(result.path("status").asText()));
        } catch (RestClientException | IllegalArgumentException ex) {
            throw unavailable();
        }
    }

    String reconciliationToken(UUID learner,String license,String authorization) {
        String token=identity.authorizeFor(learner,license,authorization,RIGHTS);
        if (token==null) throw unavailable();
        return token;
    }

    private static UUID uuid(JsonNode node,String field) {
        try {
            String raw=node.path(field).asText();
            UUID id=UUID.fromString(raw);
            if (!id.toString().equals(raw) || id.equals(new UUID(0,0))) throw unavailable();
            return id;
        } catch (IllegalArgumentException ex) {
            throw unavailable();
        }
    }

    private static JsonNode read(int status,InputStream input) throws IOException {
        if (status<200 || status>=300) throw unavailable();
        byte[] bytes=input.readNBytes(MAX_RESPONSE_BYTES+1);
        if (bytes.length>MAX_RESPONSE_BYTES) throw unavailable();
        var node=JSON.readTree(bytes);
        if (node==null || !node.path("success").asBoolean() || !node.path("data").isObject()) throw unavailable();
        return node.path("data");
    }

    static IllegalStateException unavailable() {
        return new IllegalStateException("SIMULATION_SOURCE_UNAVAILABLE");
    }
}
