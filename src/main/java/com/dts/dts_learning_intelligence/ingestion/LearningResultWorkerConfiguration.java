package com.dts.dts_learning_intelligence.ingestion;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(prefix = "dts.learning-results", name = "enabled", havingValue = "true")
class LearningResultWorkerConfiguration {
    private final LearningResultIngestion ingestion;

    LearningResultWorkerConfiguration(LearningResultIngestion ingestion) {
        this.ingestion = ingestion;
    }

    @Scheduled(fixedDelayString = "${dts.learning-results.poll-ms:1000}")
    void process() {
        ingestion.processNext();
    }
}
