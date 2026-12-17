package com.somnisense.advanced.service;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.ModelVersionEntity;
import com.somnisense.advanced.domain.PatientEntity;
import com.somnisense.advanced.domain.PredictedEventIntervalEntity;
import com.somnisense.advanced.domain.PredictionRunEntity;
import com.somnisense.advanced.domain.RecordingSessionEntity;
import com.somnisense.advanced.domain.StreamAssetEntity;
import com.somnisense.advanced.web.ApiExceptions;
import com.somnisense.advanced.repository.ModelVersionRepository;
import com.somnisense.advanced.repository.PredictedEventIntervalRepository;
import com.somnisense.advanced.repository.PredictionRunRepository;
import com.somnisense.advanced.repository.RecordingSessionRepository;
import com.somnisense.advanced.repository.StreamAssetRepository;
import com.somnisense.advanced.security.DbContextHolder;
import com.somnisense.advanced.security.DbExecutionContext;
import com.somnisense.advanced.storage.BlobStoragePort;
import jakarta.persistence.EntityManager;
import java.net.SocketTimeoutException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.ResourceAccessException;

@Service
public class DurableInferenceQueueService {

    private static final Logger log = LoggerFactory.getLogger(DurableInferenceQueueService.class);
    private volatile InferenceRetryPolicy retryPolicy = new InferenceRetryPolicy();

    private static final List<DomainEnums.JobStatus> ACTIVE_EXECUTION_STAGES = List.of(
            DomainEnums.JobStatus.LOADING_CHECKPOINTS,
            DomainEnums.JobStatus.EXTRACTING_FEATURES,
            DomainEnums.JobStatus.INFERRING,
            DomainEnums.JobStatus.CALIBRATING,
            DomainEnums.JobStatus.POSTPROCESSING
    );

    public record ClaimedRunLease(
            UUID tenantId,
            UUID runId,
            UUID sessionId,
            UUID modelVersionId,
            String workerId,
            UUID workerLeaseToken,
            long fencingGeneration,
            int attemptCount,
            int maxAttempts,
            Instant leaseExpiresAt
    ) {
        public String stagingOutputNpzKey() {
            return "sessions/" + sessionId
                    + "/runs/" + runId
                    + "/attempts/" + attemptCount + "_" + fencingGeneration + "_" + workerLeaseToken + ".npz";
        }

        public String canonicalOutputNpzKey() {
            return "sessions/" + sessionId
                    + "/runs/" + runId
                    + "/published/" + attemptCount + "_" + fencingGeneration + "_" + workerLeaseToken + ".npz";
        }
    }

    public record NormalizedSyncParameters(double syncSlope, double syncInterceptS) {
    }

    public static NormalizedSyncParameters normalizeSyncParameters(Double syncSlope, Double syncInterceptS) {
        double effectiveSlope = syncSlope != null ? syncSlope : 1.0;
        double effectiveIntercept = syncInterceptS != null ? syncInterceptS : 0.0;
        if (!Double.isFinite(effectiveSlope) || effectiveSlope < 0.1 || effectiveSlope > 10.0) {
            throw new ApiExceptions.InvalidRequestException(
                    "INVALID_SYNC_PARAMS",
                    "syncSlope must be finite and within [0.1, 10.0]."
            );
        }
        if (!Double.isFinite(effectiveIntercept) || Math.abs(effectiveIntercept) > 172_800.0) {
            throw new ApiExceptions.InvalidRequestException(
                    "INVALID_SYNC_PARAMS",
                    "syncInterceptS must be finite and within [-172800, 172800]."
            );
        }
        return new NormalizedSyncParameters(effectiveSlope, effectiveIntercept);
    }

    public record ClaimedRunInputs(
            String patientPseudonym,
            DomainEnums.CohortOrigin cohortOrigin,
            String modelTag,
            String bundleSha256,
            String calibratorSha256,
            String audioKey,
            String audioSha256,
            String spo2Key,
            String spo2Sha256,
            String nasalKey,
            String nasalSha256,
            DomainEnums.SyncContract syncContract,
            double syncSlope,
            double syncInterceptS,
            String qcRuleProfile,
            boolean applyQualitySafetyRules,
            DomainEnums.OperatingRegime operatingRegime,
            DomainEnums.CalibrationStatus calibrationStatus
    ) {
    }

    public record RecoverySummary(
            int untouchedUnclaimedQueued,
            int requeuedExpiredQueued,
            int failedExpiredOrOrphanedRuns
    ) {
    }

    public enum FailureDisposition {
        RETRY_QUEUED,
        TERMINAL_FAILED
    }

    public static final class StaleWorkerLeaseException extends RuntimeException {
        public StaleWorkerLeaseException(String message) {
            super(message);
        }
    }

