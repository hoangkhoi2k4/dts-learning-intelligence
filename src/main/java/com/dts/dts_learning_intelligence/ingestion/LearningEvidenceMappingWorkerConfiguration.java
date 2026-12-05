package com.dts.dts_learning_intelligence.ingestion;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(prefix = "dts.learning-evidence.mapping", name = "enabled", havingValue = "true")
class LearningEvidenceMappingWorkerConfiguration {
    private final LearningEvidenceMappingBinder binder;

    LearningEvidenceMappingWorkerConfiguration(LearningEvidenceMappingBinder binder) {
        this.binder = binder;
    }

    @Scheduled(fixedDelayString = "${dts.learning-evidence.mapping.poll-ms:1000}")
    void retryWaitingResult() {
        binder.bindNext();
    }
}
