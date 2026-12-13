package com.somnisense.advanced.security;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManagerFactory;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Single JpaTransactionManager that binds all six transaction-local PostgreSQL RLS GUCs
 * on the exact JDBC connection acquired in {@link #doBegin}. Fails closed and evicts the
 * connection if context initialization fails, guaranteeing zero application SQL executes
 * without active context binding.
 */
public class TenantContextJpaTransactionManager extends JpaTransactionManager {

    private static final String SET_CONTEXT_SQL = """
            SELECT pg_catalog.set_config('somnisense.tenant_id', ?, true),
                   pg_catalog.set_config('somnisense.user_id', ?, true),
                   pg_catalog.set_config('somnisense.actor_subject', ?, true),
                   pg_catalog.set_config('somnisense.actor_roles', ?, true),
                   pg_catalog.set_config('somnisense.auth_issuer', ?, true),
                   pg_catalog.set_config('somnisense.auth_subject', ?, true)
            """;

    public TenantContextJpaTransactionManager(EntityManagerFactory emf, DataSource dataSource) {
        super(Objects.requireNonNull(emf, "EntityManagerFactory is required."));
        setDataSource(Objects.requireNonNull(dataSource, "DataSource is required."));
        setJpaDialect(new HibernateJpaDialect());
        setNestedTransactionAllowed(false);
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {
        super.doBegin(transaction, definition);
        DataSource ds = getDataSource();
        if (ds == null) {
            throw new CannotCreateTransactionException("DataSource is not configured on TenantContextJpaTransactionManager.");
        }
        ConnectionHolder holder = (ConnectionHolder) TransactionSynchronizationManager.getResource(ds);
        if (holder == null) {
            cleanupTransactionSafely(transaction);
            throw new CannotCreateTransactionException("No JDBC ConnectionHolder bound after super.doBegin.");
        }
        Connection connection = holder.getConnection();
        try {
            if (connection.getAutoCommit()) {
                throw new IllegalStateException("PostgreSQL transaction connection must enforce autoCommit=false before binding is_local GUCs.");
            }
            applyContextToConnection(connection, DbContextHolder.getOrEmpty());
        } catch (Throwable ex) {
            rollbackQuietly(connection);
            evictFailedConnection(ds, connection);
            cleanupTransactionSafely(transaction);
            throw new CannotCreateTransactionException(
                    "Failed to bind PostgreSQL transaction-local RLS context before application SQL execution.",
                    ex
            );
        }
    }

    /**
     * Parameterized transaction-local ({@code is_local = true}) GUC binding.
     * Protected so adversarial pool-size-1 exception tests can inject a binding failure deterministically.
     */
    protected void applyContextToConnection(Connection connection, DbExecutionContext context) throws SQLException {
        DbExecutionContext effective = context != null ? context : DbExecutionContext.empty();
        try (PreparedStatement ps = connection.prepareStatement(SET_CONTEXT_SQL)) {
            ps.setString(1, nonNull(effective.tenantId()));
            ps.setString(2, nonNull(effective.userId()));
            ps.setString(3, nonNull(effective.actorSubject()));
            ps.setString(4, nonNull(effective.actorRoles()));
            ps.setString(5, nonNull(effective.authIssuer()));
            ps.setString(6, nonNull(effective.authSubject()));
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new SQLException("PostgreSQL RLS set_config query returned no verification row.");
                }
            }
        }
    }

    private static String nonNull(String value) {
        return value != null ? value : "";
    }

    private static void rollbackQuietly(Connection connection) {
        try {
            if (!connection.isClosed() && !connection.getAutoCommit()) {
                connection.rollback();
            }
        } catch (Exception ignored) {
        }
    }

    private static void evictFailedConnection(DataSource ds, Connection connection) {
        try {
            if (ds instanceof HikariDataSource hikari) {
                hikari.evictConnection(connection);
            } else if (ds.isWrapperFor(HikariDataSource.class)) {
                ds.unwrap(HikariDataSource.class).evictConnection(connection);
            }
        } catch (Exception ignored) {
        }
        try {
            if (!connection.isClosed()) {
                connection.abort(Runnable::run);
            }
        } catch (Exception ignored) {
        }
    }

    private void cleanupTransactionSafely(Object transaction) {
        try {
            super.doCleanupAfterCompletion(transaction);
        } catch (Exception ignored) {
        }
    }
}
