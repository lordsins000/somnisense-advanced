package com.somnisense.advanced.security;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.client.oidc.authentication.logout.OidcLogoutToken;
import org.springframework.security.oauth2.client.oidc.session.OidcSessionInformation;
import org.springframework.security.oauth2.client.oidc.session.OidcSessionRegistry;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionOperations;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * PostgreSQL-backed persistent OidcSessionRegistry correlating BFF HTTP sessions
 * with OIDC Provider session IDs (sid), subjects (sub), issuers (iss), and audiences (aud).
 */
public class JdbcOidcSessionRegistry implements OidcSessionRegistry {

    private static final TypeReference<Map<String, String>> STRING_MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, Object>> CLAIM_MAP_TYPE = new TypeReference<>() {};

    private final JdbcOperations jdbc;
    private final ObjectMapper objectMapper;
    private final java.time.Duration sessionTimeout;
    private final TransactionOperations bffTx;

    public JdbcOidcSessionRegistry(JdbcOperations jdbc, ObjectMapper objectMapper) {
        this(jdbc, objectMapper, java.time.Duration.ofMinutes(30), null);
    }

    public JdbcOidcSessionRegistry(JdbcOperations jdbc, ObjectMapper objectMapper, java.time.Duration sessionTimeout) {
        this(jdbc, objectMapper, sessionTimeout, null);
    }

