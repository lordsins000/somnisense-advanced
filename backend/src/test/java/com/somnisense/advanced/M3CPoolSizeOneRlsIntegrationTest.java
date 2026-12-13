package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.PatientEntity;
import com.somnisense.advanced.domain.RecordingSessionEntity;
import com.somnisense.advanced.repository.PatientRepository;
import com.somnisense.advanced.repository.RecordingSessionRepository;
import com.somnisense.advanced.repository.TenantRepository;
import com.somnisense.advanced.security.DbContextHolder;
import com.somnisense.advanced.security.DbExecutionContext;
import com.somnisense.advanced.security.TenantContextJpaTransactionManager;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManagerFactory;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.transaction.autoconfigure.TransactionManagerCustomizers;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * M3-C-I3 AT-6 Verification: Real HikariCP pool size 1 sequential reuse across
 * commit, rollback, context-init exception eviction, and zero leaked GUCs.
 */
@SpringBootTest(properties = "spring.main.allow-bean-definition-overriding=true")
@ActiveProfiles("local")
class M3CPoolSizeOneRlsIntegrationTest {

    @TempDir
    static Path tempStorageRoot;

    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("somnisense_advanced")
            .withUsername("somnisense_pg_admin")
            .withPassword("test_admin_pwd_123");

    private static final UUID TENANT_A = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final UUID TENANT_B = UUID.fromString("00000000-0000-4000-8000-0000000000b1");
    private static final AtomicBoolean FAIL_NEXT_GUC_BIND = new AtomicBoolean(false);

    @BeforeAll
    static void startPostgresWithSplitRoles() throws Exception {
        postgres.start();
        try (Connection conn = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement st = conn.createStatement()) {
            st.execute("CREATE ROLE somnisense_migrator WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'test_mig_pwd'");
            st.execute("CREATE ROLE somnisense_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'test_app_pwd'");
            st.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC");
            st.execute("REVOKE ALL ON DATABASE somnisense_advanced FROM PUBLIC");
            st.execute("ALTER DATABASE somnisense_advanced OWNER TO somnisense_migrator");
            st.execute("ALTER SCHEMA public OWNER TO somnisense_migrator");
            st.execute("GRANT CONNECT ON DATABASE somnisense_advanced TO somnisense_migrator, somnisense_app");
            st.execute("GRANT USAGE, CREATE ON SCHEMA public TO somnisense_migrator");
            st.execute("GRANT USAGE ON SCHEMA public TO somnisense_app");
        }
    }

    @AfterAll
    static void stopPostgres() {
        DbContextHolder.clear();
        postgres.stop();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry reg) {
        reg.add("spring.datasource.url", postgres::getJdbcUrl);
        reg.add("spring.flyway.enabled", () -> true);
        reg.add("spring.datasource.username", () -> "somnisense_app");
        reg.add("spring.datasource.password", () -> "test_app_pwd");
        reg.add("spring.datasource.hikari.maximum-pool-size", () -> "1");
        reg.add("spring.datasource.hikari.minimum-idle", () -> "1");
        reg.add("spring.flyway.user", () -> "somnisense_migrator");
        reg.add("spring.flyway.password", () -> "test_mig_pwd");
        reg.add("somnisense.storage.root", () -> tempStorageRoot.toAbsolutePath().toString());
        reg.add("somnisense.security.local-jwt-secret", () -> "pool1-integration-test-hmac-key-0123456789abcdef");
    }

    @TestConfiguration
    static class FaultInjectableTxConfig {
        @Bean(name = "transactionManager")
        @Primary
        TenantContextJpaTransactionManager transactionManager(
                EntityManagerFactory emf,
                DataSource dataSource,
                ObjectProvider<TransactionManagerCustomizers> customizers
        ) {
            TenantContextJpaTransactionManager txMgr = new TenantContextJpaTransactionManager(emf, dataSource) {
                @Override
                protected void applyContextToConnection(Connection connection, DbExecutionContext context)
                        throws SQLException {
                    if (FAIL_NEXT_GUC_BIND.compareAndSet(true, false)) {
                        throw new SQLException("Simulated set_config RLS binding failure for AT-6(c)", "42501");
                    }
                    super.applyContextToConnection(connection, context);
                }
            };
            customizers.ifAvailable(c -> c.customize(txMgr));
            return txMgr;
        }
    }

    @Autowired DataSource dataSource;
    @Autowired PlatformTransactionManager txManager;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired TenantRepository tenantRepository;
    @Autowired PatientRepository patientRepository;
    @Autowired RecordingSessionRepository sessionRepository;

