package com.somnisense.advanced.web;

import com.somnisense.advanced.service.PatientConsentService;
import com.somnisense.advanced.service.PatientPortalSummaryService;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/patient")
public class PatientPortalController {

    private final PatientConsentService patientConsentService;
    private final PatientPortalSummaryService patientPortalSummaryService;

    public PatientPortalController(
            PatientConsentService patientConsentService,
            PatientPortalSummaryService patientPortalSummaryService
    ) {
        this.patientConsentService = patientConsentService;
        this.patientPortalSummaryService = patientPortalSummaryService;
    }

    @GetMapping("/consent")
    @PreAuthorize("hasRole('patient')")
    public ApiDtos.PatientConsentStatusResponse getOwnConsent(
            @RequestHeader(value = "X-Tenant-ID", required = false) UUID tenantId,
            Authentication authentication
    ) {
        return patientConsentService.getOwnConsentStatus(authentication);
    }

    @PostMapping("/consent/withdraw")
    @PreAuthorize("hasRole('patient')")
    public ApiDtos.PatientConsentStatusResponse withdrawOwnConsent(
            @Valid @RequestBody(required = false) ApiDtos.WithdrawPatientConsentRequest request,
            @RequestHeader(value = "X-Tenant-ID", required = false) UUID tenantId,
            Authentication authentication
    ) {
        return patientConsentService.withdrawOwnConsent(request, authentication);
    }

    @GetMapping("/summary")
    @PreAuthorize("hasRole('patient')")
    public ApiDtos.PatientPortalSummaryResponse getOwnSummary(
            @RequestHeader(value = "X-Tenant-ID", required = false) UUID tenantId,
            Authentication authentication
    ) {
        return patientPortalSummaryService.getOwnPortalSummary(authentication);
    }

    @GetMapping("/summary/sessions/{sessionId}")
    @PreAuthorize("hasRole('patient')")
    public ApiDtos.PatientSessionSummaryResponse getOwnSessionSummary(
            @PathVariable UUID sessionId,
            @RequestHeader(value = "X-Tenant-ID", required = false) UUID tenantId,
            Authentication authentication
    ) {
        return patientPortalSummaryService.getOwnSessionSummary(sessionId, authentication);
    }
}
