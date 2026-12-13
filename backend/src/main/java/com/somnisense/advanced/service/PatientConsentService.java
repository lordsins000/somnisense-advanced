package com.somnisense.advanced.service;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.PatientConsentEventEntity;
import com.somnisense.advanced.domain.PatientEntity;
import com.somnisense.advanced.domain.PatientUserLinkEntity;
import com.somnisense.advanced.domain.UserEntity;
import com.somnisense.advanced.repository.PatientConsentEventRepository;
import com.somnisense.advanced.repository.PatientRepository;
import com.somnisense.advanced.repository.PatientUserLinkRepository;
import com.somnisense.advanced.security.DbContextHolder;
import com.somnisense.advanced.security.DbExecutionContext;
import com.somnisense.advanced.web.ApiDtos;
import com.somnisense.advanced.web.ApiExceptions;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class PatientConsentService {

    public static final String DEFAULT_POLICY_VERSION = "m5-portal-consent-v1";
    public static final String NON_CLINICAL_DISCLAIMER =
            "NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY - Not medical diagnosis or clinical care guidance.";

    private final PatientRepository patientRepository;
    private final PatientUserLinkRepository patientUserLinkRepository;
    private final PatientConsentEventRepository consentEventRepository;
    private final IdentityLifecycleService identityLifecycleService;
    private final AuditService auditService;
    private final TransactionTemplate writeTx;

    public PatientConsentService(
            PatientRepository patientRepository,
            PatientUserLinkRepository patientUserLinkRepository,
            PatientConsentEventRepository consentEventRepository,
            IdentityLifecycleService identityLifecycleService,
            AuditService auditService
    ) {
        this(patientRepository, patientUserLinkRepository, consentEventRepository, identityLifecycleService, auditService, null);
    }

    @Autowired
    public PatientConsentService(
            PatientRepository patientRepository,
            PatientUserLinkRepository patientUserLinkRepository,
            PatientConsentEventRepository consentEventRepository,
            IdentityLifecycleService identityLifecycleService,
            AuditService auditService,
            PlatformTransactionManager txManager
    ) {
        this.patientRepository = patientRepository;
        this.patientUserLinkRepository = patientUserLinkRepository;
        this.consentEventRepository = consentEventRepository;
        this.identityLifecycleService = identityLifecycleService;
        this.auditService = auditService;
        this.writeTx = txManager != null ? new TransactionTemplate(txManager) : null;
    }

    private <T> T inWriteTx(Supplier<T> action) {
        return writeTx != null ? writeTx.execute(status -> action.get()) : action.get();
    }

    public ApiDtos.PatientConsentStatusResponse getConsentStatusForGovernance(UUID patientId, Authentication auth) {
        UUID tenantId = requireActiveTenantIdOrDeny(auth, "PATIENT_CONSENT_READ", "patient:" + patientId);
        return inWriteTx(() -> {
            patientRepository.findById(patientId)
                    .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("PATIENT_NOT_FOUND", "Patient record not found."));

            Optional<PatientUserLinkEntity> activeLink =
                    patientUserLinkRepository.findByPatient_PatientIdAndLinkStatus(patientId, DomainEnums.LinkStatus.ACTIVE);
            UUID activeUserId = activeLink.map(l -> l.getUser().getUserId()).orElse(null);

            List<PatientConsentEventEntity> events = activeUserId != null
                    ? consentEventRepository.findAllByTenantIdAndPatientIdAndUserIdAndConsentScopeOrderByOccurredAtDescConsentEventIdDesc(
                            tenantId, patientId, activeUserId, DomainEnums.ConsentScope.PORTAL_SUMMARY_READ)
                    : consentEventRepository.findAllByTenantIdAndPatientIdOrderByOccurredAtDescConsentEventIdDesc(tenantId, patientId);

            auditService.record(auth, "PATIENT_CONSENT_READ", "patient:" + patientId, DomainEnums.AuditOutcome.ALLOW);
            return buildStatusResponse(tenantId, patientId, activeUserId, activeLink.isPresent(), events);
        });
    }

    public ApiDtos.PatientConsentStatusResponse recordConsentForGovernance(
            UUID patientId,
            ApiDtos.RecordPatientConsentRequest request,
            Authentication auth
    ) {
        UUID tenantId = requireActiveTenantIdOrDeny(auth, "PATIENT_CONSENT_WRITE", "patient:" + patientId);
        try {
            return inWriteTx(() -> {
                PatientEntity patient = patientRepository.findById(patientId)
                        .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("PATIENT_NOT_FOUND", "Patient record not found."));

                if (!PatientRegistryService.isPortalEligible(patient)) {
                    throw new DeferredDenyException(
                            "PATIENT_CONSENT_WRITE",
                            "patient:" + patientId,
                            HttpStatus.BAD_REQUEST,
                            "SYNTHETIC_PATIENT_PORTAL_FORBIDDEN",
                            "Synthetic simulator patients (ADV_SIM_*) are excluded from patient portal consent."
                    );
                }

                PatientUserLinkEntity activeLink = patientUserLinkRepository
                        .findByPatient_PatientIdAndLinkStatus(patientId, DomainEnums.LinkStatus.ACTIVE)
                        .orElseThrow(() -> new DeferredDenyException(
                                "PATIENT_CONSENT_WRITE",
                                "patient:" + patientId,
                                HttpStatus.CONFLICT,
                                "PATIENT_PORTAL_LINK_REQUIRED",
                                "An ACTIVE patient-user portal link is required before recording consent."
                        ));

                UUID linkedUserId = activeLink.getUser().getUserId();
                if (request.userId() != null && !request.userId().equals(linkedUserId)) {
                    throw new DeferredDenyException(
                            "PATIENT_CONSENT_WRITE",
                            "patient:" + patientId,
                            HttpStatus.CONFLICT,
                            "PATIENT_USER_LINK_MISMATCH",
                            "Target userId does not match the patient's ACTIVE portal user link."
                    );
                }

                String policyVersion = request.policyVersion().trim();
                String actorSubject = resolveActorSubject(auth);
                Optional<PatientConsentEventEntity> latestExisting = consentEventRepository
                        .findFirstByTenantIdAndPatientIdAndUserIdAndConsentScopeOrderByOccurredAtDescConsentEventIdDesc(
                                tenantId, patientId, linkedUserId, DomainEnums.ConsentScope.PORTAL_SUMMARY_READ);

                PatientConsentEventEntity event = new PatientConsentEventEntity(
                        tenantId,
                        patientId,
                        linkedUserId,
                        DomainEnums.ConsentScope.PORTAL_SUMMARY_READ,
                        request.eventType(),
                        policyVersion,
                        actorSubject,
                        UUID.randomUUID(),
                        nextMonotonicOccurredAt(latestExisting)
                );

                try {
                    consentEventRepository.saveAndFlush(event);
                } catch (DataAccessException ex) {
                    throw new DeferredDenyException(
                            "PATIENT_CONSENT_WRITE",
                            "patient:" + patientId,
                            HttpStatus.BAD_REQUEST,
                            "CONSENT_INVARIANT_REJECTED",
                            "Consent event rejected by database security or lifecycle invariants."
                    );
                }

                String auditAction = request.eventType() == DomainEnums.ConsentEventType.GRANTED
                        ? "PATIENT_CONSENT_GRANTED"
                        : "PATIENT_CONSENT_WITHDRAWN";
                auditService.record(auth, auditAction, "patient:" + patientId + ":user:" + linkedUserId, DomainEnums.AuditOutcome.ALLOW);

                List<PatientConsentEventEntity> events = consentEventRepository
                        .findAllByTenantIdAndPatientIdAndUserIdAndConsentScopeOrderByOccurredAtDescConsentEventIdDesc(
                                tenantId, patientId, linkedUserId, DomainEnums.ConsentScope.PORTAL_SUMMARY_READ);
                return buildStatusResponse(tenantId, patientId, linkedUserId, true, events);
            });
        } catch (DeferredDenyException ex) {
            throw denyConsent(auth, ex.action(), ex.resource(), ex.status(), ex.errorCode(), ex.getMessage());
        }
    }

    public ApiDtos.PatientConsentStatusResponse getOwnConsentStatus(Authentication auth) {
        UUID tenantId = requireActiveTenantIdOrDeny(auth, "PATIENT_CONSENT_READ", "user:self");
        return inWriteTx(() -> {
            UserEntity actorUser = requireActivePortalUser(auth);
            Optional<PatientUserLinkRepository.ActiveLinkView> activeLink = findSingleActiveLinkForPatient(actorUser.getUserId());
            if (activeLink.isEmpty()) {
                auditService.record(auth, "PATIENT_CONSENT_READ", "user:" + actorUser.getUserId(), DomainEnums.AuditOutcome.ALLOW);
                return buildStatusResponse(tenantId, null, actorUser.getUserId(), false, List.of());
            }

            UUID patientId = activeLink.get().getPatientId();
            List<PatientConsentEventEntity> events = consentEventRepository
                    .findAllByTenantIdAndPatientIdAndUserIdAndConsentScopeOrderByOccurredAtDescConsentEventIdDesc(
                            tenantId, patientId, actorUser.getUserId(), DomainEnums.ConsentScope.PORTAL_SUMMARY_READ);
            auditService.record(auth, "PATIENT_CONSENT_READ", "patient:" + patientId, DomainEnums.AuditOutcome.ALLOW);
            return buildStatusResponse(tenantId, patientId, actorUser.getUserId(), true, events);
        });
    }

    public ApiDtos.PatientConsentStatusResponse withdrawOwnConsent(
            ApiDtos.WithdrawPatientConsentRequest request,
            Authentication auth
    ) {
        UUID tenantId = requireActiveTenantIdOrDeny(auth, "PATIENT_CONSENT_WITHDRAWN", "user:self");
        try {
            return inWriteTx(() -> {
                UserEntity actorUser = requireActivePortalUser(auth);
                String actorSubject = resolveActorSubject(auth);

                PatientUserLinkRepository.ActiveLinkView activeLink = findSingleActiveLinkForPatient(actorUser.getUserId())
                        .orElseThrow(() -> new DeferredDenyException(
                                "PATIENT_CONSENT_WITHDRAWN",
                                "user:" + actorUser.getUserId(),
                                HttpStatus.FORBIDDEN,
                                "PATIENT_PORTAL_LINK_REQUIRED",
                                "An active patient portal link is required."
                        ));

                UUID patientId = activeLink.getPatientId();
                Optional<PatientConsentEventEntity> latestExisting = consentEventRepository
                        .findFirstByTenantIdAndPatientIdAndUserIdAndConsentScopeOrderByOccurredAtDescConsentEventIdDesc(
                                tenantId, patientId, actorUser.getUserId(), DomainEnums.ConsentScope.PORTAL_SUMMARY_READ);

                String policyVersion = (request != null && request.policyVersion() != null && !request.policyVersion().isBlank())
                        ? request.policyVersion().trim()
                        : latestExisting
                                .map(PatientConsentEventEntity::getPolicyVersion)
                                .orElse(DEFAULT_POLICY_VERSION);

                PatientConsentEventEntity event = new PatientConsentEventEntity(
                        tenantId,
                        patientId,
                        actorUser.getUserId(),
                        DomainEnums.ConsentScope.PORTAL_SUMMARY_READ,
                        DomainEnums.ConsentEventType.WITHDRAWN,
                        policyVersion,
                        actorSubject,
                        UUID.randomUUID(),
                        nextMonotonicOccurredAt(latestExisting)
                );
                try {
                    consentEventRepository.saveAndFlush(event);
                } catch (DataAccessException ex) {
                    throw new DeferredDenyException(
                            "PATIENT_CONSENT_WITHDRAWN",
                            "patient:" + patientId,
                            HttpStatus.BAD_REQUEST,
                            "CONSENT_INVARIANT_REJECTED",
                            "Consent withdrawal rejected by database security invariants."
                    );
                }

                auditService.record(auth, "PATIENT_CONSENT_WITHDRAWN", "patient:" + patientId, DomainEnums.AuditOutcome.ALLOW);
                List<PatientConsentEventEntity> events = consentEventRepository
                        .findAllByTenantIdAndPatientIdAndUserIdAndConsentScopeOrderByOccurredAtDescConsentEventIdDesc(
                                tenantId, patientId, actorUser.getUserId(), DomainEnums.ConsentScope.PORTAL_SUMMARY_READ);
                return buildStatusResponse(tenantId, patientId, actorUser.getUserId(), true, events);
            });
        } catch (DeferredDenyException ex) {
            throw denyConsent(auth, ex.action(), ex.resource(), ex.status(), ex.errorCode(), ex.getMessage());
        }
    }

    public static Instant nextMonotonicOccurredAt(Optional<PatientConsentEventEntity> latestExisting) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        if (latestExisting != null && latestExisting.isPresent() && latestExisting.get().getOccurredAt() != null) {
            Instant floor = latestExisting.get().getOccurredAt().truncatedTo(ChronoUnit.MICROS).plus(1, ChronoUnit.MICROS);
            if (!now.isAfter(latestExisting.get().getOccurredAt().truncatedTo(ChronoUnit.MICROS))) {
                return floor;
            }
        }
        return now;
    }

    public Optional<PatientUserLinkRepository.ActiveLinkView> findSingleActiveLinkForPatient(UUID userId) {
        List<PatientUserLinkRepository.ActiveLinkView> links = patientUserLinkRepository.findActiveLinkViewsForUser(userId);
        if (links.isEmpty()) {
            return Optional.empty();
        }
        if (links.size() > 1) {
            throw new ApiExceptions.ConflictException(
                    "PATIENT_PORTAL_LINK_AMBIGUOUS",
                    "Multiple active patient portal links detected for account."
            );
        }
        return Optional.of(links.get(0));
    }

    public UserEntity requireActivePortalUser(Authentication auth) {
        UserEntity user = identityLifecycleService.findActorUser(auth)
                .orElseThrow(() -> new ApiExceptions.ApiProblemException(
                        HttpStatus.FORBIDDEN,
                        "USER_NOT_FOUND",
                        "Authenticated portal account was not found."
                ));
        if (user.getAccountStatus() != DomainEnums.AccountStatus.ACTIVE) {
            throw new ApiExceptions.ApiProblemException(
                    HttpStatus.FORBIDDEN,
                    "ACCOUNT_NOT_ACTIVE",
                    "Portal account must be ACTIVE."
            );
        }
        return user;
    }

    private UUID requireActiveTenantIdOrDeny(Authentication auth, String action, String resource) {
        DbExecutionContext ctx = DbContextHolder.get();
        if (ctx == null || ctx.tenantId() == null) {
            throw denyConsent(
                    auth,
                    action,
                    resource,
                    HttpStatus.FORBIDDEN,
                    "TENANT_CONTEXT_REQUIRED",
                    "An active tenant context is required for this operation."
            );
        }
        try {
            return UUID.fromString(ctx.tenantId());
        } catch (IllegalArgumentException ex) {
            throw denyConsent(
                    auth,
                    action,
                    resource,
                    HttpStatus.FORBIDDEN,
                    "TENANT_CONTEXT_REQUIRED",
                    "Active tenant context is invalid."
            );
        }
    }

    public static UUID requireActiveTenantId() {
        DbExecutionContext ctx = DbContextHolder.get();
        if (ctx == null || ctx.tenantId() == null) {
            throw new ApiExceptions.ApiProblemException(
                    HttpStatus.FORBIDDEN,
                    "TENANT_CONTEXT_REQUIRED",
                    "An active tenant context is required for this operation."
            );
        }
        try {
            return UUID.fromString(ctx.tenantId());
        } catch (IllegalArgumentException ex) {
            throw new ApiExceptions.ApiProblemException(
                    HttpStatus.FORBIDDEN,
                    "TENANT_CONTEXT_REQUIRED",
                    "Active tenant context is invalid."
            );
        }
    }

    public static String resolveActorSubject(Authentication auth) {
        DbExecutionContext ctx = DbContextHolder.get();
        if (ctx != null && ctx.actorSubject() != null && !ctx.actorSubject().isBlank()) {
            return ctx.actorSubject();
        }
        if (auth != null && auth.getName() != null && !auth.getName().isBlank()) {
            return auth.getName().trim();
        }
        throw new ApiExceptions.ApiProblemException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "Actor subject missing.");
    }

    private ApiDtos.PatientConsentStatusResponse buildStatusResponse(
            UUID tenantId,
            UUID patientId,
            UUID userId,
            boolean linked,
            List<PatientConsentEventEntity> events
    ) {
        String effectiveStatus;
        String latestPolicyVersion = null;
        Instant lastUpdatedAt = null;
        if (!linked || events.isEmpty()) {
            effectiveStatus = "NONE";
            if (!events.isEmpty()) {
                latestPolicyVersion = events.get(0).getPolicyVersion();
                lastUpdatedAt = events.get(0).getOccurredAt();
            }
        } else {
            PatientConsentEventEntity latest = events.get(0);
            effectiveStatus = latest.getEventType().name();
            latestPolicyVersion = latest.getPolicyVersion();
            lastUpdatedAt = latest.getOccurredAt();
        }
        List<ApiDtos.PatientConsentEventResponse> history = events.stream()
                .map(e -> new ApiDtos.PatientConsentEventResponse(
                        e.getConsentEventId(),
                        e.getTenantId(),
                        e.getPatientId(),
                        e.getUserId(),
                        e.getConsentScope(),
                        e.getEventType(),
                        e.getPolicyVersion(),
                        e.getActorSubject(),
                        e.getRequestId(),
                        e.getOccurredAt()
                ))
                .toList();
        return new ApiDtos.PatientConsentStatusResponse(
                tenantId,
                patientId,
                userId,
                linked,
                DomainEnums.ConsentScope.PORTAL_SUMMARY_READ,
                effectiveStatus,
                latestPolicyVersion,
                lastUpdatedAt,
                history,
                NON_CLINICAL_DISCLAIMER
        );
    }

    private ApiExceptions.ApiProblemException denyConsent(
            Authentication auth,
            String action,
            String resource,
            HttpStatus status,
            String errorCode,
            String message
    ) {
        auditService.recordIndependent(auth, action, resource, DomainEnums.AuditOutcome.DENY);
        return new ApiExceptions.ApiProblemException(status, errorCode, message);
    }

    private static final class DeferredDenyException extends RuntimeException {
        private final String action;
        private final String resource;
        private final HttpStatus status;
        private final String errorCode;

        private DeferredDenyException(String action, String resource, HttpStatus status, String errorCode, String message) {
            super(message);
            this.action = action;
            this.resource = resource;
            this.status = status;
            this.errorCode = errorCode;
        }

        private String action() { return action; }
        private String resource() { return resource; }
        private HttpStatus status() { return status; }
        private String errorCode() { return errorCode; }
    }
}
