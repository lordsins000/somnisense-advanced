package com.somnisense.advanced.web;

import com.somnisense.advanced.security.LocalJwtService;
import com.somnisense.advanced.service.IdentityLifecycleService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("local")
@ConditionalOnProperty(prefix = "somnisense.security", name = "local-dev-auth-enabled", havingValue = "true")
@RequestMapping("/dev-auth")
public class LocalDevAuthController {

    private static final List<String> ALLOWED_ROLES = List.of(
            "researcher_analyst", "clinician_reviewer", "ml_operator", "system_admin", "patient"
    );

    private final LocalJwtService localJwtService;
    private final IdentityLifecycleService identityLifecycleService;

    public LocalDevAuthController(
            LocalJwtService localJwtService,
            IdentityLifecycleService identityLifecycleService
    ) {
        this.localJwtService = localJwtService;
        this.identityLifecycleService = identityLifecycleService;
    }

    public record TokenRequest(
            @NotBlank @Size(max = 255) String subject,
            @NotEmpty List<String> roles
    ) {
    }

    public record TokenResponse(
            String accessToken,
            String tokenType,
            long expiresInSeconds
    ) {
    }

    @PostMapping("/token")
    public TokenResponse mintLocalToken(@Valid @RequestBody TokenRequest req) {
        for (String r : req.roles()) {
            if (!ALLOWED_ROLES.contains(r)) {
                throw new ApiExceptions.InvalidRequestException("INVALID_DEV_ROLE", "Unsupported role: " + r);
            }
        }
        String subject = req.subject().trim();
        identityLifecycleService.ensureLocalDevUserProvisioned(subject, req.roles());
        String token = localJwtService.mintToken(subject, req.roles(), 900L);
        return new TokenResponse(token, "Bearer", 900L);
    }
}
