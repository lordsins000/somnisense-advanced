package com.somnisense.advanced.service;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.RecordingSessionEntity;
import com.somnisense.advanced.domain.StreamAssetEntity;
import com.somnisense.advanced.repository.RecordingSessionRepository;
import com.somnisense.advanced.repository.StreamAssetRepository;
import com.somnisense.advanced.storage.BlobStoragePort;
import com.somnisense.advanced.web.ApiDtos;
import com.somnisense.advanced.web.ApiExceptions;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class SimulatorOrchestrationService {

    private final RecordingSessionRepository sessionRepository;
    private final StreamAssetRepository streamAssetRepository;
    private final BlobStoragePort blobStorage;
    private final FastApiSimulatorClient simulatorClient;
    private final AuditService auditService;
    private final TransactionTemplate readTx;

    public SimulatorOrchestrationService(
            RecordingSessionRepository sessionRepository,
            StreamAssetRepository streamAssetRepository,
            BlobStoragePort blobStorage,
            FastApiSimulatorClient simulatorClient,
            AuditService auditService,
            PlatformTransactionManager txManager
    ) {
        this.sessionRepository = sessionRepository;
        this.streamAssetRepository = streamAssetRepository;
        this.blobStorage = blobStorage;
        this.simulatorClient = simulatorClient;
        this.auditService = auditService;
        this.readTx = new TransactionTemplate(txManager);
        this.readTx.setReadOnly(true);
    }

    public ApiDtos.PlaybackStateResponse initPlayback(
            UUID sessionId,
            ApiDtos.InitPlaybackRequest request,
            Authentication auth
    ) {
        record SessionBundle(
                RecordingSessionEntity session,
                DomainEnums.CohortOrigin cohort,
                StreamAssetEntity audio,
                StreamAssetEntity spo2
        ) {}

        SessionBundle bundle = readTx.execute(status -> {
            RecordingSessionEntity s = sessionRepository.findWithPatientBySessionId(sessionId)
                    .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("SESSION_NOT_FOUND", "Recording session not found."));
            if (s.getPurgedAt() != null
                    || s.getLifecycleStatus() == DomainEnums.SessionLifecycleStatus.FAILED
                    || s.getLifecycleStatus() == DomainEnums.SessionLifecycleStatus.ARCHIVED) {
                throw new ApiExceptions.ConflictException("SESSION_NOT_PLAYABLE", "Session is purged, failed, or archived.");
            }
            if (s.getFinalizedAt() == null) {
                throw new ApiExceptions.ConflictException("SESSION_NOT_FINALIZED", "Recording session must be finalized before simulator playback.");
            }
            if (s.getSyncContract() != DomainEnums.SyncContract.CONTRACT_A_RETROSPECTIVE) {
                throw new ApiExceptions.InvalidRequestException("UNAPPROVED_SYNC_CONTRACT", "Only CONTRACT_A_RETROSPECTIVE sessions are permitted.");
            }
            Map<DomainEnums.StreamKind, StreamAssetEntity> byKind = streamAssetRepository
                    .findAllBySession_SessionIdOrderByCreatedAtAsc(sessionId)
                    .stream()
                    .collect(Collectors.toMap(StreamAssetEntity::getStreamKind, Function.identity(), (a, b) -> b));
            return new SessionBundle(
                    s,
                    s.getPatient().getCohortOrigin(),
                    byKind.get(DomainEnums.StreamKind.RAW_AUDIO_WAV),
                    byKind.get(DomainEnums.StreamKind.SPO2_1HZ_CSV)
            );
        });

        if (bundle.audio() == null && bundle.spo2() == null) {
            throw new ApiExceptions.InvalidRequestException("NO_SENSOR_ASSETS", "Session has neither audio WAV nor SpO2 CSV.");
        }
        if (bundle.audio() != null && !blobStorage.verifySha256(bundle.audio().getStorageKey(), bundle.audio().getSha256Hex())) {
            auditService.recordIndependent(auth, "SIMULATOR_INIT_CHECKSUM_FAIL", "session:" + sessionId, DomainEnums.AuditOutcome.ERROR);
            throw new ApiExceptions.ChecksumMismatchException("Audio WAV failed SHA-256 verification before simulator playback.");
        }
        if (bundle.spo2() != null && !blobStorage.verifySha256(bundle.spo2().getStorageKey(), bundle.spo2().getSha256Hex())) {
            auditService.recordIndependent(auth, "SIMULATOR_INIT_CHECKSUM_FAIL", "session:" + sessionId, DomainEnums.AuditOutcome.ERROR);
            throw new ApiExceptions.ChecksumMismatchException("SpO2 CSV failed SHA-256 verification before simulator playback.");
        }

        double speed = (request != null && request.speed() != null) ? request.speed() : 1.0;
        String provenance = bundle.cohort() == DomainEnums.CohortOrigin.SYNTHETIC_SIM
                ? "SYNTHETIC_FIXTURE"
                : "REAL_RECORDING";
        RecordingSessionEntity s = bundle.session();
        FastApiSimulatorClient.InternalInitPlaybackRequest upstreamReq = new FastApiSimulatorClient.InternalInitPlaybackRequest(
                sessionId,
                true,
                s.getFinalizedAt(),
                provenance,
                s.getSyncContract().name(),
                s.getSyncSlope(),
                s.getSyncInterceptS(),
                s.getDurationSeconds(),
                speed,
                auth.getName(),
                bundle.audio() != null
                        ? new FastApiSimulatorClient.InternalAssetSpec(bundle.audio().getStorageKey(), bundle.audio().getSha256Hex())
                        : null,
                bundle.spo2() != null
                        ? new FastApiSimulatorClient.InternalAssetSpec(bundle.spo2().getStorageKey(), bundle.spo2().getSha256Hex())
                        : null
        );
        try {
            FastApiSimulatorClient.InternalPlaybackStateResponse res = simulatorClient.initPlayback(upstreamReq);
            auditService.recordIndependent(auth, "SIMULATOR_PLAYBACK_INIT", "session:" + sessionId + ":playback:" + res.playback_id(), DomainEnums.AuditOutcome.ALLOW);
            return toPublicState(res);
        } catch (RuntimeException ex) {
            auditService.recordIndependent(auth, "SIMULATOR_PLAYBACK_INIT", "session:" + sessionId, DomainEnums.AuditOutcome.ERROR);
            throw ex;
        }
    }

    public ApiDtos.PlaybackStateResponse getPlaybackState(UUID sessionId, UUID playbackId, Authentication auth) {
        requireFinalizedPlayableSession(sessionId);
        try {
            FastApiSimulatorClient.InternalPlaybackStateResponse res =
                    simulatorClient.getPlaybackState(playbackId, sessionId, auth.getName());
            auditService.recordIndependent(auth, "SIMULATOR_PLAYBACK_READ", "session:" + sessionId + ":playback:" + playbackId, DomainEnums.AuditOutcome.ALLOW);
            return toPublicState(res);
        } catch (RuntimeException ex) {
            auditService.recordIndependent(auth, "SIMULATOR_PLAYBACK_READ", "session:" + sessionId + ":playback:" + playbackId, DomainEnums.AuditOutcome.ERROR);
            throw ex;
        }
    }

    public ApiDtos.PlaybackStateResponse controlPlayback(
            UUID sessionId,
            UUID playbackId,
            ApiDtos.ControlPlaybackRequest request,
            Authentication auth
    ) {
        requireFinalizedPlayableSession(sessionId);
        FastApiSimulatorClient.InternalControlPlaybackRequest upstreamReq =
                new FastApiSimulatorClient.InternalControlPlaybackRequest(
                        sessionId,
                        auth.getName(),
                        request.action(),
                        request.targetS(),
                        request.speed()
                );
        try {
            FastApiSimulatorClient.InternalPlaybackStateResponse res =
                    simulatorClient.controlPlayback(playbackId, upstreamReq);
            auditService.recordIndependent(auth, "SIMULATOR_PLAYBACK_CONTROL", "session:" + sessionId + ":playback:" + playbackId + ":" + request.action(), DomainEnums.AuditOutcome.ALLOW);
            return toPublicState(res);
        } catch (RuntimeException ex) {
            auditService.recordIndependent(auth, "SIMULATOR_PLAYBACK_CONTROL", "session:" + sessionId + ":playback:" + playbackId + ":" + request.action(), DomainEnums.AuditOutcome.ERROR);
            throw ex;
        }
    }

    public ApiDtos.PlaybackWindowResponse readWindow(
            UUID sessionId,
            UUID playbackId,
            ApiDtos.WindowReadRequest request,
            Authentication auth
    ) {
        requireFinalizedPlayableSession(sessionId);
        boolean incAudio = request.includeAudio() == null || request.includeAudio();
        boolean incSpo2 = request.includeSpo2() == null || request.includeSpo2();
        FastApiSimulatorClient.InternalWindowReadRequest upstreamReq =
                new FastApiSimulatorClient.InternalWindowReadRequest(
                        sessionId,
                        auth.getName(),
                        request.windowS(),
                        request.startS(),
                        incAudio,
                        incSpo2,
                        request.maxFrames(),
                        request.maxRows()
                );
        try {
            FastApiSimulatorClient.InternalWindowReadResponse res =
                    simulatorClient.readWindow(playbackId, upstreamReq);
            auditService.recordIndependent(auth, "SIMULATOR_PLAYBACK_WINDOW", "session:" + sessionId + ":playback:" + playbackId, DomainEnums.AuditOutcome.ALLOW);
            return toPublicWindow(res);
        } catch (RuntimeException ex) {
            auditService.recordIndependent(auth, "SIMULATOR_PLAYBACK_WINDOW", "session:" + sessionId + ":playback:" + playbackId, DomainEnums.AuditOutcome.ERROR);
            throw ex;
        }
    }

    public void deletePlayback(UUID sessionId, UUID playbackId, Authentication auth) {
        requireFinalizedPlayableSession(sessionId);
        try {
            simulatorClient.deletePlayback(playbackId, sessionId, auth.getName());
            auditService.recordIndependent(auth, "SIMULATOR_PLAYBACK_DELETE", "session:" + sessionId + ":playback:" + playbackId, DomainEnums.AuditOutcome.ALLOW);
        } catch (RuntimeException ex) {
            auditService.recordIndependent(auth, "SIMULATOR_PLAYBACK_DELETE", "session:" + sessionId + ":playback:" + playbackId, DomainEnums.AuditOutcome.ERROR);
            throw ex;
        }
    }

    private void requireFinalizedPlayableSession(UUID sessionId) {
        readTx.executeWithoutResult(status -> {
            RecordingSessionEntity s = sessionRepository.findById(sessionId)
                    .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("SESSION_NOT_FOUND", "Recording session not found."));
            if (s.getPurgedAt() != null
                    || s.getLifecycleStatus() == DomainEnums.SessionLifecycleStatus.FAILED
                    || s.getLifecycleStatus() == DomainEnums.SessionLifecycleStatus.ARCHIVED) {
                throw new ApiExceptions.ConflictException("SESSION_NOT_PLAYABLE", "Session is purged, failed, or archived.");
            }
            if (s.getFinalizedAt() == null) {
                throw new ApiExceptions.ConflictException("SESSION_NOT_FINALIZED", "Recording session must be finalized before simulator playback.");
            }
            if (s.getSyncContract() != DomainEnums.SyncContract.CONTRACT_A_RETROSPECTIVE) {
                throw new ApiExceptions.InvalidRequestException("UNAPPROVED_SYNC_CONTRACT", "Only CONTRACT_A_RETROSPECTIVE sessions are permitted.");
            }
        });
    }

    private static ApiDtos.PlaybackStateResponse toPublicState(FastApiSimulatorClient.InternalPlaybackStateResponse res) {
        ApiDtos.WavMetaPublicDto wavDto = res.wav() != null
                ? new ApiDtos.WavMetaPublicDto(
                        res.wav().sample_rate_hz(),
                        res.wav().channels(),
                        res.wav().bits_per_sample(),
                        res.wav().frame_count(),
                        res.wav().duration_s(),
                        res.wav().sha256_hex()
                )
                : null;
        ApiDtos.CsvMetaPublicDto csvDto = res.csv() != null
                ? new ApiDtos.CsvMetaPublicDto(
                        res.csv().column_names() != null ? res.csv().column_names() : List.of(),
                        res.csv().column_count(),
                        res.csv().row_count(),
                        res.csv().valid_spo2_count(),
                        res.csv().missing_spo2_count(),
                        res.csv().first_timestamp_s(),
                        res.csv().last_timestamp_s(),
                        res.csv().sha256_hex()
                )
                : null;
        return new ApiDtos.PlaybackStateResponse(
                res.playback_id(),
                res.session_id(),
                res.provenance(),
                res.provenance_label(),
                DomainEnums.SyncContract.valueOf(res.sync_contract()),
                res.state(),
                res.position_s(),
                res.duration_s(),
                res.speed(),
                res.has_audio(),
                res.has_spo2(),
                wavDto,
                csvDto,
                res.volatile_instance_notice(),
                res.research_disclaimer()
        );
    }

    private static ApiDtos.PlaybackWindowResponse toPublicWindow(FastApiSimulatorClient.InternalWindowReadResponse res) {
        ApiDtos.AudioWindowPublicDto audioDto = res.audio() != null
                ? new ApiDtos.AudioWindowPublicDto(
                        res.audio().start_s(),
                        res.audio().end_s(),
                        res.audio().start_frame(),
                        res.audio().frame_count(),
                        res.audio().sample_rate_hz(),
                        res.audio().channels(),
                        res.audio().source_sha256(),
                        res.audio().pcm16_base64()
                )
                : null;
        ApiDtos.Spo2WindowPublicDto spo2Dto = null;
        if (res.spo2() != null) {
            List<ApiDtos.Spo2RowPublicDto> rows = res.spo2().rows() != null
                    ? res.spo2().rows().stream()
                            .map(r -> new ApiDtos.Spo2RowPublicDto(
                                    r.timestamp_s(),
                                    r.spo2(),
                                    r.extra_values() != null ? r.extra_values() : List.of()
                            ))
                            .toList()
                    : List.of();
            spo2Dto = new ApiDtos.Spo2WindowPublicDto(
                    res.spo2().start_s(),
                    res.spo2().end_s(),
                    rows,
                    res.spo2().source_sha256()
            );
        }
        return new ApiDtos.PlaybackWindowResponse(
                res.playback_id(),
                res.session_id(),
                res.provenance_label(),
                res.position_s(),
                res.state(),
                audioDto,
                spo2Dto,
                res.research_disclaimer()
        );
    }
}
