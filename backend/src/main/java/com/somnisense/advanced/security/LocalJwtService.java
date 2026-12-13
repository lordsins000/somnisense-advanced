package com.somnisense.advanced.security;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.somnisense.advanced.config.AppProperties;
import jakarta.annotation.PostConstruct;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Service;

@Service
@Profile("local")
@ConditionalOnProperty(prefix = "somnisense.security", name = "local-dev-auth-enabled", havingValue = "true")
public class LocalJwtService {

    private final Environment environment;
    private final SecretKey hmacKey;

    public LocalJwtService(AppProperties props, Environment environment) {
        this.environment = environment;
        String configured = props.security().localJwtSecret();
        byte[] keyBytes;
        if (configured != null && configured.trim().length() >= 32) {
            keyBytes = configured.trim().getBytes(StandardCharsets.UTF_8);
        } else {
            keyBytes = new byte[32];
            new SecureRandom().nextBytes(keyBytes);
        }
        this.hmacKey = new SecretKeySpec(keyBytes, "HmacSHA256");
    }

    @PostConstruct
    void verifyProfileIsolation() {
        if (environment.acceptsProfiles(Profiles.of("prod"))) {
            throw new IllegalStateException("SECURITY VIOLATION: 'local' dev-auth profile cannot be active alongside 'prod'.");
        }
    }

    public JwtDecoder buildLocalJwtDecoder() {
        return NimbusJwtDecoder.withSecretKey(hmacKey)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
    }

    public String mintToken(String subject, List<String> roles, long ttlSeconds) {
        try {
            Instant now = Instant.now();
            JWTClaimsSet claims = new JWTClaimsSet.Builder()
                    .issuer("somnisense-local-dev")
                    .subject(subject)
                    .claim("roles", roles)
                    .issueTime(Date.from(now))
                    .expirationTime(Date.from(now.plusSeconds(Math.max(60L, Math.min(ttlSeconds, 3600L)))))
                    .build();
            SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
            jwt.sign(new MACSigner(hmacKey));
            return jwt.serialize();
        } catch (JOSEException ex) {
            throw new IllegalStateException("Unable to mint local development JWT", ex);
        }
    }
}