    public JdbcOidcSessionRegistry(
            JdbcOperations jdbc,
            ObjectMapper objectMapper,
            java.time.Duration sessionTimeout,
            PlatformTransactionManager transactionManager
    ) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.sessionTimeout = (sessionTimeout != null && !sessionTimeout.isNegative() && !sessionTimeout.isZero())
                ? sessionTimeout
                : java.time.Duration.ofMinutes(30);
        this.bffTx = transactionManager != null
                ? RlsTransactionConfiguration.createBffTransactionOperations(transactionManager)
                : TransactionOperations.withoutTransaction();
    }

    @Override
    public void saveSessionInformation(OidcSessionInformation info) {
        if (info == null || info.getPrincipal() == null) {
            return;
        }
        bffTx.execute(status -> {
            doSaveSessionInformation(info);
            return null;
        });
    }

    private void doSaveSessionInformation(OidcSessionInformation info) {
        OidcUser user = info.getPrincipal();
        String clientSessionId = info.getSessionId();
        String issuer = user.getIssuer() != null
                ? user.getIssuer().toString()
                : String.valueOf(user.getClaims().getOrDefault("iss", ""));
        String subject = user.getSubject() != null ? user.getSubject() : user.getName();
        String oidcSessionId = user.getClaimAsString("sid");
        List<String> audiences = user.getAudience() != null ? user.getAudience() : List.of();
        String principalName = (subject != null && !subject.isBlank()) ? subject : clientSessionId;

        OidcIdToken idToken = user.getIdToken();
        String tokenValue = idToken != null ? idToken.getTokenValue() : "";
        Instant issuedAt = (idToken != null && idToken.getIssuedAt() != null) ? idToken.getIssuedAt() : Instant.now();
        Instant idTokenExp = idToken != null ? idToken.getExpiresAt() : null;
        Instant sessionBackedExp = Instant.now().plus(sessionTimeout);
        Instant effectiveExpiry = (idTokenExp != null && idTokenExp.isAfter(sessionBackedExp))
                ? idTokenExp
                : sessionBackedExp;
        Map<String, Object> claims = idToken != null ? idToken.getClaims() : user.getClaims();

        String audiencesJson = writeJson(audiences);
        String authoritiesJson = writeJson(info.getAuthorities() != null ? info.getAuthorities() : Map.of());
        String claimsJson = writeJson(claims != null ? claims : Map.of());

        // Advisory lock serializes concurrent session writes per subject to avoid correlation races.
        String lockKey = issuer + ":" + principalName;
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtext(?))", Object.class, lockKey);

        jdbc.update("""
                INSERT INTO oidc_provider_sessions (
                    client_session_id,
                    oidc_issuer,
                    oidc_subject,
                    oidc_session_id,
                    oidc_audiences_json,
                    principal_name,
                    authorities_json,
                    id_token_value,
                    id_token_issued_at,
                    id_token_expires_at,
                    id_token_claims_json,
                    created_at,
                    expires_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW(), ?)
                ON CONFLICT (client_session_id) DO UPDATE SET
                    oidc_issuer = EXCLUDED.oidc_issuer,
                    oidc_subject = EXCLUDED.oidc_subject,
                    oidc_session_id = EXCLUDED.oidc_session_id,
                    oidc_audiences_json = EXCLUDED.oidc_audiences_json,
                    principal_name = EXCLUDED.principal_name,
                    authorities_json = EXCLUDED.authorities_json,
                    id_token_value = EXCLUDED.id_token_value,
                    id_token_issued_at = EXCLUDED.id_token_issued_at,
                    id_token_expires_at = EXCLUDED.id_token_expires_at,
                    id_token_claims_json = EXCLUDED.id_token_claims_json,
                    expires_at = EXCLUDED.expires_at
                """,
                clientSessionId,
                issuer,
                subject,
                oidcSessionId,
                audiencesJson,
                principalName,
                authoritiesJson,
                tokenValue,
                Timestamp.from(issuedAt),
                idTokenExp != null ? Timestamp.from(idTokenExp) : null,
                claimsJson,
                Timestamp.from(effectiveExpiry)
        );
    }

    @Override
    public OidcSessionInformation removeSessionInformation(String clientSessionId) {
        if (clientSessionId == null || clientSessionId.isBlank()) {
            return null;
        }
        return bffTx.execute(status -> {
            List<OidcSessionInformation> found = jdbc.query(
                    "SELECT * FROM oidc_provider_sessions WHERE client_session_id = ?",
                    (rs, rowNum) -> mapRow(rs),
                    clientSessionId
            );
            jdbc.update("DELETE FROM oidc_provider_sessions WHERE client_session_id = ?", clientSessionId);
            return found.isEmpty() ? null : found.getFirst();
        });
    }

    @Override
    public Iterable<OidcSessionInformation> removeSessionInformation(OidcLogoutToken token) {
        if (token == null || token.getIssuer() == null) {
            return List.of();
        }
        return bffTx.execute(status -> {
            String issuer = token.getIssuer().toString();
            List<String> tokenAudiences = token.getAudience() != null ? token.getAudience() : List.of();
            String sid = token.getSessionId();
            String subject = token.getSubject();

            List<OidcSessionInformation> candidates;
            if (sid != null && !sid.isBlank()) {
                candidates = jdbc.query(
                        "SELECT * FROM oidc_provider_sessions WHERE oidc_issuer = ? AND oidc_session_id = ?",
                        (rs, rowNum) -> mapRow(rs),
                        issuer,
                        sid
                );
            } else if (subject != null && !subject.isBlank()) {
                candidates = jdbc.query(
                        "SELECT * FROM oidc_provider_sessions WHERE oidc_issuer = ? AND oidc_subject = ?",
                        (rs, rowNum) -> mapRow(rs),
                        issuer,
                        subject
                );
            } else {
                return List.of();
            }

            List<OidcSessionInformation> matched = candidates.stream()
                    .filter(info -> {
                        List<String> storedAudiences = info.getPrincipal().getAudience();
                        return storedAudiences != null
                                && !tokenAudiences.isEmpty()
                                && !Collections.disjoint(tokenAudiences, storedAudiences);
                    })
                    .toList();

            for (OidcSessionInformation info : matched) {
                jdbc.update("DELETE FROM oidc_provider_sessions WHERE client_session_id = ?", info.getSessionId());
            }
            return matched;
        });
    }

    public List<String> removeAllByPrincipalName(String principalName) {
        if (principalName == null || principalName.isBlank()) {
            return List.of();
        }
        return bffTx.execute(status -> {
            List<String> ids = jdbc.queryForList(
                    "SELECT client_session_id FROM oidc_provider_sessions WHERE principal_name = ?",
                    String.class,
                    principalName
            );
            jdbc.update("DELETE FROM oidc_provider_sessions WHERE principal_name = ?", principalName);
            return ids;
        });
    }

    public void purgeExpired() {
        bffTx.execute(status -> {
            jdbc.update("DELETE FROM oidc_provider_sessions WHERE expires_at IS NOT NULL AND expires_at < NOW()");
            return null;
        });
    }

    private OidcSessionInformation mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        String clientSessionId = rs.getString("client_session_id");
        String tokenValue = rs.getString("id_token_value");
        Instant issuedAt = rs.getTimestamp("id_token_issued_at").toInstant();
        Timestamp expTs = rs.getTimestamp("id_token_expires_at");
        Instant expiresAt = expTs != null ? expTs.toInstant() : issuedAt.plusSeconds(300);

        Map<String, Object> rawClaims = readJson(rs.getString("id_token_claims_json"), CLAIM_MAP_TYPE, new LinkedHashMap<>());
        // Ensure temporal and core claims retain valid types for DefaultOidcUser/OidcIdToken accessors.
        rawClaims.putIfAbsent("iss", rs.getString("oidc_issuer"));
        rawClaims.putIfAbsent("sub", rs.getString("oidc_subject"));
        if (rs.getString("oidc_session_id") != null) {
            rawClaims.putIfAbsent("sid", rs.getString("oidc_session_id"));
        }
        List<String> storedAudiences = readJson(rs.getString("oidc_audiences_json"), STRING_LIST_TYPE, List.of());
        rawClaims.put("aud", storedAudiences);

        Map<String, String> authoritiesMap = readJson(rs.getString("authorities_json"), STRING_MAP_TYPE, Map.of());
        OidcIdToken idToken = new OidcIdToken(tokenValue, issuedAt, expiresAt, rawClaims);
        Set<GrantedAuthority> granted = Set.of();
        OidcUser oidcUser = new DefaultOidcUser(granted, idToken, "sub");
        return new OidcSessionInformation(clientSessionId, authoritiesMap, oidcUser);
    }

    private String writeJson(Object value) {
        return objectMapper.writeValueAsString(value);
    }

    private <T> T readJson(String json, TypeReference<T> typeRef, T fallback) {
        if (json == null || json.isBlank()) {
            return fallback;
        }
        try {
            return objectMapper.readValue(json.getBytes(StandardCharsets.UTF_8), typeRef);
        } catch (Exception ex) {
            return fallback;
        }
    }
}
