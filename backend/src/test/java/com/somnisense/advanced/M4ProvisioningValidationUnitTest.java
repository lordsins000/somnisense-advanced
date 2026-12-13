package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.somnisense.advanced.config.AppProperties;
import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.PlatformRoleEntity;
import com.somnisense.advanced.domain.UserEntity;
import com.somnisense.advanced.repository.PatientRepository;
import com.somnisense.advanced.repository.PatientUserLinkRepository;
import com.somnisense.advanced.repository.PlatformRoleRepository;
import com.somnisense.advanced.repository.TenantMembershipRepository;
import com.somnisense.advanced.repository.TenantPatientLinkRepository;
import com.somnisense.advanced.repository.TenantRepository;
import com.somnisense.advanced.repository.UserRepository;
import com.somnisense.advanced.service.AuditService;
import com.somnisense.advanced.service.IdentityLifecycleService;
import com.somnisense.advanced.web.ApiExceptions;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.util.ReflectionTestUtils;

class M4ProvisioningValidationUnitTest {

    @Test
    void enforcesHttpsIssuerOutsideLocalDevAndDistinguishesNonUniqueIntegrityErrors() {
        UserRepository userRepo = mock(UserRepository.class);
        PlatformRoleRepository roleRepo = mock(PlatformRoleRepository.class);
        AuditService auditService = mock(AuditService.class);

        MockEnvironment prodEnv = new MockEnvironment().withProperty("dummy", "1");
        prodEnv.setActiveProfiles("prod");
        AppProperties prodProps = new AppProperties(
                new AppProperties.StorageProperties("target/test-storage", 52_428_800L, 1_048_576L),
                new AppProperties.SecurityProperties(false, ""),
                new AppProperties.AsyncProperties(2, 4, 20, 60),
                new AppProperties.InferenceProperties(false, "http://127.0.0.1:8090", "", 5000, 15000)
        );

        IdentityLifecycleService service = new IdentityLifecycleService(
                mock(TenantRepository.class),
                userRepo,
                roleRepo,
                mock(TenantMembershipRepository.class),
                mock(TenantPatientLinkRepository.class),
                mock(PatientUserLinkRepository.class),
                mock(PatientRepository.class),
                auditService,
                prodEnv,
                prodProps
        );

        UUID adminUuid = UUID.randomUUID();
        UserEntity admin = new UserEntity("https://idp.prod.example/realms/main", "prod-admin", "Prod Admin", DomainEnums.AccountStatus.ACTIVE);
        ReflectionTestUtils.setField(admin, "userId", adminUuid);
        when(userRepo.findByOidcIssuerAndOidcSubject("https://idp.prod.example/realms/main", "prod-admin"))
                .thenReturn(Optional.of(admin));
        when(roleRepo.existsByUser_UserIdAndRoleName(adminUuid, DomainEnums.PlatformRoleName.system_admin))
                .thenReturn(true);

        var adminAuth = new UsernamePasswordAuthenticationToken(
                "prod-admin",
                "n/a",
                List.of(new SimpleGrantedAuthority("ROLE_system_admin"))
        );
        // Simulate non-local JWT issuer extraction via OIDC/Jwt? In prod without JWT principal, extractIdentity uses "spring-principal":
        UserEntity springPrincipalAdmin = new UserEntity("spring-principal", "prod-admin", "Prod Admin", DomainEnums.AccountStatus.ACTIVE);
        ReflectionTestUtils.setField(springPrincipalAdmin, "userId", adminUuid);
        when(userRepo.findByOidcIssuerAndOidcSubject("spring-principal", "prod-admin"))
                .thenReturn(Optional.of(springPrincipalAdmin));

        // 1. Local dev issuer and HTTP issuer rejected outside local dev
        assertThatThrownBy(() -> service.provisionUserDto("somnisense-local-dev", "user-1", "User 1", adminAuth))
                .isInstanceOf(ApiExceptions.InvalidRequestException.class)
                .hasMessageContaining("Local development issuer");

        assertThatThrownBy(() -> service.provisionUserDto("http://insecure.example/realm", "user-1", "User 1", adminAuth))
                .isInstanceOf(ApiExceptions.InvalidRequestException.class)
                .hasMessageContaining("HTTPS");

        // 2. Valid HTTPS issuer succeeds and audits
        when(userRepo.findByOidcIssuerAndOidcSubject("https://idp.prod.example/realms/main", "user-ok"))
                .thenReturn(Optional.empty());
        when(userRepo.saveAndFlush(any(UserEntity.class))).thenAnswer(inv -> {
            UserEntity u = inv.getArgument(0);
            ReflectionTestUtils.setField(u, "userId", UUID.randomUUID());
            return u;
        });
        when(roleRepo.findAllByUser_UserId(any())).thenReturn(List.<PlatformRoleEntity>of());

        var created = service.provisionUserDto("https://idp.prod.example/realms/main", "user-ok", "User OK", adminAuth);
        assertThat(created.oidcIssuer()).isEqualTo("https://idp.prod.example/realms/main");
        assertThat(created.accountStatus()).isEqualTo(DomainEnums.AccountStatus.PENDING_ACTIVATION);
        verify(auditService).record(any(), any(), any(), any());

        // 3. Non-unique DataIntegrityViolationException maps to 400 INVALID_USER_DATA, not 409 USER_ALREADY_EXISTS
        when(userRepo.findByOidcIssuerAndOidcSubject("https://idp.prod.example/realms/main", "user-chk"))
                .thenReturn(Optional.empty());
        when(userRepo.saveAndFlush(any(UserEntity.class)))
                .thenThrow(new DataIntegrityViolationException("check violation", new java.sql.SQLException("chk failed", "23514")));
        assertThatThrownBy(() -> service.provisionUserDto("https://idp.prod.example/realms/main", "user-chk", "User Check", adminAuth))
                .isInstanceOf(ApiExceptions.InvalidRequestException.class)
                .hasMessageContaining("integrity validation");
    }
}
