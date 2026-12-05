package com.dts.dts_learning_intelligence.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

@Service
@ConditionalOnProperty(prefix = "dts.learning-results.reconciliation", name = "enabled", havingValue = "true")
public class PracticeLearningResultRecovery {
    private final RestClient practice;
    private final LearningEventInbox inbox;

    public PracticeLearningResultRecovery(LearningEventInbox inbox, Environment env,
            @Value("${dts.learning-results.reconciliation.origin}") URI origin) {
        String scheme = origin.getScheme(), host = origin.getHost();
        if (host == null || !("https".equals(scheme) || "http".equals(scheme)) || origin.getUserInfo() != null
                || origin.getQuery() != null || origin.getFragment() != null
                || !List.of("", "/").contains(origin.getPath())
                || (List.of(env.getActiveProfiles()).contains("local") && !List.of("localhost","127.0.0.1").contains(host))) {
            throw new IllegalArgumentException("Invalid Practice reconciliation origin");
        }
        var http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5)).build();
        var requests = new JdkClientHttpRequestFactory(http);
        requests.setReadTimeout(Duration.ofSeconds(10));
        this.practice = RestClient.builder().baseUrl(origin.toString()).requestFactory(requests).build();
        this.inbox = inbox;
    }

    public record Scope(String resultKey, UUID userId, UUID sessionId, String domain, String bank, String license) {}
    public record SourceReceipt(UUID sessionId, UUID eventId, String payloadHash) {}

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void recover(Scope expected, String accessToken) throws IOException {
        recoverWithReceipt(expected,accessToken);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public SourceReceipt recoverWithReceipt(Scope expected, String accessToken) throws IOException {
        return recover(expected,accessToken,null);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public SourceReceipt recoverSimulation(SimulationRecoveryBinding binding,String accessToken) throws IOException {
        return recover(new Scope(binding.resultKey(),binding.learner(),binding.attempt(),"SIMULATION",
                binding.bank(),binding.license()),accessToken,binding);
    }

    private SourceReceipt recover(Scope expected,String accessToken,SimulationRecoveryBinding simulation) throws IOException {
        if (accessToken == null || accessToken.isBlank()) throw new IllegalArgumentException("Source credential required");
        String raw = practice.get().uri(uri -> uri.path("/api/v1/internal/learning-results")
                        .queryParam("resultKey", expected.resultKey()).build())
                .headers(headers -> headers.setBearerAuth(accessToken))
                .retrieve().body(String.class);
        if (raw == null || raw.isBlank()) throw new IOException("Practice returned an empty result");
        var envelope = LearningEventEnvelope.parse(raw, "dts-practice");
        JsonNode root = LearningResultEnvelopeManifest.JSON.readTree(envelope.canonicalPayload());
        if (!expected.resultKey().equals(root.path("resultKey").asText())
                || !expected.userId().toString().equals(root.path("userId").asText())
                || !expected.sessionId().toString().equals(root.path("sourceSessionId").asText())
                || !expected.domain().equals(root.path("domain").asText())
                || !expected.bank().equals(root.path("bankVersion").asText())
                || !expected.license().equals(root.path("licenseClass").asText())) {
            throw new IllegalArgumentException("Recovered Practice result scope mismatch");
        }
        LearningResultEnvelopeManifest.verify(root);
        if (simulation != null) simulation.verify(root,envelope.eventType());
        var outcome = inbox.receive(envelope);
        if (simulation != null && outcome == LearningEventInbox.Receipt.CONFLICT) {
            throw new IllegalArgumentException("Simulation result conflicts with the existing inbox event");
        }
        return new SourceReceipt(expected.sessionId(),envelope.eventId(),envelope.payloadHash());
    }
}
