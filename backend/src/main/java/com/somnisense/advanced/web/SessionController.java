package com.somnisense.advanced.web;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.service.AuditService;
import com.somnisense.advanced.service.InferenceOrchestrationService;
import com.somnisense.advanced.service.SessionService;
import com.somnisense.advanced.service.StreamIngestService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1/sessions")
public class SessionController {

    private final SessionService sessionService;
    private final StreamIngestService streamIngestService;
    private final InferenceOrchestrationService inferenceService;
    private final AuditService auditService;

    public SessionController(
            SessionService sessionService,
            StreamIngestService streamIngestService,
            InferenceOrchestrationService inferenceService,
            AuditService auditService
    ) {
        this.sessionService = sessionService;
        this.streamIngestService = streamIngestService;
        this.inferenceService = inferenceService;
        this.auditService = auditService;
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('researcher_analyst','clinician_reviewer','system_admin')")
    public List<ApiDtos.SessionResponse> listSessions(Authentication authentication) {
        return sessionService.listVisibleSessions(authentication);
    }

    @PostMapping
    @PreAuthorize("hasRole('researcher_analyst')")
    public ResponseEntity<ApiDtos.SessionResponse> createSession(
            @Valid @RequestBody ApiDtos.CreateSessionRequest request,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-Tenant-ID", required = false) UUID tenantId,
            Authentication authentication
    ) {
        ApiDtos.SessionResponse created = sessionService.createSession(request, authentication, tenantId);
        return ResponseEntity
                .created(URI.create("/api/v1/sessions/" + created.sessionId()))
                .body(created);
    }

    @GetMapping("/{sessionId}")
    @PreAuthorize("@sessionAccessGuard.canReadSession(#sessionId, authentication)")
    public ApiDtos.SessionResponse getSession(@PathVariable UUID sessionId, Authentication authentication) {
        return sessionService.getSessionDetail(sessionId, authentication);
    }

    @PutMapping(value = "/{sessionId}/streams/{streamKind}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("@sessionAccessGuard.canModifySession(#sessionId, authentication)")
    public ResponseEntity<ApiDtos.StreamAssetResponse> uploadStreamMultipart(
            @PathVariable UUID sessionId,
            @PathVariable DomainEnums.StreamKind streamKind,
            @RequestPart("file") MultipartFile file,
            Authentication authentication
    ) throws IOException {
        try (InputStream in = file.getInputStream()) {
            ApiDtos.StreamAssetResponse resp = streamIngestService.ingestStream(sessionId, streamKind, in, authentication);
            return resp.idempotentReplay()
                    ? ResponseEntity.ok(resp)
                    : ResponseEntity.created(URI.create("/api/v1/sessions/" + sessionId + "/streams/" + streamKind)).body(resp);
        }
    }

    @PutMapping(value = "/{sessionId}/streams/{streamKind}", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    @PreAuthorize("@sessionAccessGuard.canModifySession(#sessionId, authentication)")
    public ResponseEntity<ApiDtos.StreamAssetResponse> uploadStreamOctet(
            @PathVariable UUID sessionId,
            @PathVariable DomainEnums.StreamKind streamKind,
            HttpServletRequest request,
            Authentication authentication
    ) throws IOException {
        try (InputStream in = request.getInputStream()) {
            ApiDtos.StreamAssetResponse resp = streamIngestService.ingestStream(sessionId, streamKind, in, authentication);
            return resp.idempotentReplay()
                    ? ResponseEntity.ok(resp)
                    : ResponseEntity.created(URI.create("/api/v1/sessions/" + sessionId + "/streams/" + streamKind)).body(resp);
        }
    }

    @GetMapping("/{sessionId}/streams")
    @PreAuthorize("@sessionAccessGuard.canReadSession(#sessionId, authentication)")
    public List<ApiDtos.StreamAssetResponse> listStreams(@PathVariable UUID sessionId, Authentication authentication) {
        return streamIngestService.listStreams(sessionId, authentication);
    }

    @GetMapping("/{sessionId}/streams/{streamKind}")
    @PreAuthorize("@sessionAccessGuard.canReadSession(#sessionId, authentication)")
    public ApiDtos.StreamAssetResponse getStream(
            @PathVariable UUID sessionId,
            @PathVariable DomainEnums.StreamKind streamKind,
            Authentication authentication
    ) {
        return streamIngestService.getStreamVerified(sessionId, streamKind, authentication);
    }

    @PutMapping("/{sessionId}/assignments")
    @PreAuthorize("@sessionAccessGuard.canManageAssignments(#sessionId, authentication)")
    public ApiDtos.ReviewerAssignmentResponse assignReviewer(
            @PathVariable UUID sessionId,
            @Valid @RequestBody ApiDtos.AssignReviewerRequest request,
            Authentication authentication
    ) {
        return sessionService.assignReviewer(sessionId, request.reviewerSubject(), authentication);
    }

    @DeleteMapping("/{sessionId}/assignments/{reviewerSubject}")
    @PreAuthorize("@sessionAccessGuard.canManageAssignments(#sessionId, authentication)")
    public ResponseEntity<Void> revokeReviewer(
            @PathVariable UUID sessionId,
            @PathVariable String reviewerSubject,
            Authentication authentication
    ) {
        sessionService.revokeReviewer(sessionId, reviewerSubject, authentication);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{sessionId}/quality-check")
    @PreAuthorize("@sessionAccessGuard.canModifySession(#sessionId, authentication)")
    public ResponseEntity<ApiDtos.QualityAssessmentResponse> runQualityCheck(
            @PathVariable UUID sessionId,
            @Valid @RequestBody(required = false) ApiDtos.QualityCheckRequest request,
            Authentication authentication
    ) {
        ApiDtos.QualityAssessmentResponse resp = inferenceService.triggerQualityCheck(sessionId, request, authentication);
        return ResponseEntity
                .created(URI.create("/api/v1/sessions/" + sessionId + "/quality"))
                .body(resp);
    }

    @GetMapping("/{sessionId}/quality")
    @PreAuthorize("@sessionAccessGuard.canReadSession(#sessionId, authentication)")
    public List<ApiDtos.QualityAssessmentResponse> listQuality(
            @PathVariable UUID sessionId,
            Authentication authentication
    ) {
        return inferenceService.listQualityAssessments(sessionId, authentication);
    }

    @PostMapping("/{sessionId}/runs")
    @PreAuthorize("@sessionAccessGuard.canModifySession(#sessionId, authentication)")
    public ResponseEntity<ApiDtos.PredictionRunResponse> enqueueRun(
            @PathVariable UUID sessionId,
            @Valid @RequestBody(required = false) ApiDtos.CreateRunRequest request,
            Authentication authentication
    ) {
        ApiDtos.PredictionRunResponse run = inferenceService.enqueueRun(sessionId, request, authentication);
        return ResponseEntity
                .accepted()
                .location(URI.create("/api/v1/sessions/" + sessionId + "/runs/" + run.runId()))
                .body(run);
    }

    @GetMapping("/{sessionId}/runs")
    @PreAuthorize("@sessionAccessGuard.canReadSession(#sessionId, authentication)")
    public List<ApiDtos.PredictionRunResponse> listRuns(
            @PathVariable UUID sessionId,
            Authentication authentication
    ) {
        return inferenceService.listRuns(sessionId, authentication);
    }

    @GetMapping("/{sessionId}/runs/{runId}")
    @PreAuthorize("@sessionAccessGuard.canReadSession(#sessionId, authentication)")
    public ApiDtos.PredictionRunResponse getRun(
            @PathVariable UUID sessionId,
            @PathVariable UUID runId,
            Authentication authentication
    ) {
        return inferenceService.getRun(sessionId, runId, authentication);
    }

    @GetMapping("/{sessionId}/runs/{runId}/events")
    @PreAuthorize("@sessionAccessGuard.canReadSession(#sessionId, authentication)")
    public List<ApiDtos.PredictedEventResponse> getRunEvents(
            @PathVariable UUID sessionId,
            @PathVariable UUID runId,
            Authentication authentication
    ) {
        return inferenceService.getRunEvents(sessionId, runId, authentication);
    }

    @GetMapping("/{sessionId}/runs/{runId}/timeline")
    @PreAuthorize("@sessionAccessGuard.canReadSession(#sessionId, authentication)")
    public ApiDtos.TimelineSliceApiResponse getRunTimeline(
            @PathVariable UUID sessionId,
            @PathVariable UUID runId,
            @RequestParam(defaultValue = "0.0") double startS,
            @RequestParam(required = false) Double endS,
            @RequestParam(defaultValue = "1") int downsampleFactor,
            Authentication authentication
    ) {
        return inferenceService.getRunTimeline(sessionId, runId, startS, endS, downsampleFactor, authentication);
    }
}
