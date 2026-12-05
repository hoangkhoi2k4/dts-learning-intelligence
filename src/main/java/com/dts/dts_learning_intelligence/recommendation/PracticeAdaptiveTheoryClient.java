package com.dts.dts_learning_intelligence.recommendation;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

@Component
@ConditionalOnProperty(prefix="dts.practice.adaptive-theory",name="enabled",havingValue="true")
public class PracticeAdaptiveTheoryClient {
    private static final String PATH="/api/v1/internal/adaptive-theory-sessions";
    private static final int MAX_BYTES=32768;
    private static final ObjectMapper JSON=new ObjectMapper();
    private final URI origin;
    private final RestClient practice;

    public PracticeAdaptiveTheoryClient(@Value("${dts.practice.adaptive-theory.origin}") URI origin) {
        String host=origin.getHost();
        boolean local=host!=null && List.of("localhost","127.0.0.1","[::1]").contains(host);
        if (host==null || !("https".equals(origin.getScheme()) || (local && "http".equals(origin.getScheme())))
                || origin.getUserInfo()!=null || origin.getQuery()!=null || origin.getFragment()!=null
                || !List.of("","/").contains(origin.getPath())) {
            throw new IllegalArgumentException("Invalid Practice Adaptive origin");
        }
        this.origin=origin;
        var http=HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(2)).build();
        var factory=new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(4));
        this.practice=RestClient.builder().requestFactory(factory).build();
    }

    public record Start(UUID executionId,UUID proposalId,UUID userId,String bankVersion,String licenseClass,
                        String timezone,int durationMinutes,List<LockedTheoryPracticePreflight.Item> items) {}
    public record Session(UUID sessionId,UUID userId,String bankVersion,String licenseClass,String status,
                          List<Integer> practiceIds) {}

    public boolean supports(String bank,String token) {
        verifyToken(token);
        var result=practice.get().uri(origin.resolve(PATH+"/capability")).headers(h -> h.setBearerAuth(token))
                .exchange((call,response) -> {
                    if (!response.getStatusCode().is2xxSuccessful()) return null;
                    byte[] bytes=response.getBody().readNBytes(MAX_BYTES+1);
                    if (bytes.length>MAX_BYTES) return null;
                    return JSON.readValue(bytes,Capability.class);
                });
        return result!=null && bank.equals(result.bankVersion()) && result.adaptiveTheory();
    }

    private record Capability(String bankVersion,boolean adaptiveTheory) {}

    /** Reuse executionId and all request fields on every retry, including after a lost response. */
    public Session start(UUID executionId,UUID learner,LockedTheoryPracticePreflight.VerifiedOrder locked,
                         String timezone,int durationMinutes,String accessToken) {
        verifyCall(learner,executionId,accessToken);
        if (locked==null || durationMinutes<1 || durationMinutes>240
                || timezone==null || !ZoneId.getAvailableZoneIds().contains(timezone)) {
            throw new IllegalArgumentException("Invalid Adaptive Theory request");
        }
        var request=new Start(executionId,locked.proposalId(),learner,locked.bankVersion(),
                locked.licenseClass(),timezone,durationMinutes,locked.items());
        var session=practice.post().uri(origin.resolve(PATH)).contentType(MediaType.APPLICATION_JSON)
                .body(request).headers(h -> h.setBearerAuth(accessToken))
                .exchange((call,response) -> {
                    if (!response.getStatusCode().is2xxSuccessful()) {
                        throw new IllegalStateException(response.getStatusCode().value()==409
                                ? "PRACTICE_ADAPTIVE_START_CONFLICT" : "PRACTICE_ADAPTIVE_START_UNAVAILABLE");
                    }
                    return decode(response.getBody());
                });
        checkScope(session,executionId,learner,locked);
        return session;
    }

    public java.util.Optional<Session> lookup(UUID executionId,UUID learner,
                                              LockedTheoryPracticePreflight.VerifiedOrder locked,String accessToken) {
        verifyCall(learner,executionId,accessToken);
        var session=practice.get().uri(origin.resolve(PATH+"/"+executionId+"?owner="+learner))
                .headers(h -> h.setBearerAuth(accessToken)).exchange((call,response) -> {
                    if (response.getStatusCode().value()==404) return null;
                    if (!response.getStatusCode().is2xxSuccessful()) {
                        throw new IllegalStateException("PRACTICE_ADAPTIVE_LOOKUP_UNAVAILABLE");
                    }
                    return decode(response.getBody());
                });
        if (session!=null) checkScope(session,executionId,learner,locked);
        return java.util.Optional.ofNullable(session);
    }

    private static Session decode(java.io.InputStream input) throws java.io.IOException {
        byte[] bytes=input.readNBytes(MAX_BYTES+1);
        if (bytes.length>MAX_BYTES) throw new IllegalStateException("PRACTICE_ADAPTIVE_RESPONSE_TOO_LARGE");
        return JSON.readValue(bytes,Session.class);
    }

    private static void verifyCall(UUID learner,UUID execution,String accessToken) {
        if (learner==null || execution==null) {
            throw new IllegalArgumentException("Missing Adaptive Theory scope");
        }
        verifyToken(accessToken);
    }

    private static void verifyToken(String accessToken) {
        if (accessToken==null || !accessToken.matches("[A-Za-z0-9._~-]{1,8192}")) {
            throw new IllegalArgumentException("Missing Adaptive Theory credential");
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Practice call requires no database transaction");
        }
    }

    private static void checkScope(Session session,UUID executionId,UUID learner,
                                   LockedTheoryPracticePreflight.VerifiedOrder locked) {
        if (session==null || locked==null || !executionId.equals(session.sessionId()) || !learner.equals(session.userId())
                || !locked.bankVersion().equals(session.bankVersion()) || !locked.licenseClass().equals(session.licenseClass())
                || session.status()==null || !List.of("IN_PROGRESS","PAUSED","COMPLETED","TIMEOUT").contains(session.status())
                || !locked.items().stream().map(LockedTheoryPracticePreflight.Item::practiceId).toList()
                        .equals(session.practiceIds())) {
            throw new IllegalStateException("PRACTICE_ADAPTIVE_SESSION_SCOPE_MISMATCH");
        }
    }
}
