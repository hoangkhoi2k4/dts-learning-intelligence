package com.dts.dts_learning_intelligence.execution;

import com.dts.dts_learning_intelligence.recommendation.LockedTheoryPracticePreflight;
import com.dts.dts_learning_intelligence.recommendation.PracticeAdaptiveTheoryClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClientException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@Service
@ConditionalOnProperty(name={"dts.theory-execution.enabled","dts.practice.adaptive-theory.enabled",
        "dts.practice.catalog-proof.enabled","dts.theory-source-hashes.enabled"},havingValue="true")
public class TheoryExecutionService {
    private final TheoryExecutionLedger ledger;
    private final LockedTheoryPracticePreflight preflight;
    private final PracticeAdaptiveTheoryClient practice;
    private final List<TheoryExecutionAccess> authorities;

    public TheoryExecutionService(TheoryExecutionLedger ledger,LockedTheoryPracticePreflight preflight,
                                  PracticeAdaptiveTheoryClient practice,List<TheoryExecutionAccess> authorities) {
        this.ledger=ledger;
        this.preflight=preflight;
        this.practice=practice;
        this.authorities=List.copyOf(authorities);
    }

    public record View(UUID executionId,UUID proposalId,UUID sourceSessionId,String status,String timezone,String reason) {}

    public View start(UUID learner,UUID proposal,String key,String license,String timezone,String authorization) {
        if (learner==null || proposal==null || key==null || !key.matches("[A-Za-z0-9:_.-]{1,128}")
                || license==null || !license.matches("[A-Z0-9]{1,8}") || timezone==null
                || timezone.length()>64 || !ZoneId.getAvailableZoneIds().contains(timezone)) {
            throw new IllegalArgumentException("INVALID_THEORY_EXECUTION_REQUEST");
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Theory start requires no ambient database transaction");
        }
        if (authorities.size()!=1) throw new IllegalStateException("THEORY_START_CAPABILITY_UNAVAILABLE");
        var grant=authorities.get(0).authorize(learner,license,authorization);
        if (grant==null || !learner.equals(grant.learner()) || !license.equals(grant.license())) {
            throw new IllegalStateException("THEORY_START_CAPABILITY_UNAVAILABLE");
        }
        String hash=requestHash(learner,proposal,license,timezone);
        var execution=ledger.byProposal(learner,proposal);
        if (execution==null) {
            var order=preflight.verify(learner,proposal,grant.license(),grant.catalogToken());
            execution=ledger.reserve(learner,key,hash,timezone,order);
        }
        TheoryExecutionLedger.requireSame(execution,key,hash);
        if (!"START_PENDING".equals(execution.status())) return view(execution);
        var claim=ledger.claim(execution.id());
        if (claim!=null) send(execution,learner,claim,grant.startToken());
        return view(ledger.byId(learner,execution.id()));
    }

    private void send(TheoryExecutionLedger.Execution execution,UUID learner,TheoryExecutionLedger.Claim claim,String token) {
        var payload=execution.payload();
        PracticeAdaptiveTheoryClient.Session session;
        try {
            var recovered=claim.attempt()>1
                    ? practice.lookup(execution.id(),learner,payload.order(),token)
                    : java.util.Optional.<PracticeAdaptiveTheoryClient.Session>empty();
            session=recovered.orElseGet(() -> practice.start(execution.id(),learner,payload.order(),
                    execution.timezone(),payload.durationMinutes(),token));
        } catch (RestClientException error) {
            ledger.fail(execution.id(),claim,false);
            return;
        } catch (IllegalStateException error) {
            boolean conflict="PRACTICE_ADAPTIVE_START_CONFLICT".equals(error.getMessage())
                    || "PRACTICE_ADAPTIVE_SESSION_SCOPE_MISMATCH".equals(error.getMessage());
            ledger.fail(execution.id(),claim,conflict);
            return;
        }
        boolean finalized="COMPLETED".equals(session.status()) || "TIMEOUT".equals(session.status());
        ledger.recordSession(execution.id(),claim,session.sessionId(),finalized);
    }

    public View find(UUID learner,UUID execution) {
        var existing=ledger.byId(learner,execution);
        return existing==null ? null : view(existing);
    }

    private static View view(TheoryExecutionLedger.Execution e) {
        return new View(e.id(),e.recommendationId(),e.sessionId(),e.status(),e.timezone(),e.lastError());
    }

    private static String requestHash(UUID learner,UUID proposal,String license,String timezone) {
        String content="THEORY_EXECUTION_START_V1\n"+learner+"\n"+proposal+"\n"+license+"\n"+timezone;
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
