package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.PatientConsentEventEntity;
import com.somnisense.advanced.domain.PatientEntity;
import com.somnisense.advanced.domain.TenantEntity;
import com.somnisense.advanced.domain.UserEntity;
import com.somnisense.advanced.repository.PatientConsentEventRepository;
import com.somnisense.advanced.repository.PatientRepository;
import com.somnisense.advanced.repository.PatientUserLinkRepository;
import com.somnisense.advanced.repository.PredictionRunRepository;
import com.somnisense.advanced.repository.RecordingSessionRepository;
import com.somnisense.advanced.repository.TenantMembershipRepository;
import com.somnisense.advanced.repository.TenantRepository;
import com.somnisense.advanced.repository.UserRepository;
import com.somnisense.advanced.security.DbContextHolder;
import com.somnisense.advanced.security.DbExecutionContext;
import com.somnisense.advanced.service.AuditService;
import com.somnisense.advanced.service.PatientConsentService;
import com.somnisense.advanced.service.PatientPortalSummaryService;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@SpringBootTest(classes = WorkstreamEAndIRecoverySecurityTest.ReadinessTestApp.class)
@AutoConfigureMockMvc(addFilters = false)
class WorkstreamEAndIRecoverySecurityTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationEventPublisher eventPublisher;

    @AfterEach
    void restoreReadinessAndContext() {
        AvailabilityChangeEvent.publish(eventPublisher, this, ReadinessState.ACCEPTING_TRAFFIC);
        DbContextHolder.clear();
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    void actuatorReadinessEndpointReturns503OutOfServiceWhenStartupRecoveryFailsClosed() throws Exception {
        AvailabilityChangeEvent.publish(eventPublisher, this, ReadinessState.REFUSING_TRAFFIC);

        mockMvc.perform(get("/actuator/health/readiness"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().json("{\"status\":\"OUT_OF_SERVICE\"}", true));

        AvailabilityChangeEvent.publish(eventPublisher, this, ReadinessState.ACCEPTING_TRAFFIC);

        mockMvc.perform(get("/actuator/health/readiness"))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"status\":\"UP\"}", true));
    }

    @Test
    void patientPortalSummaryRejectsOuterTransactionAndNeverLeaksElevatedDbContext() {
        PatientConsentService consentService = mock(PatientConsentService.class);
        PatientConsentEventRepository consentRepo = mock(PatientConsentEventRepository.class);
        PatientRepository patientRepo = mock(PatientRepository.class);
        RecordingSessionRepository sessionRepo = mock(RecordingSessionRepository.class);
        PredictionRunRepository runRepo = mock(PredictionRunRepository.class);
        UserRepository userRepo = mock(UserRepository.class);
        TenantRepository tenantRepo = mock(TenantRepository.class);
        TenantMembershipRepository membershipRepo = mock(TenantMembershipRepository.class);
        AuditService audit = mock(AuditService.class);
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        PatientPortalSummaryService service = new PatientPortalSummaryService(
                consentService, consentRepo, patientRepo, sessionRepo, runRepo,
                userRepo, tenantRepo, membershipRepo, audit, txManager);
        var patAuth = new UsernamePasswordAuthenticationToken("pat-adv", "n/a", List.of(new SimpleGrantedAuthority("ROLE_patient")));

        // 1. Active outer transaction must fail closed before opening nested context switch
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> service.getOwnPortalSummary(patAuth))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("active outer transaction");
            assertThatThrownBy(() -> service.getOwnSessionSummary(UUID.randomUUID(), patAuth))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("active outer transaction");
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }

        // 2. getOwnSessionSummary succeeds strictly for verified link/consent and restores ROLE_patient DbContextHolder afterward
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID patientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UserEntity patUser = new UserEntity("somnisense-local-dev", "pat-adv", "Patient Adv", DomainEnums.AccountStatus.ACTIVE);
        ReflectionTestUtils.setField(patUser, "userId", userId);
        when(consentService.requireActivePortalUser(patAuth)).thenReturn(patUser);
        when(userRepo.findById(userId)).thenReturn(Optional.of(patUser));
        TenantEntity activeTenant = new TenantEntity("default_research", "Default Research");
        ReflectionTestUtils.setField(activeTenant, "tenantId", tenantId);
        when(tenantRepo.findById(tenantId)).thenReturn(Optional.of(activeTenant));
        when(membershipRepo.existsByTenant_TenantIdAndUser_UserIdAndTenantRoleAndMembershipStatus(
                tenantId, userId, DomainEnums.TenantRole.patient, DomainEnums.MembershipStatus.ACTIVE))
                .thenReturn(true);

        PatientUserLinkRepository.ActiveLinkView linkView = mock(PatientUserLinkRepository.ActiveLinkView.class);
        when(linkView.getPatientId()).thenReturn(patientId);
        when(consentService.findSingleActiveLinkForPatient(userId)).thenReturn(Optional.of(linkView));
        when(consentRepo.findFirstByTenantIdAndPatientIdAndUserIdAndConsentScopeOrderByOccurredAtDescConsentEventIdDesc(
                tenantId, patientId, userId, DomainEnums.ConsentScope.PORTAL_SUMMARY_READ))
                .thenReturn(Optional.of(new PatientConsentEventEntity(
                        tenantId, patientId, userId, DomainEnums.ConsentScope.PORTAL_SUMMARY_READ,
                        DomainEnums.ConsentEventType.GRANTED, "m5-v1", "admin", UUID.randomUUID())));

        PatientEntity realPatient = new PatientEntity("ADV_SDB_0100", DomainEnums.CohortOrigin.SCIENCEDB_19070, tenantId);
        ReflectionTestUtils.setField(realPatient, "patientId", patientId);
        when(patientRepo.findById(patientId)).thenReturn(Optional.of(realPatient));

        RecordingSessionRepository.PatientSessionSummaryProjection sProj = mock(RecordingSessionRepository.PatientSessionSummaryProjection.class);
        when(sProj.getSessionId()).thenReturn(sessionId);
        when(sProj.getLifecycleStatus()).thenReturn(DomainEnums.SessionLifecycleStatus.READY);
        when(sProj.getSyncContract()).thenReturn(DomainEnums.SyncContract.CONTRACT_A_RETROSPECTIVE);
        when(sProj.getDurationSeconds()).thenReturn(60.0);
        when(sProj.getIngestedAt()).thenReturn(Instant.now());
        when(sessionRepo.findSanitizedSummaryByPatientIdAndSessionId(patientId, sessionId)).thenReturn(Optional.of(sProj));
        when(runRepo.findSanitizedRunSummariesByPatientIdAndSessionId(patientId, sessionId)).thenReturn(List.of());

        DbExecutionContext callerCtx = DbExecutionContext.authenticatedUser(
                tenantId, userId, "pat-adv", List.of("ROLE_patient"), null, null);
        DbContextHolder.runWithContextVoid(callerCtx, () -> {
            var sessSummary = service.getOwnSessionSummary(sessionId, patAuth);
            assertThat(sessSummary.sessionId()).isEqualTo(sessionId);
            assertThat(sessSummary.nonClinicalNotice()).isEqualTo(PatientPortalSummaryService.PROTOTYPE_NOTICE);
            // Caller context restored without lingering ROLE_system_admin
            DbExecutionContext restored = DbContextHolder.get();
            assertThat(restored).isNotNull();
            assertThat(restored.actorRoles()).isEqualTo("ROLE_patient");
            assertThat(restored.actorRoles()).doesNotContain("ROLE_system_admin");

            // 3. Even when readTx throws inside the elevated projection block, ROLE_patient is restored cleanly
            when(sessionRepo.findSanitizedSummaryByPatientIdAndSessionId(patientId, sessionId))
                    .thenThrow(new IllegalStateException("simulated DB failure inside readTx"));
            assertThatThrownBy(() -> service.getOwnSessionSummary(sessionId, patAuth))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("simulated DB failure");
            DbExecutionContext afterException = DbContextHolder.get();
            assertThat(afterException).isNotNull();
            assertThat(afterException.actorRoles()).isEqualTo("ROLE_patient");
            assertThat(afterException.actorRoles()).doesNotContain("ROLE_system_admin");
        });
        assertThat(DbContextHolder.get()).isNull();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {
            DataSourceAutoConfiguration.class,
            HibernateJpaAutoConfiguration.class,
            FlywayAutoConfiguration.class,
            SecurityAutoConfiguration.class,
            SecurityFilterAutoConfiguration.class
    })
    static class ReadinessTestApp {
        @Bean
        HealthIndicator dbHealthIndicator() {
            return () -> Health.up().build();
        }
    }
}
