package com.dts.dts_learning_intelligence.assessment;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(prefix = "dts.learner-profile", name = "enabled", havingValue = "true")
class LearnerProfileRuntimeConfiguration {
    private final LearnerProfileRefresh refresh;

    LearnerProfileRuntimeConfiguration(JdbcTemplate jdbc, LearnerProfileRebuildService rebuild,
                                       @Value("${dts.learner-profile.theory-bank}") String bank) {
        if (bank.isBlank() || bank.length() > 64) throw new IllegalArgumentException("Invalid Learner Profile Theory bank");
        this.refresh = new LearnerProfileRefresh(jdbc,rebuild,bank);
    }

    @Scheduled(fixedDelayString = "${dts.learner-profile.poll-ms:15000}")
    void refresh() {
        refresh.refreshBatch();
    }
}
