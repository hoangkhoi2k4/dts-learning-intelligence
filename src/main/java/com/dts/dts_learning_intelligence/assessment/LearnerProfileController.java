package com.dts.dts_learning_intelligence.assessment;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;
import java.util.UUID;

@RestController
@ConditionalOnProperty(prefix = "dts.learner-profile", name = "enabled", havingValue = "true")
public class LearnerProfileController {
    private static final Set<String> LICENSES = Set.of(
            "A1","A","B1","B","C1","C","D1","D2","D","BE","C1E","CE","D1E","D2E","DE");
    private final LearnerProfileQuery profiles;

    public LearnerProfileController(LearnerProfileQuery profiles) {
        this.profiles = profiles;
    }

    @GetMapping(value = "/api/learning-intelligence/v1/me/profile", params = "domain")
    public ResponseEntity<LearnerProfileQuery.View> getMyProfile(
            @AuthenticationPrincipal UUID user, @RequestParam("domain") String domain,
            @RequestParam("licenseClass") String license) {
        if (user == null) return ResponseEntity.status(401).cacheControl(CacheControl.noStore()).build();
        if (!LICENSES.contains(license)) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
        }
        return switch (domain) {
            case "THEORY" -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(profiles.theory(user,license));
            case "SIMULATION" -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(profiles.simulation(user,license));
            default -> ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
        };
    }
}
