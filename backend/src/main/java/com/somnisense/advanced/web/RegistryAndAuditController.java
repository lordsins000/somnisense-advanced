package com.somnisense.advanced.web;

import com.somnisense.advanced.domain.AuditLogEntity;
import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.ModelVersionEntity;
import com.somnisense.advanced.repository.AuditLogRepository;
import com.somnisense.advanced.repository.ModelVersionRepository;
import com.somnisense.advanced.service.AuditService;
import com.somnisense.advanced.service.IdentityLifecycleService;
import jakarta.persistence.criteria.Predicate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class RegistryAndAuditController {

    private final ModelVersionRepository modelVersionRepository;
    private final AuditLogRepository auditLogRepository;
    private final AuditService auditService;
    private final IdentityLifecycleService identityLifecycleService;

    public RegistryAndAuditController(
            ModelVersionRepository modelVersionRepository,
            AuditLogRepository auditLogRepository,
            AuditService auditService,
            IdentityLifecycleService identityLifecycleService
    ) {
        this.modelVersionRepository = modelVersionRepository;
        this.auditLogRepository = auditLogRepository;
        this.auditService = auditService;
        this.identityLifecycleService = identityLifecycleService;
    }

    @GetMapping("/models")
    @PreAuthorize("isAuthenticated()")
    @Transactional
    public List<ApiDtos.ModelVersionResponse> listModels(Authentication auth) {
        auditService.record(auth, "MODEL_LIST", "registry:models", DomainEnums.AuditOutcome.ALLOW);
        return modelVersionRepository.findAllByOrderByCreatedAtDesc()
                .stream()
                .map(RegistryAndAuditController::toModelResponse)
                .toList();
    }

    @GetMapping("/audit-logs")
    @PreAuthorize("hasRole('system_admin')")
    @Transactional
    public List<ApiDtos.AuditLogResponse> listAuditLogs(
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(required = false) DomainEnums.AuditOutcome outcome,
            @RequestParam(required = false) String actionType,
            @RequestParam(required = false) String actorSubject,
            Authentication auth
    ) {
        identityLifecycleService.requireActiveAdminActor(auth);
        int clamped = Math.max(1, Math.min(limit, 500));
        String cleanAction = actionType != null ? actionType.trim() : null;
        String cleanActor = actorSubject != null ? actorSubject.trim() : null;
        auditService.record(auth, "AUDIT_LOG_QUERY", "system:audit_logs", DomainEnums.AuditOutcome.ALLOW);
        PageRequest page = PageRequest.of(0, clamped, Sort.by(Sort.Direction.DESC, "occurredAt"));
        if (outcome == null && (cleanAction == null || cleanAction.isEmpty()) && (cleanActor == null || cleanActor.isEmpty())) {
            return auditLogRepository.findAllByOrderByOccurredAtDesc(PageRequest.of(0, clamped))
                    .stream()
                    .map(RegistryAndAuditController::toAuditResponse)
                    .toList();
        }
        Specification<AuditLogEntity> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (outcome != null) {
                predicates.add(cb.equal(root.get("outcome"), outcome));
            }
            if (cleanAction != null && !cleanAction.isEmpty()) {
                predicates.add(cb.like(
                        cb.upper(root.get("actionType")),
                        "%" + escapeLikePattern(cleanAction.toUpperCase(Locale.ROOT)) + "%",
                        '\\'
                ));
            }
            if (cleanActor != null && !cleanActor.isEmpty()) {
                predicates.add(cb.like(
                        cb.lower(root.get("actorSubject")),
                        "%" + escapeLikePattern(cleanActor.toLowerCase(Locale.ROOT)) + "%",
                        '\\'
                ));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };
        return auditLogRepository.findAll(spec, page)
                .getContent()
                .stream()
                .map(RegistryAndAuditController::toAuditResponse)
                .toList();
    }

    private static String escapeLikePattern(String raw) {
        return raw.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }

    private static ApiDtos.ModelVersionResponse toModelResponse(ModelVersionEntity m) {
        return new ApiDtos.ModelVersionResponse(
                m.getModelVersionId(),
                m.getModelTag(),
                m.getArchitecture(),
                m.getCalibrationKind(),
                m.getBundleSha256(),
                m.getCalibratorSha256(),
                m.isActiveForResearch(),
                m.getCreatedAt()
        );
    }

    private static ApiDtos.AuditLogResponse toAuditResponse(AuditLogEntity a) {
        return new ApiDtos.AuditLogResponse(
                a.getAuditId(),
                a.getActorSubject(),
                a.getActorRole(),
                a.getActionType(),
                a.getTargetResource(),
                a.getRequestId(),
                a.getOutcome(),
                a.getOccurredAt()
        );
    }
}
