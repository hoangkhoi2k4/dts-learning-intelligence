package com.dts.dts_learning_intelligence.execution;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/learning-intelligence/v1/me/executions/{id}")
@ConditionalOnProperty(name={"dts.theory-execution-sync.enabled","dts.learning-results.reconciliation.enabled"},
        havingValue="true")
public class TheoryExecutionSyncController {
    private final TheoryExecutionReconciliation reconciliation;

    public TheoryExecutionSyncController(TheoryExecutionReconciliation reconciliation) {
        this.reconciliation=reconciliation;
    }

    @GetMapping("/sync")
    public ResponseEntity<TheoryExecutionReconciliation.View> status(@AuthenticationPrincipal UUID learner,
                                                                     @PathVariable("id") UUID execution) {
        if (learner==null) return ResponseEntity.status(401).cacheControl(CacheControl.noStore()).build();
        return respond(reconciliation.status(learner,execution),false);
    }

    @PostMapping("/reconcile")
    public ResponseEntity<TheoryExecutionReconciliation.View> reconcile(@AuthenticationPrincipal UUID learner,
            @PathVariable("id") UUID execution,@RequestHeader("Authorization") String authorization) {
        if (learner==null) return ResponseEntity.status(401).cacheControl(CacheControl.noStore()).build();
        return respond(reconciliation.reconcile(learner,execution,authorization),true);
    }

    private static ResponseEntity<TheoryExecutionReconciliation.View> respond(
            TheoryExecutionReconciliation.View view,boolean attempt) {
        if (view==null) return ResponseEntity.notFound().build();
        int status=200;
        if (attempt && view.reason()!=null) {
            status=switch (view.reason()) {
                case "THEORY_START_CAPABILITY_UNAVAILABLE","PRACTICE_RESULT_UNAVAILABLE","PROJECTION_UNAVAILABLE" -> 503;
                case "PRACTICE_RESULT_SCOPE_OR_MANIFEST_MISMATCH" -> 409;
                default -> 202;
            };
        }
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(view);
    }
}
