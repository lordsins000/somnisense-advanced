package com.somnisense.advanced.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "somnisense.security.oidc")
public record OidcProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("keycloak") String registrationId,
        @DefaultValue("") String issuerUri,
        @DefaultValue("") String clientId,
        @DefaultValue("") String clientSecret,
        @DefaultValue("somnisense-advanced-api") String expectedAudience,
        @DefaultValue("") String sessionCookieName,
        @DefaultValue("3") int maxSessionsPerUser,
        @DefaultValue("/") String postLoginRedirectUri,
        @DefaultValue("/") String postLogoutRedirectUri,
        @DefaultValue("") String authorizationUri,
        @DefaultValue("") String tokenUri,
        @DefaultValue("") String jwkSetUri,
        @DefaultValue("") String userInfoUri,
        @DefaultValue("") String endSessionUri,
        @DefaultValue("") String revocationUri
) {
    public String effectiveRegistrationId() {
        return (registrationId == null || registrationId.isBlank()) ? "keycloak" : registrationId.trim();
    }

    public String effectiveSessionCookieName(boolean localProfile) {
        if (sessionCookieName != null && !sessionCookieName.isBlank()) {
            return sessionCookieName.trim();
        }
        return localProfile ? "SOMNISENSE_SESSION" : "__Host-SOMNISENSE_SESSION";
    }

    public int effectiveMaxSessionsPerUser() {
        return Math.max(1, maxSessionsPerUser);
    }
}
