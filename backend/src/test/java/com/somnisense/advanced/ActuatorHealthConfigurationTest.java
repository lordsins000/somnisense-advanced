package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.Properties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.context.annotation.Bean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(classes = ActuatorHealthConfigurationTest.IsolatedHealthApplication.class)
@AutoConfigureMockMvc(addFilters = false)
class ActuatorHealthConfigurationTest {
    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ControlledDatabaseHealthIndicator databaseHealth;

    @AfterEach
    void restoreDatabaseHealth() {
        databaseHealth.setUp(true);
    }

    @Test
    void livenessExcludesDatabaseAndReadinessIncludesItWithoutPublicDetails() {
        var yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties properties = yaml.getObject();
        assertThat(properties.getProperty("management.endpoint.health.group.liveness.include")).isEqualTo("livenessState");
        assertThat(properties.getProperty("management.endpoint.health.group.readiness.include")).isEqualTo("readinessState,db");
        assertThat(properties.getProperty("management.endpoint.health.status.http-mapping.down")).isEqualTo("503");
        assertThat(properties.getProperty("management.endpoint.health.show-details")).isEqualTo("never");
        assertThat(properties.getProperty("management.endpoints.web.exposure.include")).isEqualTo("health,metrics");
    }

    @Test
    void livenessRemainsUpAndReadinessFailsClosedWhenDatabaseIsUnavailable() throws Exception {
        databaseHealth.setUp(false);

        mockMvc.perform(get("/actuator/health/liveness"))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"status\":\"UP\"}", true));

        mockMvc.perform(get("/actuator/health/readiness"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().json("{\"status\":\"DOWN\"}", true))
                .andExpect(result -> {
                    String body = result.getResponse().getContentAsString();
                    assertThat(body).doesNotContain("jdbc:postgresql", "db-user-sentinel", "db-password-sentinel",
                            "connection-message-sentinel", "connectionString", "exception");
                });
    }

    @Test
    void readinessIsUpWhenDatabaseHealthIsUp() throws Exception {
        databaseHealth.setUp(true);

        mockMvc.perform(get("/actuator/health/readiness"))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"status\":\"UP\"}", true));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {
            DataSourceAutoConfiguration.class,
            HibernateJpaAutoConfiguration.class,
            FlywayAutoConfiguration.class,
            SecurityAutoConfiguration.class,
            SecurityFilterAutoConfiguration.class
    })
    static class IsolatedHealthApplication {
        @Bean(name = "dbHealthIndicator")
        ControlledDatabaseHealthIndicator dbHealthIndicator() {
            return new ControlledDatabaseHealthIndicator();
        }
    }

    static final class ControlledDatabaseHealthIndicator implements HealthIndicator {
        private final AtomicBoolean up = new AtomicBoolean(true);

        void setUp(boolean value) {
            up.set(value);
        }

        @Override
        public Health health() {
            if (up.get()) return Health.up().build();
            return Health.down()
                    .withDetail("connectionString", "jdbc:postgresql://db-user-sentinel/db-password-sentinel")
                    .withDetail("message", "connection-message-sentinel")
                    .build();
        }
    }
}