    private final EntityManager entityManager;
    private final PredictionRunRepository runRepository;
    private final RecordingSessionRepository sessionRepository;
    private final StreamAssetRepository streamAssetRepository;
    private final ModelVersionRepository modelVersionRepository;
    private final PredictedEventIntervalRepository eventRepository;
    private final BlobStoragePort blobStorage;
    private final AuditService auditService;
    private final TransactionTemplate writeTx;
    private final TransactionTemplate readTx;
    private volatile OperationalMetrics operationalMetrics;

    @Autowired
    public DurableInferenceQueueService(
            EntityManager entityManager,
            PredictionRunRepository runRepository,
            RecordingSessionRepository sessionRepository,
            StreamAssetRepository streamAssetRepository,
            ModelVersionRepository modelVersionRepository,
            PredictedEventIntervalRepository eventRepository,
            BlobStoragePort blobStorage,
            AuditService auditService,
            PlatformTransactionManager txManager
    ) {
        this.entityManager = entityManager;
        this.runRepository = runRepository;
        this.sessionRepository = sessionRepository;
        this.streamAssetRepository = streamAssetRepository;
        this.modelVersionRepository = modelVersionRepository;
        this.eventRepository = eventRepository;
        this.blobStorage = blobStorage;
        this.auditService = auditService;
        this.writeTx = new TransactionTemplate(txManager);
        this.writeTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.readTx = new TransactionTemplate(txManager);
        this.readTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.readTx.setReadOnly(true);
    }

    @Autowired(required = false)
    public void setOperationalMetrics(OperationalMetrics operationalMetrics) {
        this.operationalMetrics = operationalMetrics;
    }

    public void setRetryPolicy(InferenceRetryPolicy retryPolicy) {
        this.retryPolicy = retryPolicy != null ? retryPolicy : new InferenceRetryPolicy();
    }

    public List<UUID> discoverActiveTenants() {
        return DbContextHolder.runWithContext(DbExecutionContext.systemRecovery(null), () ->
                readTx.execute(status -> {
                    @SuppressWarnings("unchecked")
                    List<UUID> rows = entityManager.createNativeQuery(
                                    "SELECT t.tenant_id FROM public.tenants t WHERE t.tenant_status = 'ACTIVE' ORDER BY t.created_at ASC, t.tenant_id ASC")
                            .getResultList();
                    if (operationalMetrics != null) {
                        Object[] snapshot = (Object[]) entityManager.createNativeQuery(
                                        "SELECT count(*), coalesce(extract(epoch from (pg_catalog.clock_timestamp() - min(pr.created_at))), 0) "
                                                + "FROM public.prediction_runs pr WHERE pr.job_status = 'QUEUED'")
                                .getSingleResult();
                        long depth = ((Number) snapshot[0]).longValue();
                        long ageMillis = Math.max(0L, (long) (((Number) snapshot[1]).doubleValue() * 1000.0));
                        operationalMetrics.queueSnapshot(depth, ageMillis);
                    }
                    return rows == null ? List.of() : List.copyOf(rows);
                }));
    }

    public boolean hasClaimableQueuedRuns(UUID tenantId) {
        if (tenantId == null) {
            return false;
        }
        Number claimable = DbContextHolder.runWithContext(DbExecutionContext.systemWorker(tenantId), () ->
                readTx.execute(status -> (Number) entityManager.createNativeQuery(
                                "SELECT count(*) FILTER (WHERE pr.attempt_count < pr.max_attempts "
                                        + "AND (pr.next_attempt_at IS NULL OR pr.next_attempt_at <= pg_catalog.clock_timestamp()) "
                                        + "AND (pr.worker_lease_token IS NULL "
                                        + "OR (pr.lease_expires_at IS NOT NULL AND pr.lease_expires_at < pg_catalog.clock_timestamp()))), "
                                        + "FROM public.prediction_runs pr "
                                        + "WHERE pr.job_status = 'QUEUED'")
                        .getSingleResult()));
        return claimable.longValue() > 0L;
    }

    public Optional<Duration> findNextDelayedRetryWait(UUID tenantId) {
        if (tenantId == null) {
            return Optional.empty();
        }
        Number remainingSeconds = DbContextHolder.runWithContext(DbExecutionContext.systemWorker(tenantId), () ->
                readTx.execute(status -> (Number) entityManager.createNativeQuery(
                                "SELECT extract(epoch FROM (min(pr.next_attempt_at) - pg_catalog.clock_timestamp())) "
                                        + "FROM public.prediction_runs pr "
                                        + "WHERE pr.job_status = 'QUEUED' "
                                        + "  AND pr.attempt_count < pr.max_attempts "
                                        + "  AND pr.worker_lease_token IS NULL "
                                        + "  AND pr.next_attempt_at IS NOT NULL")
                        .getSingleResult()));
        if (remainingSeconds == null) {
            return Optional.empty();
        }
        double secs = remainingSeconds.doubleValue();
        if (secs <= 0.0d) {
            return Optional.of(Duration.ZERO);
        }
        long millis = Math.max(1L, (long) Math.ceil(secs * 1000.0d));
        return Optional.of(Duration.ofMillis(millis));
    }

