package com.dts.dts_learning_intelligence.planner;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

@RestController
@RequestMapping("/api/learning-intelligence/v1/me")
@ConditionalOnProperty(prefix="dts.study-planner",name="enabled",havingValue="true")
public class StudyPlannerController {
    private static final Set<String> CONFLICTS=Set.of("STUDY_GOAL_REVISION_CHANGED","STUDY_PLAN_REVISION_CHANGED",
            "STUDY_GOAL_REQUIRED","STUDY_PLAN_POLICY_CHANGED","STUDY_GOAL_POLICY_CHANGED","STUDY_PLAN_ITEM_ALREADY_STARTED");
    private final StudyPlannerService planner;

    public StudyPlannerController(StudyPlannerService planner) {
        this.planner=planner;
    }

    @GetMapping("/study-goal")
    public ResponseEntity<?> goal(@AuthenticationPrincipal UUID learner,@RequestParam("licenseClass") String license) {
        return respond(learner,() -> planner.goalState(learner,license));
    }

    @PutMapping("/study-goal")
    public ResponseEntity<?> goal(@AuthenticationPrincipal UUID learner,@RequestHeader("Authorization") String authorization,
                                  @RequestBody StudyPlannerService.GoalInput input) {
        return respond(learner,() -> planner.setGoal(learner,input,authorization));
    }

    @GetMapping("/plans/today")
    public ResponseEntity<?> today(@AuthenticationPrincipal UUID learner,@RequestParam("licenseClass") String license) {
        return respond(learner,() -> planner.today(learner,license));
    }

    @PostMapping("/plans/today/generate")
    public ResponseEntity<?> generate(@AuthenticationPrincipal UUID learner,@RequestHeader("Authorization") String authorization,
                                      @RequestBody StudyPlannerService.Generate input) {
        return respond(learner,() -> planner.generate(learner,input,authorization));
    }

    public record Skip(long expectedRevision) {}

    @PostMapping("/plans/{id}/items/{itemId}/skip")
    public ResponseEntity<?> skip(@AuthenticationPrincipal UUID learner,@PathVariable("id") UUID plan,
                                  @PathVariable("itemId") UUID item,@RequestBody Skip input) {
        return respond(learner,() -> planner.skip(learner,plan,item,input.expectedRevision()));
    }

    private static ResponseEntity<?> respond(UUID user,Supplier<?> operation) {
        if (user==null) return ResponseEntity.status(401).cacheControl(CacheControl.noStore()).build();
        try {
            Object result=operation.get();
            return result==null ? ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build()
                    : ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(Map.of("code","INVALID_PLANNER_REQUEST"));
        } catch (IllegalStateException rejected) {
            String code=rejected.getMessage();
            if (code==null) throw rejected;
            int status=CONFLICTS.contains(code) ? 409 : switch (code) {
                case "STUDY_GOAL_SCOPE_UNVERIFIED" -> 403;
                case "STUDY_PLAN_NOT_FOUND" -> 404;
                case "ACTIVE_PLANNER_POLICY_REQUIRED","PLANNER_POLICY_INVALID" -> 503;
                default -> throw rejected;
            };
            return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("code",code));
        }
    }
}
