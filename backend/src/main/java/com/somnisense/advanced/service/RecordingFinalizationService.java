package com.somnisense.advanced.service;

import com.somnisense.advanced.config.SimulatorProperties;
import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.RecordingSessionEntity;
import com.somnisense.advanced.domain.StreamAssetEntity;
import com.somnisense.advanced.repository.RecordingSessionRepository;
import com.somnisense.advanced.repository.StreamAssetRepository;
import com.somnisense.advanced.storage.BlobStoragePort;
import com.somnisense.advanced.web.ApiDtos;
import com.somnisense.advanced.web.ApiExceptions;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
public class RecordingFinalizationService {

    private static final double MAX_DURATION_SECONDS = 172_800.0;
    private static final double MAX_SPO2_TIMESTAMP_SECONDS = 172_799.0;

    private final RecordingSessionRepository sessionRepository;
    private final StreamAssetRepository streamAssetRepository;
    private final BlobStoragePort blobStorage;
    private final StreamValidator streamValidator;
    private final FastApiSimulatorClient simulatorClient;
    private final SimulatorProperties simulatorProperties;
    private final AuditService auditService;
    private final TransactionTemplate readTx;
    private final TransactionTemplate writeTx;

    public RecordingFinalizationService(
            RecordingSessionRepository sessionRepository,
            StreamAssetRepository streamAssetRepository,
            BlobStoragePort blobStorage,
            StreamValidator streamValidator,
            FastApiSimulatorClient simulatorClient,
            SimulatorProperties simulatorProperties,
            AuditService auditService,
            PlatformTransactionManager txManager
    ) {
        this.sessionRepository = sessionRepository;
        this.streamAssetRepository = streamAssetRepository;
        this.blobStorage = blobStorage;
        this.streamValidator = streamValidator;
        this.simulatorClient = simulatorClient;
        this.simulatorProperties = simulatorProperties;
        this.auditService = auditService;
        this.readTx = new TransactionTemplate(txManager);
        this.readTx.setReadOnly(true);
        this.writeTx = new TransactionTemplate(txManager);
    }

    public ApiDtos.SessionFinalizeResponse finalizeSession(UUID sessionId, Authentication auth) {
        record SnapshotData(
                RecordingSessionEntity session,
                DomainEnums.CohortOrigin cohortOrigin,
                List<StreamAssetEntity> assets,
                Map<DomainEnums.StreamKind, StreamAssetEntity> byKind
        ) {}

        SnapshotData initial = readTx.execute(status -> {
            RecordingSessionEntity session = sessionRepository.findWithPatientBySessionId(sessionId)
                    .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("SESSION_NOT_FOUND", "Recording session not found."));
            List<StreamAssetEntity> assets = streamAssetRepository.findAllBySession_SessionIdOrderByCreatedAtAsc(sessionId);
            Map<DomainEnums.StreamKind, StreamAssetEntity> byKind = assets.stream()
                    .collect(Collectors.toMap(StreamAssetEntity::getStreamKind, Function.identity(), (a, b) -> b));
            return new SnapshotData(session, session.getPatient().getCohortOrigin(), assets, byKind);
        });

        RecordingSessionEntity s0 = initial.session();
        if (s0.getPurgedAt() != null
                || s0.getLifecycleStatus() == DomainEnums.SessionLifecycleStatus.FAILED
                || s0.getLifecycleStatus() == DomainEnums.SessionLifecycleStatus.ARCHIVED) {
            auditService.recordIndependent(auth, "SESSION_FINALIZE_REJECT", "session:" + sessionId, DomainEnums.AuditOutcome.DENY);
            throw new ApiExceptions.ConflictException(
                    "SESSION_NOT_FINALIZABLE",
                    "Cannot finalize a purged, failed, or archived recording session."
            );
        }

        if (s0.getFinalizedAt() != null) {
            List<ApiDtos.StreamAssetResponse> replayStreams = verifyAllAssetsAndToDtos(sessionId, initial.assets(), auth);
            auditService.recordIndependent(auth, "SESSION_FINALIZE_REPLAY", "session:" + sessionId, DomainEnums.AuditOutcome.ALLOW);
            return buildResponse(s0, initial.cohortOrigin(), replayStreams, true);
        }

        // Verify synchronization contract, finite duration, and affine parameters before heavy file checks
        validateSessionContractAndTimingParams(s0, sessionId, auth);

