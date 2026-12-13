package com.somnisense.advanced.config;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** Runs configuration validation before regular singleton initialization, including DataSource and Flyway. */
@Configuration(proxyBeanMethods = false)
public class DatabaseStartupSafetyConfiguration {

    @Bean
    static BeanFactoryPostProcessor validateDatabaseStartupConfiguration(Environment environment) {
        DatabaseStartupSafetyValidator.validate(environment);
        return beanFactory -> { };
    }
}
