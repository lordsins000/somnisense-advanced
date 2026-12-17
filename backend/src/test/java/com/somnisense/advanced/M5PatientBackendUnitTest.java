package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.PatientConsentEventEntity;
import com.somnisense.advanced.domain.PatientEntity;
import com.somnisense.advanced.domain.PatientUserLinkEntity;
import com.somnisense.advanced.domain.TenantEntity;
import com.somnisense.advanced.domain.UserEntity;
import com.somnisense.advanced.repository.PatientConsentEventRepository;
import com.somnisense.advanced.repository.PatientRepository;
import com.somnisense.advanced.repository.PatientUserLinkRepository;
import com.somnisense.advanced.repository.PredictionRunRepository;
import com.somnisense.advanced.repository.RecordingSessionRepository;
import com.somnisense.advanced.repository.TenantMembershipRepository;
import com.somnisense.advanced.repository.TenantPatientLinkRepository;
import com.somnisense.advanced.repository.TenantRepository;
import com.somnisense.advanced.repository.UserRepository;
import com.somnisense.advanced.security.DbContextHolder;
import com.somnisense.advanced.security.DbExecutionContext;
import com.somnisense.advanced.service.AuditService;
import com.somnisense.advanced.service.IdentityLifecycleService;
import com.somnisense.advanced.service.PatientConsentService;
import com.somnisense.advanced.service.PatientPortalSummaryService;
import com.somnisense.advanced.service.PatientRegistryService;
import com.somnisense.advanced.web.ApiDtos;
import com.somnisense.advanced.web.ApiExceptions;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class M5PatientBackendUnitTest {

    @Test
    void patientRegistryEnforcesSyntheticNamingAndGlobalPseudonymConflict() {
        PatientRepository patientRepo = mock(PatientRepository.class);
        TenantPatientLinkRepository tenantPatientLinkRepo = mock(TenantPatientLinkRepository.class);
        IdentityLifecycleService lifecycle = mock(IdentityLifecycleService.class);
        AuditService audit = mock(AuditService.class);

        PatientRegistryService service = new PatientRegistryService(patientRepo, tenantPatientLinkRepo, lifecycle, audit);
        var auth = new UsernamePasswordAuthenticationToken("res-1", "n/a", List.of(new SimpleGrantedAuthority("ROLE_researcher_analyst")));
        UUID tenantId = UUID.randomUUID();
        TenantEntity tenant = new TenantEntity("tenant_a", "Tenant A");
        ReflectionTestUtils.setField(tenant, "tenantId", tenantId);
        when(lifecycle.resolveActiveTenantForPatientWrite(auth, tenantId)).thenReturn(tenant);

        // Cohort/pseudonym mismatch rejected both ways
        assertThatThrownBy(() -> service.createPatient(
                new ApiDtos.CreatePatientRequest("ADV_APSAA_0001", DomainEnums.CohortOrigin.SYNTHETIC_SIM), tenantId, auth))
                .isInstanceOf(ApiExceptions.InvalidRequestException.class)
                .extracting(ex -> ((ApiExceptions.ApiProblemException) ex).getErrorCode())
                .isEqualTo("COHORT_PSEUDONYM_MISMATCH");

        assertThatThrownBy(() -> service.createPatient(
                new ApiDtos.CreatePatientRequest("ADV_SIM_0001", DomainEnums.CohortOrigin.APSAA_V2), tenantId, auth))
                .isInstanceOf(ApiExceptions.InvalidRequestException.class)
                .extracting(ex -> ((ApiExceptions.ApiProblemException) ex).getErrorCode())
                .isEqualTo("COHORT_PSEUDONYM_MISMATCH");

        // Cross-tenant DB unique constraint (23505) translates to 409 PATIENT_PSEUDONYM_UNAVAILABLE
        when(patientRepo.findByPatientPseudonym("ADV_APSAA_0999")).thenReturn(Optional.empty());
        when(patientRepo.saveAndFlush(any(PatientEntity.class))).thenThrow(
                new DataIntegrityViolationException("duplicate key", new java.sql.SQLException("duplicate key", "23505")));

        assertThatThrownBy(() -> service.createPatient(
                new ApiDtos.CreatePatientRequest("ADV_APSAA_0999", DomainEnums.CohortOrigin.APSAA_V2), tenantId, auth))
                .isInstanceOf(ApiExceptions.ConflictException.class)
                .extracting(ex -> ((ApiExceptions.ApiProblemException) ex).getErrorCode())
                .isEqualTo("PATIENT_PSEUDONYM_UNAVAILABLE");

        // Monotonic occurredAt ensures same-microsecond consent transitions do not collide on UUIDv4 tie-breaking
        Instant t0 = Instant.parse("2026-12-11T12:00:00.123456Z");
        PatientConsentEventEntity prior = new PatientConsentEventEntity(
                tenantId, UUID.randomUUID(), UUID.randomUUID(),
                DomainEnums.ConsentScope.PORTAL_SUMMARY_READ,
                DomainEnums.ConsentEventType.GRANTED,
                "m5-v1", "admin-1", UUID.randomUUID(), t0);
        Instant next = PatientConsentService.nextMonotonicOccurredAt(Optional.of(prior));
        assertThat(next).isAfter(t0);

        PatientEntity realPatient = new PatientEntity("ADV_APSAA_0002", DomainEnums.CohortOrigin.APSAA_V2, tenantId);
        PatientEntity synthPatient = new PatientEntity("ADV_SIM_0002", DomainEnums.CohortOrigin.SYNTHETIC_SIM, tenantId);
        assertThat(PatientRegistryService.isPortalEligible(realPatient)).isTrue();
        assertThat(PatientRegistryService.isPortalEligible(synthPatient)).isFalse();
    }

    @Test
    void consentServiceRejectsMissingTenantSyntheticPatientsAndUnlinkedPatients() {
        PatientRepository patientRepo = mock(PatientRepository.class);
        PatientUserLinkRepository linkRepo = mock(PatientUserLinkRepository.class);
        PatientConsentEventRepository consentRepo = mock(PatientConsentEventRepository.class);
        IdentityLifecycleService lifecycle = mock(IdentityLifecycleService.class);
        AuditService audit = mock(AuditService.class);

        PatientConsentService service = new PatientConsentService(patientRepo, linkRepo, consentRepo, lifecycle, audit);
        var adminAuth = new UsernamePasswordAuthenticationToken("admin-1", "n/a", List.of(new SimpleGrantedAuthority("ROLE_system_admin")));
        UUID patientId = UUID.randomUUID();
        UUID tenantId = UUID.randomUUID();

        // Missing tenant context fails closed
        DbContextHolder.clear();
        assertThatThrownBy(() -> service.getConsentStatusForGovernance(patientId, adminAuth))
                .isInstanceOf(ApiExceptions.ApiProblemException.class)
                .extracting(ex -> ((ApiExceptions.ApiProblemException) ex).getErrorCode())
                .isEqualTo("TENANT_CONTEXT_REQUIRED");

        DbContextHolder.runWithContextVoid(
                DbExecutionContext.authenticatedUser(tenantId, UUID.randomUUID(), "admin-1", List.of("ROLE_system_admin"), null, null),
                () -> {
                    PatientEntity synth = new PatientEntity("ADV_SIM_1001", DomainEnums.CohortOrigin.SYNTHETIC_SIM, tenantId);
                    ReflectionTestUtils.setField(synth, "patientId", patientId);
                    when(patientRepo.findById(patientId)).thenReturn(Optional.of(synth));

                    assertThatThrownBy(() -> service.recordConsentForGovernance(
                            patientId,
                            new ApiDtos.RecordPatientConsentRequest(DomainEnums.ConsentEventType.GRANTED, "m5-v1", null),
                            adminAuth))
                            .isInstanceOf(ApiExceptions.ApiProblemException.class)
                            .extracting(ex -> ((ApiExceptions.ApiProblemException) ex).getErrorCode())
                            .isEqualTo("SYNTHETIC_PATIENT_PORTAL_FORBIDDEN");
                    verify(audit).recordIndependent(eq(adminAuth), eq("PATIENT_CONSENT_WRITE"), eq("patient:" + patientId), eq(DomainEnums.AuditOutcome.DENY));

                    PatientEntity real = new PatientEntity("ADV_APSAA_1001", DomainEnums.CohortOrigin.APSAA_V2, tenantId);
                    ReflectionTestUtils.setField(real, "patientId", patientId);
                    when(patientRepo.findById(patientId)).thenReturn(Optional.of(real));
                    when(linkRepo.findByPatient_PatientIdAndLinkStatus(patientId, DomainEnums.LinkStatus.ACTIVE))
                            .thenReturn(Optional.empty());

                    assertThatThrownBy(() -> service.recordConsentForGovernance(
                            patientId,
                            new ApiDtos.RecordPatientConsentRequest(DomainEnums.ConsentEventType.GRANTED, "m5-v1", null),
                            adminAuth))
                            .isInstanceOf(ApiExceptions.ApiProblemException.class)
                            .extracting(ex -> ((ApiExceptions.ApiProblemException) ex).getErrorCode())
                            .isEqualTo("PATIENT_PORTAL_LINK_REQUIRED");
                }
        );
    }

    @Test
    void summaryServiceSuppressesMetricsOnIncompleteRunsAndRequiresConsent() {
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

        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID patientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        var patAuth = new UsernamePasswordAuthenticationToken("pat-1", "n/a", List.of(new SimpleGrantedAuthority("ROLE_patient")));
        UserEntity patUser = new UserEntity("somnisense-local-dev", "pat-1", "Patient 1", DomainEnums.AccountStatus.ACTIVE);
        ReflectionTestUtils.setField(patUser, "userId", userId);
        when(consentService.requireActivePortalUser(patAuth)).thenReturn(patUser);
        when(userRepo.findById(userId)).thenReturn(Optional.of(patUser));
        com.somnisense.advanced.domain.TenantEntity tenant = new com.somnisense.advanced.domain.TenantEntity("default_research", "Default");
        ReflectionTestUtils.setField(tenant, "tenantId", tenantId);
        when(tenantRepo.findById(tenantId)).thenReturn(Optional.of(tenant));
        when(membershipRepo.existsByTenant_TenantIdAndUser_UserIdAndTenantRoleAndMembershipStatus(
                tenantId, userId, DomainEnums.TenantRole.patient, DomainEnums.MembershipStatus.ACTIVE))
                .thenReturn(true);

        PatientUserLinkRepository.ActiveLinkView linkView = mock(PatientUserLinkRepository.ActiveLinkView.class);
        when(linkView.getPatientId()).thenReturn(patientId);
        when(consentService.findSingleActiveLinkForPatient(userId)).thenReturn(Optional.of(linkView));

        // 1. WITHDRAWN latest consent -> 403 PORTAL_CONSENT_REQUIRED
        PatientConsentEventEntity withdrawn = new PatientConsentEventEntity(
                tenantId, patientId, userId,
                DomainEnums.ConsentScope.PORTAL_SUMMARY_READ,
                DomainEnums.ConsentEventType.WITHDRAWN,
                "m5-v1", "pat-1", UUID.randomUUID());
        when(consentRepo.findFirstByTenantIdAndPatientIdAndUserIdAndConsentScopeOrderByOccurredAtDescConsentEventIdDesc(
                tenantId, patientId, userId, DomainEnums.ConsentScope.PORTAL_SUMMARY_READ))
                .thenReturn(Optional.of(withdrawn));

        DbContextHolder.runWithContextVoid(
                DbExecutionContext.authenticatedUser(tenantId, userId, "pat-1", List.of("ROLE_patient"), null, null),
                () -> {
                    assertThatThrownBy(() -> service.getOwnPortalSummary(patAuth))
                            .isInstanceOf(ApiExceptions.ApiProblemException.class)
                            .extracting(ex -> ((ApiExceptions.ApiProblemException) ex).getErrorCode())
                            .isEqualTo("PORTAL_CONSENT_REQUIRED");

                    // 2. GRANTED consent -> returns sanitized summary, masking metrics on FAILED run
                    PatientConsentEventEntity granted = new PatientConsentEventEntity(
                            tenantId, patientId, userId,
                            DomainEnums.ConsentScope.PORTAL_SUMMARY_READ,
                            DomainEnums.ConsentEventType.GRANTED,
                            "m5-v1", "admin-1", UUID.randomUUID());
                    when(consentRepo.findFirstByTenantIdAndPatientIdAndUserIdAndConsentScopeOrderByOccurredAtDescConsentEventIdDesc(
                            tenantId, patientId, userId, DomainEnums.ConsentScope.PORTAL_SUMMARY_READ))
                            .thenReturn(Optional.of(granted));

                    PatientEntity patient = new PatientEntity("ADV_APSAA_2001", DomainEnums.CohortOrigin.APSAA_V2, tenantId);
                    ReflectionTestUtils.setField(patient, "patientId", patientId);
                    when(patientRepo.findById(patientId)).thenReturn(Optional.of(patient));

                    RecordingSessionRepository.PatientSessionSummaryProjection sProj = mock(RecordingSessionRepository.PatientSessionSummaryProjection.class);
                    when(sProj.getSessionId()).thenReturn(sessionId);
                    when(sProj.getLifecycleStatus()).thenReturn(DomainEnums.SessionLifecycleStatus.READY);
                    when(sProj.getSyncContract()).thenReturn(DomainEnums.SyncContract.CONTRACT_A_RETROSPECTIVE);
                    when(sProj.getDurationSeconds()).thenReturn(120.0);
                    when(sProj.getIngestedAt()).thenReturn(Instant.now());
                    when(sessionRepo.findSanitizedSummariesByPatientId(patientId)).thenReturn(List.of(sProj));

                    PredictionRunRepository.PatientRunSummaryProjection completedRun = mock(PredictionRunRepository.PatientRunSummaryProjection.class);
                    when(completedRun.getRunId()).thenReturn(UUID.randomUUID());
                    when(completedRun.getSessionId()).thenReturn(sessionId);
                    when(completedRun.getJobStatus()).thenReturn(DomainEnums.JobStatus.COMPLETED);
                    when(completedRun.getAbstainPct()).thenReturn(12.5f);
                    when(completedRun.getEventRatePerValidHour()).thenReturn(4.2f);
                    when(completedRun.getCreatedAt()).thenReturn(Instant.now());

                    PredictionRunRepository.PatientRunSummaryProjection failedRun = mock(PredictionRunRepository.PatientRunSummaryProjection.class);
                    when(failedRun.getRunId()).thenReturn(UUID.randomUUID());
                    when(failedRun.getSessionId()).thenReturn(sessionId);
                    when(failedRun.getJobStatus()).thenReturn(DomainEnums.JobStatus.FAILED);
                    when(failedRun.getAbstainPct()).thenReturn(99.0f);
                    when(failedRun.getEventRatePerValidHour()).thenReturn(88.0f);
                    when(failedRun.getCreatedAt()).thenReturn(Instant.now());

                    PredictionRunRepository.PatientRunSummaryProjection abstainedRun = mock(PredictionRunRepository.PatientRunSummaryProjection.class);
                    when(abstainedRun.getRunId()).thenReturn(UUID.randomUUID());
                    when(abstainedRun.getSessionId()).thenReturn(sessionId);
                    when(abstainedRun.getJobStatus()).thenReturn(DomainEnums.JobStatus.ABSTAINED_FULL);
                    when(abstainedRun.getAbstainPct()).thenReturn(100.0f);
                    when(abstainedRun.getEventRatePerValidHour()).thenReturn(0.0f);
                    when(abstainedRun.getCreatedAt()).thenReturn(Instant.now());

                    PredictionRunRepository.PatientRunSummaryProjection queuedRun = mock(PredictionRunRepository.PatientRunSummaryProjection.class);
                    when(queuedRun.getRunId()).thenReturn(UUID.randomUUID());
                    when(queuedRun.getSessionId()).thenReturn(sessionId);
                    when(queuedRun.getJobStatus()).thenReturn(DomainEnums.JobStatus.QUEUED);
                    when(queuedRun.getAbstainPct()).thenReturn(50.0f);
                    when(queuedRun.getEventRatePerValidHour()).thenReturn(5.0f);
                    when(queuedRun.getCreatedAt()).thenReturn(Instant.now());

                    when(runRepo.findSanitizedRunSummariesByPatientId(patientId)).thenReturn(
                            List.of(completedRun, abstainedRun, failedRun, queuedRun));

                    ApiDtos.PatientPortalSummaryResponse summary = service.getOwnPortalSummary(patAuth);
                    assertThat(summary.patientId()).isEqualTo(patientId);
                    assertThat(summary.nonClinicalDisclaimer()).isEqualTo(PatientPortalSummaryService.NON_CLINICAL_DISCLAIMER);
                    assertThat(summary.sessions()).hasSize(1);
                    assertThat(summary.sessions().get(0).runs()).hasSize(4);
                    assertThat(summary.sessions().get(0).runs().get(0).abstainPct()).isEqualTo(12.5f);
                    assertThat(summary.sessions().get(0).runs().get(1).abstainPct()).isEqualTo(100.0f);
                    assertThat(summary.sessions().get(0).runs().get(2).abstainPct()).isNull();
                    assertThat(summary.sessions().get(0).runs().get(2).eventRatePerValidHour()).isNull();
                    assertThat(summary.sessions().get(0).runs().get(3).abstainPct()).isNull();
                    assertThat(summary.sessions().get(0).runs().get(3).eventRatePerValidHour()).isNull();
                }
        );
    }
}