        StreamAssetEntity audioAsset = initial.byKind().get(DomainEnums.StreamKind.RAW_AUDIO_WAV);
        StreamAssetEntity spo2Asset = initial.byKind().get(DomainEnums.StreamKind.SPO2_1HZ_CSV);
        if (audioAsset == null && spo2Asset == null) {
            auditService.recordIndependent(auth, "SESSION_FINALIZE_NO_ASSETS", "session:" + sessionId, DomainEnums.AuditOutcome.ERROR);
            throw new ApiExceptions.InvalidRequestException(
                    "NO_SENSOR_ASSETS",
                    "At least one playable sensor stream (RAW_AUDIO_WAV or SPO2_1HZ_CSV) is required before finalization."
            );
        }

        // Verify SHA-256 and extract exact measured stream metadata outside DB transaction (single pass per asset)
        StreamValidator.FinalizationStreamMetrics audioMeta = audioAsset != null
                ? verifyAndInspectForFinalization(sessionId, audioAsset, auth)
                : null;
        StreamValidator.FinalizationStreamMetrics spo2Meta = spo2Asset != null
                ? verifyAndInspectForFinalization(sessionId, spo2Asset, auth)
                : null;
        verifyRemainingChecksumsOrThrow(sessionId, initial.assets(), auth);

        double slope = s0.getSyncSlope() != null ? s0.getSyncSlope() : 1.0;
        double intercept = s0.getSyncInterceptS() != null ? s0.getSyncInterceptS() : 0.0;
        verifyExactDurationAndOverlap(s0.getDurationSeconds(), slope, intercept, audioMeta, spo2Meta, sessionId, auth);

        // If internal simulator service is enabled, enforce strict M1-C2 Python inspection parity as well
        if (simulatorProperties.enabled()) {
            String provenance = initial.cohortOrigin() == DomainEnums.CohortOrigin.SYNTHETIC_SIM
                    ? "SYNTHETIC_FIXTURE"
                    : "REAL_RECORDING";
            FastApiSimulatorClient.InternalInspectRequest inspectReq = new FastApiSimulatorClient.InternalInspectRequest(
                    sessionId,
                    provenance,
                    s0.getSyncContract().name(),
                    slope,
                    intercept,
                    s0.getDurationSeconds(),
                    audioAsset != null ? new FastApiSimulatorClient.InternalAssetSpec(audioAsset.getStorageKey(), audioAsset.getSha256Hex()) : null,
                    spo2Asset != null ? new FastApiSimulatorClient.InternalAssetSpec(spo2Asset.getStorageKey(), spo2Asset.getSha256Hex()) : null
            );
            simulatorClient.inspect(inspectReq);
        }

        Map<UUID, String> expectedAssetSnapshot = initial.assets().stream()
                .collect(Collectors.toMap(StreamAssetEntity::getAssetId, StreamAssetEntity::getSha256Hex));

        record CommitResult(
                RecordingSessionEntity session,
                DomainEnums.CohortOrigin cohortOrigin,
                List<StreamAssetEntity> assets,
                boolean replay
        ) {}

