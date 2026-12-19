package com.dts.dts_learning_intelligence;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:tc:postgresql:16-alpine:///dts_simulation_test",
        "spring.datasource.driver-class-name=org.testcontainers.jdbc.ContainerDatabaseDriver",
        "spring.datasource.username=test", "spring.datasource.password=test",
        "spring.jpa.hibernate.ddl-auto=create-drop", "dts.kafka.enabled=false",
        "dts.schema.bootstrap=false", "dts.rag.enabled=false", "dts.practice.mock-enabled=true"
})
class DtsLearningIntelligenceApplicationTests {

	@Test
	void contextLoads() {
	}

}
