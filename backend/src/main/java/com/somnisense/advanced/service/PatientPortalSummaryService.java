package com.somnisense.advanced.service;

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
import com.somnisense.advanced.web.ApiDtos;
import com.somnisense.advanced.web.ApiExceptions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Provides strictly tenant-scoped, consent-gated, non-clinical summary projections for
 * authenticated {@code ROLE_patient} accounts without exposing base clinical entities,
 * raw streams, QC details, or internal execution/artifact metadata.
 */
@Service
public class PatientPortalSummaryService {

    public static final String NON_CLINICAL_DISCLAIMER =
            "NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY";
    public static final String PROTOTYPE_NOTICE =
            "This summary comes from an investigational non-clinical research prototype. It is not a medical diagnosis, sleep study report, or clinical recommendation.";

    private final PatientConsentService patientConsentService;
    private final PatientConsentEventRepository consentEventRepository;
    private final PatientRepository patientRepository;
    private final RecordingSessionRepository recordingSessionRepository;
    private final PredictionRunRepository predictionRunRepository;
    private final UserRepository userRepository;
    private final TenantRepository tenantRepository;
    private final TenantMembershipRepository tenantMembershipRepository;
    private final AuditService auditService;
    private final TransactionTemplate readTx;
    private final TransactionTemplate projectionReadTx;

