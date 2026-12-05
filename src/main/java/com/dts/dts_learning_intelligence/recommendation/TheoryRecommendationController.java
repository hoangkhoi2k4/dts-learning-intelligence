package com.dts.dts_learning_intelligence.recommendation;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/learning-intelligence/v1/me/recommendations")
@ConditionalOnProperty(prefix="dts.theory-recommendations",name="enabled",havingValue="true")
public class TheoryRecommendationController {
    private static final Set<String> LICENSES =
            Set.of("A1","A","B1","B","C1","C","D1","D2","D","BE","C1E","CE","D1E","D2E","DE");
    private final TheoryRecommendationService proposals;
    private SimulationRecommendationService simulation;

    public TheoryRecommendationController(TheoryRecommendationService proposals) {
        this.proposals=proposals;
    }

    @Autowired(required=false)
    void simulation(SimulationRecommendationService service) {
        simulation=service;
    }

    @GetMapping(params="domain")
    public ResponseEntity<TheoryRecommendationService.Result> preview(@AuthenticationPrincipal UUID user,
            @RequestParam("domain") String domain,@RequestParam("licenseClass") String license,
            @RequestParam(name="goal",defaultValue="MIXED_CHECK") TheoryRecommendationEngine.Goal goal,
            @RequestParam(name="count",defaultValue="10") int count,
            @RequestParam(name="budgetMinutes",defaultValue="10") int budget,
            @RequestParam(name="targetSkillId",required=false) UUID target,
            @RequestHeader(name="Authorization",required=false) String authorization) {
        return respond(user,new TheoryRecommendationService.Request(domain,license,goal,count,budget,target),false,authorization);
    }

    @PostMapping
    public ResponseEntity<TheoryRecommendationService.Result> create(@AuthenticationPrincipal UUID user,
            @RequestBody TheoryRecommendationService.Request request,
            @RequestHeader(name="Authorization",required=false) String authorization) {
        return respond(user,request,true,authorization);
    }

    private ResponseEntity<TheoryRecommendationService.Result> respond(UUID user,
            TheoryRecommendationService.Request request,boolean persist,String authorization) {
        if (user==null) return ResponseEntity.status(401).cacheControl(CacheControl.noStore()).build();
        if (request==null || request.licenseClass()==null || !LICENSES.contains(request.licenseClass())
                || !("THEORY".equals(request.domain()) || "SIMULATION".equals(request.domain()))
                || request.goal()==null || request.count()<1 || request.count()>50
                || request.budgetMinutes()<1 || request.budgetMinutes()>240
                || (request.goal()==TheoryRecommendationEngine.Goal.REVIEW_DUE && request.targetSkillId()==null)) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
                    .body(TheoryRecommendationService.unavailable("INVALID_RECOMMENDATION_REQUEST"));
        }
        try {
            var result="SIMULATION".equals(request.domain()) && simulation!=null
                    ? simulation.recommend(user,request,persist,authorization)
                    : proposals.recommend(user,request,persist,authorization);
            return ResponseEntity.status(result.proposalId()==null ? 200 : 201)
                    .cacheControl(CacheControl.noStore()).body(result);
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
                    .body(TheoryRecommendationService.unavailable("INVALID_RECOMMENDATION_REQUEST"));
        }
    }
}
