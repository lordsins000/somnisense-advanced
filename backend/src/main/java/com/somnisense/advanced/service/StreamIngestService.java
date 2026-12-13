package com.somnisense.advanced.service;

import com.somnisense.advanced.config.AppProperties;
import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.RecordingSessionEntity;
import com.somnisense.advanced.domain.StreamAssetEntity;
import com.somnisense.advanced.repository.RecordingSessionRepository;
import com.somnisense.advanced.repository.StreamAssetRepository;
import com.somnisense.advanced.storage.BlobStoragePort;
import com.somnisense.advanced.storage.LocalFilesystemBlobStorageAdapter;
import com.somnisense.advanced.web.ApiDtos;
import com.somnisense.advanced.web.ApiExceptions;
import java.io.InputStream;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class StreamIngestService {

    private final RecordingSessionRepository sessionRepository;
    private final StreamAssetRepository streamAssetRepository;
    private final BlobStoragePort blobStorage;
    private final StreamValidator streamValidator;
    private final AuditService auditService;
    private final AppProperties appProperties;
    private final TransactionTemplate readTx;
    private final TransactionTemplate writeTx;

    public StreamIngestService(
            RecordingSessionRepository sessionRepository,
            StreamAssetRepository streamAssetRepository,
            BlobStoragePort blobStorage,
            StreamValidator streamValidator,
            AuditService auditService,
            AppProperties appProperties,
            PlatformTransactionManager txManager
    ) {
        this.sessionRepository = sessionRepository;
        this.streamAssetRepository = streamAssetRepository;
        this.blobStorage = blobStorage;
        this.streamValidator = streamValidator;
        this.auditService = auditService;
        this.appProperties = appProperties;
        this.readTx = new TransactionTemplate(txManager);
        this.readTx.setReadOnly(true);
        this.writeTx = new TransactionTemplate(txManager);
    }

    public ApiDtos.StreamAssetResponse ingestStream(
            UUID sessionId,
            DomainEnums.StreamKind streamKind,
            InputStream inputStream,
            Authentication auth
    ) {
        // Pre-validate session existence & ingestible lifecycle state before staging up to 2 GiB
        readTx.executeWithoutResult(status -> {
            RecordingSessionEntity session = sessionRepository.findById(sessionId)
                    .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("SESSION_NOT_FOUND", "Recording session not found."));
            requireIngestibleSession(session);
        });

        long maxBytes = streamKind == DomainEnums.StreamKind.RAW_AUDIO_WAV
                ? appProperties.storage().maxAudioBytes()
                : appProperties.storage().maxTextAssetBytes();

        // Stream, validate syntax/headers, and compute SHA-256 outside any DB transaction
        BlobStoragePort.StagedBlob staged = blobStorage.stageValidatedStream(
                inputStream,
                maxBytes,
                path -> streamValidator.validateAndExtractSampleRateHz(streamKind, path)
        );

        record DbIngestOutcome(StreamAssetEntity asset, boolean createdNew, boolean conflict) {}
        String committedLogicalKey = null;
        try {
            UUID assetIdHint = UUID.randomUUID();
            String candidateKey = LocalFilesystemBlobStorageAdapter.buildLogicalKey(sessionId, assetIdHint, streamKind.name());
            final String[] keyHolder = new String[1];

            DbIngestOutcome txOutcome;
            try {
                txOutcome = writeTx.execute(status -> {
                    RecordingSessionEntity session = sessionRepository.findLockedBySessionId(sessionId)
                            .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("SESSION_NOT_FOUND", "Recording session not found."));
                    requireIngestibleSession(session);

                    Optional<StreamAssetEntity> existingOpt =
                            streamAssetRepository.findBySession_SessionIdAndStreamKind(sessionId, streamKind);
                    if (existingOpt.isPresent()) {
                        StreamAssetEntity existing = existingOpt.get();
                        boolean same = existing.getSha256Hex().equalsIgnoreCase(staged.sha256Hex());
                        return new DbIngestOutcome(existing, false, !same);
                    }

                    blobStorage.commitStagedBlob(staged, candidateKey);
                    keyHolder[0] = candidateKey;

                    StreamAssetEntity entity = new StreamAssetEntity(
                            session,
                            streamKind,
                            candidateKey,
                            staged.sha256Hex(),
                            staged.byteSize(),
                            staged.sampleRateHz()
                    );
                    StreamAssetEntity saved = streamAssetRepository.saveAndFlush(entity);
                    if (session.getLifecycleStatus() == DomainEnums.SessionLifecycleStatus.CREATED
                            || session.getLifecycleStatus() == DomainEnums.SessionLifecycleStatus.UPLOADING) {
                        session.setLifecycleStatus(DomainEnums.SessionLifecycleStatus.STREAM_VALIDATED);
                        sessionRepository.save(session);
                    }
                    auditService.record(auth, "STREAM_INGEST", "session:" + sessionId + ":" + streamKind, DomainEnums.AuditOutcome.ALLOW);
                    return new DbIngestOutcome(saved, true, false);
                });
                committedLogicalKey = keyHolder[0];
            } catch (DataIntegrityViolationException raceEx) {
                // Either concurrent upload won unique constraint or finalization locked/froze the session
                blobStorage.deleteCommittedBlob(candidateKey);
                blobStorage.discardStagedBlob(staged);
                RecordingSessionEntity latestSession = readTx.execute(status ->
                        sessionRepository.findById(sessionId).orElse(null)
                );
                if (latestSession != null && latestSession.getFinalizedAt() != null) {
                    auditService.recordIndependent(auth, "STREAM_INGEST_FINALIZED_REJECT", "session:" + sessionId + ":" + streamKind, DomainEnums.AuditOutcome.DENY);
                    throw new ApiExceptions.ConflictException(
                            "SESSION_ALREADY_FINALIZED",
                            "Cannot ingest or modify streams on a finalized recording session."
                    );
                }
                StreamAssetEntity winner = readTx.execute(status ->
                        streamAssetRepository.findBySession_SessionIdAndStreamKind(sessionId, streamKind)
                                .orElseThrow(() -> raceEx)
                );
                return resolveExistingAssetOutcome(winner, sessionId, streamKind, staged.sha256Hex(), auth);
            } catch (RuntimeException writeEx) {
                committedLogicalKey = keyHolder[0];
                throw writeEx;
            }

            if (txOutcome.createdNew()) {
                return SessionService.toStreamResponse(txOutcome.asset(), sessionId, false, true);
            }
            blobStorage.discardStagedBlob(staged);
            if (txOutcome.conflict()) {
                auditService.recordIndependent(auth, "STREAM_INGEST_CONFLICT", "session:" + sessionId + ":" + streamKind, DomainEnums.AuditOutcome.DENY);
                throw new ApiExceptions.ConflictException(
                        "STREAM_CONFLICT_CHECKSUM_MISMATCH",
                        "Stream kind " + streamKind + " already exists for session with a different SHA-256 checksum."
                );
            }
            return resolveExistingAssetOutcome(txOutcome.asset(), sessionId, streamKind, staged.sha256Hex(), auth);
        } catch (RuntimeException ex) {
            if (committedLogicalKey != null) {
                blobStorage.deleteCommittedBlob(committedLogicalKey);
            }
            blobStorage.discardStagedBlob(staged);
            throw ex;
        }
    }

    private ApiDtos.StreamAssetResponse resolveExistingAssetOutcome(
            StreamAssetEntity existing,
            UUID sessionId,
            DomainEnums.StreamKind streamKind,
            String uploadedSha256Hex,
            Authentication auth
    ) {
        if (existing.getSha256Hex().equalsIgnoreCase(uploadedSha256Hex)) {
            boolean verified = blobStorage.verifySha256(existing.getStorageKey(), existing.getSha256Hex());
            if (!verified) {
                auditService.recordIndependent(auth, "STREAM_VERIFY_FAIL", "session:" + sessionId + ":" + streamKind, DomainEnums.AuditOutcome.ERROR);
                throw new ApiExceptions.ChecksumMismatchException("Existing stream blob failed SHA-256 verification.");
            }
            auditService.recordIndependent(auth, "STREAM_INGEST_REPLAY", "session:" + sessionId + ":" + streamKind, DomainEnums.AuditOutcome.ALLOW);
            return SessionService.toStreamResponse(existing, sessionId, true, true);
        }
        auditService.recordIndependent(auth, "STREAM_INGEST_CONFLICT", "session:" + sessionId + ":" + streamKind, DomainEnums.AuditOutcome.DENY);
        throw new ApiExceptions.ConflictException(
                "STREAM_CONFLICT_CHECKSUM_MISMATCH",
                "Stream kind " + streamKind + " already exists for session with a different SHA-256 checksum."
        );
    }

    private static void requireIngestibleSession(RecordingSessionEntity session) {
        if (session.getFinalizedAt() != null) {
            throw new ApiExceptions.ConflictException(
                    "SESSION_ALREADY_FINALIZED",
                    "Cannot ingest or modify streams on a finalized recording session."
            );
        }
        if (session.getPurgedAt() != null
                || session.getLifecycleStatus() == DomainEnums.SessionLifecycleStatus.FAILED
                || session.getLifecycleStatus() == DomainEnums.SessionLifecycleStatus.ARCHIVED) {
            throw new ApiExceptions.ConflictException(
                    "SESSION_NOT_INGESTIBLE",
                    "Cannot ingest streams into a purged, failed, or archived session."
            );
        }
    }

    public List<ApiDtos.StreamAssetResponse> listStreams(UUID sessionId, Authentication auth) {
        List<StreamAssetEntity> assets = readTx.execute(status -> {
            if (!sessionRepository.existsById(sessionId)) {
                throw new ApiExceptions.ResourceNotFoundException("SESSION_NOT_FOUND", "Recording session not found.");
            }
            return streamAssetRepository.findAllBySession_SessionIdOrderByCreatedAtAsc(sessionId);
        });
        List<ApiDtos.StreamAssetResponse> out = assets.stream()
                .map(a -> SessionService.toStreamResponse(a, sessionId, false, blobStorage.verifySha256(a.getStorageKey(), a.getSha256Hex())))
                .toList();
        auditService.recordIndependent(auth, "STREAM_LIST", "session:" + sessionId, DomainEnums.AuditOutcome.ALLOW);
        return out;
    }

    public ApiDtos.StreamAssetResponse getStreamVerified(UUID sessionId, DomainEnums.StreamKind kind, Authentication auth) {
        StreamAssetEntity asset = readTx.execute(status ->
                streamAssetRepository.findBySession_SessionIdAndStreamKind(sessionId, kind)
                        .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("STREAM_NOT_FOUND", "Stream asset not found."))
        );
        boolean ok = blobStorage.verifySha256(asset.getStorageKey(), asset.getSha256Hex());
        if (!ok) {
            auditService.recordIndependent(auth, "STREAM_VERIFY_FAIL", "session:" + sessionId + ":" + kind, DomainEnums.AuditOutcome.ERROR);
            throw new ApiExceptions.ChecksumMismatchException("Stored asset failed SHA-256 verification.");
        }
        auditService.recordIndependent(auth, "STREAM_READ", "session:" + sessionId + ":" + kind, DomainEnums.AuditOutcome.ALLOW);
        return SessionService.toStreamResponse(asset, sessionId, false, true);
    }
}
