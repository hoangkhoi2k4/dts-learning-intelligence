package com.dts.dts_learning_intelligence.execution;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/learning-intelligence/v1/me")
@ConditionalOnProperty(name={"dts.theory-execution.enabled","dts.practice.adaptive-theory.enabled",
        "dts.practice.catalog-proof.enabled","dts.theory-source-hashes.enabled"},havingValue="true")
public class TheoryExecutionController {
    private static final Set<String> CONFLICTS=Set.of("THEORY_START_REQUEST_CONFLICT","THEORY_PROPOSAL_NOT_STARTABLE",
            "THEORY_PROPOSAL_CHANGED","THEORY_PROPOSAL_INCOMPLETE","LOCKED_CONTENT_UNVERIFIED",
            "LOCKED_CONTENT_UNAVAILABLE","SOURCE_HASH_SCHEMA_MISMATCH","THEORY_REVIEW_SCHEDULE_UNAVAILABLE");
    private final TheoryExecutionService executions;
    private SimulationPlaylistService simulation;
    private SimulationPlaylistReconciliation simulationResults;

    public TheoryExecutionController(TheoryExecutionService executions) {
        this.executions=executions;
    }

    @Autowired(required=false)
    void simulation(SimulationPlaylistService service) {
        this.simulation=service;
    }

    @Autowired(required=false)
    void simulationResults(SimulationPlaylistReconciliation service) {
        this.simulationResults=service;
    }

    public record Start(String licenseClass,String timezone) {}

    @PostMapping("/recommendations/{id}/start")
    public ResponseEntity<?> start(@AuthenticationPrincipal UUID learner,@PathVariable("id") UUID proposal,
            @RequestHeader("Idempotency-Key") String key,@RequestHeader("Authorization") String authorization,
            @RequestBody Start request) {
        if (learner==null) return ResponseEntity.status(401).cacheControl(CacheControl.noStore()).build();
        if (simulation!=null && simulation.ownsProposal(learner,proposal)) {
            return simulationResponse(() -> simulation.start(learner,proposal,key,request.licenseClass(),request.timezone(),authorization));
        }
        try {
            var response=executions.start(learner,proposal,key,request.licenseClass(),request.timezone(),authorization);
            return ResponseEntity.status("START_PENDING".equals(response.status()) ? 202 : 200)
                    .cacheControl(CacheControl.noStore()).body(response);
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
                    .body(Map.of("code","INVALID_THEORY_EXECUTION_REQUEST"));
        } catch (IllegalStateException failure) {
            if ("THEORY_START_CAPABILITY_UNAVAILABLE".equals(failure.getMessage())) {
                return ResponseEntity.status(503).cacheControl(CacheControl.noStore())
                        .body(Map.of("code","THEORY_START_CAPABILITY_UNAVAILABLE"));
            }
            if (failure.getMessage()!=null && CONFLICTS.contains(failure.getMessage())) {
                return ResponseEntity.status(409).cacheControl(CacheControl.noStore())
                        .body(Map.of("code",failure.getMessage()));
            }
            throw failure;
        }
    }

    @GetMapping("/executions/{id}")
    public ResponseEntity<?> find(@AuthenticationPrincipal UUID learner,
                                                             @PathVariable("id") UUID execution) {
        if (learner==null) return ResponseEntity.status(401).cacheControl(CacheControl.noStore()).build();
        if (simulation!=null) {
            var playlist=simulation.find(learner,execution);
            if (playlist!=null) return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(playlist);
        }
        var response=executions.find(learner,execution);
        return response==null ? ResponseEntity.notFound().build()
                : ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PostMapping("/executions/{id}/items/{itemId}/start")
    public ResponseEntity<?> startItem(@AuthenticationPrincipal UUID learner,@PathVariable("id") UUID execution,
            @PathVariable("itemId") UUID item,@RequestHeader("Idempotency-Key") String key,
            @RequestHeader("Authorization") String authorization) {
        if (learner==null) return ResponseEntity.status(401).cacheControl(CacheControl.noStore()).build();
        if (simulation==null) return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build();
        return simulationResponse(() -> simulation.startItem(learner,execution,item,key,authorization));
    }

    @PostMapping("/executions/{id}/items/{itemId}/reconcile")
    public ResponseEntity<?> reconcileItem(@AuthenticationPrincipal UUID learner,@PathVariable("id") UUID execution,
            @PathVariable("itemId") UUID item,@RequestHeader("Authorization") String authorization) {
        if (learner==null) return ResponseEntity.status(401).cacheControl(CacheControl.noStore()).build();
        if (simulationResults==null) return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build();
        return simulationResponse(() -> simulationResults.reconcile(learner,execution,item,authorization));
    }

    private static ResponseEntity<?> simulationResponse(java.util.function.Supplier<?> operation) {
        try {
            Object result=operation.get();
            if (result instanceof SimulationPlaylistReconciliation.View state && state.reason()!=null) {
                int status=switch(state.reason()) {
                    case "SIMULATION_SOURCE_UNAVAILABLE","PROJECTION_UNAVAILABLE" -> 503;
                    case "SIMULATION_RESULT_SCOPE_MISMATCH" -> 409;
                    default -> 202;
                };
                return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(state);
            }
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
                    .body(Map.of("code","INVALID_SIMULATION_START_REQUEST"));
        } catch (IllegalStateException rejected) {
            String code=rejected.getMessage();
            if (code==null) throw rejected;
            int status=switch (code) {
                case "SIMULATION_PLAYLIST_NOT_FOUND" -> 404;
                case "SIMULATION_SOURCE_UNAVAILABLE" -> 503;
                case "SIMULATION_SCOPE_CHANGED","SIMULATION_SCOPE_UNVERIFIED","SIMULATION_START_CONFLICT",
                     "SIMULATION_ITEM_NOT_STARTABLE","SIMULATION_ATTEMPT_MISMATCH","SIMULATION_PROPOSAL_NOT_STARTABLE",
                     "SIMULATION_REVIEW_SCHEDULE_UNAVAILABLE" -> 409;
                default -> throw rejected;
            };
            return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("code",code));
        }
    }
}
