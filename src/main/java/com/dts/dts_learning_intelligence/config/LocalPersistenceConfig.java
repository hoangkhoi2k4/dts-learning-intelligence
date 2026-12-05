package com.dts.dts_learning_intelligence.config;

import com.dts.dts_learning_intelligence.entity.SkillTaxonomy;
import com.dts.dts_learning_intelligence.repository.SkillTaxonomyRepository;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

@Configuration(proxyBeanMethods = false)
@Profile("local")
@EntityScan(basePackageClasses = SkillTaxonomy.class)
@EnableJpaRepositories(basePackageClasses = SkillTaxonomyRepository.class)
public class LocalPersistenceConfig {
}