    public Optional<ClaimedRunLease> claimNextQueuedRun(UUID tenantId, String workerId, Duration leaseDuration) {
        if (tenantId == null || workerId == null || workerId.isBlank()) {
            throw new IllegalArgumentException("tenantId and non-blank workerId are required.");
        }
        long leaseSeconds = Math.max(1L, leaseDuration != null ? leaseDuration.toSeconds() : 60L);
        return DbContextHolder.runWithContext(DbExecutionContext.systemWorker(tenantId), () ->
                writeTx.execute(status -> {
                    @SuppressWarnings("unchecked")
                    List<Object[]> candidates = entityManager.createNativeQuery(
                                    "SELECT pr.run_id, pr.session_id, pr.model_version_id, pr.attempt_count, pr.max_attempts, pr.fencing_generation "
                                            + "FROM public.prediction_runs pr "
                                            + "WHERE pr.job_status = 'QUEUED' "
                                            + "  AND pr.attempt_count < pr.max_attempts "
                                            + "  AND (pr.next_attempt_at IS NULL OR pr.next_attempt_at <= pg_catalog.clock_timestamp()) "
                                            + "  AND (pr.worker_lease_token IS NULL "
                                            + "       OR (pr.lease_expires_at IS NOT NULL AND pr.lease_expires_at < pg_catalog.clock_timestamp())) "
                                            + "ORDER BY COALESCE(pr.next_attempt_at, pr.created_at) ASC, pr.created_at ASC, pr.run_id ASC "
                                            + "FOR UPDATE OF pr SKIP LOCKED "
                                            + "LIMIT 1")
                            .getResultList();

                    if (candidates == null || candidates.isEmpty()) {
                        return Optional.empty();
                    }

                    Object[] row = candidates.get(0);
                    UUID runId = toUuid(row[0]);
                    UUID sessionId = toUuid(row[1]);
                    UUID modelVersionId = toUuid(row[2]);
                    int currentAttempt = ((Number) row[3]).intValue();
                    int maxAttempts = ((Number) row[4]).intValue();
                    long currentGen = row[5] != null ? ((Number) row[5]).longValue() : 0L;

                    int nextAttempt = currentAttempt + 1;
                    long nextGen = currentGen + 1L;
                    UUID leaseToken = UUID.randomUUID();

                    Object expiresRaw = entityManager.createNativeQuery(
                                    "UPDATE public.prediction_runs "
                                            + "SET worker_id = :workerId, "
                                            + "    worker_lease_token = :leaseToken, "
                                            + "    claimed_at = pg_catalog.clock_timestamp(), "
                                            + "    lease_expires_at = pg_catalog.clock_timestamp() + pg_catalog.make_interval(secs => :leaseSeconds), "
                                            + "    heartbeat_at = pg_catalog.clock_timestamp(), "
                                            + "    next_attempt_at = NULL, "
                                            + "    attempt_count = :nextAttempt, "
                                            + "    fencing_generation = :nextGen "
                                            + "WHERE run_id = :runId AND job_status = 'QUEUED' "
                                            + "RETURNING lease_expires_at")
                            .setParameter("workerId", workerId.trim())
                            .setParameter("leaseToken", leaseToken)
                            .setParameter("leaseSeconds", (int) Math.min(Integer.MAX_VALUE, leaseSeconds))
                            .setParameter("nextAttempt", nextAttempt)
                            .setParameter("nextGen", nextGen)
                            .setParameter("runId", runId)
                            .getSingleResult();

                    auditService.record(
                            null,
                            "RUN_LEASE_CLAIMED",
                            "run:" + runId + ":attempt:" + nextAttempt + ":gen:" + nextGen,
                            DomainEnums.AuditOutcome.ALLOW
                    );

                    return Optional.of(new ClaimedRunLease(
                            tenantId,
                            runId,
                            sessionId,
                            modelVersionId,
                            workerId.trim(),
                            leaseToken,
                            nextGen,
                            nextAttempt,
                            maxAttempts,
                            toInstant(expiresRaw)
                    ));
                }));
    }

