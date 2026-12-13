package com.somnisense.advanced.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

class DatabaseStartupSafetyTest {

    private static final AtomicBoolean INFRASTRUCTURE_INITIALIZED = new AtomicBoolean();

    @BeforeEach
    void resetProbe() {
        INFRASTRUCTURE_INITIALIZED.set(false);
    }

    @Test
    void localStageFiveTargetWithFlywayDisabledIsAcceptedFromActualYaml() throws IOException {
        StandardEnvironment environment = environment("local", Map.of("SPRING_FLYWAY_ENABLED", "false"));

        DatabaseStartupSafetyValidator.validate(environment);

        assertThat(environment.getProperty("spring.datasource.url"))
                .isEqualTo("jdbc:postgresql://127.0.0.1:5435/somnisense_advanced");
        assertThat(environment.getProperty("spring.flyway.enabled", Boolean.class)).isFalse();
    }

    @Test
    void localCanonicalTargetIsRejectedEvenWhenFlywayIsDisabled() throws IOException {
        StandardEnvironment environment = environment("local", Map.of(
                "SOMNISENSE_DB_PORT", "5434",
                "SPRING_FLYWAY_ENABLED", "false"
        ));

        assertThatThrownBy(() -> DatabaseStartupSafetyValidator.validate(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("canonical local PostgreSQL :5434");
    }

    @Test
    void localCanonicalTargetIsRejectedWhenFlywayIsEnabled() throws IOException {
        StandardEnvironment environment = environment("local", Map.of(
                "SOMNISENSE_DB_PORT", "5434",
                "SPRING_FLYWAY_ENABLED", "true"
        ));

        assertThatThrownBy(() -> DatabaseStartupSafetyValidator.validate(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("canonical local PostgreSQL :5434");
    }

    @Test
    void missingLocalFlywayOverrideFailsClosedForStageFiveTarget() throws IOException {
        StandardEnvironment environment = environment("local", Map.of());

        assertThatThrownBy(() -> DatabaseStartupSafetyValidator.validate(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Flyway must be disabled for the isolated local Stage 5 target");
    }

    @Test
    void canonicalTargetWithFlywayEnabledIsRejected() throws IOException {
        StandardEnvironment environment = environment("prod", Map.of(
                "SOMNISENSE_DB_HOST", "127.0.0.1",
                "SOMNISENSE_DB_PORT", "5434",
                "SPRING_FLYWAY_ENABLED", "true"
        ));

        assertThatThrownBy(() -> DatabaseStartupSafetyValidator.validate(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("canonical local PostgreSQL :5434");
    }

    @Test
    void productionRequiresAnExplicitDatabaseHostAndPreservesConfiguredFlyway() throws IOException {
        StandardEnvironment missingHost = environment("prod", Map.of());
        assertThatThrownBy(() -> DatabaseStartupSafetyValidator.validate(missingHost))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("missing or invalid");

        StandardEnvironment production = environment("prod", Map.of(
                "SOMNISENSE_DB_HOST", "db.production.example",
                "SOMNISENSE_DB_PORT", "5432",
                "SPRING_FLYWAY_ENABLED", "true"
        ));
        DatabaseStartupSafetyValidator.validate(production);
        assertThat(production.getProperty("spring.flyway.enabled", Boolean.class)).isTrue();
    }

    @Test
    void missingFlywayBindingFailsClosed() throws IOException {
        StandardEnvironment environment = environment("prod", Map.of(
                "SOMNISENSE_DB_HOST", "db.production.example"));

        assertThatThrownBy(() -> DatabaseStartupSafetyValidator.validate(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("missing or invalid");
    }

    @Test
    void systemEnvironmentOverridesYamlUsingSpringRelaxedBinding() throws IOException {
        StandardEnvironment environment = environment("local", Map.of(
                "SOMNISENSE_DB_PORT", "5435",
                "SPRING_FLYWAY_ENABLED", "true"
        ));

        assertThat(environment.getProperty("spring.flyway.enabled", Boolean.class)).isTrue();
        assertThatThrownBy(() -> DatabaseStartupSafetyValidator.validate(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Flyway must be disabled");
    }

    @Test
    void datasourceEnvironmentOverrideIsValidatedInsteadOfYamlTarget() throws IOException {
        StandardEnvironment environment = environment("prod", Map.of(
                "SOMNISENSE_DB_HOST", "db.production.example",
                "SPRING_DATASOURCE_URL", "jdbc:postgresql://127.0.0.1:5434/somnisense_advanced",
                "SPRING_FLYWAY_ENABLED", "false"
        ));

        assertThatThrownBy(() -> DatabaseStartupSafetyValidator.validate(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("canonical local PostgreSQL :5434");
    }

    @Test
    void hikariJdbcUrlOverrideIsValidatedAsTheEffectiveDatasourceTarget() throws IOException {
        StandardEnvironment environment = environment("prod", Map.of(
                "SOMNISENSE_DB_HOST", "db.production.example",
                "SPRING_FLYWAY_ENABLED", "false",
                "SPRING_DATASOURCE_HIKARI_JDBC_URL", "jdbc:postgresql://127.0.0.1:5434/somnisense_advanced"
        ));

        assertThatThrownBy(() -> DatabaseStartupSafetyValidator.validate(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("canonical local PostgreSQL :5434");
    }

    @Test
    void separateFlywayTargetIsValidatedWhenMigrationsAreEnabled() throws IOException {
        StandardEnvironment environment = environment("prod", Map.of(
                "SOMNISENSE_DB_HOST", "db.production.example",
                "SPRING_FLYWAY_ENABLED", "true",
                "SPRING_FLYWAY_URL", "jdbc:postgresql://localhost:5434/somnisense_advanced"
        ));

        assertThatThrownBy(() -> DatabaseStartupSafetyValidator.validate(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("canonical local PostgreSQL :5434");
    }

    @Test
    void unverifiableJndiDatasourceFailsClosed() throws IOException {
        StandardEnvironment environment = environment("prod", Map.of(
                "SOMNISENSE_DB_HOST", "db.production.example",
                "SPRING_FLYWAY_ENABLED", "false",
                "SPRING_DATASOURCE_JNDI_NAME", "java:comp/env/jdbc/somnisense"
        ));

        assertThatThrownBy(() -> DatabaseStartupSafetyValidator.validate(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JNDI datasource targets cannot be verified");
    }

    @Test
    void unverifiableCustomDatasourceTypeFailsClosed() throws IOException {
        StandardEnvironment environment = environment("prod", Map.of(
                "SOMNISENSE_DB_HOST", "db.production.example",
                "SPRING_FLYWAY_ENABLED", "false",
                "SPRING_DATASOURCE_TYPE", "com.example.CustomDataSource"
        ));

        assertThatThrownBy(() -> DatabaseStartupSafetyValidator.validate(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("custom datasource types cannot be verified");
    }

    @Test
    void conflictingProfilesAreRejected() throws IOException {
        StandardEnvironment environment = environment("local,prod", Map.of(
                "SOMNISENSE_DB_PORT", "5435",
                "SPRING_FLYWAY_ENABLED", "false"
        ));

        assertThatThrownBy(() -> DatabaseStartupSafetyValidator.validate(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cannot be active together");
    }

    @Test
    void malformedDatasourceAndEmbeddedCredentialsAreNeverEchoed() throws IOException {
        StandardEnvironment environment = environment("prod", Map.of(
                "SPRING_DATASOURCE_URL", "jdbc:postgresql://user:sentinel-secret@/missing-db",
                "SPRING_FLYWAY_ENABLED", "false"
        ));

        assertThatThrownBy(() -> DatabaseStartupSafetyValidator.validate(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("missing or invalid")
                .hasMessageNotContaining("sentinel-secret")
                .hasMessageNotContaining("jdbc:postgresql");
    }

    @Test
    void startupGuardRejectsBeforeRegularInfrastructureBeansInitialize() {
        new ApplicationContextRunner()
                .withUserConfiguration(DatabaseStartupSafetyConfiguration.class, InfrastructureProbe.class)
                .withPropertyValues(
                        "spring.profiles.active=prod",
                        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5434/somnisense_advanced",
                        "spring.flyway.enabled=true"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("canonical local PostgreSQL :5434");
                    assertThat(INFRASTRUCTURE_INITIALIZED).isFalse();
                });
    }

    private static StandardEnvironment environment(String activeProfiles, Map<String, Object> overrides)
            throws IOException {
        StandardEnvironment environment = new StandardEnvironment();
        environment.setActiveProfiles(activeProfiles.split(","));
        MutablePropertySources sources = environment.getPropertySources();
        sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);

        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        List<PropertySource<?>> base = loader.load(
                "application", new ClassPathResource("application.yml"));
        base.forEach(sources::addLast);
        if (activeProfiles.contains("local")) {
            List<PropertySource<?>> local = loader.load(
                    "application-local", new ClassPathResource("application-local.yml"));
            local.forEach(sources::addFirst);
        }
        sources.addFirst(new SystemEnvironmentPropertySource("testSystemEnvironment", overrides));
        return environment;
    }

    @Configuration(proxyBeanMethods = false)
    static class InfrastructureProbe {
        @Bean
        DataSource dataSource() {
            INFRASTRUCTURE_INITIALIZED.set(true);
            return org.mockito.Mockito.mock(DataSource.class);
        }
    }
}