    public PatientPortalSummaryService(
            PatientConsentService patientConsentService,
            PatientConsentEventRepository consentEventRepository,
            PatientRepository patientRepository,
            RecordingSessionRepository recordingSessionRepository,
            PredictionRunRepository predictionRunRepository,
            UserRepository userRepository,
            TenantRepository tenantRepository,
            TenantMembershipRepository tenantMembershipRepository,
            AuditService auditService,
            PlatformTransactionManager txManager
    ) {
        this.patientConsentService = patientConsentService;
        this.consentEventRepository = consentEventRepository;
        this.patientRepository = patientRepository;
        this.recordingSessionRepository = recordingSessionRepository;
        this.predictionRunRepository = predictionRunRepository;
        this.userRepository = userRepository;
        this.tenantRepository = tenantRepository;
        this.tenantMembershipRepository = tenantMembershipRepository;
        this.auditService = auditService;
        this.readTx = new TransactionTemplate(txManager);
        this.readTx.setReadOnly(true);
        // Projection authorization and summary queries share one REPEATABLE READ snapshot:
        // revocations committed before the projection checkpoint deny immediately, while
        // concurrent revocations committed after snapshot start follow MVCC snapshot semantics.
        this.projectionReadTx = new TransactionTemplate(txManager);
        this.projectionReadTx.setReadOnly(true);
        this.projectionReadTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    private record VerifiedPortalAccess(
            UUID tenantId,
            UUID userId,
            UUID patientId,
            String actorSubject,
            String policyVersion,
            Instant consentGrantedAt
    ) {
    }

    private record ProjectionOutcome<T>(T value, String denyErrorCode, String denyMessage, HttpStatus denyStatus) {
        static <T> ProjectionOutcome<T> ok(T value) {
            return new ProjectionOutcome<>(value, null, null, null);
        }

        static <T> ProjectionOutcome<T> deny(HttpStatus status, String code, String message) {
            return new ProjectionOutcome<>(null, code, message, status);
        }
    }

    private record SnapshotAuthorizationResult<T>(
            ProjectionOutcome<T> denyOutcome,
            String snapshotPolicyVersion,
            Instant snapshotConsentGrantedAt
    ) {
        static <T> SnapshotAuthorizationResult<T> authorized(String policyVersion, Instant grantedAt) {
            return new SnapshotAuthorizationResult<>(null, policyVersion, grantedAt);
        }

        static <T> SnapshotAuthorizationResult<T> denied(ProjectionOutcome<T> denyOutcome) {
            return new SnapshotAuthorizationResult<>(denyOutcome, null, null);
        }
    }

    public ApiDtos.PatientPortalSummaryResponse getOwnPortalSummary(Authentication auth) {
        assertNoOuterTransactionActive();
        VerifiedPortalAccess access = verifyLinkAndActiveConsentUnderPatientRole(auth, "system:patient_summary");
        DbExecutionContext projectionCtx = buildTenantBoundProjectionContext(access);

        ProjectionOutcome<ApiDtos.PatientPortalSummaryResponse> outcome = DbContextHolder.runWithContext(projectionCtx, () ->
                projectionReadTx.execute(status -> {
                    SnapshotAuthorizationResult<ApiDtos.PatientPortalSummaryResponse> snapAuth =
                            verifyAuthorizationInProjectionSnapshot(access);
                    if (snapAuth.denyOutcome() != null) {
                        return snapAuth.denyOutcome();
                    }
                    Optional<PatientEntity> patientOpt = patientRepository.findById(access.patientId());
                    if (patientOpt.isEmpty()) {
                        return ProjectionOutcome.deny(HttpStatus.NOT_FOUND, "PATIENT_NOT_FOUND", "Patient record not found.");
                    }
                    PatientEntity patient = patientOpt.get();
                    if (!PatientRegistryService.isPortalEligible(patient)) {
                        return ProjectionOutcome.deny(
                                HttpStatus.FORBIDDEN,
                                "SYNTHETIC_PATIENT_PORTAL_FORBIDDEN",
                                "Synthetic simulator patients cannot be viewed through the patient portal."
                        );
                    }
                    List<RecordingSessionRepository.PatientSessionSummaryProjection> sessions =
                            recordingSessionRepository.findSanitizedSummariesByPatientId(access.patientId());
                    List<PredictionRunRepository.PatientRunSummaryProjection> runs =
                            predictionRunRepository.findSanitizedRunSummariesByPatientId(access.patientId());

                    Map<UUID, List<ApiDtos.PatientRunSummaryResponse>> runsBySession = new LinkedHashMap<>();
                    for (PredictionRunRepository.PatientRunSummaryProjection run : runs) {
                        runsBySession.computeIfAbsent(run.getSessionId(), k -> new ArrayList<>())
                                .add(toSanitizedRunSummary(run));
                    }
                    List<ApiDtos.PatientSessionSummaryResponse> sessionDtos = sessions.stream()
                            .map(s -> new ApiDtos.PatientSessionSummaryResponse(
                                    s.getSessionId(),
                                    s.getLifecycleStatus(),
                                    s.getSyncContract(),
                                    s.getDurationSeconds(),
                                    s.getIngestedAt(),
                                    s.getFinalizedAt(),
                                    List.copyOf(runsBySession.getOrDefault(s.getSessionId(), List.of())),
                                    PROTOTYPE_NOTICE
                            ))
                            .toList();

                    return ProjectionOutcome.ok(new ApiDtos.PatientPortalSummaryResponse(
                            access.tenantId(),
                            access.patientId(),
                            patient.getPatientPseudonym(),
                            DomainEnums.ConsentScope.PORTAL_SUMMARY_READ,
                            snapAuth.snapshotPolicyVersion(),
                            snapAuth.snapshotConsentGrantedAt(),
                            sessionDtos.size(),
                            sessionDtos,
                            NON_CLINICAL_DISCLAIMER,
                            PROTOTYPE_NOTICE
                    ));
                })
        );

        if (outcome == null || outcome.denyErrorCode() != null) {
            auditService.recordIndependent(auth, "PATIENT_SUMMARY_READ", "patient:" + access.patientId(), DomainEnums.AuditOutcome.DENY);
            if (outcome != null && outcome.denyStatus() == HttpStatus.NOT_FOUND) {
                throw new ApiExceptions.ResourceNotFoundException(outcome.denyErrorCode(), outcome.denyMessage());
            }
            throw new ApiExceptions.ApiProblemException(
                    outcome != null ? outcome.denyStatus() : HttpStatus.FORBIDDEN,
                    outcome != null ? outcome.denyErrorCode() : "PATIENT_PORTAL_ACCESS_DENIED",
                    outcome != null ? outcome.denyMessage() : "Unable to load patient summary."
            );
        }

        auditService.recordIndependent(auth, "PATIENT_SUMMARY_READ", "patient:" + access.patientId(), DomainEnums.AuditOutcome.ALLOW);
        return outcome.value();
    }

    public ApiDtos.PatientSessionSummaryResponse getOwnSessionSummary(UUID sessionId, Authentication auth) {
        assertNoOuterTransactionActive();
        VerifiedPortalAccess access = verifyLinkAndActiveConsentUnderPatientRole(auth, "session:" + sessionId);
        DbExecutionContext projectionCtx = buildTenantBoundProjectionContext(access);

        ProjectionOutcome<ApiDtos.PatientSessionSummaryResponse> outcome = DbContextHolder.runWithContext(projectionCtx, () ->
                projectionReadTx.execute(status -> {
                    SnapshotAuthorizationResult<ApiDtos.PatientSessionSummaryResponse> snapAuth =
                            verifyAuthorizationInProjectionSnapshot(access);
                    if (snapAuth.denyOutcome() != null) {
                        return snapAuth.denyOutcome();
                    }
                    Optional<PatientEntity> patientOpt = patientRepository.findById(access.patientId());
                    if (patientOpt.isEmpty()) {
                        return ProjectionOutcome.deny(HttpStatus.NOT_FOUND, "PATIENT_NOT_FOUND", "Patient record not found.");
                    }
                    if (!PatientRegistryService.isPortalEligible(patientOpt.get())) {
                        return ProjectionOutcome.deny(
                                HttpStatus.FORBIDDEN,
                                "SYNTHETIC_PATIENT_PORTAL_FORBIDDEN",
                                "Synthetic simulator patients cannot be viewed through the patient portal."
                        );
                    }
                    Optional<RecordingSessionRepository.PatientSessionSummaryProjection> sessionOpt =
                            recordingSessionRepository.findSanitizedSummaryByPatientIdAndSessionId(access.patientId(), sessionId);
                    if (sessionOpt.isEmpty()) {
                        return ProjectionOutcome.deny(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Recording session not found.");
                    }
                    RecordingSessionRepository.PatientSessionSummaryProjection s = sessionOpt.get();
                    List<ApiDtos.PatientRunSummaryResponse> runs = predictionRunRepository
                            .findSanitizedRunSummariesByPatientIdAndSessionId(access.patientId(), sessionId)
                            .stream()
                            .map(PatientPortalSummaryService::toSanitizedRunSummary)
                            .toList();
                    return ProjectionOutcome.ok(new ApiDtos.PatientSessionSummaryResponse(
                            s.getSessionId(),
                            s.getLifecycleStatus(),
                            s.getSyncContract(),
                            s.getDurationSeconds(),
                            s.getIngestedAt(),
                            s.getFinalizedAt(),
                            runs,
                            PROTOTYPE_NOTICE
                    ));
                })
        );

        if (outcome == null || outcome.denyErrorCode() != null) {
            auditService.recordIndependent(auth, "PATIENT_SUMMARY_READ", "session:" + sessionId, DomainEnums.AuditOutcome.DENY);
            if (outcome != null && outcome.denyStatus() == HttpStatus.NOT_FOUND) {
                throw new ApiExceptions.ResourceNotFoundException(outcome.denyErrorCode(), outcome.denyMessage());
            }
            throw new ApiExceptions.ApiProblemException(
                    outcome != null ? outcome.denyStatus() : HttpStatus.FORBIDDEN,
                    outcome != null ? outcome.denyErrorCode() : "PATIENT_PORTAL_ACCESS_DENIED",
                    outcome != null ? outcome.denyMessage() : "Unable to load patient session summary."
            );
        }

        auditService.recordIndependent(auth, "PATIENT_SUMMARY_READ", "session:" + sessionId, DomainEnums.AuditOutcome.ALLOW);
        return outcome.value();
    }

    private VerifiedPortalAccess verifyLinkAndActiveConsentUnderPatientRole(Authentication auth, String targetResource) {
        UUID tenantId;
        try {
            tenantId = PatientConsentService.requireActiveTenantId();
        } catch (ApiExceptions.ApiProblemException ex) {
            auditService.recordIndependent(auth, "PATIENT_SUMMARY_READ", targetResource, DomainEnums.AuditOutcome.DENY);
            throw ex;
        }
        String actorSubject = PatientConsentService.resolveActorSubject(auth);

        VerifiedPortalAccess access = readTx.execute(status -> {
            UserEntity actorUser = patientConsentService.requireActivePortalUser(auth);
            Optional<PatientUserLinkRepository.ActiveLinkView> activeLinkOpt =
                    patientConsentService.findSingleActiveLinkForPatient(actorUser.getUserId());
            if (activeLinkOpt.isEmpty()) {
                return new VerifiedPortalAccess(tenantId, actorUser.getUserId(), null, actorSubject, null, null);
            }
            UUID patientId = activeLinkOpt.get().getPatientId();
            Optional<PatientConsentEventEntity> latestConsent = consentEventRepository
                    .findFirstByTenantIdAndPatientIdAndUserIdAndConsentScopeOrderByOccurredAtDescConsentEventIdDesc(
                            tenantId, patientId, actorUser.getUserId(), DomainEnums.ConsentScope.PORTAL_SUMMARY_READ);
            if (latestConsent.isEmpty() || latestConsent.get().getEventType() != DomainEnums.ConsentEventType.GRANTED) {
                return new VerifiedPortalAccess(tenantId, actorUser.getUserId(), patientId, actorSubject, null, null);
            }
            PatientConsentEventEntity granted = latestConsent.get();
            return new VerifiedPortalAccess(
                    tenantId,
                    actorUser.getUserId(),
                    patientId,
                    actorSubject,
                    granted.getPolicyVersion(),
                    granted.getOccurredAt()
            );
        });

        if (access == null || access.patientId() == null) {
            auditService.recordIndependent(auth, "PATIENT_SUMMARY_READ", targetResource, DomainEnums.AuditOutcome.DENY);
            throw new ApiExceptions.ApiProblemException(
                    HttpStatus.FORBIDDEN,
                    "PATIENT_PORTAL_LINK_REQUIRED",
                    "An active patient portal link is required to view summaries."
            );
        }
        if (access.consentGrantedAt() == null) {
            auditService.recordIndependent(auth, "PATIENT_SUMMARY_READ", "patient:" + access.patientId(), DomainEnums.AuditOutcome.DENY);
            throw new ApiExceptions.ApiProblemException(
                    HttpStatus.FORBIDDEN,
                    "PORTAL_CONSENT_REQUIRED",
                    "Active PORTAL_SUMMARY_READ consent is required before accessing patient summaries."
            );
        }
        return access;
    }

    /**
     * Authoritative projection authorization checkpoint inside the read-only REPEATABLE READ
     * transaction: the first query establishes the PostgreSQL MVCC snapshot, then verifies
     * active portal user account, active tenant & patient membership, active 1:1 link, and
     * latest GRANTED consent, returning consent metadata from this exact snapshot.
     */
    private <T> SnapshotAuthorizationResult<T> verifyAuthorizationInProjectionSnapshot(VerifiedPortalAccess access) {
        Optional<UserEntity> userOpt = userRepository.findById(access.userId());
        if (userOpt.isEmpty()) {
            return SnapshotAuthorizationResult.denied(ProjectionOutcome.deny(
                    HttpStatus.FORBIDDEN,
                    "USER_NOT_FOUND",
                    "Authenticated portal account was not found."
            ));
        }
        if (userOpt.get().getAccountStatus() != DomainEnums.AccountStatus.ACTIVE) {
            return SnapshotAuthorizationResult.denied(ProjectionOutcome.deny(
                    HttpStatus.FORBIDDEN,
                    "ACCOUNT_NOT_ACTIVE",
                    "Portal account must be ACTIVE."
            ));
        }

        Optional<TenantEntity> tenantOpt = tenantRepository.findById(access.tenantId());
        if (tenantOpt.isEmpty() || tenantOpt.get().getTenantStatus() != DomainEnums.TenantStatus.ACTIVE) {
            return SnapshotAuthorizationResult.denied(ProjectionOutcome.deny(
                    HttpStatus.FORBIDDEN,
                    "TENANT_INACTIVE",
                    "Active tenant context is required for portal access."
            ));
        }

        if (!tenantMembershipRepository.existsByTenant_TenantIdAndUser_UserIdAndTenantRoleAndMembershipStatus(
                access.tenantId(),
                access.userId(),
                DomainEnums.TenantRole.patient,
                DomainEnums.MembershipStatus.ACTIVE
        )) {
            return SnapshotAuthorizationResult.denied(ProjectionOutcome.deny(
                    HttpStatus.FORBIDDEN,
                    "TENANT_MEMBERSHIP_REQUIRED",
                    "An active patient tenant membership is required for portal access."
            ));
        }

        Optional<PatientUserLinkRepository.ActiveLinkView> activeLinkOpt =
                patientConsentService.findSingleActiveLinkForPatient(access.userId());
        if (activeLinkOpt.isEmpty() || !access.patientId().equals(activeLinkOpt.get().getPatientId())) {
            return SnapshotAuthorizationResult.denied(ProjectionOutcome.deny(
                    HttpStatus.FORBIDDEN,
                    "PATIENT_PORTAL_LINK_REQUIRED",
                    "An active patient portal link is required to view summaries."
            ));
        }

        Optional<PatientConsentEventEntity> latestConsent = consentEventRepository
                .findFirstByTenantIdAndPatientIdAndUserIdAndConsentScopeOrderByOccurredAtDescConsentEventIdDesc(
                        access.tenantId(),
                        access.patientId(),
                        access.userId(),
                        DomainEnums.ConsentScope.PORTAL_SUMMARY_READ
                );
        if (latestConsent.isEmpty() || latestConsent.get().getEventType() != DomainEnums.ConsentEventType.GRANTED) {
            return SnapshotAuthorizationResult.denied(ProjectionOutcome.deny(
                    HttpStatus.FORBIDDEN,
                    "PORTAL_CONSENT_REQUIRED",
                    "Active PORTAL_SUMMARY_READ consent is required before accessing patient summaries."
            ));
        }
        PatientConsentEventEntity granted = latestConsent.get();
        return SnapshotAuthorizationResult.authorized(granted.getPolicyVersion(), granted.getOccurredAt());
    }

    private static void assertNoOuterTransactionActive() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "PatientPortalSummaryService must not run inside an active outer transaction.");
        }
    }

    /**
     * Scopes the read-only summary projection strictly to the verified active tenantId & userId,
     * preserving V12 tenant FORCE RLS isolation while permitting narrow scalar projection reads
     * across patients/recording_sessions/prediction_runs (which exclude ROLE_patient directly).
     */
    private static DbExecutionContext buildTenantBoundProjectionContext(VerifiedPortalAccess access) {
        return DbExecutionContext.authenticatedUser(
                access.tenantId(),
                access.userId(),
                access.actorSubject(),
                Set.of("ROLE_system_admin"),
                null,
                null
        );
    }

    private static ApiDtos.PatientRunSummaryResponse toSanitizedRunSummary(
            PredictionRunRepository.PatientRunSummaryProjection r
    ) {
        boolean finalizedSuccess = r.getJobStatus() == DomainEnums.JobStatus.COMPLETED
                || r.getJobStatus() == DomainEnums.JobStatus.ABSTAINED_FULL;
        return new ApiDtos.PatientRunSummaryResponse(
                r.getRunId(),
                r.getJobStatus(),
                r.getOperatingRegime(),
                r.getCalibrationStatus(),
                r.getSyncContractUsed(),
                finalizedSuccess ? r.getAbstainPct() : null,
                finalizedSuccess ? r.getEventRatePerValidHour() : null,
                r.getCreatedAt(),
                r.getCompletedAt(),
                PROTOTYPE_NOTICE
        );
    }
}