    public ClaimedRunLease renewLease(ClaimedRunLease lease, Duration leaseDuration) {
        long leaseSeconds = Math.max(1L, leaseDuration != null ? leaseDuration.toSeconds() : 60L);
        return DbContextHolder.runWithContext(DbExecutionContext.systemWorker(lease.tenantId()), () ->
                writeTx.execute(status -> {
                    bindWorkerFencingGucs(lease.workerLeaseToken(), lease.fencingGeneration());
                    @SuppressWarnings("unchecked")
                    List<Object> updated = entityManager.createNativeQuery(
                                    "UPDATE public.prediction_runs "
                                            + "SET heartbeat_at = pg_catalog.clock_timestamp(), "
                                            + "    lease_expires_at = pg_catalog.clock_timestamp() + pg_catalog.make_interval(secs => :leaseSeconds) "
                                            + "WHERE run_id = :runId "
                                            + "  AND worker_lease_token = :leaseToken "
                                            + "  AND fencing_generation = :fencingGen "
                                            + "  AND (lease_expires_at IS NULL OR lease_expires_at >= pg_catalog.clock_timestamp()) "
                                            + "  AND job_status IN ('QUEUED', 'LOADING_CHECKPOINTS', 'EXTRACTING_FEATURES', 'INFERRING', 'CALIBRATING', 'POSTPROCESSING') "
                                            + "RETURNING lease_expires_at")
                            .setParameter("leaseSeconds", (int) Math.min(Integer.MAX_VALUE, leaseSeconds))
                            .setParameter("runId", lease.runId())
                            .setParameter("leaseToken", lease.workerLeaseToken())
                            .setParameter("fencingGen", lease.fencingGeneration())
                            .getResultList();

                    if (updated == null || updated.isEmpty()) {
                        throw new StaleWorkerLeaseException("Lease renewal rejected for run " + lease.runId());
                    }

                    return new ClaimedRunLease(
                            lease.tenantId(),
                            lease.runId(),
                            lease.sessionId(),
                            lease.modelVersionId(),
                            lease.workerId(),
                            lease.workerLeaseToken(),
                            lease.fencingGeneration(),
                            lease.attemptCount(),
                            lease.maxAttempts(),
                            toInstant(updated.get(0))
                    );
                }));
    }

    public void transitionStage(ClaimedRunLease lease, DomainEnums.JobStatus targetStage) {
        if (targetStage == null || targetStage == DomainEnums.JobStatus.QUEUED) {
            throw new IllegalArgumentException("targetStage must be an active or terminal stage.");
        }
        DbContextHolder.runWithContextVoid(DbExecutionContext.systemWorker(lease.tenantId()), () ->
                writeTx.executeWithoutResult(status -> {
                    bindWorkerFencingGucs(lease.workerLeaseToken(), lease.fencingGeneration());
                    int updated = entityManager.createNativeQuery(
                                    "UPDATE public.prediction_runs "
                                            + "SET job_status = :targetStage "
                                            + "WHERE run_id = :runId "
                                            + "  AND worker_lease_token = :leaseToken "
                                            + "  AND fencing_generation = :fencingGen "
                                            + "  AND (lease_expires_at IS NULL OR lease_expires_at >= pg_catalog.clock_timestamp()) "
                                            + "  AND job_status NOT IN ('COMPLETED', 'ABSTAINED_FULL', 'FAILED')")
                            .setParameter("targetStage", targetStage.name())
                            .setParameter("runId", lease.runId())
                            .setParameter("leaseToken", lease.workerLeaseToken())
                            .setParameter("fencingGen", lease.fencingGeneration())
                            .executeUpdate();
                    if (updated != 1) {
                        throw new StaleWorkerLeaseException("Stage transition rejected for run " + lease.runId());
                    }
                }));
    }

