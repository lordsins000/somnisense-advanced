package com.somnisense.advanced.service;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.PatientEntity;
import com.somnisense.advanced.domain.RecordingSessionEntity;
import com.somnisense.advanced.domain.SessionOwnerUserMapEntity;
import com.somnisense.advanced.domain.SessionReviewerAssignmentEntity;
import com.somnisense.advanced.domain.SessionTenantMapEntity;
import com.somnisense.advanced.domain.StreamAssetEntity;
import com.somnisense.advanced.domain.TenantEntity;
import com.somnisense.advanced.domain.TenantPatientLinkEntity;
import com.somnisense.advanced.repository.PatientRepository;
import com.somnisense.advanced.repository.RecordingSessionRepository;
import com.somnisense.advanced.repository.SessionOwnerUserMapRepository;
import com.somnisense.advanced.repository.SessionReviewerAssignmentRepository;
import com.somnisense.advanced.repository.SessionTenantMapRepository;
import com.somnisense.advanced.repository.StreamAssetRepository;
import com.somnisense.advanced.repository.TenantPatientLinkRepository;
import com.somnisense.advanced.security.SessionAccessGuard;
import com.somnisense.advanced.storage.BlobStoragePort;
import com.somnisense.advanced.web.ApiDtos;
import com.somnisense.advanced.web.ApiExceptions;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class SessionService {

    public static final String RESEARCH_DISCLAIMER = "NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY";
    public static final String SYNTHETIC_DISPLAY_LABEL = "SYNTHETIC FIXTURE - NON-CLINICAL TEST DATA";
    public static final String REAL_DISPLAY_LABEL = "REAL RECORDING - NON-CLINICAL RESEARCH PROTOTYPE";
    private static final Pattern SIM_PSEUDONYM = Pattern.compile("^ADV_SIM_[0-9]{4,}$");

    public static String toProvenance(DomainEnums.CohortOrigin cohortOrigin) {
        return cohortOrigin == DomainEnums.CohortOrigin.SYNTHETIC_SIM
                ? "SYNTHETIC_FIXTURE"
                : "REAL_RECORDING";
    }

    public static String toProvenanceLabel(DomainEnums.CohortOrigin cohortOrigin) {
        return cohortOrigin == DomainEnums.CohortOrigin.SYNTHETIC_SIM
                ? SYNTHETIC_DISPLAY_LABEL
                : REAL_DISPLAY_LABEL;
    }

    private final PatientRepository patientRepository;
    private final RecordingSessionRepository sessionRepository;
    private final SessionReviewerAssignmentRepository assignmentRepository;
    private final StreamAssetRepository streamAssetRepository;
    private final TenantPatientLinkRepository tenantPatientLinkRepository;
    private final SessionTenantMapRepository sessionTenantMapRepository;
    private final SessionOwnerUserMapRepository sessionOwnerUserMapRepository;
    private final IdentityLifecycleService identityLifecycleService;
    private final BlobStoragePort blobStorage;
    private final AuditService auditService;
    private final TransactionTemplate readTx;
    private final TransactionTemplate writeTx;

    public SessionService(
            PatientRepository patientRepository,
            RecordingSessionRepository sessionRepository,
            SessionReviewerAssignmentRepository assignmentRepository,
            StreamAssetRepository streamAssetRepository,
            TenantPatientLinkRepository tenantPatientLinkRepository,
            SessionTenantMapRepository sessionTenantMapRepository,
            SessionOwnerUserMapRepository sessionOwnerUserMapRepository,
            IdentityLifecycleService identityLifecycleService,
            BlobStoragePort blobStorage,
            AuditService auditService,
            PlatformTransactionManager txManager
    ) {
        this.patientRepository = patientRepository;
        this.sessionRepository = sessionRepository;
        this.assignmentRepository = assignmentRepository;
        this.streamAssetRepository = streamAssetRepository;
        this.tenantPatientLinkRepository = tenantPatientLinkRepository;
        this.sessionTenantMapRepository = sessionTenantMapRepository;
        this.sessionOwnerUserMapRepository = sessionOwnerUserMapRepository;
        this.identityLifecycleService = identityLifecycleService;
        this.blobStorage = blobStorage;
        this.auditService = auditService;
        this.readTx = new TransactionTemplate(txManager);
        this.readTx.setReadOnly(true);
        this.writeTx = new TransactionTemplate(txManager);
    }

    public ApiDtos.SessionResponse createSession(ApiDtos.CreateSessionRequest req, Authentication auth) {
        return createSession(req, auth, null);
    }

    public ApiDtos.SessionResponse createSession(ApiDtos.CreateSessionRequest req, Authentication auth, UUID requestedTenantId) {
        if (req.cohortOrigin() == DomainEnums.CohortOrigin.MESA) {
            throw new ApiExceptions.InvalidRequestException(
                    "COHORT_ON_HOLD",
                    "Cohort MESA is currently on hold under the active research dataset policy and cannot create new sessions."
            );
        }
        boolean isSynthetic = req.cohortOrigin() == DomainEnums.CohortOrigin.SYNTHETIC_SIM;
        boolean matchesSimPattern = SIM_PSEUDONYM.matcher(req.patientPseudonym()).matches();
        if (isSynthetic != matchesSimPattern) {
            throw new ApiExceptions.InvalidRequestException(
                    "COHORT_PSEUDONYM_MISMATCH",
                    "SYNTHETIC_SIM cohort strictly requires ADV_SIM_xxxx pseudonym (and real cohorts forbid ADV_SIM_)."
            );
        }
        if (req.syncSlope() != null
                && (!Double.isFinite(req.syncSlope()) || req.syncSlope() < 0.1 || req.syncSlope() > 10.0)) {
            throw new ApiExceptions.InvalidRequestException("INVALID_SYNC_SLOPE", "syncSlope must be finite and within [0.1, 10.0].");
        }
        if (req.syncInterceptS() != null
                && (!Double.isFinite(req.syncInterceptS()) || Math.abs(req.syncInterceptS()) > 172_800.0)) {
            throw new ApiExceptions.InvalidRequestException("INVALID_SYNC_INTERCEPT", "syncInterceptS must be finite and within [-172800, 172800].");
        }
        if (!Double.isFinite(req.durationSeconds()) || req.durationSeconds() < 0.0 || req.durationSeconds() > 172_800.0) {
            throw new ApiExceptions.InvalidRequestException("INVALID_DURATION", "durationSeconds must be finite and within [0.0, 172800.0].");
        }

        // Sequential non-overlapping transactions keep DENY audits safe even under HikariCP pool size 1.
        TenantEntity targetTenant = identityLifecycleService.resolveActiveTenantForSessionWrite(auth, requestedTenantId);
        return writeTx.execute(status -> {
            PatientEntity patient = patientRepository.findByPatientPseudonym(req.patientPseudonym())
                    .map(existing -> {
                        UUID existingTenantId = tenantPatientLinkRepository.findByPatient_PatientId(existing.getPatientId())
                                .map(link -> link.getTenant().getTenantId())
                                .orElse(existing.getTenantId());
                        if (existingTenantId != null && !existingTenantId.equals(targetTenant.getTenantId())) {
                            throw new ApiExceptions.ConflictException(
                                    "PATIENT_PSEUDONYM_UNAVAILABLE",
                                    "Patient pseudonym is already registered."
                            );
                        }
                        if (existing.getCohortOrigin() != req.cohortOrigin()) {
                            throw new ApiExceptions.ConflictException(
                                    "PATIENT_COHORT_CONFLICT",
                                    "Pseudonym already exists under a different cohortOrigin."
                            );
                        }
                        return existing;
                    })
                    .orElseGet(() -> {
                        try {
                            // V12 AFTER INSERT trigger trg_patients_sync_tenant_link populates tenant_patient_links atomically.
                            return patientRepository.saveAndFlush(
                                    new PatientEntity(req.patientPseudonym(), req.cohortOrigin(), targetTenant.getTenantId())
                            );
                        } catch (DataIntegrityViolationException ex) {
                            throw new ApiExceptions.ConflictException(
                                    "PATIENT_PSEUDONYM_UNAVAILABLE",
                                    "Patient pseudonym is already registered."
                            );
                        }
                    });

            // V12 AFTER INSERT trigger trg_recording_sessions_sync_tenant_map populates session_tenant_map atomically on flush.
            RecordingSessionEntity saved = sessionRepository.saveAndFlush(new RecordingSessionEntity(
                    patient,
                    auth.getName(),
                    req.syncContract(),
                    req.syncSlope(),
                    req.syncInterceptS(),
                    req.durationSeconds(),
                    targetTenant.getTenantId()
            ));
            identityLifecycleService.findActorUser(auth).ifPresent(actorUser ->
                    sessionOwnerUserMapRepository.save(new SessionOwnerUserMapEntity(saved.getSessionId(), actorUser.getUserId()))
            );
            auditService.record(auth, "SESSION_CREATE", "session:" + saved.getSessionId(), DomainEnums.AuditOutcome.ALLOW);
            return toSessionResponse(saved, List.of());
        });
    }

    @Transactional
    public List<ApiDtos.SessionResponse> listVisibleSessions(Authentication auth) {
        List<RecordingSessionEntity> sessions;
        if (SessionAccessGuard.hasRole(auth, "system_admin")) {
            sessions = sessionRepository.findAllByOrderByIngestedAtDesc();
        } else if (SessionAccessGuard.hasRole(auth, "researcher_analyst")) {
            sessions = sessionRepository.findAllByOwnerSubjectOrderByIngestedAtDesc(auth.getName());
        } else if (SessionAccessGuard.hasRole(auth, "clinician_reviewer")) {
            sessions = sessionRepository.findAssignedSessions(auth.getName());
        } else {
            sessions = List.of();
        }
        auditService.record(auth, "SESSION_LIST", "system:sessions", DomainEnums.AuditOutcome.ALLOW);
        return sessions.stream()
                .map(s -> toSessionResponse(s, List.of()))
                .toList();
    }

    public ApiDtos.SessionResponse getSessionDetail(UUID sessionId, Authentication auth) {
        record SessionSnapshot(ApiDtos.SessionResponse baseResponse, List<StreamAssetEntity> assets) {}
        SessionSnapshot snapshot = readTx.execute(status -> {
            RecordingSessionEntity session = sessionRepository.findWithPatientBySessionId(sessionId)
                    .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("SESSION_NOT_FOUND", "Recording session not found."));
            List<StreamAssetEntity> assets = streamAssetRepository.findAllBySession_SessionIdOrderByCreatedAtAsc(sessionId);
            return new SessionSnapshot(toSessionResponse(session, List.of()), assets);
        });
        List<ApiDtos.StreamAssetResponse> streams = snapshot.assets().stream()
                .map(a -> toStreamResponse(a, sessionId, false, blobStorage.verifySha256(a.getStorageKey(), a.getSha256Hex())))
                .toList();
        auditService.recordIndependent(auth, "SESSION_READ", "session:" + sessionId, DomainEnums.AuditOutcome.ALLOW);
        ApiDtos.SessionResponse base = snapshot.baseResponse();
        return new ApiDtos.SessionResponse(
                base.sessionId(),
                base.patientId(),
                base.patientPseudonym(),
                base.cohortOrigin(),
                base.ownerSubject(),
                base.lifecycleStatus(),
                base.syncContract(),
                base.syncSlope(),
                base.syncInterceptS(),
                base.durationSeconds(),
                base.ingestedAt(),
                base.finalizedAt(),
                RESEARCH_DISCLAIMER,
                streams
        );
    }

    public ApiDtos.ReviewerAssignmentResponse assignReviewer(UUID sessionId, String reviewerSubject, Authentication auth) {
        UUID sessionTenantId = readTx.execute(status -> {
            RecordingSessionEntity session = sessionRepository.findById(sessionId)
                    .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("SESSION_NOT_FOUND", "Recording session not found."));
            return session.getTenantId() != null
                    ? session.getTenantId()
                    : sessionTenantMapRepository.findById(sessionId)
                            .map(SessionTenantMapEntity::getTenantId)
                            .orElse(IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID);
        });
        String canonicalSubject = identityLifecycleService
                .requireEligibleReviewerInTenant(sessionId, sessionTenantId, reviewerSubject, auth)
                .getOidcSubject();
        return writeTx.execute(status -> {
            RecordingSessionEntity session = sessionRepository.findById(sessionId)
                    .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("SESSION_NOT_FOUND", "Recording session not found."));
            SessionReviewerAssignmentEntity saved = assignmentRepository
                    .findBySession_SessionIdAndReviewerSubject(sessionId, canonicalSubject)
                    .orElseGet(() -> assignmentRepository.save(new SessionReviewerAssignmentEntity(session, canonicalSubject)));
            auditService.record(auth, "SESSION_ASSIGN_REVIEWER", "session:" + sessionId, DomainEnums.AuditOutcome.ALLOW);
            return new ApiDtos.ReviewerAssignmentResponse(
                    saved.getAssignmentId(), sessionId, saved.getReviewerSubject(), saved.getAssignedAt()
            );
        });
    }

    @Transactional
    public void revokeReviewer(UUID sessionId, String reviewerSubject, Authentication auth) {
        String normalized = reviewerSubject == null ? "" : reviewerSubject.trim();
        if (normalized.isEmpty() || normalized.length() > 255) {
            throw new ApiExceptions.InvalidRequestException(
                    "INVALID_REVIEWER_SUBJECT",
                    "Reviewer subject must be between 1 and 255 characters."
            );
        }
        SessionReviewerAssignmentEntity existing = assignmentRepository
                .findBySession_SessionIdAndReviewerSubject(sessionId, normalized)
                .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("ASSIGNMENT_NOT_FOUND", "Reviewer assignment not found."));
        assignmentRepository.delete(existing);
        auditService.record(auth, "SESSION_REVOKE_REVIEWER", "session:" + sessionId, DomainEnums.AuditOutcome.ALLOW);
    }

    /**
     * Lists reviewer delegations strictly within the active transaction tenant (D2: empty when no tenant bound).
     */
    @Transactional
    public List<ApiDtos.AdminReviewerAssignmentResponse> listReviewerAssignmentsForAdmin(Authentication auth) {
        identityLifecycleService.requireActiveAdminActor(auth);
        auditService.record(auth, "ADMIN_ASSIGNMENTS_LIST", "tenant:active", DomainEnums.AuditOutcome.ALLOW);
        return assignmentRepository.findAllWithSessionOrderByAssignedAtDesc().stream()
                .map(a -> new ApiDtos.AdminReviewerAssignmentResponse(
                        a.getAssignmentId(),
                        a.getSession().getSessionId(),
                        a.getSession().getPatient().getPatientPseudonym(),
                        a.getSession().getOwnerSubject(),
                        a.getReviewerSubject(),
                        a.getAssignedAt()
                ))
                .toList();
    }

    public static ApiDtos.StreamAssetResponse toStreamResponse(StreamAssetEntity a, boolean replay, boolean checksumOk) {
        return toStreamResponse(a, a.getSession().getSessionId(), replay, checksumOk);
    }

    public static ApiDtos.StreamAssetResponse toStreamResponse(
            StreamAssetEntity a,
            UUID sessionId,
            boolean replay,
            boolean checksumOk
    ) {
        return new ApiDtos.StreamAssetResponse(
                a.getAssetId(),
                sessionId,
                a.getStreamKind(),
                a.getSha256Hex(),
                a.getByteSize(),
                a.getSampleRateHz(),
                a.getCreatedAt(),
                replay,
                checksumOk
        );
    }

    private static ApiDtos.SessionResponse toSessionResponse(RecordingSessionEntity s, List<ApiDtos.StreamAssetResponse> streams) {
        PatientEntity p = s.getPatient();
        return new ApiDtos.SessionResponse(
                s.getSessionId(),
                p.getPatientId(),
                p.getPatientPseudonym(),
                p.getCohortOrigin(),
                s.getOwnerSubject(),
                s.getLifecycleStatus(),
                s.getSyncContract(),
                s.getSyncSlope(),
                s.getSyncInterceptS(),
                s.getDurationSeconds(),
                s.getIngestedAt(),
                s.getFinalizedAt(),
                RESEARCH_DISCLAIMER,
                streams
        );
    }
}
