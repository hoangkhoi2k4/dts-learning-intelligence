package com.dts.dts_learning_intelligence.execution;

import com.dts.dts_learning_intelligence.ingestion.LearningResultApplyService;
import com.dts.dts_learning_intelligence.ingestion.PracticeLearningResultRecovery;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

@Service
@ConditionalOnProperty(name={"dts.theory-execution-sync.enabled","dts.learning-results.reconciliation.enabled"},
        havingValue="true")
public class TheoryExecutionReconciliation {
    private final JdbcTemplate jdbc;
    private final TheoryExecutionLedger ledger;
    private final PracticeLearningResultRecovery recovery;
    private final LearningResultApplyService apply;
    private final List<TheoryExecutionAccess> authorities;

    public TheoryExecutionReconciliation(JdbcTemplate jdbc,TheoryExecutionLedger ledger,
            PracticeLearningResultRecovery recovery,LearningResultApplyService apply,List<TheoryExecutionAccess> authorities) {
        this.jdbc=jdbc;
        this.ledger=ledger;
        this.recovery=recovery;
        this.apply=apply;
        this.authorities=List.copyOf(authorities);
    }

    public record View(UUID executionId,UUID sourceSessionId,String executionStatus,UUID syncId,
                       String syncStatus,Long cutoff,String reason) {}
    private record Sync(UUID id,String status,Long cutoff) {}

    public View status(UUID user,UUID executionId) {
        var execution=ledger.byId(user,executionId);
        return execution==null ? null : view(execution,sync(user,execution),null);
    }

    public View reconcile(UUID user,UUID executionId,String authorization) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Practice reconciliation requires no database transaction");
        }
        var execution=ledger.byId(user,executionId);
        if (execution==null) return null;
        var existing=sync(user,execution);
        if ("COMPLETED".equals(execution.status()) || execution.sessionId()==null
                || !List.of("IN_PROGRESS","COMPLETED_SYNC_PENDING").contains(execution.status())) {
            return view(execution,existing,null);
        }
        var order=execution.payload().order();
        if (authorities.size()!=1) return view(execution,existing,"THEORY_START_CAPABILITY_UNAVAILABLE");
        var grant=authorities.get(0).authorize(user,order.licenseClass(),authorization);
        if (grant==null || !user.equals(grant.learner()) || !order.licenseClass().equals(grant.license())) {
            return view(execution,existing,"THEORY_START_CAPABILITY_UNAVAILABLE");
        }
        var scope=new PracticeLearningResultRecovery.Scope("theory-exam:"+execution.sessionId(),user,
                execution.sessionId(),"THEORY",order.bankVersion(),order.licenseClass());
        PracticeLearningResultRecovery.SourceReceipt receipt;
        try {
            receipt=recovery.recoverWithReceipt(scope,grant.catalogToken());
        } catch (RestClientResponseException reason) {
            return view(execution,existing,reason.getStatusCode().value()==404
                    ? "PRACTICE_RESULT_NOT_FINALIZED" : "PRACTICE_RESULT_UNAVAILABLE");
        } catch (RestClientException | IOException transport) {
            return view(execution,existing,"PRACTICE_RESULT_UNAVAILABLE");
        } catch (IllegalArgumentException mismatch) {
            return view(execution,existing,"PRACTICE_RESULT_SCOPE_OR_MANIFEST_MISMATCH");
        }
        ledger.awaitResult(user,executionId,receipt.sessionId());
        execution=ledger.byId(user,executionId);
        var staged=sync(user,execution);
        if (staged==null || !"EVIDENCE_READY".equals(staged.status())) {
            return view(execution,staged,"EVIDENCE_NOT_READY");
        }
        var outcome=apply.applyVerifiedExecution(staged.id(),receipt);
        var current=ledger.byId(user,executionId);
        return view(current,sync(user,current),outcome.status()==LearningResultApplyService.Status.APPLIED
                || outcome.status()==LearningResultApplyService.Status.ALREADY_APPLIED ? null : outcome.status().name());
    }

    private Sync sync(UUID user,TheoryExecutionLedger.Execution execution) {
        if (execution.sessionId()==null) return null;
        return jdbc.query("""
                SELECT id,status,applied_seq FROM learning_intelligence.learning_result_sync
                WHERE source_service='dts-practice' AND source_type='THEORY_EXAM' AND operation='FINALIZE'
                  AND user_id=? AND source_session_id=? AND result_key=?
                """,(r,n) -> new Sync(r.getObject("id",UUID.class),r.getString("status"),
                r.getObject("applied_seq",Long.class)),user,execution.sessionId(),"theory-exam:"+execution.sessionId())
                .stream().findFirst().orElse(null);
    }

    private static View view(TheoryExecutionLedger.Execution execution,Sync sync,String reason) {
        return new View(execution.id(),execution.sessionId(),execution.status(),sync==null ? null : sync.id(),
                sync==null ? null : sync.status(),sync==null ? null : sync.cutoff(),reason);
    }
}
