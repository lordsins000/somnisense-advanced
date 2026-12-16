package com.somnisense.advanced.service;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.PatientEntity;
import com.somnisense.advanced.domain.TenantEntity;
import com.somnisense.advanced.repository.PatientRepository;
import com.somnisense.advanced.repository.TenantPatientLinkRepository;
import com.somnisense.advanced.web.ApiDtos;
import com.somnisense.advanced.web.ApiExceptions;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class PatientRegistryService {

    private static final Pattern SIM_PSEUDONYM = Pattern.compile("^ADV_SIM_[0-9]{4,}$");

    private final PatientRepository patientRepository;
    private final TenantPatientLinkRepository tenantPatientLinkRepository;
    private final IdentityLifecycleService identityLifecycleService;
    private final AuditService auditService;
    private final TransactionTemplate writeTx;

    public PatientRegistryService(
            PatientRepository patientRepository,
            TenantPatientLinkRepository tenantPatientLinkRepository,
            IdentityLifecycleService identityLifecycleService,
            AuditService auditService
    ) {
        this(patientRepository, tenantPatientLinkRepository, identityLifecycleService, auditService, null);
    }

    @Autowired
    public PatientRegistryService(
            PatientRepository patientRepository,
            TenantPatientLinkRepository tenantPatientLinkRepository,
            IdentityLifecycleService identityLifecycleService,
            AuditService auditService,
            PlatformTransactionManager txManager
    ) {
        this.patientRepository = patientRepository;
        this.tenantPatientLinkRepository = tenantPatientLinkRepository;
        this.identityLifecycleService = identityLifecycleService;
        this.auditService = auditService;
        this.writeTx = txManager != null ? new TransactionTemplate(txManager) : null;
    }

    private <T> T inWriteTx(Supplier<T> action) {
        return writeTx != null ? writeTx.execute(status -> action.get()) : action.get();
    }

    @Transactional
    public List<ApiDtos.PatientRecordResponse> listPatients(DomainEnums.CohortOrigin cohortOrigin, Authentication auth) {
        List<PatientEntity> patients = (cohortOrigin == null)
                ? patientRepository.findAllByOrderByCreatedAtDesc()
                : patientRepository.findAllByCohortOriginOrderByCreatedAtDesc(cohortOrigin);
        auditService.record(auth, "PATIENT_LIST", "system:patients", DomainEnums.AuditOutcome.ALLOW);
        return patients.stream()
                .map(this::toPatientResponse)
                .toList();
    }

    @Transactional
    public ApiDtos.PatientRecordResponse getPatient(UUID patientId, Authentication auth) {
        PatientEntity patient = patientRepository.findById(patientId)
                .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("PATIENT_NOT_FOUND", "Patient record not found."));
        auditService.record(auth, "PATIENT_READ", "patient:" + patientId, DomainEnums.AuditOutcome.ALLOW);
        return toPatientResponse(patient);
    }

    public ApiDtos.PatientRecordResponse createPatient(
            ApiDtos.CreatePatientRequest request,
            UUID requestedTenantId,
            Authentication auth
    ) {
        String pseudonym = request.patientPseudonym().trim();
        if (request.cohortOrigin() == DomainEnums.CohortOrigin.MESA) {
            throw new ApiExceptions.InvalidRequestException(
                    "COHORT_ON_HOLD",
                    "Cohort MESA is currently on hold under the active research dataset policy and cannot register new patients."
            );
        }
        boolean isSynthetic = request.cohortOrigin() == DomainEnums.CohortOrigin.SYNTHETIC_SIM;
        boolean matchesSimPattern = SIM_PSEUDONYM.matcher(pseudonym).matches();
        if (isSynthetic != matchesSimPattern) {
            throw new ApiExceptions.InvalidRequestException(
                    "COHORT_PSEUDONYM_MISMATCH",
                    "SYNTHETIC_SIM cohort strictly requires ADV_SIM_xxxx pseudonym (and real cohorts forbid ADV_SIM_)."
            );
        }

        // Sequential non-overlapping transactions keep DENY audits safe even under HikariCP pool size 1.
        TenantEntity targetTenant = identityLifecycleService.resolveActiveTenantForPatientWrite(auth, requestedTenantId);

        return inWriteTx(() -> {
            if (patientRepository.findByPatientPseudonym(pseudonym).isPresent()) {
                throw new ApiExceptions.ConflictException(
                        "PATIENT_PSEUDONYM_UNAVAILABLE",
                        "Patient pseudonym is already registered."
                );
            }

            PatientEntity saved;
            try {
                saved = patientRepository.saveAndFlush(
                        new PatientEntity(pseudonym, request.cohortOrigin(), targetTenant.getTenantId())
                );
            } catch (DataIntegrityViolationException ex) {
                if (IdentityLifecycleService.isUniqueConstraintViolation(ex) || writeTx == null) {
                    throw new ApiExceptions.ConflictException(
                            "PATIENT_PSEUDONYM_UNAVAILABLE",
                            "Patient pseudonym is already registered."
                    );
                }
                throw new ApiExceptions.InvalidRequestException(
                        "INVALID_PATIENT_DATA",
                        "Patient creation rejected by database integrity constraints."
                );
            }

            auditService.record(auth, "PATIENT_CREATE", "patient:" + saved.getPatientId(), DomainEnums.AuditOutcome.ALLOW);
            return toPatientResponse(saved);
        });
    }

    public static boolean isPortalEligible(PatientEntity patient) {
        return patient != null
                && patient.getCohortOrigin() != DomainEnums.CohortOrigin.SYNTHETIC_SIM
                && (patient.getPatientPseudonym() == null || !patient.getPatientPseudonym().startsWith("ADV_SIM_"));
    }

    private ApiDtos.PatientRecordResponse toPatientResponse(PatientEntity p) {
        UUID effectiveTenantId = p.getTenantId();
        if (effectiveTenantId == null) {
            effectiveTenantId = tenantPatientLinkRepository.findByPatient_PatientId(p.getPatientId())
                    .map(link -> link.getTenant().getTenantId())
                    .orElse(null);
        }
        return new ApiDtos.PatientRecordResponse(
                p.getPatientId(),
                effectiveTenantId,
                p.getPatientPseudonym(),
                p.getCohortOrigin(),
                SessionService.toProvenance(p.getCohortOrigin()),
                isPortalEligible(p),
                p.getCreatedAt(),
                SessionService.RESEARCH_DISCLAIMER
        );
    }
}
