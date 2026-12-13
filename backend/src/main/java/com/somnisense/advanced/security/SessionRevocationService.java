package com.somnisense.advanced.security;

import com.somnisense.advanced.config.OidcProperties;
import com.somnisense.advanced.domain.UserEntity;
import java.util.LinkedHashSet;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.Session;
import org.springframework.session.events.SessionDestroyedEvent;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Coordinates revocation across Spring Session JDBC, persistent OIDC session mappings,
 * and OAuth2AuthorizedClient storage upon logout, back-channel logout, or admin suspension.
 * All operations bind {@code ROLE_bff_session_store} prior to beginning PostgreSQL transactions.
 */
@Service
public class SessionRevocationService {

    private final ObjectProvider<FindByIndexNameSessionRepository<? extends Session>> sessionRepositoryProvider;
    private final ObjectProvider<JdbcOidcSessionRegistry> oidcSessionRegistryProvider;
    private final ObjectProvider<OAuth2AuthorizedClientService> authorizedClientServiceProvider;
    private final ObjectProvider<JdbcOperations> jdbcProvider;
    private final OidcProperties oidcProperties;
    private final TransactionOperations bffTx;
    private final TransactionTemplate bffRequiresNewTx;

    public SessionRevocationService(
            ObjectProvider<FindByIndexNameSessionRepository<? extends Session>> sessionRepositoryProvider,
            ObjectProvider<JdbcOidcSessionRegistry> oidcSessionRegistryProvider,
            ObjectProvider<OAuth2AuthorizedClientService> authorizedClientServiceProvider,
            ObjectProvider<JdbcOperations> jdbcProvider,
            OidcProperties oidcProperties,
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider
    ) {
        this.sessionRepositoryProvider = sessionRepositoryProvider;
        this.oidcSessionRegistryProvider = oidcSessionRegistryProvider;
        this.authorizedClientServiceProvider = authorizedClientServiceProvider;
        this.jdbcProvider = jdbcProvider;
        this.oidcProperties = oidcProperties;
        PlatformTransactionManager txManager = transactionManagerProvider.getIfAvailable();
        if (txManager != null) {
            this.bffTx = RlsTransactionConfiguration.createBffTransactionOperations(txManager);
            TransactionTemplate rn = new TransactionTemplate(txManager);
            rn.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            this.bffRequiresNewTx = rn;
        } else {
            this.bffTx = TransactionOperations.withoutTransaction();
            this.bffRequiresNewTx = null;
        }
    }

    public void revokeSessionById(String sessionId, String principalName) {
        bffTx.execute(status -> {
            if (sessionId != null && !sessionId.isBlank()) {
                FindByIndexNameSessionRepository<? extends Session> repo = sessionRepositoryProvider.getIfAvailable();
                if (repo != null) {
                    repo.deleteById(sessionId);
                }
                JdbcOidcSessionRegistry oidcRegistry = oidcSessionRegistryProvider.getIfAvailable();
                if (oidcRegistry != null) {
                    oidcRegistry.removeSessionInformation(sessionId);
                }
            }
            if (principalName != null && !principalName.isBlank()) {
                removeAuthorizedClientIfNoActiveSessions(principalName);
            }
            return null;
        });
    }

    public int revokeAllSessionsForUser(UserEntity user) {
        if (user == null || user.getOidcSubject() == null || user.getOidcSubject().isBlank()) {
            return 0;
        }
        String principalName = user.getOidcSubject().trim();
        Integer count = DbContextHolder.runWithContext(DbExecutionContext.bffSessionStore(), () -> {
            if (bffRequiresNewTx != null) {
                return bffRequiresNewTx.execute(status -> doRevokeAllForPrincipal(principalName));
            }
            return doRevokeAllForPrincipal(principalName);
        });
        return count != null ? count : 0;
    }

    private int doRevokeAllForPrincipal(String principalName) {
        Set<String> sessionIds = new LinkedHashSet<>();

        FindByIndexNameSessionRepository<? extends Session> repo = sessionRepositoryProvider.getIfAvailable();
        if (repo != null) {
            sessionIds.addAll(repo.findByPrincipalName(principalName).keySet());
        }
        JdbcOidcSessionRegistry oidcRegistry = oidcSessionRegistryProvider.getIfAvailable();
        if (oidcRegistry != null) {
            sessionIds.addAll(oidcRegistry.removeAllByPrincipalName(principalName));
        }

        if (repo != null) {
            for (String sessionId : sessionIds) {
                repo.deleteById(sessionId);
            }
        }
        JdbcOperations jdbc = jdbcProvider.getIfAvailable();
        if (jdbc != null) {
            jdbc.update("DELETE FROM spring_session WHERE principal_name = ?", principalName);
            jdbc.update("DELETE FROM oidc_provider_sessions WHERE principal_name = ?", principalName);
            jdbc.update("DELETE FROM oauth2_authorized_client WHERE principal_name = ?", principalName);
        } else {
            doRemoveAuthorizedClient(principalName);
        }
        return sessionIds.size();
    }

    @EventListener
    public void onSessionDestroyed(SessionDestroyedEvent event) {
        if (event == null || event.getSessionId() == null) {
            return;
        }
        bffTx.execute(status -> {
            JdbcOidcSessionRegistry oidcRegistry = oidcSessionRegistryProvider.getIfAvailable();
            if (oidcRegistry != null) {
                oidcRegistry.removeSessionInformation(event.getSessionId());
            }
            return null;
        });
    }

    public void removeAuthorizedClient(String principalName) {
        if (principalName == null || principalName.isBlank()) {
            return;
        }
        bffTx.execute(status -> {
            doRemoveAuthorizedClient(principalName);
            return null;
        });
    }

    private void doRemoveAuthorizedClient(String principalName) {
        OAuth2AuthorizedClientService service = authorizedClientServiceProvider.getIfAvailable();
        if (service != null) {
            service.removeAuthorizedClient(oidcProperties.effectiveRegistrationId(), principalName);
        }
        JdbcOperations jdbc = jdbcProvider.getIfAvailable();
        if (jdbc != null) {
            jdbc.update("DELETE FROM oauth2_authorized_client WHERE principal_name = ?", principalName);
        }
    }

    private void removeAuthorizedClientIfNoActiveSessions(String principalName) {
        FindByIndexNameSessionRepository<? extends Session> repo = sessionRepositoryProvider.getIfAvailable();
        if (repo == null || repo.findByPrincipalName(principalName).isEmpty()) {
            doRemoveAuthorizedClient(principalName);
        }
    }
}
