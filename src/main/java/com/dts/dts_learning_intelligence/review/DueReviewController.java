package com.dts.dts_learning_intelligence.review;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@RestController
@ConditionalOnProperty(prefix="dts.theory-exam-review",name="enabled",havingValue="true")
public class DueReviewController {
    private static final Set<String> LICENSE_CLASSES =
            Set.of("A1","A","B1","B","C1","C","D1","D2","D","BE","C1E","CE","D1E","D2E","DE");
    private final DueReviewQuery query;
    @Value("${dts.simulation-review.enabled:false}")
    private boolean simulationReview;

    public DueReviewController(DueReviewQuery query) {
        this.query = query;
    }

    @GetMapping(value = "/api/learning-intelligence/v1/me/reviews/due", params = "domain")
    public ResponseEntity<DueReviewQuery.Result> due(@AuthenticationPrincipal UUID user,
            @RequestParam("domain") String domain,@RequestParam("licenseClass") String license,
            @RequestParam(name="limit",defaultValue="20") int limit) {
        if (user==null) return ResponseEntity.status(401).cacheControl(CacheControl.noStore()).build();
        if (!LICENSE_CLASSES.contains(license) || limit<1 || limit>50) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
        }
        return switch (domain) {
            case "THEORY" -> ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .body(query.theory(user,license,Instant.now(),limit));
            case "SIMULATION" -> ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .body(simulationReview ? query.simulation(user,license,Instant.now(),limit)
                            : new DueReviewQuery.Result(domain,license,"SIMULATION_SCOPE_UNVERIFIED",List.of()));
            default -> ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
        };
    }
}