        CommitResult committed = writeTx.execute(status -> {
            RecordingSessionEntity locked = sessionRepository.findLockedBySessionId(sessionId)
                    .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("SESSION_NOT_FOUND", "Recording session not found."));
            DomainEnums.CohortOrigin cohortOrigin = locked.getPatient().getCohortOrigin();
            List<StreamAssetEntity> currentAssets = streamAssetRepository.findAllBySession_SessionIdOrderByCreatedAtAsc(sessionId);

            if (locked.getPurgedAt() != null
                    || locked.getLifecycleStatus() == DomainEnums.SessionLifecycleStatus.FAILED
                    || locked.getLifecycleStatus() == DomainEnums.SessionLifecycleStatus.ARCHIVED) {
                throw new ApiExceptions.ConflictException(
                        "SESSION_NOT_FINALIZABLE",
                        "Cannot finalize a purged, failed, or archived recording session."
                );
            }
            if (locked.getFinalizedAt() != null) {
                auditService.record(auth, "SESSION_FINALIZE_REPLAY", "session:" + sessionId, DomainEnums.AuditOutcome.ALLOW);
                return new CommitResult(locked, cohortOrigin, currentAssets, true);
            }

            Map<UUID, String> currentSnapshot = currentAssets.stream()
                    .collect(Collectors.toMap(StreamAssetEntity::getAssetId, StreamAssetEntity::getSha256Hex));
            if (!currentSnapshot.equals(expectedAssetSnapshot)) {
                throw new ApiExceptions.ConflictException(
                        "CONCURRENT_ASSET_MODIFICATION",
                        "Session stream assets changed concurrently during finalization; retry finalization."
                );
            }

            Instant candidateFinalized = Instant.now().truncatedTo(ChronoUnit.MICROS);
            Instant ingestedMicros = locked.getIngestedAt().truncatedTo(ChronoUnit.MICROS);
            locked.setFinalizedAt(candidateFinalized.isBefore(ingestedMicros) ? ingestedMicros : candidateFinalized);
            RecordingSessionEntity saved = sessionRepository.saveAndFlush(locked);
            auditService.record(auth, "SESSION_FINALIZE", "session:" + sessionId, DomainEnums.AuditOutcome.ALLOW);
            return new CommitResult(saved, cohortOrigin, currentAssets, false);
        });

        List<ApiDtos.StreamAssetResponse> streamDtos = committed.assets().stream()
                .map(a -> SessionService.toStreamResponse(a, sessionId, false, true))
                .toList();
        return buildResponse(committed.session(), committed.cohortOrigin(), streamDtos, committed.replay());
    }

    private void validateSessionContractAndTimingParams(RecordingSessionEntity s, UUID sessionId, Authentication auth) {
        if (s.getSyncContract() != DomainEnums.SyncContract.CONTRACT_A_RETROSPECTIVE) {
            auditService.recordIndependent(auth, "SESSION_FINALIZE_BAD_CONTRACT", "session:" + sessionId, DomainEnums.AuditOutcome.DENY);
            throw new ApiExceptions.InvalidRequestException(
                    "UNAPPROVED_SYNC_CONTRACT",
                    "Only CONTRACT_A_RETROSPECTIVE sessions may be finalized."
            );
        }
        Double dur = s.getDurationSeconds();
        if (dur == null || !Double.isFinite(dur) || dur <= 0.0 || dur > MAX_DURATION_SECONDS) {
            auditService.recordIndependent(auth, "SESSION_FINALIZE_INVALID_DURATION", "session:" + sessionId, DomainEnums.AuditOutcome.DENY);
            throw new ApiExceptions.InvalidRequestException(
                    "INVALID_DURATION",
                    "Session durationSeconds must be finite and within (0, 172800] before finalization."
            );
        }
        if (s.getSyncSlope() != null
                && (!Double.isFinite(s.getSyncSlope()) || s.getSyncSlope() < 0.1 || s.getSyncSlope() > 10.0)) {
            auditService.recordIndependent(auth, "SESSION_FINALIZE_INVALID_SYNC", "session:" + sessionId, DomainEnums.AuditOutcome.DENY);
            throw new ApiExceptions.InvalidRequestException("INVALID_SYNC_PARAMS", "syncSlope must be finite and within [0.1, 10.0].");
        }
        if (s.getSyncInterceptS() != null
                && (!Double.isFinite(s.getSyncInterceptS()) || Math.abs(s.getSyncInterceptS()) > MAX_DURATION_SECONDS)) {
            auditService.recordIndependent(auth, "SESSION_FINALIZE_INVALID_SYNC", "session:" + sessionId, DomainEnums.AuditOutcome.DENY);
            throw new ApiExceptions.InvalidRequestException("INVALID_SYNC_PARAMS", "syncInterceptS must be finite and within [-172800, 172800].");
        }
    }

    private void verifyExactDurationAndOverlap(
            double sessionDurationS,
            double slope,
            double intercept,
            StreamValidator.FinalizationStreamMetrics audioMeta,
            StreamValidator.FinalizationStreamMetrics spo2Meta,
            UUID sessionId,
            Authentication auth
    ) {
        if (spo2Meta != null) {
            double firstT = spo2Meta.csvFirstTimestampS();
            double lastT = spo2Meta.csvLastTimestampS();
            if (firstT < 0.0 || lastT > sessionDurationS || lastT > MAX_SPO2_TIMESTAMP_SECONDS) {
                auditService.recordIndependent(auth, "SESSION_FINALIZE_ALIGNMENT_FAIL", "session:" + sessionId, DomainEnums.AuditOutcome.ERROR);
                throw new ApiExceptions.InvalidRequestException(
                        "STREAM_ALIGNMENT_INVALID",
                        "SpO2 CSV timestamps fall outside valid 1 Hz timeline [0, min(D, 172799)]."
                );
            }
        }
        if (audioMeta != null) {
            double a0 = intercept;
            double a1 = intercept + slope * audioMeta.wavDurationSeconds();
            if (!Double.isFinite(a0) || !Double.isFinite(a1) || Math.min(sessionDurationS, a1) <= Math.max(0.0, a0)) {
                auditService.recordIndependent(auth, "SESSION_FINALIZE_ALIGNMENT_FAIL", "session:" + sessionId, DomainEnums.AuditOutcome.ERROR);
                throw new ApiExceptions.InvalidRequestException(
                        "STREAM_ALIGNMENT_INVALID",
                        "Mapped WAV audio timeline has zero positive overlap with session timeline [0, D]."
                );
            }
            if (spo2Meta != null) {
                double firstT = spo2Meta.csvFirstTimestampS();
                double lastT = spo2Meta.csvLastTimestampS();
                boolean overlaps = (lastT > firstT)
                        ? (Math.min(lastT, a1) > Math.max(firstT, a0))
                        : (a0 <= firstT && firstT <= a1);
                if (!overlaps) {
                    auditService.recordIndependent(auth, "SESSION_FINALIZE_ALIGNMENT_FAIL", "session:" + sessionId, DomainEnums.AuditOutcome.ERROR);
                    throw new ApiExceptions.InvalidRequestException(
                            "STREAM_ALIGNMENT_INVALID",
                            "Mapped WAV audio and SpO2 CSV timelines have zero overlap under affine sync parameters."
                    );
                }
            }
        }
    }

    private StreamValidator.FinalizationStreamMetrics verifyAndInspectForFinalization(
            UUID sessionId,
            StreamAssetEntity asset,
            Authentication auth
    ) {
        try {
            return blobStorage.inspectVerifiedAsset(
                    asset.getStorageKey(),
                    asset.getSha256Hex(),
                    path -> streamValidator.inspectForFinalization(asset.getStreamKind(), path)
            );
        } catch (ApiExceptions.ChecksumMismatchException ex) {
            auditService.recordIndependent(auth, "FINALIZE_CHECKSUM_FAIL", "session:" + sessionId + ":" + asset.getStreamKind(), DomainEnums.AuditOutcome.ERROR);
            throw ex;
        }
    }

    private void verifyRemainingChecksumsOrThrow(UUID sessionId, List<StreamAssetEntity> assets, Authentication auth) {
        for (StreamAssetEntity asset : assets) {
            if (asset.getStreamKind() == DomainEnums.StreamKind.RAW_AUDIO_WAV
                    || asset.getStreamKind() == DomainEnums.StreamKind.SPO2_1HZ_CSV) {
                continue;
            }
            if (!blobStorage.verifySha256(asset.getStorageKey(), asset.getSha256Hex())) {
                auditService.recordIndependent(auth, "FINALIZE_CHECKSUM_FAIL", "session:" + sessionId + ":" + asset.getStreamKind(), DomainEnums.AuditOutcome.ERROR);
                throw new ApiExceptions.ChecksumMismatchException("Stored asset failed SHA-256 verification: " + asset.getStreamKind());
            }
        }
    }

    private void verifyAllChecksumsOrThrow(UUID sessionId, List<StreamAssetEntity> assets, Authentication auth) {
        for (StreamAssetEntity asset : assets) {
            if (!blobStorage.verifySha256(asset.getStorageKey(), asset.getSha256Hex())) {
                auditService.recordIndependent(auth, "FINALIZE_CHECKSUM_FAIL", "session:" + sessionId + ":" + asset.getStreamKind(), DomainEnums.AuditOutcome.ERROR);
                throw new ApiExceptions.ChecksumMismatchException("Stored asset failed SHA-256 verification: " + asset.getStreamKind());
            }
        }
    }

    private List<ApiDtos.StreamAssetResponse> verifyAllAssetsAndToDtos(
            UUID sessionId, List<StreamAssetEntity> assets, Authentication auth) {
        verifyAllChecksumsOrThrow(sessionId, assets, auth);
        return assets.stream()
                .map(a -> SessionService.toStreamResponse(a, sessionId, false, true))
                .toList();
    }

    private static ApiDtos.SessionFinalizeResponse buildResponse(
            RecordingSessionEntity session,
            DomainEnums.CohortOrigin cohortOrigin,
            List<ApiDtos.StreamAssetResponse> streams,
            boolean replay
    ) {
        return new ApiDtos.SessionFinalizeResponse(
                session.getSessionId(),
                session.getFinalizedAt(),
                session.getLifecycleStatus(),
                cohortOrigin,
                SessionService.toProvenance(cohortOrigin),
                SessionService.toProvenanceLabel(cohortOrigin),
                session.getSyncContract(),
                session.getDurationSeconds(),
                replay,
                SessionService.RESEARCH_DISCLAIMER,
                streams
        );
    }
}
