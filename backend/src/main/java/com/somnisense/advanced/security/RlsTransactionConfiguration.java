package com.somnisense.advanced.security;

import jakarta.persistence.EntityManagerFactory;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.transaction.autoconfigure.TransactionManagerCustomizers;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Configures {@link TenantContextJpaTransactionManager} as the primary transaction manager
 * and ensures Spring Session JDBC executes strictly inside {@code ROLE_bff_session_store}
 * transactions (Decision D1 Option A).
 */
@Configuration
public class RlsTransactionConfiguration {

    @Bean(name = "transactionManager")
    @Primary
    public TenantContextJpaTransactionManager transactionManager(
            EntityManagerFactory emf,
            DataSource dataSource,
            ObjectProvider<TransactionManagerCustomizers> customizers
    ) {
        TenantContextJpaTransactionManager txManager = new TenantContextJpaTransactionManager(emf, dataSource);
        customizers.ifAvailable(c -> c.customize(txManager));
        return txManager;
    }

    /**
     * Consumed automatically by Spring Session's {@code JdbcHttpSessionConfiguration}
     * ({@code @Qualifier("springSessionTransactionOperations")}). Uses {@code PROPAGATION_REQUIRES_NEW}
     * when called inside an outer non-BFF transaction and {@code PROPAGATION_REQUIRED} otherwise.
     */
    @Bean(name = "springSessionTransactionOperations")
    public TransactionOperations springSessionTransactionOperations(PlatformTransactionManager transactionManager) {
        return createBffTransactionOperations(transactionManager);
    }

    public static TransactionOperations createBffTransactionOperations(PlatformTransactionManager transactionManager) {
        TransactionTemplate requiredTx = new TransactionTemplate(transactionManager);
        requiredTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);

        TransactionTemplate requiresNewTx = new TransactionTemplate(transactionManager);
        requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        return new TransactionOperations() {
            @Override
            public <T> @Nullable T execute(TransactionCallback<T> action) throws TransactionException {
                boolean activeTx = TransactionSynchronizationManager.isActualTransactionActive();
                DbExecutionContext current = DbContextHolder.get();
                boolean needsNewTx = activeTx && (current == null || !current.hasRole("ROLE_bff_session_store"));
                TransactionTemplate chosen = needsNewTx ? requiresNewTx : requiredTx;
                return DbContextHolder.runWithContext(
                        DbExecutionContext.bffSessionStore(),
                        () -> chosen.execute(action)
                );
            }
        };
    }
}