    public ClaimedRunInputs loadClaimedRunInputs(ClaimedRunLease lease) {
        DbExecutionContext readContext = DbExecutionContext.authenticatedUser(
                lease.tenantId(),
                null,
                "system_worker_input_reader",
                Set.of("ROLE_system_admin"),
                null,
                null
        );
        return DbContextHolder.runWithContext(readContext, () ->
                readTx.execute(status -> {
                    PredictionRunEntity run = runRepository.findById(lease.runId())
                            .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("RUN_NOT_FOUND", "Prediction run not found."));
                    RecordingSessionEntity session = sessionRepository.findById(lease.sessionId())
                            .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("SESSION_NOT_FOUND", "Recording session not found."));
                    ModelVersionEntity model = modelVersionRepository.findById(lease.modelVersionId())
                            .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("MODEL_NOT_FOUND", "Model version not found."));
                    PatientEntity patient = session.getPatient();
                    if (patient.getCohortOrigin() == DomainEnums.CohortOrigin.MESA) {
                        throw new ApiExceptions.InvalidRequestException(
                                "COHORT_ON_HOLD",
                                "Cohort MESA is currently on hold under the active research dataset policy and cannot execute inference."
                        );
                    }
                    NormalizedSyncParameters sync = normalizeSyncParameters(
                            session.getSyncSlope(),
                            session.getSyncInterceptS()
                    );

                    List<StreamAssetEntity> assets = streamAssetRepository.findAllBySession_SessionIdOrderByCreatedAtAsc(lease.sessionId());
                    StreamAssetEntity audio = assets.stream()
                            .filter(a -> a.getStreamKind() == DomainEnums.StreamKind.RAW_AUDIO_WAV)
                            .findFirst()
                            .orElse(null);
                    StreamAssetEntity spo2 = assets.stream()
                            .filter(a -> a.getStreamKind() == DomainEnums.StreamKind.SPO2_1HZ_CSV)
                            .findFirst()
                            .orElse(null);

                    return new ClaimedRunInputs(
                            patient.getPatientPseudonym(),
                            patient.getCohortOrigin(),
                            model.getModelTag(),
                            model.getBundleSha256(),
                            model.getCalibratorSha256(),
                            audio != null ? audio.getStorageKey() : null,
                            audio != null ? audio.getSha256Hex() : null,
                            spo2 != null ? spo2.getStorageKey() : null,
                            spo2 != null ? spo2.getSha256Hex() : null,
                            null,
                            null,
                            run.getSyncContractUsed(),
                            sync.syncSlope(),
                            sync.syncInterceptS(),
                            run.getQcRuleProfile(),
                            run.isApplyQualitySafetyRules(),
                            run.getOperatingRegime(),
                            run.getCalibrationStatus()
                    );
                }));
    }

    public record IntervalResult(
            double onsetRelS,
            double offsetRelS,
            float peakProb,
            float meanProb,
            boolean audioUsed
    ) {
    }

    public void publishVerifiedResultAndComplete(
            ClaimedRunLease lease,
            String stagingOutputNpzKey,
            String canonicalOutputNpzKey,
            String expectedArtifactSha256Hex,
            DomainEnums.JobStatus terminalStatus,
            String calibratorSha256,
            String hysteresisConfigJson,
            String hardQualityMaskedReasonsJson,
            Float abstainPct,
            Float audioActivePct,
            Float spo2ActivePct,
            Float meanGatePhys,
            Float meanGateAudio,
            Float maxGateAudioObserved,
            Float eventRatePerValidHour,
            List<IntervalResult> intervals
    ) {
        if (terminalStatus != DomainEnums.JobStatus.COMPLETED
                && terminalStatus != DomainEnums.JobStatus.ABSTAINED_FULL) {
            throw new IllegalArgumentException("terminalStatus must be COMPLETED or ABSTAINED_FULL.");
        }
        if (stagingOutputNpzKey == null || !stagingOutputNpzKey.equals(lease.stagingOutputNpzKey())
                || canonicalOutputNpzKey == null || !canonicalOutputNpzKey.equals(lease.canonicalOutputNpzKey())
                || canonicalOutputNpzKey.equals(stagingOutputNpzKey)) {
            throw new IllegalArgumentException("Artifact keys must match immutable attempt-specific lease staging and canonical keys.");
        }

        DbContextHolder.runWithContextVoid(DbExecutionContext.systemWorker(lease.tenantId()), () ->
                writeTx.executeWithoutResult(status -> {
                    bindWorkerFencingGucs(lease.workerLeaseToken(), lease.fencingGeneration());

                    @SuppressWarnings("unchecked")
                    List<Object> locked = entityManager.createNativeQuery(
                                    "SELECT pr.run_id "
                                            + "FROM public.prediction_runs pr "
                                            + "WHERE pr.run_id = :runId "
                                            + "  AND pr.worker_lease_token = :leaseToken "
                                            + "  AND pr.fencing_generation = :fencingGen "
                                            + "  AND pr.attempt_count = :attemptCount "
                                            + "  AND (pr.lease_expires_at IS NULL OR pr.lease_expires_at >= pg_catalog.clock_timestamp()) "
                                            + "  AND pr.job_status NOT IN ('COMPLETED', 'ABSTAINED_FULL', 'FAILED') "
                                            + "FOR UPDATE")
                            .setParameter("runId", lease.runId())
                            .setParameter("leaseToken", lease.workerLeaseToken())
                            .setParameter("fencingGen", lease.fencingGeneration())
                            .setParameter("attemptCount", lease.attemptCount())
                            .getResultList();

                    if (locked == null || locked.isEmpty()) {
                        throw new StaleWorkerLeaseException("Pre-publication fencing check failed for run " + lease.runId());
                    }

                    RecordingSessionEntity lockedSession = sessionRepository.findLockedBySessionId(lease.sessionId())
                            .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("SESSION_NOT_FOUND", "Recording session missing."));
                    PredictionRunEntity run = runRepository.findById(lease.runId())
                            .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("RUN_NOT_FOUND", "Prediction run missing."));

                    if (lockedSession.getPurgedAt() != null
                            || lockedSession.getLifecycleStatus() == DomainEnums.SessionLifecycleStatus.FAILED
                            || lockedSession.getLifecycleStatus() == DomainEnums.SessionLifecycleStatus.ARCHIVED) {
                        run.markFailed("SESSION_INELIGIBLE");
                        runRepository.save(run);
                        blobStorage.deleteCommittedBlob(stagingOutputNpzKey);
                        auditService.record(null, "RUN_ABORTED_INELIGIBLE_SESSION", "run:" + lease.runId(), DomainEnums.AuditOutcome.DENY);
                        return;
                    }
                    if (run.getOutputNpzKey() != null || blobStorage.exists(canonicalOutputNpzKey)) {
                        throw new ApiExceptions.StorageFailureException(
                                "Immutable canonical output artifact already exists for this run or attempt.");
                    }

                    blobStorage.promoteVerifiedBlob(stagingOutputNpzKey, canonicalOutputNpzKey, expectedArtifactSha256Hex);

                    if (intervals != null && !intervals.isEmpty()) {
                        List<PredictedEventIntervalEntity> rows = intervals.stream()
                                .map(ev -> new PredictedEventIntervalEntity(
                                        run,
                                        ev.onsetRelS(),
                                        ev.offsetRelS(),
                                        ev.peakProb(),
                                        ev.meanProb(),
                                        ev.audioUsed()
                                ))
                                .toList();
                        eventRepository.saveAllAndFlush(rows);
                    }

                    run.markSucceeded(
                            terminalStatus,
                            calibratorSha256,
                            hysteresisConfigJson,
                            hardQualityMaskedReasonsJson,
                            canonicalOutputNpzKey,
                            expectedArtifactSha256Hex,
                            abstainPct,
                            audioActivePct,
                            spo2ActivePct,
                            meanGatePhys,
                            meanGateAudio,
                            maxGateAudioObserved,
                            eventRatePerValidHour
                    );
                    runRepository.saveAndFlush(run);

                    lockedSession.setLifecycleStatus(DomainEnums.SessionLifecycleStatus.READY);
                    sessionRepository.save(lockedSession);

                    auditService.record(
                            null,
                            terminalStatus == DomainEnums.JobStatus.ABSTAINED_FULL ? "RUN_ABSTAINED_FULL" : "RUN_COMPLETED",
                            "run:" + lease.runId() + ":attempt:" + lease.attemptCount() + ":gen:" + lease.fencingGeneration(),
                            DomainEnums.AuditOutcome.ALLOW
                    );
                }));
    }

    public FailureDisposition handleRunExecutionFailure(ClaimedRunLease lease, Throwable failure) {
        return handleRunExecutionFailure(
                lease,
                failure,
                InferenceRetryPolicy.ExecutionPhase.OWNERSHIP_UNCERTAIN
        );
    }

    public FailureDisposition handleRunExecutionFailure(
            ClaimedRunLease lease,
            Throwable failure,
            InferenceRetryPolicy.ExecutionPhase executionPhase
    ) {
        String errorCode = classifyErrorCode(failure);
        String boundedErrorCode = (errorCode == null || errorCode.isBlank())
                ? "ASYNC_INFERENCE_EXECUTION_ERROR"
                : (errorCode.length() > 128 ? errorCode.substring(0, 128) : errorCode);
        InferenceRetryPolicy.Decision retryDecision = retryPolicy.evaluate(
                failure,
                executionPhase,
                lease.attemptCount(),
                lease.maxAttempts()
        );
        boolean retryable = retryDecision.retryEligible();

        return DbContextHolder.runWithContext(DbExecutionContext.systemWorker(lease.tenantId()), () ->
                writeTx.execute(status -> {
                    bindWorkerFencingGucs(lease.workerLeaseToken(), lease.fencingGeneration());

                    if (retryable) {
                        double delaySeconds = Math.max(
                                0.005d,
                                Math.min(
                                        (double) InferenceRetryPolicy.MAX_BACKOFF.toSeconds(),
                                        retryDecision.delay().toNanos() / 1_000_000_000.0d
                                )
                        );
                        int updated = entityManager.createNativeQuery(
                                        "UPDATE public.prediction_runs "
                                                + "SET job_status = 'QUEUED', "
                                                + "    worker_id = NULL, "
                                                + "    worker_lease_token = NULL, "
                                                + "    claimed_at = NULL, "
                                                + "    lease_expires_at = NULL, "
                                                + "    heartbeat_at = NULL, "
                                                + "    next_attempt_at = pg_catalog.clock_timestamp() + pg_catalog.make_interval(secs => :delaySeconds), "
                                                + "    error_code = :errorCode "
                                                + "WHERE run_id = :runId "
                                                + "  AND worker_lease_token = :leaseToken "
                                                + "  AND fencing_generation = :fencingGen "
                                                + "  AND (lease_expires_at IS NULL OR lease_expires_at >= pg_catalog.clock_timestamp()) "
                                                + "  AND job_status NOT IN ('COMPLETED', 'ABSTAINED_FULL', 'FAILED')")
                                .setParameter("delaySeconds", delaySeconds)
                                .setParameter("errorCode", boundedErrorCode)
                                .setParameter("runId", lease.runId())
                                .setParameter("leaseToken", lease.workerLeaseToken())
                                .setParameter("fencingGen", lease.fencingGeneration())
                                .executeUpdate();

                        if (updated != 1) {
                            throw new StaleWorkerLeaseException("Retry requeue rejected for run " + lease.runId());
                        }

                        auditService.record(
                                null,
                                "RUN_REQUEUED",
                                "run:" + lease.runId() + ":attempt:" + lease.attemptCount() + ":code:" + boundedErrorCode,
                                DomainEnums.AuditOutcome.ERROR
                        );
                        return FailureDisposition.RETRY_QUEUED;
                    }

                    int updated = entityManager.createNativeQuery(
                                    "UPDATE public.prediction_runs "
                                            + "SET job_status = 'FAILED', "
                                            + "    error_code = :errorCode, "
                                            + "    completed_at = pg_catalog.clock_timestamp() "
                                            + "WHERE run_id = :runId "
                                            + "  AND worker_lease_token = :leaseToken "
                                            + "  AND fencing_generation = :fencingGen "
                                            + "  AND (lease_expires_at IS NULL OR lease_expires_at >= pg_catalog.clock_timestamp()) "
                                            + "  AND job_status NOT IN ('COMPLETED', 'ABSTAINED_FULL', 'FAILED')")
                            .setParameter("errorCode", boundedErrorCode)
                            .setParameter("runId", lease.runId())
                            .setParameter("leaseToken", lease.workerLeaseToken())
                            .setParameter("fencingGen", lease.fencingGeneration())
                            .executeUpdate();

                    if (updated != 1) {
                        throw new StaleWorkerLeaseException("Terminal failure update rejected for run " + lease.runId());
                    }

                    markSessionFailedIfNoRemainingWork(lease.sessionId());
                    auditService.record(
                            null,
                            "RUN_FAILED",
                            "run:" + lease.runId() + ":attempt:" + lease.attemptCount() + ":code:" + boundedErrorCode,
                            DomainEnums.AuditOutcome.ERROR
                    );
                    return FailureDisposition.TERMINAL_FAILED;
                }));
    }

    public RecoverySummary recoverTenantRuns(UUID tenantId) {
        return DbContextHolder.runWithContext(DbExecutionContext.systemRecovery(tenantId), () ->
                writeTx.execute(status -> {
                    int untouchedUnclaimedQueued = ((Number) entityManager.createNativeQuery(
                                    "SELECT count(*) FROM public.prediction_runs "
                                            + "WHERE job_status = 'QUEUED' AND worker_lease_token IS NULL")
                            .getSingleResult()).intValue();

                    int requeuedExpiredQueued = entityManager.createNativeQuery(
                                    "UPDATE public.prediction_runs "
                                            + "SET worker_id = NULL, "
                                            + "    worker_lease_token = NULL, "
                                            + "    claimed_at = NULL, "
                                            + "    lease_expires_at = NULL, "
                                            + "    heartbeat_at = NULL "
                                            + "WHERE job_status = 'QUEUED' "
                                            + "  AND worker_lease_token IS NOT NULL "
                                            + "  AND lease_expires_at IS NOT NULL "
                                            + "  AND lease_expires_at < pg_catalog.clock_timestamp() "
                                            + "  AND attempt_count < max_attempts")
                            .executeUpdate();

                    @SuppressWarnings("unchecked")
                    List<Object> exhaustedQueuedSessions = entityManager.createNativeQuery(
                                    "UPDATE public.prediction_runs "
                                            + "SET job_status = 'FAILED', "
                                            + "    error_code = 'WORKER_LEASE_EXPIRED', "
                                            + "    completed_at = pg_catalog.clock_timestamp() "
                                            + "WHERE job_status = 'QUEUED' "
                                            + "  AND worker_lease_token IS NOT NULL "
                                            + "  AND lease_expires_at IS NOT NULL "
                                            + "  AND lease_expires_at < pg_catalog.clock_timestamp() "
                                            + "  AND attempt_count >= max_attempts "
                                            + "RETURNING session_id")
                            .getResultList();

                    @SuppressWarnings("unchecked")
                    List<Object> expiredInFlightSessions = entityManager.createNativeQuery(
                                    "UPDATE public.prediction_runs "
                                            + "SET job_status = 'FAILED', "
                                            + "    error_code = 'WORKER_LEASE_EXPIRED', "
                                            + "    completed_at = pg_catalog.clock_timestamp() "
                                            + "WHERE job_status IN ('LOADING_CHECKPOINTS', 'EXTRACTING_FEATURES', 'INFERRING', 'CALIBRATING', 'POSTPROCESSING') "
                                            + "  AND worker_lease_token IS NOT NULL "
                                            + "  AND lease_expires_at IS NOT NULL "
                                            + "  AND lease_expires_at < pg_catalog.clock_timestamp() "
                                            + "RETURNING session_id")
                            .getResultList();

                    @SuppressWarnings("unchecked")
                    List<Object> unleasedInFlightSessions = entityManager.createNativeQuery(
                                    "UPDATE public.prediction_runs "
                                            + "SET job_status = 'FAILED', "
                                            + "    error_code = 'ORPHANED_BY_RESTART', "
                                            + "    completed_at = pg_catalog.clock_timestamp() "
                                            + "WHERE job_status IN ('LOADING_CHECKPOINTS', 'EXTRACTING_FEATURES', 'INFERRING', 'CALIBRATING', 'POSTPROCESSING') "
                                            + "  AND worker_lease_token IS NULL "
                                            + "RETURNING session_id")
                            .getResultList();

                    List<Object> affectedSessionRows = new ArrayList<>();
                    if (exhaustedQueuedSessions != null) {
                        affectedSessionRows.addAll(exhaustedQueuedSessions);
                    }
                    if (expiredInFlightSessions != null) {
                        affectedSessionRows.addAll(expiredInFlightSessions);
                    }
                    if (unleasedInFlightSessions != null) {
                        affectedSessionRows.addAll(unleasedInFlightSessions);
                    }
                    for (Object rawSessionId : affectedSessionRows) {
                        markSessionFailedIfNoRemainingWork(toUuid(rawSessionId));
                    }

                    int failedCount = affectedSessionRows.size();
                    if (requeuedExpiredQueued > 0 || failedCount > 0) {
                        auditService.record(
                                null,
                                "STARTUP_ORPHAN_RUN_RECOVERY",
                                "tenant:" + tenantId + ":requeued:" + requeuedExpiredQueued + ":failed:" + failedCount,
                                DomainEnums.AuditOutcome.ALLOW
                        );
                    }
                    return new RecoverySummary(untouchedUnclaimedQueued, requeuedExpiredQueued, failedCount);
                }));
    }

    public static String classifyErrorCode(Throwable ex) {
        if (ex instanceof StaleWorkerLeaseException) {
            return "WORKER_LEASE_FENCED";
        }
        if (ex instanceof GpuResourceLeaseService.StaleGpuLeaseException) {
            return "GPU_LEASE_FENCED";
        }
        if (ex instanceof ApiExceptions.ChecksumMismatchException) {
            return "ARTIFACT_CHECKSUM_MISMATCH";
        }
        if (ex instanceof ApiExceptions.InvalidStreamException) {
            return "INVALID_STREAM_INPUT";
        }
        if (ex instanceof ApiExceptions.ApiProblemException problem && problem.getErrorCode() != null) {
            return problem.getErrorCode();
        }
        if (ex instanceof TimeoutException || ex instanceof SocketTimeoutException
                || (ex != null && ex.getCause() instanceof SocketTimeoutException)) {
            return "INFERENCE_TIMEOUT";
        }
        if (ex instanceof ResourceAccessException) {
            return "INFERENCE_UNAVAILABLE";
        }
        return "ASYNC_INFERENCE_EXECUTION_ERROR";
    }

    private void bindWorkerFencingGucs(UUID leaseToken, long fencingGeneration) {
        entityManager.createNativeQuery(
                        "SELECT pg_catalog.set_config('somnisense.worker_lease_token', :leaseToken, true), "
                                + "pg_catalog.set_config('somnisense.fencing_generation', :fencingGeneration, true)")
                .setParameter("leaseToken", leaseToken.toString())
                .setParameter("fencingGeneration", Long.toString(fencingGeneration))
                .getSingleResult();
    }

    private void markSessionFailedIfNoRemainingWork(UUID sessionId) {
        if (sessionId == null) {
            return;
        }
        sessionRepository.findById(sessionId).ifPresent(session -> {
            if (session.getLifecycleStatus() != DomainEnums.SessionLifecycleStatus.READY
                    && session.getLifecycleStatus() != DomainEnums.SessionLifecycleStatus.ARCHIVED
                    && session.getLifecycleStatus() != DomainEnums.SessionLifecycleStatus.FAILED) {
                boolean hasActiveOrSucceeded = runRepository.existsBySession_SessionIdAndJobStatusIn(
                        sessionId,
                        List.of(
                                DomainEnums.JobStatus.QUEUED,
                                DomainEnums.JobStatus.LOADING_CHECKPOINTS,
                                DomainEnums.JobStatus.EXTRACTING_FEATURES,
                                DomainEnums.JobStatus.INFERRING,
                                DomainEnums.JobStatus.CALIBRATING,
                                DomainEnums.JobStatus.POSTPROCESSING,
                                DomainEnums.JobStatus.COMPLETED,
                                DomainEnums.JobStatus.ABSTAINED_FULL
                        )
                );
                if (!hasActiveOrSucceeded) {
                    session.setLifecycleStatus(DomainEnums.SessionLifecycleStatus.FAILED);
                    sessionRepository.save(session);
                }
            }
        });
    }

    private static UUID toUuid(Object value) {
        if (value instanceof UUID u) {
            return u;
        }
        return UUID.fromString(String.valueOf(value));
    }

    private static Instant toInstant(Object value) {
        if (value instanceof Instant instant) {
            return instant;
        }
        if (value instanceof Timestamp ts) {
            return ts.toInstant();
        }
        if (value instanceof java.time.OffsetDateTime odt) {
            return odt.toInstant();
        }
        return Instant.parse(String.valueOf(value));
    }
}