    @Test
    void poolSizeOneSequentialReuseCommitRollbackAndExceptionEvictionFailClosed() throws Exception {
        assertThat(dataSource.unwrap(HikariDataSource.class).getMaximumPoolSize()).isEqualTo(1);
        TransactionTemplate writeTx = new TransactionTemplate(txManager);
        TransactionTemplate readTx = new TransactionTemplate(txManager);
        readTx.setReadOnly(true);

        // Seed Tenant B and one patient/session in Tenant A and Tenant B using valid DbExecutionContext
        DbContextHolder.runWithContextVoid(
                DbExecutionContext.authenticatedUser(null, UUID.randomUUID(), "pool1-admin", List.of("ROLE_system_admin"), null, null),
                () -> writeTx.executeWithoutResult(status -> jdbcTemplate.update(
                        "INSERT INTO tenants (tenant_id, tenant_slug, display_name, tenant_status) VALUES (?, 'pool1_b', 'Pool1 B', 'ACTIVE') ON CONFLICT DO NOTHING",
                        TENANT_B))
        );

        UUID pidA = DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(TENANT_A, UUID.randomUUID(), "pool1-res-a", List.of("ROLE_researcher_analyst"), null, null),
                () -> writeTx.execute(status -> {
                    PatientEntity p = patientRepository.saveAndFlush(
                            new PatientEntity("ADV_MESA_7101", DomainEnums.CohortOrigin.MESA, TENANT_A));
                    sessionRepository.saveAndFlush(new RecordingSessionEntity(
                            p, "pool1-res-a", DomainEnums.SyncContract.CONTRACT_A_RETROSPECTIVE, 1.0, 0.0, 60.0, TENANT_A));
                    return p.getPatientId();
                })
        );
        assertThat(pidA).isNotNull();

        DbContextHolder.runWithContextVoid(
                DbExecutionContext.authenticatedUser(TENANT_B, UUID.randomUUID(), "pool1-res-b", List.of("ROLE_researcher_analyst"), null, null),
                () -> writeTx.executeWithoutResult(status -> {
                    PatientEntity p = patientRepository.saveAndFlush(
                            new PatientEntity("ADV_MESA_7102", DomainEnums.CohortOrigin.MESA, TENANT_B));
                    sessionRepository.saveAndFlush(new RecordingSessionEntity(
                            p, "pool1-res-b", DomainEnums.SyncContract.CONTRACT_A_RETROSPECTIVE, 1.0, 0.0, 60.0, TENANT_B));
                })
        );

        // 1. Commit path: Tenant A commits -> next unset transaction reuses exact PG backend PID & sees 0 rows
        Integer pidCommitA = DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(TENANT_A, UUID.randomUUID(), "pool1-res-a", List.of("ROLE_researcher_analyst"), null, null),
                () -> readTx.execute(status -> {
                    assertThat(sessionRepository.findAllByOrderByIngestedAtDesc()).hasSize(1);
                    return jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Integer.class);
                })
        );

        DbContextHolder.clear();
        Integer pidAfterCommit = readTx.execute(status -> {
            assertThat(sessionRepository.findAllByOrderByIngestedAtDesc()).isEmpty();
            assertThat(patientRepository.findAll()).isEmpty();
            assertThat(jdbcTemplate.queryForObject("SELECT current_setting('somnisense.tenant_id', true)", String.class)).isEmpty();
            assertThat(jdbcTemplate.queryForObject("SELECT current_setting('somnisense.actor_roles', true)", String.class)).isEmpty();
            return jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Integer.class);
        });
        assertThat(pidAfterCommit).isEqualTo(pidCommitA);

        // 2. Rollback path: Tenant B inserts a patient and rolls back -> next unset transaction sees 0 rows & same PID
        DbContextHolder.runWithContextVoid(
                DbExecutionContext.authenticatedUser(TENANT_B, UUID.randomUUID(), "pool1-res-b", List.of("ROLE_researcher_analyst"), null, null),
                () -> assertThatThrownBy(() -> writeTx.executeWithoutResult(status -> {
                    patientRepository.saveAndFlush(
                            new PatientEntity("ADV_MESA_7199", DomainEnums.CohortOrigin.MESA, TENANT_B));
                    throw new IllegalStateException("Forced rollback after write");
                })).isInstanceOf(IllegalStateException.class)
        );
        DbContextHolder.clear();
        Integer pidAfterRollback = readTx.execute(status -> {
            assertThat(sessionRepository.findAllByOrderByIngestedAtDesc()).isEmpty();
            assertThat(jdbcTemplate.queryForObject("SELECT current_setting('somnisense.tenant_id', true)", String.class)).isEmpty();
            return jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Integer.class);
        });
        assertThat(pidAfterRollback).isEqualTo(pidCommitA);

        // 3. Exception during set_config in doBegin -> zero app SQL executes, broken connection is evicted (new backend PID)
        AtomicInteger callbackExecutions = new AtomicInteger(0);
        FAIL_NEXT_GUC_BIND.set(true);
        DbContextHolder.runWithContextVoid(
                DbExecutionContext.authenticatedUser(TENANT_A, UUID.randomUUID(), "pool1-res-a", List.of("ROLE_researcher_analyst"), null, null),
                () -> assertThatThrownBy(() -> readTx.execute(status -> {
                    callbackExecutions.incrementAndGet();
                    return sessionRepository.findAllByOrderByIngestedAtDesc();
                })).isInstanceOf(CannotCreateTransactionException.class)
        );
        assertThat(callbackExecutions.get()).isZero();

        DbContextHolder.clear();
        Integer pidAfterEviction = readTx.execute(status -> {
            assertThat(sessionRepository.findAllByOrderByIngestedAtDesc()).isEmpty();
            return jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Integer.class);
        });
        assertThat(pidAfterEviction).isNotEqualTo(pidCommitA);
    }
}
