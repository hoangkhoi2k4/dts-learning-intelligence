package com.dts.dts_learning_intelligence.execution;

import com.dts.dts_learning_intelligence.ingestion.LearningEvidenceMappingBinder;
import com.dts.dts_learning_intelligence.ingestion.LearningResultIngestion;
import com.dts.dts_learning_intelligence.ingestion.PracticeLearningResultRecovery;
import com.dts.dts_learning_intelligence.ingestion.SimulationPlaylistResultApply;
import com.dts.dts_learning_intelligence.ingestion.SimulationRecoveryBinding;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.io.IOException;
import java.util.UUID;

@Service
@ConditionalOnProperty(name={"dts.simulation-playlist.enabled","dts.learning-results.reconciliation.enabled",
        "dts.simulation-source-hashes.enabled"},havingValue="true")
public class SimulationPlaylistReconciliation {
    private final SimulationPlaylistService playlists;
    private final SimulationPracticeSource source;
    private final PracticeLearningResultRecovery recovery;
    private final LearningResultIngestion ingestion;
    private final LearningEvidenceMappingBinder mapping;
    private final SimulationPlaylistResultApply apply;
    private final TransactionTemplate tx;

    public SimulationPlaylistReconciliation(SimulationPlaylistService playlists, SimulationPracticeSource source,
            PracticeLearningResultRecovery recovery, LearningResultIngestion ingestion, LearningEvidenceMappingBinder mapping,
            SimulationPlaylistResultApply apply, PlatformTransactionManager manager) {
        this.playlists=playlists;
        this.source=source;
        this.recovery=recovery;
        this.ingestion=ingestion;
        this.mapping=mapping;
        this.apply=apply;
        this.tx=new TransactionTemplate(manager);
    }

    public record View(UUID executionId,UUID itemId,UUID attemptId,String status,boolean playlistCompleted,String reason) {}

    public View reconcile(UUID learner,UUID execution,UUID item,String authorization) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Simulation reconciliation requires no ambient transaction");
        }
        var binding=playlists.reconcileTarget(learner,execution,item);
        if ("APPLIED".equals(binding.item().status())) {
            return new View(execution,item,binding.item().attemptId(),"APPLIED",binding.playlistCompleted(),null);
        }
        var grant=source.reconciliationToken(learner,binding.license(),authorization);
        if (!"COMPLETED_SYNC_PENDING".equals(binding.item().status())) {
            // Inspect the existing attempt. This path never sends a create command.
            var result=source.startOrResume(item,binding.item().attemptId(),binding.item().scenarioId(),
                    binding.license(),binding.bank(),binding.scoring(),authorization);
            var observed=playlists.recordResultState(learner,execution,item,result);
            if (!"COMPLETED_SYNC_PENDING".equals(observed.item().status())) {
                return new View(execution,item,binding.item().attemptId(),observed.item().status(),false,
                        "ABANDONED".equals(observed.item().status()) ? null : "PRACTICE_RESULT_NOT_FINALIZED");
            }
        }
        var expected=new SimulationRecoveryBinding(learner,binding.item().attemptId(),binding.item().scenarioId(),
                binding.license(),binding.bank(),binding.scoring(),binding.manifest(),binding.catalogHash());
        PracticeLearningResultRecovery.SourceReceipt receipt;
        try {
            receipt=recovery.recoverSimulation(expected,grant);
        } catch (RestClientResponseException ex) {
            return pending(execution,item,binding,ex.getStatusCode().value()==404
                    ? "PRACTICE_RESULT_NOT_FINALIZED" : "SIMULATION_SOURCE_UNAVAILABLE");
        } catch (RestClientException | IOException ex) {
            return pending(execution,item,binding,"SIMULATION_SOURCE_UNAVAILABLE");
        } catch (IllegalArgumentException rejected) {
            return pending(execution,item,binding,"SIMULATION_RESULT_SCOPE_MISMATCH");
        }
        tx.executeWithoutResult(status -> {
            ingestion.processRecoveredSimulation(receipt.eventId());
            mapping.bindRecoveredSimulation(receipt.eventId());
        });
        var result=apply.apply(learner,execution,item,receipt);
        return switch (result.status()) {
            case APPLIED, ALREADY_APPLIED -> new View(execution,item,binding.item().attemptId(),"APPLIED",
                    result.playlistCompleted(),null);
            case NOT_READY, PROJECTION_UNAVAILABLE -> pending(execution,item,binding,result.status().name());
        };
    }

    private static View pending(UUID execution,UUID item,SimulationPlaylistService.ReconcileTarget binding,String reason) {
        return new View(execution,item,binding.item().attemptId(),"COMPLETED_SYNC_PENDING",false,reason);
    }
}
