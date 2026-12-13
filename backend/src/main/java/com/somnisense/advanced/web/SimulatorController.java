package com.somnisense.advanced.web;

import com.somnisense.advanced.service.RecordingFinalizationService;
import com.somnisense.advanced.service.SimulatorOrchestrationService;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/sessions/{sessionId}")
public class SimulatorController {

    private final RecordingFinalizationService finalizationService;
    private final SimulatorOrchestrationService simulatorService;

    public SimulatorController(
            RecordingFinalizationService finalizationService,
            SimulatorOrchestrationService simulatorService
    ) {
        this.finalizationService = finalizationService;
        this.simulatorService = simulatorService;
    }

    @PostMapping("/finalize")
    @PreAuthorize("@sessionAccessGuard.canModifySession(#sessionId, authentication)")
    public ResponseEntity<ApiDtos.SessionFinalizeResponse> finalizeSession(
            @PathVariable UUID sessionId,
            Authentication authentication
    ) {
        return ResponseEntity.ok(finalizationService.finalizeSession(sessionId, authentication));
    }

    @PostMapping("/simulator/playbacks")
    @PreAuthorize("@sessionAccessGuard.canModifySession(#sessionId, authentication)")
    public ResponseEntity<ApiDtos.PlaybackStateResponse> initPlayback(
            @PathVariable UUID sessionId,
            @Valid @RequestBody(required = false) ApiDtos.InitPlaybackRequest request,
            Authentication authentication
    ) {
        ApiDtos.PlaybackStateResponse created = simulatorService.initPlayback(sessionId, request, authentication);
        return ResponseEntity
                .created(URI.create("/api/v1/sessions/" + sessionId + "/simulator/playbacks/" + created.playbackId()))
                .body(created);
    }

    @GetMapping("/simulator/playbacks/{playbackId}")
    @PreAuthorize("@sessionAccessGuard.canModifySession(#sessionId, authentication)")
    public ApiDtos.PlaybackStateResponse getPlaybackState(
            @PathVariable UUID sessionId,
            @PathVariable UUID playbackId,
            Authentication authentication
    ) {
        return simulatorService.getPlaybackState(sessionId, playbackId, authentication);
    }

    @PostMapping("/simulator/playbacks/{playbackId}/control")
    @PreAuthorize("@sessionAccessGuard.canModifySession(#sessionId, authentication)")
    public ApiDtos.PlaybackStateResponse controlPlayback(
            @PathVariable UUID sessionId,
            @PathVariable UUID playbackId,
            @Valid @RequestBody ApiDtos.ControlPlaybackRequest request,
            Authentication authentication
    ) {
        return simulatorService.controlPlayback(sessionId, playbackId, request, authentication);
    }

    @PostMapping("/simulator/playbacks/{playbackId}/window")
    @PreAuthorize("@sessionAccessGuard.canModifySession(#sessionId, authentication)")
    public ApiDtos.PlaybackWindowResponse readPlaybackWindow(
            @PathVariable UUID sessionId,
            @PathVariable UUID playbackId,
            @Valid @RequestBody ApiDtos.WindowReadRequest request,
            Authentication authentication
    ) {
        return simulatorService.readWindow(sessionId, playbackId, request, authentication);
    }

    @DeleteMapping("/simulator/playbacks/{playbackId}")
    @PreAuthorize("@sessionAccessGuard.canModifySession(#sessionId, authentication)")
    public ResponseEntity<Void> deletePlayback(
            @PathVariable UUID sessionId,
            @PathVariable UUID playbackId,
            Authentication authentication
    ) {
        simulatorService.deletePlayback(sessionId, playbackId, authentication);
        return ResponseEntity.noContent().build();
    }
}
