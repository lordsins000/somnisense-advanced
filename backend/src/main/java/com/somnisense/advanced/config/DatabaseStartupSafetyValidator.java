package com.somnisense.advanced.config;

import java.net.URI;
import java.util.Locale;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/** Validates effective database targets before DataSource and Flyway singletons initialize. */
public final class DatabaseStartupSafetyValidator {

    private static final int CANONICAL_LOCAL_PORT = 5434;
    private static final int STAGE_FIVE_LOCAL_PORT = 5435;
    private static final String HIKARI_DATASOURCE_TYPE = "com.zaxxer.hikari.HikariDataSource";

    private DatabaseStartupSafetyValidator() {
    }

    public static void validate(Environment environment) {
        final String jdbcUrl;
        final String flywayUrl;
        final String jndiName;
        final String datasourceType;
        final Boolean flywayEnabled;
        try {
            Binder binder = Binder.get(environment);
            String hikariJdbcUrl = binder.bind("spring.datasource.hikari.jdbc-url", String.class).orElse(null);
            String datasourceUrl = binder.bind("spring.datasource.url", String.class).orElse(null);
            jdbcUrl = isBlank(hikariJdbcUrl) ? datasourceUrl : hikariJdbcUrl;
            flywayUrl = binder.bind("spring.flyway.url", String.class).orElse(null);
            jndiName = binder.bind("spring.datasource.jndi-name", String.class).orElse(null);
            datasourceType = binder.bind("spring.datasource.type", String.class).orElse(null);
            flywayEnabled = binder.bind("spring.flyway.enabled", Boolean.class).orElse(null);
        } catch (RuntimeException invalidBinding) {
            throw invalidConfiguration();
        }

        if (!isBlank(jndiName)) {
            throw new IllegalStateException(
                    "Startup rejected: JNDI datasource targets cannot be verified by the database safety guard. "
                            + "Configure a validated PostgreSQL JDBC target."
            );
        }
        if (!isBlank(datasourceType) && !HIKARI_DATASOURCE_TYPE.equals(datasourceType.trim())) {
            throw new IllegalStateException(
                    "Startup rejected: custom datasource types cannot be verified by the database safety guard. "
                            + "Use the configured Hikari datasource or add an explicitly reviewed target validator."
            );
        }
        if (isBlank(jdbcUrl) || flywayEnabled == null) {
            throw invalidConfiguration();
        }

        boolean localProfile = environment.acceptsProfiles(Profiles.of("local"));
        boolean productionProfile = environment.acceptsProfiles(Profiles.of("prod"));
        if (localProfile && productionProfile) {
            throw new IllegalStateException(
                    "Startup rejected: 'local' and 'prod' profiles cannot be active together. Select one profile explicitly."
            );
        }

        DatabaseTarget datasourceTarget = parseTarget(jdbcUrl);
        boolean loopback = isLoopbackOrHostBridge(datasourceTarget.host());
        rejectCanonicalLocalTarget(datasourceTarget);

        if (flywayEnabled && !isBlank(flywayUrl)) {
            rejectCanonicalLocalTarget(parseTarget(flywayUrl));
        }

        if (localProfile) {
            if (datasourceTarget.port() == STAGE_FIVE_LOCAL_PORT && flywayEnabled) {
                throw new IllegalStateException(
                        "Startup rejected: Flyway must be disabled for the isolated local Stage 5 target (:5435). "
                                + "Set SPRING_FLYWAY_ENABLED=false for ordinary runtime startup."
                );
            }
            if (!loopback) {
                throw new IllegalStateException(
                        "Startup rejected: the local application profile requires a loopback PostgreSQL host."
                );
            }
        }
    }

    private static void rejectCanonicalLocalTarget(DatabaseTarget target) {
        if (isLoopbackOrHostBridge(target.host()) && target.port() == CANONICAL_LOCAL_PORT) {
            throw new IllegalStateException(
                    "Startup rejected: canonical local PostgreSQL :5434 is protected from ordinary application startup. "
                            + "Use the isolated local database target or an explicitly configured production database."
            );
        }
    }

    private static DatabaseTarget parseTarget(String jdbcUrl) {
        try {
            if (!jdbcUrl.startsWith("jdbc:postgresql://")) {
                throw invalidConfiguration();
            }
            URI uri = URI.create(jdbcUrl.substring("jdbc:".length()));
            String host = uri.getHost();
            String path = uri.getPath();
            int port = uri.getPort();
            if (!"postgresql".equalsIgnoreCase(uri.getScheme())
                    || host == null || host.isBlank()
                    || path == null || path.length() <= 1
                    || (port != -1 && (port < 1 || port > 65535))) {
                throw invalidConfiguration();
            }
            if (port == -1) {
                port = 5432;
            }
            return new DatabaseTarget(host, port);
        } catch (IllegalArgumentException invalidUrl) {
            throw invalidConfiguration();
        }
    }

    private static boolean isLoopbackOrHostBridge(String host) {
        String normalized = host.toLowerCase(Locale.ROOT);
        if (normalized.startsWith("[") && normalized.endsWith("]")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        while (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized.equals("localhost")
                || normalized.equals("host.docker.internal")
                || normalized.equals("0.0.0.0")
                || normalized.equals("::")
                || normalized.equals("::1")
                || normalized.equals("0:0:0:0:0:0:0:1")
                || normalized.startsWith("127.")
                || normalized.startsWith("::ffff:127.")
                || normalized.startsWith("::ffff:7f")
                || normalized.startsWith("0:0:0:0:0:ffff:7f");
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static IllegalStateException invalidConfiguration() {
        return new IllegalStateException(
                "Startup rejected: datasource or Flyway configuration is missing or invalid. "
                        + "Set a valid PostgreSQL target and review SPRING_FLYWAY_ENABLED. "
                        + "Credentials and datasource values are intentionally omitted."
        );
    }

    private record DatabaseTarget(String host, int port) {
    }
}
