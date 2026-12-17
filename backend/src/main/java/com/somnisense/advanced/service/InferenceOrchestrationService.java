package com.somnisense.advanced.service;

import com.somnisense.advanced.config.AppProperties;
import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.ModelVersionEntity;
import com.somnisense.advanced.domain.PredictedEventIntervalEntity;
import com.somnisense.advanced.domain.PredictionRunEntity;
import com.somnisense.advanced.domain.RecordingSessionEntity;
import com.somnisense.advanced.domain.SessionTenantMapEntity;
import com.somnisense.advanced.domain.SignalQualityAssessmentEntity;
import com.somnisense.advanced.domain.StreamAssetEntity;
import com.somnisense.advanced.domain.TenantEntity;
import com.somnisense.advanced.repository.ModelVersionRepository;
import com.somnisense.advanced.repository.PredictedEventIntervalRepository;
import com.somnisense.advanced.repository.PredictionRunRepository;
import com.somnisense.advanced.repository.RecordingSessionRepository;
import com.somnisense.advanced.repository.SessionTenantMapRepository;
import com.somnisense.advanced.repository.SignalQualityAssessmentRepository;
import com.somnisense.advanced.repository.StreamAssetRepository;
import com.somnisense.advanced.repository.TenantRepository;
import com.somnisense.advanced.security.DbContextHolder;
import com.somnisense.advanced.security.DbExecutionContext;
import com.somnisense.advanced.storage.BlobStoragePort;
import com.somnisense.advanced.web.ApiDtos;
import com.somnisense.advanced.web.ApiExceptions;
import com.somnisense.advanced.web.RequestCorrelation;
import com.somnisense.advanced.web.TelemetryLog;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import jakarta.persistence.PersistenceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.core.task.TaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class InferenceOrchestrationService implements InferenceProviderPort {

    private static final Logger log = LoggerFactory.getLogger(InferenceOrchestrationService.class);

    private static final double MAX_DURATION_SECONDS = 172_800.0;
    private static final double MIN_SYNC_SLOPE = 0.1;
    private static final double MAX_SYNC_SLOPE = 10.0;
    private static final double MAX_SYNC_INTERCEPT_ABS = 172_800.0;
    private static final long CANONICAL_AUDIO_SR_HZ = 4_000L;
    private static final long LONG_TIMELINE_COVERAGE_THRESHOLD_S = 1_800L;

    private static final Set<DomainEnums.JobStatus> ACTIVE_NON_TERMINAL_STATUSES = EnumSet.of(
            DomainEnums.JobStatus.QUEUED,
            DomainEnums.JobStatus.LOADING_CHECKPOINTS,
            DomainEnums.JobStatus.EXTRACTING_FEATURES,
            DomainEnums.JobStatus.INFERRING,
            DomainEnums.JobStatus.CALIBRATING,
            DomainEnums.JobStatus.POSTPROCESSING
    );

    private static final Set<DomainEnums.JobStatus> TERMINAL_JOB_STATUSES = EnumSet.of(
            DomainEnums.JobStatus.COMPLETED,
            DomainEnums.JobStatus.ABSTAINED_FULL,
            DomainEnums.JobStatus.FAILED
    );

    private static final Set<String> ALLOWED_QC_PROFILES = Set.of(
            "R6_Composite_Hardened6B",
            "R7_Composite_Plus_FloorJump120s",
            "R0_Phase6A_Rail01"
    );
    private static final int MAX_EXECUTOR_REJECTION_RETRIES = 8;

    private volatile OperationalMetrics operationalMetrics;

    private final RecordingSessionRepository sessionRepository;
    private final StreamAssetRepository streamAssetRepository;
    private final SignalQualityAssessmentRepository qcRepository;
    private final ModelVersionRepository modelVersionRepository;
    private final PredictionRunRepository runRepository;
    private final PredictedEventIntervalRepository eventRepository;
    private final BlobStoragePort blobStorage;
    private final StreamValidator streamValidator;
    private final FastApiInferenceClient fastApiClient;
    private final AuditService auditService;
    private final AppProperties appProperties;
    private final ObjectMapper objectMapper;
    private final TaskExecutor inferenceExecutor;
    private final TenantRepository tenantRepository;
    private final SessionTenantMapRepository sessionTenantMapRepository;
    public enum HeartbeatOwnershipState {
        CONFIRMED,
        UNCERTAIN,
        AUTHORITATIVELY_LOST
    }

    public enum StartupRecoveryStatus {
        NOT_STARTED,
        IN_PROGRESS,
        COMPLETED,
        RETRY_SCHEDULED,
        FAILED_EXHAUSTED
    }

    public record StartupRecoveryState(
            StartupRecoveryStatus status,
            int attempts,
            String lastErrorCode,
            Instant lastAttemptAt,
            Instant completedAt
    ) {
    }

    public record RecoveryPassResult(
            StartupRecoveryStatus status,
            int activeTenantsProcessed,
            boolean expiredGpuLeaseRecovered,
            int untouchedUnclaimedQueued,
            int requeuedExpiredQueued,
            int failedExpiredOrOrphanedRuns,
            String errorCode
    ) {
    }

    private final AtomicBoolean startupRecoveryCompleted = new AtomicBoolean(false);
    private final AtomicBoolean startupRecoveryObserved = new AtomicBoolean(false);
    private final Object startupRecoveryLock = new Object();
    private final AtomicReference<StartupRecoveryState> startupRecoveryState = new AtomicReference<>(
            new StartupRecoveryState(StartupRecoveryStatus.NOT_STARTED, 0, "NONE", null, null)
    );
    private final AtomicReference<ScheduledFuture<?>> pendingStartupRecoveryRetry = new AtomicReference<>();
    private final TransactionTemplate readTx;
    private final TransactionTemplate writeTx;
    private final Semaphore inferenceConcurrencyGuard = new Semaphore(1);
    private final ScheduledExecutorService heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "inference-lease-heartbeat");
        t.setDaemon(true);
        return t;
    });
    private volatile DurableInferenceQueueService durableQueueService;
    private volatile GpuResourceLeaseService gpuLeaseService;
    private volatile ApplicationEventPublisher applicationEventPublisher;
    private final ConcurrentHashMap<UUID, AtomicBoolean> pendingBusyReschedules = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, DelayedRetryWakeup> pendingDelayedRetryWakeups = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, TenantDrainSlot> tenantDrainSlots = new ConcurrentHashMap<>();
    private volatile long busyRetryBaseDelayMillis = 2_000L;
    private volatile long busyRetryMaxDelayMillis = 15_000L;
    private volatile long heartbeatIntervalMillis = Math.max(5L, GpuResourceLeaseService.DEFAULT_HEARTBEAT_INTERVAL.toSeconds()) * 1_000L;
    private volatile Duration workerLeaseDuration = GpuResourceLeaseService.DEFAULT_LEASE_DURATION;
    private volatile long heartbeatSafetyMarginMillis = 5_000L;
    private volatile int maxHeartbeatTransientRetriesPerTick = 3;
    private volatile long heartbeatTransientRetryDelayMillis = 250L;
    private volatile long startupRecoveryRetryBaseDelayMillis = 2_000L;
    private volatile long startupRecoveryRetryMaxDelayMillis = 30_000L;
    private volatile int maxStartupRecoveryAttempts = 5;

    private static final class DelayedRetryWakeup {
        ScheduledFuture<?> future;
        long targetMonoNanos;
    }

    private static final class TenantDrainSlot {
        boolean taskQueued;
        boolean draining;
        boolean rerunRequested;
        int pendingBusyAttempt;
        int consecutiveExecutorRejections;
    }

    public InferenceOrchestrationService(
            RecordingSessionRepository sessionRepository,
            StreamAssetRepository streamAssetRepository,
            SignalQualityAssessmentRepository qcRepository,
            ModelVersionRepository modelVersionRepository,
            PredictionRunRepository runRepository,
            PredictedEventIntervalRepository eventRepository,
            BlobStoragePort blobStorage,
            StreamValidator streamValidator,
            FastApiInferenceClient fastApiClient,
            AuditService auditService,
            AppProperties appProperties,
            ObjectMapper objectMapper,
            @Qualifier("inferenceExecutor") TaskExecutor inferenceExecutor,
            PlatformTransactionManager txManager,
            ObjectProvider<TenantRepository> tenantRepositoryProvider,
            ObjectProvider<SessionTenantMapRepository> sessionTenantMapRepositoryProvider
    ) {
        this.sessionRepository = sessionRepository;
        this.streamAssetRepository = streamAssetRepository;
        this.qcRepository = qcRepository;
        this.modelVersionRepository = modelVersionRepository;
        this.runRepository = runRepository;
        this.eventRepository = eventRepository;
        this.blobStorage = blobStorage;
        this.streamValidator = streamValidator;
        this.fastApiClient = fastApiClient;
        this.auditService = auditService;
        this.appProperties = appProperties;
        this.objectMapper = objectMapper;
        this.inferenceExecutor = inferenceExecutor;
        this.tenantRepository = tenantRepositoryProvider != null ? tenantRepositoryProvider.getIfAvailable() : null;
        this.sessionTenantMapRepository = sessionTenantMapRepositoryProvider != null ? sessionTenantMapRepositoryProvider.getIfAvailable() : null;
        this.readTx = new TransactionTemplate(txManager);
        this.readTx.setReadOnly(true);
        this.writeTx = new TransactionTemplate(txManager);
    }

    @Autowired(required = false)
    public void setDurableQueueService(DurableInferenceQueueService durableQueueService) {
        this.durableQueueService = durableQueueService;
    }

    @Autowired(required = false)
    public void setGpuLeaseService(GpuResourceLeaseService gpuLeaseService) {
        this.gpuLeaseService = gpuLeaseService;
    }

    @Autowired(required = false)
    public void setOperationalMetrics(OperationalMetrics operationalMetrics) {
        this.operationalMetrics = operationalMetrics;
    }

    @Autowired(required = false)
    public void setApplicationEventPublisher(ApplicationEventPublisher applicationEventPublisher) {
        this.applicationEventPublisher = applicationEventPublisher;
    }

    public void setHeartbeatPolicyForTesting(
            Duration heartbeatInterval,
            Duration leaseDuration,
            Duration safetyMargin,
            int maxTransientRetriesPerTick,
            Duration transientRetryDelay
    ) {
        this.heartbeatIntervalMillis = Math.max(20L, heartbeatInterval != null ? heartbeatInterval.toMillis() : 20_000L);
        this.workerLeaseDuration = leaseDuration != null && leaseDuration.toMillis() >= 200L
                ? leaseDuration
                : GpuResourceLeaseService.DEFAULT_LEASE_DURATION;
        this.heartbeatSafetyMarginMillis = Math.max(50L, safetyMargin != null ? safetyMargin.toMillis() : 5_000L);
        this.maxHeartbeatTransientRetriesPerTick = Math.max(0, maxTransientRetriesPerTick);
        this.heartbeatTransientRetryDelayMillis = Math.max(10L, transientRetryDelay != null ? transientRetryDelay.toMillis() : 250L);
    }

    public void setStartupRecoveryPolicyForTesting(
            Duration retryBaseDelay,
            Duration retryMaxDelay,
            int maxAttempts
    ) {
        this.startupRecoveryRetryBaseDelayMillis = Math.max(25L, retryBaseDelay != null ? retryBaseDelay.toMillis() : 2_000L);
        this.startupRecoveryRetryMaxDelayMillis = Math.max(
                this.startupRecoveryRetryBaseDelayMillis,
                retryMaxDelay != null ? retryMaxDelay.toMillis() : 30_000L
        );
        this.maxStartupRecoveryAttempts = Math.max(1, maxAttempts);
    }

    public StartupRecoveryState getStartupRecoveryState() {
        return startupRecoveryState.get();
    }

    @jakarta.annotation.PreDestroy
    public void shutdownHeartbeatScheduler() {
        ScheduledFuture<?> retryFuture = pendingStartupRecoveryRetry.getAndSet(null);
        if (retryFuture != null) {
            retryFuture.cancel(false);
        }
        heartbeatScheduler.shutdownNow();
    }

    @EventListener
    public void guardReadinessOnAvailabilityChange(AvailabilityChangeEvent<ReadinessState> event) {
        if (event != null
                && event.getState() == ReadinessState.ACCEPTING_TRAFFIC
                && startupRecoveryObserved.get()
                && !startupRecoveryCompleted.get()
                && applicationEventPublisher != null) {
            AvailabilityChangeEvent.publish(applicationEventPublisher, this, ReadinessState.REFUSING_TRAFFIC);
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recoverOrphanedRunsOnStartup() {
        synchronized (startupRecoveryLock) {
            startupRecoveryObserved.set(true);
            if (startupRecoveryCompleted.get()) {
                throw new IllegalStateException("Startup orphan recovery has already executed and cannot be re-invoked post-startup.");
            }
            runStartupRecoveryAttemptLocked(0);
        }
    }

    /**
     * Thread-safe, idempotent orphan recovery pass safe for repeated invocation without duplicate audits or result edits.
     */
    public RecoveryPassResult executeIdempotentRecoveryPass() {
        synchronized (startupRecoveryLock) {
            if (!startupRecoveryCompleted.get()) {
                return runStartupRecoveryAttemptLocked(0);
            }
            try {
                return performTenantScopedRecoveryPass();
            } catch (RuntimeException ex) {
                String boundedCode = isTransientDatabaseFailure(ex)
                        ? "STARTUP_RECOVERY_DB_TRANSIENT"
                        : "STARTUP_RECOVERY_FAILED";
                TelemetryLog.warn(log, "QUEUE_STARTUP_RECOVERY_FAILED", "error", boundedCode);
                return new RecoveryPassResult(
                        StartupRecoveryStatus.FAILED_EXHAUSTED,
                        0,
                        false,
                        0,
                        0,
                        0,
                        boundedCode
                );
            }
        }
    }

    private RecoveryPassResult runStartupRecoveryAttemptLocked(int attemptIndex) {
        int attemptNumber = attemptIndex + 1;
        Instant attemptAt = Instant.now();
        startupRecoveryState.set(new StartupRecoveryState(
                StartupRecoveryStatus.IN_PROGRESS,
                attemptNumber,
                "NONE",
                attemptAt,
                startupRecoveryState.get().completedAt()
        ));
        try {
            RecoveryPassResult counts = performTenantScopedRecoveryPass();
            Instant doneAt = Instant.now();
            startupRecoveryCompleted.set(true);
            ScheduledFuture<?> existing = pendingStartupRecoveryRetry.getAndSet(null);
            if (existing != null) {
                existing.cancel(false);
            }
            startupRecoveryState.set(new StartupRecoveryState(
                    StartupRecoveryStatus.COMPLETED,
                    attemptNumber,
                    "NONE",
                    attemptAt,
                    doneAt
            ));
            publishReadiness(ReadinessState.ACCEPTING_TRAFFIC);
            return new RecoveryPassResult(
                    StartupRecoveryStatus.COMPLETED,
                    counts.activeTenantsProcessed(),
                    counts.expiredGpuLeaseRecovered(),
                    counts.untouchedUnclaimedQueued(),
                    counts.requeuedExpiredQueued(),
                    counts.failedExpiredOrOrphanedRuns(),
                    "NONE"
            );
        } catch (RuntimeException ex) {
            publishReadiness(ReadinessState.REFUSING_TRAFFIC);
            boolean transientDb = isTransientDatabaseFailure(ex);
            String boundedCode = transientDb ? "STARTUP_RECOVERY_DB_TRANSIENT" : "STARTUP_RECOVERY_FAILED";
            if (transientDb && attemptNumber < maxStartupRecoveryAttempts && !heartbeatScheduler.isShutdown()) {
                long delayMs = computeBoundedStartupRecoveryDelayMillis(attemptIndex);
                startupRecoveryState.set(new StartupRecoveryState(
                        StartupRecoveryStatus.RETRY_SCHEDULED,
                        attemptNumber,
                        boundedCode,
                        attemptAt,
                        null
                ));
                TelemetryLog.warn(log, "QUEUE_STARTUP_RECOVERY_DEFERRED", "retrying", boundedCode);
                scheduleStartupRecoveryRetryLocked(attemptIndex + 1, delayMs);
                return new RecoveryPassResult(
                        StartupRecoveryStatus.RETRY_SCHEDULED,
                        0,
                        false,
                        0,
                        0,
                        0,
                        boundedCode
                );
            }
            String exhaustedCode = transientDb ? "STARTUP_RECOVERY_EXHAUSTED" : "STARTUP_RECOVERY_FAILED";
            startupRecoveryState.set(new StartupRecoveryState(
                    StartupRecoveryStatus.FAILED_EXHAUSTED,
                    attemptNumber,
                    exhaustedCode,
                    attemptAt,
                    null
            ));
            TelemetryLog.warn(log, "QUEUE_STARTUP_RECOVERY_FAILED", "error", exhaustedCode);
            return new RecoveryPassResult(
                    StartupRecoveryStatus.FAILED_EXHAUSTED,
                    0,
                    false,
                    0,
                    0,
                    0,
                    exhaustedCode
            );
        }
    }

    private void scheduleStartupRecoveryRetryLocked(int nextAttemptIndex, long delayMs) {
        if (heartbeatScheduler.isShutdown()) {
            return;
        }
        ScheduledFuture<?> prior = pendingStartupRecoveryRetry.getAndSet(null);
        if (prior != null && !prior.isDone()) {
            prior.cancel(false);
        }
        try {
            final AtomicReference<ScheduledFuture<?>> scheduledRef = new AtomicReference<>();
            ScheduledFuture<?> scheduled = heartbeatScheduler.schedule(() -> {
                synchronized (startupRecoveryLock) {
                    if (pendingStartupRecoveryRetry.get() == scheduledRef.get()) {
                        pendingStartupRecoveryRetry.set(null);
                    }
                    if (heartbeatScheduler.isShutdown() || startupRecoveryCompleted.get()) {
                        return;
                    }
                    runStartupRecoveryAttemptLocked(nextAttemptIndex);
                }
            }, delayMs, TimeUnit.MILLISECONDS);
            pendingStartupRecoveryRetry.set(scheduled);
            scheduledRef.set(scheduled);
        } catch (RejectedExecutionException ignored) {
            // Shutdown racing with retry scheduling leaves readiness REFUSING_TRAFFIC cleanly.
        }
    }

    private long computeBoundedStartupRecoveryDelayMillis(int attemptIndex) {
        int shift = Math.min(Math.max(0, attemptIndex), 10);
        long base = Math.max(25L, startupRecoveryRetryBaseDelayMillis);
        long max = Math.max(base, startupRecoveryRetryMaxDelayMillis);
        return Math.min(max, base * (1L << shift));
    }

    private void publishReadiness(ReadinessState state) {
        if (applicationEventPublisher != null && state != null) {
            AvailabilityChangeEvent.publish(applicationEventPublisher, this, state);
        }
    }

    private RecoveryPassResult performTenantScopedRecoveryPass() {
        if (durableQueueService != null) {
            boolean gpuRecovered = false;
            if (gpuLeaseService != null) {
                gpuRecovered = gpuLeaseService.recoverExpiredGpuLease();
            }
            List<UUID> activeTenants = durableQueueService.discoverActiveTenants();
            int totalUntouchedQueued = 0;
            int totalRequeued = 0;
            int totalFailed = 0;
            for (UUID tenantId : activeTenants) {
                DurableInferenceQueueService.RecoverySummary summary = durableQueueService.recoverTenantRuns(tenantId);
                totalUntouchedQueued += summary.untouchedUnclaimedQueued();
                totalRequeued += summary.requeuedExpiredQueued();
                totalFailed += summary.failedExpiredOrOrphanedRuns();
                if (summary.requeuedExpiredQueued() > 0 || summary.failedExpiredOrOrphanedRuns() > 0) {
                    TelemetryLog.warn(log, "QUEUE_STARTUP_RECOVERY", "success", "");
                }
                if (appProperties.inference() != null
                        && appProperties.inference().enabled()
                        && ((summary.untouchedUnclaimedQueued() + summary.requeuedExpiredQueued()) > 0
                                || durableQueueService.findNextDelayedRetryWait(tenantId).isPresent())) {
                    dispatchCoalescedTenantDrain(tenantId, true, 0);
                }
            }
            return new RecoveryPassResult(
                    StartupRecoveryStatus.COMPLETED,
                    activeTenants.size(),
                    gpuRecovered,
                    totalUntouchedQueued,
                    totalRequeued,
                    totalFailed,
                    "NONE"
            );
        }
        Authentication recoveryAuth = new UsernamePasswordAuthenticationToken(
                "system_recovery",
                "n/a",
                List.of(new SimpleGrantedAuthority("ROLE_system_recovery"))
        );
        List<UUID> activeTenantIds = DbContextHolder.runWithContext(
                DbExecutionContext.systemRecovery(null),
                () -> readTx.execute(status -> {
                    if (tenantRepository == null) {
                        return List.of(IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID);
                    }
                    return tenantRepository.findAllByOrderByCreatedAtAsc().stream()
                            .filter(t -> t.getTenantStatus() == DomainEnums.TenantStatus.ACTIVE)
                            .map(TenantEntity::getTenantId)
                            .toList();
                })
        );
        if (activeTenantIds == null) {
            return new RecoveryPassResult(StartupRecoveryStatus.COMPLETED, 0, false, 0, 0, 0, "NONE");
        }
        int totalFailed = 0;
        for (UUID tenantId : activeTenantIds) {
            int recoveredForTenant = DbContextHolder.runWithContext(
                    DbExecutionContext.systemRecovery(tenantId),
                    () -> writeTx.execute(status -> {
                        List<PredictionRunEntity> orphans = runRepository.findAllByJobStatusIn(ACTIVE_NON_TERMINAL_STATUSES);
                        for (PredictionRunEntity run : orphans) {
                            run.markFailed("ORPHANED_BY_RESTART");
                            runRepository.save(run);
                        }
                        if (!orphans.isEmpty()) {
                            auditService.record(
                                    recoveryAuth,
                                    "STARTUP_ORPHAN_RUN_RECOVERY",
                                    "tenant:" + tenantId + ":count=" + orphans.size(),
                                    DomainEnums.AuditOutcome.ALLOW
                            );
                            TelemetryLog.warn(log, "QUEUE_ORPHAN_RECOVERY", "success", "ORPHANED_BY_RESTART");
                        }
                        return orphans.size();
                    })
            );
            totalFailed += recoveredForTenant;
        }
        return new RecoveryPassResult(
                StartupRecoveryStatus.COMPLETED,
                activeTenantIds.size(),
                false,
                0,
                0,
                totalFailed,
                "NONE"
        );
    }

    @Override
    public void dispatchRunForSession(UUID sessionId) {
        if (!appProperties.inference().enabled()) {
            throw new ApiExceptions.InferenceNotReadyException(
                    "FastAPI runtime inference execution is disabled."
            );
        }
        throw new ApiExceptions.InvalidRequestException(
                "USE_AUTHENTICATED_ENQUEUE_RUN",
                "Use enqueueRun(sessionId, request, authentication) for prediction dispatch."
        );
    }

    public ApiDtos.QualityAssessmentResponse triggerQualityCheck(
            UUID sessionId,
            ApiDtos.QualityCheckRequest request,
            Authentication auth
    ) {
        if (!appProperties.inference().enabled()) {
            auditService.recordIndependent(auth, "QUALITY_AUDIT_DISABLED", "session:" + sessionId, DomainEnums.AuditOutcome.ERROR);
            throw new ApiExceptions.InferenceNotReadyException("FastAPI quality/inference service is disabled.");
        }
        String profile = normalizeQcProfile(request != null ? request.qcRuleProfile() : null);

        record QualityReadSnapshot(
                SessionEligibilitySnapshot eligibility,
                double slope,
                double intercept,
                DomainEnums.CohortOrigin cohortOrigin,
                DomainEnums.SyncContract syncContract,
                StreamAssetRef audio,
                StreamAssetRef spo2
        ) {}
        QualityReadSnapshot input = readTx.execute(status -> {
            RecordingSessionEntity session = sessionRepository.findWithPatientBySessionId(sessionId)
                    .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("SESSION_NOT_FOUND", "Recording session not found."));
            Map<DomainEnums.StreamKind, StreamAssetEntity> assets = streamAssetRepository
                    .findAllBySession_SessionIdOrderByCreatedAtAsc(sessionId)
                    .stream()
                    .collect(Collectors.toMap(StreamAssetEntity::getStreamKind, Function.identity(), (a, b) -> b));
            StreamAssetEntity audio = assets.get(DomainEnums.StreamKind.RAW_AUDIO_WAV);
            StreamAssetEntity spo2 = assets.get(DomainEnums.StreamKind.SPO2_1HZ_CSV);
            double slope = session.getSyncSlope() != null ? session.getSyncSlope() : 1.0;
            double intercept = session.getSyncInterceptS() != null ? session.getSyncInterceptS() : 0.0;
            return new QualityReadSnapshot(
                    SessionEligibilitySnapshot.from(session),
                    slope,
                    intercept,
                    session.getPatient().getCohortOrigin(),
                    session.getSyncContract(),
                    toAssetRef(audio),
                    toAssetRef(spo2)
            );
        });

        requireEligibleOutsideTx(input.eligibility(), "QUALITY_AUDIT", sessionId, auth);
        if (input.audio() == null && input.spo2() == null) {
            throw new ApiExceptions.InvalidRequestException("NO_SENSOR_ASSETS", "Session has neither audio WAV nor SpO2 CSV.");
        }
        verifyAndEnforceAudioAdmissionBudget(
                input.audio(),
                input.spo2(),
                input.slope(),
                input.intercept(),
                auth,
                "QUALITY_AUDIT",
                "QUALITY_AUDIT_CHECKSUM_FAIL",
                sessionId
        );

        FastApiInferenceClient.FastApiQualityAuditResponse upstream = fastApiClient.qualityAudit(
                new FastApiInferenceClient.FastApiQualityAuditRequest(
                        sessionId,
                        input.audio() != null ? input.audio().storageKey() : null,
                        input.audio() != null ? input.audio().sha256Hex() : null,
                        input.spo2() != null ? input.spo2().storageKey() : null,
                        input.spo2() != null ? input.spo2().sha256Hex() : null,
                        input.slope(),
                        input.intercept(),
                        profile
                )
        );

        String quantilesJson = serializeJson(upstream.feature_quantiles(), "{}");
        try {
            return writeTx.execute(status -> {
                RecordingSessionEntity lockedSession = sessionRepository.findLockedBySessionId(sessionId)
                        .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("SESSION_NOT_FOUND", "Recording session not found."));
                Optional<EligibilityReject> reject = checkEligibility(SessionEligibilitySnapshot.from(lockedSession), "QUALITY_AUDIT");
                if (reject.isPresent()) {
                    throw new InternalDenySignal(reject.get().auditAction(), "session:" + sessionId, reject.get().exception());
                }
                if (lockedSession.getLifecycleStatus() == DomainEnums.SessionLifecycleStatus.CREATED
                        || lockedSession.getLifecycleStatus() == DomainEnums.SessionLifecycleStatus.UPLOADING
                        || lockedSession.getLifecycleStatus() == DomainEnums.SessionLifecycleStatus.STREAM_VALIDATED) {
                    lockedSession.setLifecycleStatus(DomainEnums.SessionLifecycleStatus.SYNC_AUDITED);
                    sessionRepository.save(lockedSession);
                }
                SignalQualityAssessmentEntity qc = qcRepository.save(new SignalQualityAssessmentEntity(
                        lockedSession,
                        upstream.qc_schema_version(),
                        (float) upstream.valid_audio_pct(),
                        (float) upstream.valid_spo2_pct(),
                        (float) upstream.clipped_masked_pct(),
                        quantilesJson
                ));
                auditService.record(auth, "QUALITY_AUDIT_RUN", "session:" + sessionId, DomainEnums.AuditOutcome.ALLOW);
                return toQualityResponse(qc, sessionId, lockedSession.getPatient().getCohortOrigin(), lockedSession.getSyncContract());
            });
        } catch (InternalDenySignal sig) {
            auditService.recordIndependent(auth, sig.auditAction, sig.targetResource, DomainEnums.AuditOutcome.DENY);
            throw sig.problem;
        }
    }

    public List<ApiDtos.QualityAssessmentResponse> listQualityAssessments(UUID sessionId, Authentication auth) {
        record QcListSnapshot(
                DomainEnums.CohortOrigin cohortOrigin,
                DomainEnums.SyncContract syncContract,
                List<SignalQualityAssessmentEntity> items
        ) {}
        QcListSnapshot snap = readTx.execute(status -> {
            RecordingSessionEntity session = sessionRepository.findWithPatientBySessionId(sessionId)
                    .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("SESSION_NOT_FOUND", "Recording session not found."));
            List<SignalQualityAssessmentEntity> items = qcRepository.findAllBySession_SessionIdOrderByAssessedAtDescQcIdDesc(sessionId);
            return new QcListSnapshot(session.getPatient().getCohortOrigin(), session.getSyncContract(), items);
        });
        auditService.recordIndependent(auth, "QUALITY_AUDIT_LIST", "session:" + sessionId, DomainEnums.AuditOutcome.ALLOW);
        return snap.items().stream()
                .map(q -> toQualityResponse(q, sessionId, snap.cohortOrigin(), snap.syncContract()))
                .toList();
    }

    public ApiDtos.PredictionRunResponse enqueueRun(
            UUID sessionId,
            ApiDtos.CreateRunRequest request,
            Authentication auth
    ) {
        if (!appProperties.inference().enabled()) {
            auditService.recordIndependent(auth, "RUN_DISPATCH_DEFERRED", "session:" + sessionId, DomainEnums.AuditOutcome.ERROR);
            throw new ApiExceptions.InferenceNotReadyException(
                    "FastAPI runtime inference execution is disabled."
            );
        }

        DomainEnums.OperatingRegime regime = request != null && request.operatingRegime() != null
                ? request.operatingRegime()
                : DomainEnums.OperatingRegime.MAXF1;
        DomainEnums.CalibrationStatus calStatus = request != null && request.calibrationMode() != null
                ? request.calibrationMode()
                : DomainEnums.CalibrationStatus.CALIBRATED_TRAIN_ONLY;
        String qcProfile = normalizeQcProfile(request != null ? request.qcRuleProfile() : null);
        boolean applyQcRules = request == null || request.applyQualitySafetyRules() == null || request.applyQualitySafetyRules();
        String requestedTag = request != null ? request.modelTag() : null;

        record EnqueueReadSnapshot(
                SessionEligibilitySnapshot eligibility,
                double syncSlope,
                double syncInterceptS,
                StreamAssetRef audio,
                StreamAssetRef spo2,
                UUID latestQcId
        ) {}
        EnqueueReadSnapshot snapshot = readTx.execute(status -> {
            RecordingSessionEntity sCheck = sessionRepository.findById(sessionId)
                    .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("SESSION_NOT_FOUND", "Recording session not found."));
            Map<DomainEnums.StreamKind, StreamAssetEntity> assets = streamAssetRepository
                    .findAllBySession_SessionIdOrderByCreatedAtAsc(sessionId)
                    .stream()
                    .collect(Collectors.toMap(StreamAssetEntity::getStreamKind, Function.identity(), (a, b) -> b));
            StreamAssetEntity audio = assets.get(DomainEnums.StreamKind.RAW_AUDIO_WAV);
            StreamAssetEntity spo2 = assets.get(DomainEnums.StreamKind.SPO2_1HZ_CSV);
            UUID latestQcId = qcRepository.findFirstBySession_SessionIdOrderByAssessedAtDescQcIdDesc(sessionId)
                    .map(SignalQualityAssessmentEntity::getQcId)
                    .orElse(null);
            double slope = sCheck.getSyncSlope() != null ? sCheck.getSyncSlope() : 1.0;
            double intercept = sCheck.getSyncInterceptS() != null ? sCheck.getSyncInterceptS() : 0.0;
            return new EnqueueReadSnapshot(
                    SessionEligibilitySnapshot.from(sCheck),
                    slope,
                    intercept,
                    toAssetRef(audio),
                    toAssetRef(spo2),
                    latestQcId
            );
        });

        requireEligibleOutsideTx(snapshot.eligibility(), "RUN_ENQUEUE", sessionId, auth);
        if (snapshot.audio() == null && snapshot.spo2() == null) {
            throw new ApiExceptions.InvalidRequestException("NO_SENSOR_ASSETS", "Session has neither audio WAV nor SpO2 CSV.");
        }
        if (snapshot.latestQcId() == null) {
            auditService.recordIndependent(auth, "RUN_ENQUEUE_NO_QC", "session:" + sessionId, DomainEnums.AuditOutcome.DENY);
            throw new ApiExceptions.ConflictException(
                    "QUALITY_ASSESSMENT_REQUIRED",
                    "Signal quality assessment must be completed before initiating AI inference."
            );
        }

        // Verify SHA-256 digests and audio admission budget strictly OUTSIDE any database transaction
        verifyAndEnforceAudioAdmissionBudget(
                snapshot.audio(),
                snapshot.spo2(),
                snapshot.syncSlope(),
                snapshot.syncInterceptS(),
                auth,
                "RUN_ENQUEUE",
                "RUN_ENQUEUE_CHECKSUM_FAIL",
                sessionId
        );

        record QueuedContext(
                UUID runId,
                UUID tenantId,
                ApiDtos.PredictionRunResponse response,
                String patientPseudonym,
                DomainEnums.CohortOrigin cohortOrigin,
                DomainEnums.SyncContract syncContract,
                double syncSlope,
                double syncInterceptS,
                String modelTag,
                String bundleSha256,
                String calibratorSha256
        ) {}

        QueuedContext ctx;
        try {
            ctx = writeTx.execute(status -> {
                RecordingSessionEntity lockedSession = sessionRepository.findLockedBySessionId(sessionId)
                        .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("SESSION_NOT_FOUND", "Recording session not found."));

                Optional<EligibilityReject> reject = checkEligibility(SessionEligibilitySnapshot.from(lockedSession), "RUN_ENQUEUE");
                if (reject.isPresent()) {
                    throw new InternalDenySignal(reject.get().auditAction(), "session:" + sessionId, reject.get().exception());
                }
                if (runRepository.existsBySession_SessionIdAndJobStatusIn(sessionId, ACTIVE_NON_TERMINAL_STATUSES)) {
                    throw new ApiExceptions.ConflictException(
                            "RUN_ALREADY_IN_PROGRESS",
                            "An active inference run is already queued or running for this session."
                    );
                }
                SignalQualityAssessmentEntity latestQc = qcRepository
                        .findFirstBySession_SessionIdOrderByAssessedAtDescQcIdDesc(sessionId)
                        .orElseThrow(() -> new InternalDenySignal(
                                "RUN_ENQUEUE_NO_QC",
                                "session:" + sessionId,
                                new ApiExceptions.ConflictException(
                                        "QUALITY_ASSESSMENT_REQUIRED",
                                        "Signal quality assessment must be completed before initiating AI inference."
                                )
                        ));

                ModelVersionEntity modelVersion = resolveActiveModelVersion(requestedTag);
                String initialCalSha = calStatus == DomainEnums.CalibrationStatus.CALIBRATED_TRAIN_ONLY
                        ? modelVersion.getCalibratorSha256()
                        : null;
                PredictionRunEntity newRun = new PredictionRunEntity(
                        lockedSession,
                        modelVersion,
                        DomainEnums.JobStatus.QUEUED,
                        calStatus,
                        lockedSession.getSyncContract(),
                        regime,
                        qcProfile,
                        applyQcRules,
                        initialCalSha,
                        "{}"
                );
                newRun.setQualityAssessmentId(latestQc.getQcId());
                PredictionRunEntity savedRun = runRepository.saveAndFlush(newRun);
                auditService.record(auth, "RUN_ENQUEUED", "run:" + savedRun.getRunId(), DomainEnums.AuditOutcome.ALLOW);
                DomainEnums.CohortOrigin cohort = lockedSession.getPatient().getCohortOrigin();
                UUID sessionTenantId = lockedSession.getTenantId();
                if (sessionTenantId == null && sessionTenantMapRepository != null) {
                    sessionTenantId = sessionTenantMapRepository.findById(sessionId)
                            .map(SessionTenantMapEntity::getTenantId)
                            .orElse(null);
                }
                if (sessionTenantId == null) {
                    sessionTenantId = IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID;
                }
                return new QueuedContext(
                        savedRun.getRunId(),
                        sessionTenantId,
                        toRunResponse(savedRun, modelVersion.getModelTag(), modelVersion.getBundleSha256(), cohort),
                        lockedSession.getPatient().getPatientPseudonym(),
                        cohort,
                        lockedSession.getSyncContract(),
                        lockedSession.getSyncSlope() != null ? lockedSession.getSyncSlope() : 1.0,
                        lockedSession.getSyncInterceptS() != null ? lockedSession.getSyncInterceptS() : 0.0,
                        modelVersion.getModelTag(),
                        modelVersion.getBundleSha256(),
                        modelVersion.getCalibratorSha256()
                );
            });
        } catch (InternalDenySignal sig) {
            auditService.recordIndependent(auth, sig.auditAction, sig.targetResource, DomainEnums.AuditOutcome.DENY);
            throw sig.problem;
        } catch (DataIntegrityViolationException ex) {
            if (isActiveRunConstraintViolation(ex)) {
                throw new ApiExceptions.ConflictException(
                        "RUN_ALREADY_IN_PROGRESS",
                        "An active inference run is already queued or running for this session."
                );
            }
            throw ex;
        }

        UUID runId = ctx.runId();
        String outputNpzUri = "sessions/" + sessionId + "/runs/" + runId + ".npz";
        if (durableQueueService != null) {
            dispatchCoalescedTenantDrain(ctx.tenantId(), true, 0);
        } else {
            try {
                inferenceExecutor.execute(() -> executeRunAsync(
                        ctx.tenantId(),
                        runId,
                        sessionId,
                        ctx.patientPseudonym(),
                        ctx.cohortOrigin(),
                        ctx.syncContract(),
                        ctx.syncSlope(),
                        ctx.syncInterceptS(),
                        ctx.modelTag(),
                        ctx.bundleSha256(),
                        ctx.calibratorSha256(),
                        qcProfile,
                        applyQcRules,
                        regime,
                        calStatus,
                        outputNpzUri,
                        snapshot.audio(),
                        snapshot.spo2()
                ));
            } catch (TaskRejectedException ex) {
                markRunFailed(runId, "EXECUTOR_QUEUE_FULL");
                throw new ApiExceptions.UpstreamInferenceException(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "EXECUTOR_QUEUE_FULL",
                        "Inference execution queue is saturated; please retry shortly."
                );
            }
        }

        return ctx.response();
    }

    public void setBusyRetryBackoffMillis(long baseDelayMillis, long maxDelayMillis) {
        this.busyRetryBaseDelayMillis = Math.max(25L, baseDelayMillis);
        this.busyRetryMaxDelayMillis = Math.max(this.busyRetryBaseDelayMillis, maxDelayMillis);
    }

    public void drainTenantQueue(UUID tenantId) {
        drainTenantQueueInternal(tenantId, 0, false);
    }

    private void dispatchCoalescedTenantDrain(UUID tenantId, boolean resetBusyAttempt, int requestedBusyAttempt) {
        if (durableQueueService == null || tenantId == null) {
            return;
        }
        TenantDrainSlot slot = tenantDrainSlots.computeIfAbsent(tenantId, k -> new TenantDrainSlot());
        final int attemptToSubmit;
        synchronized (slot) {
            if (resetBusyAttempt) {
                slot.pendingBusyAttempt = 0;
                slot.consecutiveExecutorRejections = 0;
            } else {
                slot.pendingBusyAttempt = Math.max(slot.pendingBusyAttempt, Math.max(0, requestedBusyAttempt));
            }
            if (slot.taskQueued || slot.draining) {
                slot.rerunRequested = true;
                TelemetryLog.info(log, "QUEUE_DISPATCH_COALESCED", "coalesced", "", 0L);
                return;
            }
            slot.taskQueued = true;
            slot.rerunRequested = false;
            attemptToSubmit = slot.pendingBusyAttempt;
        }
        try {
            inferenceExecutor.execute(() -> drainTenantQueueInternal(tenantId, attemptToSubmit, true));
        } catch (RejectedExecutionException ex) {
            final int rejectionAttempt;
            final int backoffAttempt;
            synchronized (slot) {
                slot.taskQueued = false;
                slot.rerunRequested = false;
                rejectionAttempt = slot.consecutiveExecutorRejections;
                if (rejectionAttempt < MAX_EXECUTOR_REJECTION_RETRIES) {
                    slot.consecutiveExecutorRejections = rejectionAttempt + 1;
                }
                backoffAttempt = Math.max(rejectionAttempt, slot.pendingBusyAttempt);
            }
            if (heartbeatScheduler.isShutdown() || isExecutorShuttingDown()) {
                TelemetryLog.warn(log, "QUEUE_DISPATCH_DEFERRED", "deferred", "EXECUTOR_SHUTDOWN_DEFERRED");
                return;
            }
            if (rejectionAttempt >= MAX_EXECUTOR_REJECTION_RETRIES) {
                TelemetryLog.warn(log, "QUEUE_DISPATCH_DEFERRED", "deferred", "EXECUTOR_REJECTION_CAP_REACHED");
                return;
            }
            TelemetryLog.warn(log, "QUEUE_DISPATCH_DEFERRED", "deferred", "EXECUTOR_QUEUE_SATURATED");
            scheduleBoundedBusyReschedule(tenantId, backoffAttempt);
        } catch (Throwable unexpected) {
            synchronized (slot) {
                slot.taskQueued = false;
            }
            throw unexpected;
        }
    }

    private boolean isExecutorShuttingDown() {
        if (inferenceExecutor instanceof org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor tpe) {
            try {
                var pool = tpe.getThreadPoolExecutor();
                return pool.isShutdown() || pool.isTerminating() || pool.isTerminated();
            } catch (IllegalStateException ex) {
                return false;
            }
        }
        return false;
    }

    private void drainTenantQueueInternal(UUID tenantId, int busyAttempt, boolean clearTaskQueuedFlag) {
        if (durableQueueService == null || tenantId == null) {
            return;
        }
        TenantDrainSlot slot = tenantDrainSlots.computeIfAbsent(tenantId, k -> new TenantDrainSlot());
        boolean guardAcquired = false;
        boolean exitedCleanly = false;
        int currentBusyAttempt = Math.max(0, busyAttempt);
        try {
            inferenceConcurrencyGuard.acquire();
            guardAcquired = true;
            synchronized (slot) {
                if (clearTaskQueuedFlag) {
                    slot.taskQueued = false;
                    currentBusyAttempt = Math.max(currentBusyAttempt, slot.pendingBusyAttempt);
                }
                slot.draining = true;
                slot.rerunRequested = false;
                slot.pendingBusyAttempt = 0;
                slot.consecutiveExecutorRejections = 0;
            }
            String workerId = "backend-worker-" + ProcessHandle.current().pid();
            Duration leaseDuration = this.workerLeaseDuration;
            while (!Thread.currentThread().isInterrupted()) {
                if (!durableQueueService.hasClaimableQueuedRuns(tenantId)) {
                    durableQueueService.findNextDelayedRetryWait(tenantId)
                            .ifPresent(wait -> scheduleDelayedRetryWakeup(tenantId, wait));
                    synchronized (slot) {
                        if (slot.rerunRequested) {
                            slot.rerunRequested = false;
                            currentBusyAttempt = 0;
                            continue;
                        }
                        slot.draining = false;
                        exitedCleanly = true;
                    }
                    break;
                }

                GpuResourceLeaseService.GpuLeaseHandle gpuLease = null;
                long leaseBaselineNanos = System.nanoTime();
                if (gpuLeaseService != null) {
                    String gpuOwner = workerId + ":tenant:" + tenantId;
                    Optional<GpuResourceLeaseService.GpuLeaseHandle> maybeGpu =
                            gpuLeaseService.tryAcquire(tenantId, gpuOwner, leaseDuration);
                    if (maybeGpu.isEmpty()) {
                        TelemetryLog.info(log, "QUEUE_DEFERRED", "deferred", "GPU_LEASE_BUSY", 0L);
                        exitBusyAndScheduleReschedule(slot, tenantId, currentBusyAttempt);
                        exitedCleanly = true;
                        break;
                    }
                    gpuLease = maybeGpu.get();
                }

                Optional<DurableInferenceQueueService.ClaimedRunLease> claimed;
                long claimStartedNanos;
                try {
                    if (fastApiClient != null && !fastApiClient.isInferenceServiceReady()) {
                        TelemetryLog.info(log, "QUEUE_DEFERRED", "deferred", "INFERENCE_SERVICE_NOT_READY", 0L);
                        releaseUnusedGpuLease(gpuLease);
                        gpuLease = null;
                        exitBusyAndScheduleReschedule(slot, tenantId, currentBusyAttempt);
                        exitedCleanly = true;
                        break;
                    }
                    if (fastApiClient != null && fastApiClient.isCudaExecutionBusy()) {
                        TelemetryLog.info(log, "QUEUE_DEFERRED", "deferred", "CUDA_INFERENCE_BUSY", 0L);
                        releaseUnusedGpuLease(gpuLease);
                        gpuLease = null;
                        exitBusyAndScheduleReschedule(slot, tenantId, currentBusyAttempt);
                        exitedCleanly = true;
                        break;
                    }
                    claimStartedNanos = System.nanoTime();
                    claimed = durableQueueService.claimNextQueuedRun(tenantId, workerId, leaseDuration);
                } catch (Throwable preClaimEx) {
                    releaseUnusedGpuLease(gpuLease);
                    throw preClaimEx;
                }

                if (claimed.isEmpty()) {
                    releaseUnusedGpuLease(gpuLease);
                    durableQueueService.findNextDelayedRetryWait(tenantId)
                            .ifPresent(wait -> scheduleDelayedRetryWakeup(tenantId, wait));
                    synchronized (slot) {
                        if (slot.rerunRequested) {
                            slot.rerunRequested = false;
                            currentBusyAttempt = 0;
                            continue;
                        }
                        slot.draining = false;
                        exitedCleanly = true;
                    }
                    break;
                }

                long effectiveBaselineNanos = gpuLease != null
                        ? ((leaseBaselineNanos - claimStartedNanos) <= 0L ? leaseBaselineNanos : claimStartedNanos)
                        : claimStartedNanos;
                boolean requeuedForRetry = executeClaimedLease(claimed.get(), gpuLease, leaseDuration, effectiveBaselineNanos);
                if (requeuedForRetry) {
                    if (durableQueueService.hasClaimableQueuedRuns(tenantId)) {
                        currentBusyAttempt = 0;
                        continue;
                    }
                    durableQueueService.findNextDelayedRetryWait(tenantId)
                            .ifPresent(wait -> scheduleDelayedRetryWakeup(tenantId, wait));
                    synchronized (slot) {
                        if (slot.rerunRequested) {
                            slot.rerunRequested = false;
                            currentBusyAttempt = 0;
                            continue;
                        }
                        slot.draining = false;
                        exitedCleanly = true;
                    }
                    break;
                }
                currentBusyAttempt = 0;
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } finally {
            boolean needsDeferredRecovery;
            synchronized (slot) {
                if (clearTaskQueuedFlag) {
                    slot.taskQueued = false;
                }
                slot.draining = false;
                needsDeferredRecovery = !exitedCleanly
                        && slot.rerunRequested
                        && !slot.taskQueued
                        && !Thread.currentThread().isInterrupted()
                        && !heartbeatScheduler.isShutdown();
                slot.rerunRequested = false;
            }
            if (guardAcquired) {
                inferenceConcurrencyGuard.release();
            }
            if (needsDeferredRecovery) {
                scheduleBoundedBusyReschedule(tenantId, 0);
            }
        }
    }

    private void exitBusyAndScheduleReschedule(TenantDrainSlot slot, UUID tenantId, int busyAttempt) {
        final boolean rerun;
        synchronized (slot) {
            slot.draining = false;
            rerun = slot.rerunRequested;
            slot.rerunRequested = false;
        }
        scheduleBoundedBusyReschedule(tenantId, rerun ? 0 : busyAttempt);
    }

    private void scheduleBoundedBusyReschedule(UUID tenantId, int busyAttempt) {
        if (tenantId == null || heartbeatScheduler.isShutdown()) {
            return;
        }
        AtomicBoolean scheduledFlag = pendingBusyReschedules.computeIfAbsent(tenantId, k -> new AtomicBoolean(false));
        if (!scheduledFlag.compareAndSet(false, true)) {
            return;
        }
        int shift = Math.min(Math.max(0, busyAttempt), 10);
        long delayMs = Math.min(busyRetryMaxDelayMillis, busyRetryBaseDelayMillis * (1L << shift));
        int nextAttempt = busyAttempt + 1;
        try {
            heartbeatScheduler.schedule(() -> {
                scheduledFlag.set(false);
                if (heartbeatScheduler.isShutdown()) {
                    return;
                }
                dispatchCoalescedTenantDrain(tenantId, false, nextAttempt);
            }, delayMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ex) {
            scheduledFlag.set(false);
        }
    }

    private void scheduleDelayedRetryWakeup(UUID tenantId, Duration remainingWait) {
        if (tenantId == null || heartbeatScheduler.isShutdown()) {
            return;
        }
        long waitMillis = remainingWait != null ? remainingWait.toMillis() : 0L;
        long cappedDelayMillis = Math.min(
                InferenceRetryPolicy.MAX_BACKOFF.toMillis() + 50L,
                Math.max(10L, waitMillis + 10L)
        );
        long desiredMonoNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(cappedDelayMillis);
        DelayedRetryWakeup slot = pendingDelayedRetryWakeups.computeIfAbsent(tenantId, k -> new DelayedRetryWakeup());
        synchronized (slot) {
            if (slot.future != null && !slot.future.isDone()) {
                long slackNanos = TimeUnit.MILLISECONDS.toNanos(50L);
                if ((slot.targetMonoNanos - desiredMonoNanos) <= slackNanos) {
                    return;
                }
                slot.future.cancel(false);
            }
            try {
                final AtomicReference<ScheduledFuture<?>> scheduledFutureRef = new AtomicReference<>();
                slot.targetMonoNanos = desiredMonoNanos;
                ScheduledFuture<?> scheduled = heartbeatScheduler.schedule(() -> {
                    final boolean activeWakeup;
                    synchronized (slot) {
                        activeWakeup = slot.future == scheduledFutureRef.get();
                        if (activeWakeup) {
                            slot.future = null;
                            slot.targetMonoNanos = 0L;
                        }
                    }
                    if (!activeWakeup || heartbeatScheduler.isShutdown()) {
                        return;
                    }
                    dispatchCoalescedTenantDrain(tenantId, true, 0);
                }, cappedDelayMillis, TimeUnit.MILLISECONDS);
                slot.future = scheduled;
                scheduledFutureRef.set(scheduled);
            } catch (RejectedExecutionException ex) {
                slot.future = null;
                slot.targetMonoNanos = 0L;
            }
        }
    }

    private boolean executeClaimedLease(
            DurableInferenceQueueService.ClaimedRunLease initialLease,
            GpuResourceLeaseService.GpuLeaseHandle preAcquiredGpuLease,
            Duration leaseDuration,
            long claimStartedNanos
    ) {
        String attemptCorrelationId = java.util.UUID.randomUUID().toString();
        org.slf4j.MDC.put(RequestCorrelation.MDC_KEY, attemptCorrelationId);
        AtomicReference<DurableInferenceQueueService.ClaimedRunLease> leaseRef = new AtomicReference<>(initialLease);
        AtomicReference<GpuResourceLeaseService.GpuLeaseHandle> gpuLeaseRef = new AtomicReference<>(preAcquiredGpuLease);
        AtomicReference<InferenceRetryPolicy.ExecutionPhase> executionPhase = new AtomicReference<>(
                InferenceRetryPolicy.ExecutionPhase.BEFORE_DISPATCH
        );
        AtomicReference<HeartbeatOwnershipState> ownershipState = new AtomicReference<>(HeartbeatOwnershipState.CONFIRMED);
        AtomicBoolean gpuOwnershipLost = new AtomicBoolean(false);
        AtomicBoolean retainGpuLeaseOnTimeout = new AtomicBoolean(false);
        AtomicBoolean downstreamCancellationRequested = new AtomicBoolean(false);
        AtomicBoolean inCancellableHttpWait = new AtomicBoolean(false);
        AtomicBoolean executionFinished = new AtomicBoolean(false);
        Object renewalLock = new Object();
        Object httpWaitLock = new Object();
        Thread executionThread = Thread.currentThread();
        AtomicLong confirmedDeadlineMonoNanos = new AtomicLong(claimStartedNanos + leaseDuration.toNanos());
        AtomicReference<ScheduledFuture<?>> heartbeatTaskRef = new AtomicReference<>();
        String stagingOutputNpzUri = initialLease.stagingOutputNpzKey();
        long periodMillis = Math.max(20L, this.heartbeatIntervalMillis);

        ScheduledFuture<?> heartbeatTask = heartbeatScheduler.scheduleAtFixedRate(() -> {
            org.slf4j.MDC.put(RequestCorrelation.MDC_KEY, attemptCorrelationId);
            try {
                if (executionFinished.get()) {
                    return;
                }
                attemptLeaseRenewalTick(
                        leaseRef,
                        gpuLeaseRef,
                        leaseDuration,
                        ownershipState,
                        gpuOwnershipLost,
                        confirmedDeadlineMonoNanos,
                        heartbeatTaskRef,
                        renewalLock,
                        httpWaitLock,
                        inCancellableHttpWait,
                        downstreamCancellationRequested,
                        executionThread
                );
            } finally {
                org.slf4j.MDC.remove(RequestCorrelation.MDC_KEY);
            }
        }, periodMillis, periodMillis, TimeUnit.MILLISECONDS);
        heartbeatTaskRef.set(heartbeatTask);

        try {
            ensureOwnershipConfirmedOrVerify(
                    leaseRef,
                    gpuLeaseRef,
                    leaseDuration,
                    ownershipState,
                    gpuOwnershipLost,
                    confirmedDeadlineMonoNanos,
                    heartbeatTaskRef,
                    renewalLock,
                    httpWaitLock,
                    inCancellableHttpWait,
                    downstreamCancellationRequested,
                    executionThread
            );
            DurableInferenceQueueService.ClaimedRunLease lease = leaseRef.get();
            durableQueueService.transitionStage(lease, DomainEnums.JobStatus.LOADING_CHECKPOINTS);
            DurableInferenceQueueService.ClaimedRunInputs inputs = durableQueueService.loadClaimedRunInputs(lease);

            GpuResourceLeaseService.GpuLeaseHandle acquiredGpuLease;
            synchronized (gpuLeaseRef) {
                acquiredGpuLease = gpuLeaseRef.get();
            }
            if (acquiredGpuLease == null && gpuLeaseService != null) {
                ensureOwnershipConfirmedOrVerify(
                        leaseRef,
                        gpuLeaseRef,
                        leaseDuration,
                        ownershipState,
                        gpuOwnershipLost,
                        confirmedDeadlineMonoNanos,
                        heartbeatTaskRef,
                        renewalLock,
                        httpWaitLock,
                        inCancellableHttpWait,
                        downstreamCancellationRequested,
                        executionThread
                );
                String gpuOwner = lease.workerId() + ":run:" + lease.runId() + ":attempt:" + lease.attemptCount();
                acquiredGpuLease = gpuLeaseService.tryAcquire(lease.tenantId(), gpuOwner, leaseDuration)
                        .orElseThrow(() -> new ApiExceptions.UpstreamInferenceException(
                                HttpStatus.SERVICE_UNAVAILABLE,
                                "GPU_LEASE_BUSY",
                                "Primary CUDA GPU lease is currently held by another execution."
                        ));
                synchronized (gpuLeaseRef) {
                    gpuLeaseRef.set(acquiredGpuLease);
                }
            }

            FastApiInferenceClient.FastApiInferResponse resp;
            try {
                durableQueueService.transitionStage(leaseRef.get(), DomainEnums.JobStatus.INFERRING);
                FastApiInferenceClient.FastApiInferRequest inferRequest = new FastApiInferenceClient.FastApiInferRequest(
                        lease.runId(),
                        lease.sessionId(),
                        inputs.patientPseudonym(),
                        inputs.cohortOrigin().name(),
                        new FastApiInferenceClient.FastApiInferAssets(
                                inputs.audioKey(),
                                inputs.audioSha256(),
                                inputs.spo2Key(),
                                inputs.spo2Sha256()
                        ),
                        inputs.syncContract().name(),
                        inputs.syncSlope(),
                        inputs.syncInterceptS(),
                        inputs.modelTag(),
                        inputs.bundleSha256(),
                        inputs.calibratorSha256(),
                        inputs.qcRuleProfile(),
                        inputs.applyQualitySafetyRules(),
                        inputs.operatingRegime().name(),
                        inputs.calibrationStatus().name(),
                        stagingOutputNpzUri
                );
                long inferenceStarted = System.nanoTime();
                if (operationalMetrics != null) operationalMetrics.gpuActive(true);
                try {
                    executionPhase.set(InferenceRetryPolicy.ExecutionPhase.REQUEST_SENT);
                    synchronized (httpWaitLock) {
                        if (ownershipState.get() == HeartbeatOwnershipState.AUTHORITATIVELY_LOST) {
                            throw new DurableInferenceQueueService.StaleWorkerLeaseException(
                                    "Worker ownership lost prior to inference dispatch for run " + lease.runId());
                        }
                        inCancellableHttpWait.set(true);
                    }
                    try {
                        GpuResourceLeaseService.GpuLeaseHandle activeGpu;
                        synchronized (gpuLeaseRef) {
                            activeGpu = gpuLeaseRef.get();
                        }
                        resp = activeGpu != null
                                ? fastApiClient.inferWithGpuLease(
                                        inferRequest,
                                        activeGpu.leaseToken(),
                                        activeGpu.fencingGeneration()
                                )
                                : fastApiClient.infer(inferRequest);
                        executionPhase.set(InferenceRetryPolicy.ExecutionPhase.RESPONSE_RECEIVED);
                        if (operationalMetrics != null) operationalMetrics.inference(Duration.ofNanos(System.nanoTime() - inferenceStarted), true);
                    } finally {
                        synchronized (httpWaitLock) {
                            inCancellableHttpWait.set(false);
                            // Clear cancellation interrupt immediately so DB/blob cleanup never executes interrupted.
                            Thread.interrupted();
                        }
                    }
                } catch (RuntimeException ex) {
                    if (operationalMetrics != null) operationalMetrics.inference(Duration.ofNanos(System.nanoTime() - inferenceStarted), false);
                    throw ex;
                } finally {
                    if (operationalMetrics != null) operationalMetrics.gpuActive(false);
                }
            } catch (FastApiInferenceClient.InferenceReadTimeoutException timeoutEx) {
                // HTTP cancellation does not abort Python CUDA execution; retain DB GPU lease until expiry.
                retainGpuLeaseOnTimeout.set(true);
                heartbeatTask.cancel(false);
                throw timeoutEx;
            } catch (RuntimeException ex) {
                if (executionPhase.get() == InferenceRetryPolicy.ExecutionPhase.REQUEST_SENT
                        && (downstreamCancellationRequested.get()
                                || !(ex instanceof ApiExceptions.UpstreamInferenceException
                                        || ex instanceof FastApiInferenceClient.InferenceConnectException))) {
                    retainGpuLeaseOnTimeout.set(true);
                }
                throw ex;
            } finally {
                releaseGpuLeaseIfHeld(gpuLeaseRef, retainGpuLeaseOnTimeout, gpuOwnershipLost, lease.runId());
            }

            ensureOwnershipConfirmedOrVerify(
                    leaseRef,
                    gpuLeaseRef,
                    leaseDuration,
                    ownershipState,
                    gpuOwnershipLost,
                    confirmedDeadlineMonoNanos,
                    heartbeatTaskRef,
                    renewalLock,
                    httpWaitLock,
                    inCancellableHttpWait,
                    downstreamCancellationRequested,
                    executionThread
            );

            if (!lease.runId().equals(resp.run_id())
                    || !lease.sessionId().equals(resp.session_id())
                    || !stagingOutputNpzUri.equals(resp.output_npz_uri())
                    || !inputs.modelTag().equals(resp.model_tag())
                    || !inputs.bundleSha256().equalsIgnoreCase(resp.bundle_sha256())
                    || !inputs.syncContract().name().equals(resp.sync_contract_used())) {
                throw new ApiExceptions.UpstreamInferenceException(
                        HttpStatus.BAD_GATEWAY,
                        "UPSTREAM_RESPONSE_MISMATCH",
                        "Internal AI service echoed mismatched run metadata or artifact identity."
                );
            }

            durableQueueService.transitionStage(leaseRef.get(), DomainEnums.JobStatus.POSTPROCESSING);

            if (!blobStorage.verifySha256(stagingOutputNpzUri, resp.output_npz_sha256())) {
                auditService.recordIndependent(null, "RUN_NPZ_CHECKSUM_FAIL", "run:" + lease.runId(), DomainEnums.AuditOutcome.ERROR);
                throw new ApiExceptions.ChecksumMismatchException("Inference .npz SHA-256 verification failed.");
            }

            String hystJson = serializeJson(resp.hysteresis_used(), "{}");
            String reasonsJson = serializeJson(resp.hard_quality_masked_reasons(), "[]");
            DomainEnums.JobStatus terminal = resp.abstained_full()
                    ? DomainEnums.JobStatus.ABSTAINED_FULL
                    : DomainEnums.JobStatus.COMPLETED;

            List<DurableInferenceQueueService.IntervalResult> intervals = resp.predicted_events() == null
                    ? List.of()
                    : resp.predicted_events().stream()
                            .filter(ev -> Double.isFinite(ev.onset_rel_s())
                                    && Double.isFinite(ev.offset_rel_s())
                                    && Double.isFinite(ev.peak_prob())
                                    && Double.isFinite(ev.mean_prob())
                                    && ev.onset_rel_s() >= 0.0
                                    && ev.offset_rel_s() > ev.onset_rel_s())
                            .map(ev -> new DurableInferenceQueueService.IntervalResult(
                                    ev.onset_rel_s(),
                                    ev.offset_rel_s(),
                                    (float) Math.max(0.0, Math.min(1.0, ev.peak_prob())),
                                    (float) Math.max(0.0, Math.min(1.0, ev.mean_prob())),
                                    "MULTIMODAL".equals(ev.modality_mode()) || "AUDIO_ONLY".equals(ev.modality_mode())
                            ))
                            .toList();

            ensureOwnershipConfirmedOrVerify(
                    leaseRef,
                    gpuLeaseRef,
                    leaseDuration,
                    ownershipState,
                    gpuOwnershipLost,
                    confirmedDeadlineMonoNanos,
                    heartbeatTaskRef,
                    renewalLock,
                    httpWaitLock,
                    inCancellableHttpWait,
                    downstreamCancellationRequested,
                    executionThread
            );

            durableQueueService.publishVerifiedResultAndComplete(
                    leaseRef.get(),
                    stagingOutputNpzUri,
                    lease.canonicalOutputNpzKey(),
                    resp.output_npz_sha256(),
                    terminal,
                    resp.calibrator_sha256(),
                    hystJson,
                    reasonsJson,
                    (float) resp.abstain_pct(),
                    (float) resp.effective_audio_pct(),
                    (float) resp.valid_phys_pct(),
                    (float) resp.mean_gate_phys(),
                    (float) resp.mean_gate_audio(),
                    (float) resp.max_gate_audio_observed(),
                    (float) resp.event_rate_per_valid_hour(),
                    intervals
            );
            return false;
        } catch (DurableInferenceQueueService.StaleWorkerLeaseException ex) {
            blobStorage.deleteCommittedBlob(stagingOutputNpzUri);
            TelemetryLog.warn(log, "WORKER_STALE_ABORT", "aborted", "STALE_WORKER_LEASE");
            return false;
        } catch (Throwable ex) {
            blobStorage.deleteCommittedBlob(stagingOutputNpzUri);
            HeartbeatOwnershipState finalState = ownershipState.get();
            if (finalState != HeartbeatOwnershipState.CONFIRMED) {
                if (executionPhase.get() == InferenceRetryPolicy.ExecutionPhase.REQUEST_SENT) {
                    retainGpuLeaseOnTimeout.set(true);
                }
                TelemetryLog.warn(
                        log,
                        "WORKER_FAILURE_SUPPRESSED",
                        finalState == HeartbeatOwnershipState.UNCERTAIN ? "uncertain" : "fenced",
                        finalState == HeartbeatOwnershipState.UNCERTAIN ? "OWNERSHIP_UNCERTAIN" : "LEASE_LOST"
                );
                return false;
            }
            try {
                InferenceRetryPolicy.ExecutionPhase phase = executionPhase.get();
                return durableQueueService.handleRunExecutionFailure(leaseRef.get(), ex, phase)
                        == DurableInferenceQueueService.FailureDisposition.RETRY_QUEUED;
            } catch (DurableInferenceQueueService.StaleWorkerLeaseException staleEx) {
                TelemetryLog.warn(log, "WORKER_FAILURE_SUPPRESSED", "fenced", "STALE_WORKER_LEASE");
                return false;
            } catch (RuntimeException dbEx) {
                if (isTransientDatabaseFailure(dbEx)) {
                    TelemetryLog.warn(log, "WORKER_FAILURE_DEFERRED", "error", "FAILURE_PERSISTENCE_DB_ERROR");
                    return false;
                }
                throw dbEx;
            }
        } finally {
            executionFinished.set(true);
            heartbeatTask.cancel(false);
            releaseGpuLeaseIfHeld(gpuLeaseRef, retainGpuLeaseOnTimeout, gpuOwnershipLost, initialLease.runId());
            org.slf4j.MDC.remove(RequestCorrelation.MDC_KEY);
        }
    }

    private void ensureOwnershipConfirmedOrVerify(
            AtomicReference<DurableInferenceQueueService.ClaimedRunLease> leaseRef,
            AtomicReference<GpuResourceLeaseService.GpuLeaseHandle> gpuLeaseRef,
            Duration leaseDuration,
            AtomicReference<HeartbeatOwnershipState> ownershipState,
            AtomicBoolean gpuOwnershipLost,
            AtomicLong confirmedDeadlineMonoNanos,
            AtomicReference<ScheduledFuture<?>> heartbeatTaskRef,
            Object renewalLock,
            Object httpWaitLock,
            AtomicBoolean inCancellableHttpWait,
            AtomicBoolean downstreamCancellationRequested,
            Thread executionThread
    ) {
        HeartbeatOwnershipState cur = ownershipState.get();
        if (cur == HeartbeatOwnershipState.CONFIRMED) {
            return;
        }
        if (cur == HeartbeatOwnershipState.AUTHORITATIVELY_LOST) {
            throw new DurableInferenceQueueService.StaleWorkerLeaseException(
                    "Worker ownership authoritatively lost for run " + leaseRef.get().runId());
        }
        boolean verified = attemptLeaseRenewalTick(
                leaseRef,
                gpuLeaseRef,
                leaseDuration,
                ownershipState,
                gpuOwnershipLost,
                confirmedDeadlineMonoNanos,
                heartbeatTaskRef,
                renewalLock,
                httpWaitLock,
                inCancellableHttpWait,
                downstreamCancellationRequested,
                executionThread
        );
        if (!verified || ownershipState.get() != HeartbeatOwnershipState.CONFIRMED) {
            throw new DurableInferenceQueueService.StaleWorkerLeaseException(
                    "Worker ownership could not be re-verified in database for run " + leaseRef.get().runId());
        }
    }

    private boolean attemptLeaseRenewalTick(
            AtomicReference<DurableInferenceQueueService.ClaimedRunLease> leaseRef,
            AtomicReference<GpuResourceLeaseService.GpuLeaseHandle> gpuLeaseRef,
            Duration leaseDuration,
            AtomicReference<HeartbeatOwnershipState> ownershipState,
            AtomicBoolean gpuOwnershipLost,
            AtomicLong confirmedDeadlineMonoNanos,
            AtomicReference<ScheduledFuture<?>> heartbeatTaskRef,
            Object renewalLock,
            Object httpWaitLock,
            AtomicBoolean inCancellableHttpWait,
            AtomicBoolean downstreamCancellationRequested,
            Thread executionThread
    ) {
        synchronized (renewalLock) {
            if (ownershipState.get() == HeartbeatOwnershipState.AUTHORITATIVELY_LOST) {
                return false;
            }
            int maxTries = 1 + Math.max(0, maxHeartbeatTransientRetriesPerTick);
            long marginNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(50L, heartbeatSafetyMarginMillis));
            long retrySleepMillis = Math.max(10L, heartbeatTransientRetryDelayMillis);
            for (int attempt = 0; attempt < maxTries; attempt++) {
                long remainingNanos = confirmedDeadlineMonoNanos.get() - System.nanoTime();
                if (remainingNanos <= marginNanos) {
                    escalateOwnershipLoss(
                            ownershipState,
                            heartbeatTaskRef,
                            httpWaitLock,
                            inCancellableHttpWait,
                            downstreamCancellationRequested,
                            executionThread,
                            "LEASE_MARGIN_EXHAUSTED"
                    );
                    return false;
                }
                long callStartedNanos = System.nanoTime();
                try {
                    DurableInferenceQueueService.ClaimedRunLease curWorker = leaseRef.get();
                    DurableInferenceQueueService.ClaimedRunLease renewedWorker =
                            durableQueueService.renewLease(curWorker, leaseDuration);
                    if (!curWorker.workerLeaseToken().equals(renewedWorker.workerLeaseToken())
                            || curWorker.fencingGeneration() != renewedWorker.fencingGeneration()) {
                        escalateOwnershipLoss(
                                ownershipState,
                                heartbeatTaskRef,
                                httpWaitLock,
                                inCancellableHttpWait,
                                downstreamCancellationRequested,
                                executionThread,
                                "AUTHORITATIVE_OWNERSHIP_LOSS"
                        );
                        return false;
                    }
                    leaseRef.set(renewedWorker);
                    synchronized (gpuLeaseRef) {
                        GpuResourceLeaseService.GpuLeaseHandle heldGpu = gpuLeaseRef.get();
                        if (heldGpu != null && gpuLeaseService != null) {
                            GpuResourceLeaseService.GpuLeaseHandle renewedGpu =
                                    gpuLeaseService.renewLease(heldGpu, leaseDuration);
                            if (!heldGpu.leaseToken().equals(renewedGpu.leaseToken())
                                    || heldGpu.fencingGeneration() != renewedGpu.fencingGeneration()) {
                                gpuOwnershipLost.set(true);
                                escalateOwnershipLoss(
                                        ownershipState,
                                        heartbeatTaskRef,
                                        httpWaitLock,
                                        inCancellableHttpWait,
                                        downstreamCancellationRequested,
                                        executionThread,
                                        "AUTHORITATIVE_GPU_OWNERSHIP_LOSS"
                                );
                                return false;
                            }
                            gpuLeaseRef.set(renewedGpu);
                        }
                    }
                    confirmedDeadlineMonoNanos.set(callStartedNanos + leaseDuration.toNanos());
                    ownershipState.set(HeartbeatOwnershipState.CONFIRMED);
                    return true;
                } catch (DurableInferenceQueueService.StaleWorkerLeaseException ex) {
                    escalateOwnershipLoss(
                            ownershipState,
                            heartbeatTaskRef,
                            httpWaitLock,
                            inCancellableHttpWait,
                            downstreamCancellationRequested,
                            executionThread,
                            "AUTHORITATIVE_OWNERSHIP_LOSS"
                    );
                    return false;
                } catch (GpuResourceLeaseService.StaleGpuLeaseException ex) {
                    gpuOwnershipLost.set(true);
                    escalateOwnershipLoss(
                            ownershipState,
                            heartbeatTaskRef,
                            httpWaitLock,
                            inCancellableHttpWait,
                            downstreamCancellationRequested,
                            executionThread,
                            "AUTHORITATIVE_GPU_OWNERSHIP_LOSS"
                    );
                    return false;
                } catch (RuntimeException ex) {
                    if (!isTransientDatabaseFailure(ex)) {
                        escalateOwnershipLoss(
                                ownershipState,
                                heartbeatTaskRef,
                                httpWaitLock,
                                inCancellableHttpWait,
                                downstreamCancellationRequested,
                                executionThread,
                                "LEASE_RENEWAL_FAILED"
                        );
                        return false;
                    }
                    ownershipState.compareAndSet(HeartbeatOwnershipState.CONFIRMED, HeartbeatOwnershipState.UNCERTAIN);
                    TelemetryLog.warn(log, "WORKER_HEARTBEAT_UNCERTAIN", "degraded", "TRANSIENT_DB_OUTAGE");
                    long afterNanos = confirmedDeadlineMonoNanos.get() - System.nanoTime();
                    long sleepNanos = TimeUnit.MILLISECONDS.toNanos(retrySleepMillis);
                    if (attempt + 1 < maxTries && (afterNanos - sleepNanos) > marginNanos) {
                        try {
                            Thread.sleep(retrySleepMillis);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return false;
                        }
                    } else {
                        if (afterNanos <= marginNanos) {
                            escalateOwnershipLoss(
                                    ownershipState,
                                    heartbeatTaskRef,
                                    httpWaitLock,
                                    inCancellableHttpWait,
                                    downstreamCancellationRequested,
                                    executionThread,
                                    "LEASE_MARGIN_EXHAUSTED"
                            );
                        }
                        return false;
                    }
                }
            }
            return false;
        }
    }

    private void escalateOwnershipLoss(
            AtomicReference<HeartbeatOwnershipState> ownershipState,
            AtomicReference<ScheduledFuture<?>> heartbeatTaskRef,
            Object httpWaitLock,
            AtomicBoolean inCancellableHttpWait,
            AtomicBoolean downstreamCancellationRequested,
            Thread executionThread,
            String reasonCode
    ) {
        ownershipState.set(HeartbeatOwnershipState.AUTHORITATIVELY_LOST);
        ScheduledFuture<?> task = heartbeatTaskRef.get();
        if (task != null) {
            task.cancel(false);
        }
        TelemetryLog.warn(log, "WORKER_HEARTBEAT_STOPPED", "fenced", reasonCode);
        synchronized (httpWaitLock) {
            if (inCancellableHttpWait.get()) {
                downstreamCancellationRequested.set(true);
                executionThread.interrupt();
            }
        }
    }

    private void releaseUnusedGpuLease(GpuResourceLeaseService.GpuLeaseHandle gpuLease) {
        if (gpuLease != null && gpuLeaseService != null) {
            gpuLeaseService.releaseLeaseSafely(gpuLease);
        }
    }

    private void releaseGpuLeaseIfHeld(
            AtomicReference<GpuResourceLeaseService.GpuLeaseHandle> gpuLeaseRef,
            AtomicBoolean retainGpuLeaseOnTimeout,
            AtomicBoolean gpuOwnershipLost,
            UUID runId
    ) {
        synchronized (gpuLeaseRef) {
            GpuResourceLeaseService.GpuLeaseHandle toRelease = gpuLeaseRef.getAndSet(null);
            if (toRelease == null || gpuLeaseService == null || gpuOwnershipLost.get()) {
                return;
            }
            if (retainGpuLeaseOnTimeout.get()) {
                TelemetryLog.warn(log, "GPU_LEASE_RETAINED", "deferred", "AMBIGUOUS_INFERENCE_TIMEOUT");
            } else {
                gpuLeaseService.releaseLeaseSafely(toRelease);
            }
        }
    }

    private record StreamAssetRef(String storageKey, String sha256Hex) {
    }

    private static StreamAssetRef toAssetRef(StreamAssetEntity entity) {
        return entity != null ? new StreamAssetRef(entity.getStorageKey(), entity.getSha256Hex()) : null;
    }

    private void executeRunAsync(
            UUID tenantId,
            UUID runId,
            UUID sessionId,
            String patientPseudonym,
            DomainEnums.CohortOrigin cohortOrigin,
            DomainEnums.SyncContract syncContract,
            double syncSlope,
            double syncInterceptS,
            String modelTag,
            String bundleSha256,
            String calibratorSha256,
            String qcProfile,
            boolean applyQcRules,
            DomainEnums.OperatingRegime regime,
            DomainEnums.CalibrationStatus calStatus,
            String outputNpzUri,
            StreamAssetRef audio,
            StreamAssetRef spo2
    ) {
        DbContextHolder.runWithContextVoid(DbExecutionContext.systemWorker(tenantId), () -> {
            org.slf4j.MDC.put(RequestCorrelation.MDC_KEY, java.util.UUID.randomUUID().toString());
            try {
            updateRunStage(runId, DomainEnums.JobStatus.LOADING_CHECKPOINTS);
            updateRunStage(runId, DomainEnums.JobStatus.INFERRING);

            long inferenceStarted = System.nanoTime();
            if (operationalMetrics != null) operationalMetrics.gpuActive(true);
            FastApiInferenceClient.FastApiInferResponse resp;
            try {
                resp = fastApiClient.infer(
                    new FastApiInferenceClient.FastApiInferRequest(
                            runId,
                            sessionId,
                            patientPseudonym,
                            cohortOrigin.name(),
                            new FastApiInferenceClient.FastApiInferAssets(
                                    audio != null ? audio.storageKey() : null,
                                    audio != null ? audio.sha256Hex() : null,
                                    spo2 != null ? spo2.storageKey() : null,
                                    spo2 != null ? spo2.sha256Hex() : null
                            ),
                            syncContract.name(),
                            syncSlope,
                            syncInterceptS,
                            modelTag,
                            bundleSha256,
                            calibratorSha256,
                            qcProfile,
                            applyQcRules,
                            regime.name(),
                            calStatus.name(),
                            outputNpzUri
                    )
                );
                if (operationalMetrics != null) operationalMetrics.inference(Duration.ofNanos(System.nanoTime() - inferenceStarted), true);
            } catch (RuntimeException ex) {
                if (operationalMetrics != null) operationalMetrics.inference(Duration.ofNanos(System.nanoTime() - inferenceStarted), false);
                throw ex;
            } finally {
                if (operationalMetrics != null) operationalMetrics.gpuActive(false);
            }

            if (!runId.equals(resp.run_id())
                    || !sessionId.equals(resp.session_id())
                    || !outputNpzUri.equals(resp.output_npz_uri())
                    || !modelTag.equals(resp.model_tag())
                    || !bundleSha256.equalsIgnoreCase(resp.bundle_sha256())
                    || !syncContract.name().equals(resp.sync_contract_used())) {
                throw new ApiExceptions.UpstreamInferenceException(
                        HttpStatus.BAD_GATEWAY,
                        "UPSTREAM_RESPONSE_MISMATCH",
                        "Internal AI service echoed mismatched run metadata or artifact identity."
                );
            }

            updateRunStage(runId, DomainEnums.JobStatus.POSTPROCESSING);

            if (!blobStorage.verifySha256(outputNpzUri, resp.output_npz_sha256())) {
                auditService.recordIndependent(null, "RUN_NPZ_CHECKSUM_FAIL", "run:" + runId, DomainEnums.AuditOutcome.ERROR);
                throw new ApiExceptions.ChecksumMismatchException("Inference .npz SHA-256 verification failed.");
            }

            String hystJson = serializeJson(resp.hysteresis_used(), "{}");
            String reasonsJson = serializeJson(resp.hard_quality_masked_reasons(), "[]");

            writeTx.executeWithoutResult(status -> {
                RecordingSessionEntity lockedSession = sessionRepository.findLockedBySessionId(sessionId)
                        .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("SESSION_NOT_FOUND", "Recording session missing."));
                PredictionRunEntity run = runRepository.findById(runId)
                        .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("RUN_NOT_FOUND", "Prediction run missing."));

                if (lockedSession.getPurgedAt() != null
                        || lockedSession.getLifecycleStatus() == DomainEnums.SessionLifecycleStatus.FAILED
                        || lockedSession.getLifecycleStatus() == DomainEnums.SessionLifecycleStatus.ARCHIVED) {
                    if (!TERMINAL_JOB_STATUSES.contains(run.getJobStatus())) {
                        run.markFailed("SESSION_INELIGIBLE");
                        runRepository.save(run);
                    }
                    auditService.record(null, "RUN_ABORTED_INELIGIBLE_SESSION", "run:" + runId, DomainEnums.AuditOutcome.DENY);
                    return;
                }

                DomainEnums.JobStatus terminal = resp.abstained_full()
                        ? DomainEnums.JobStatus.ABSTAINED_FULL
                        : DomainEnums.JobStatus.COMPLETED;

                // Insert predicted event intervals BEFORE marking prediction_runs terminal so V12 RLS
                // (predicted_event_intervals_insert requiring active non-terminal job_status) succeeds deterministically.
                if (resp.predicted_events() != null && !resp.predicted_events().isEmpty()) {
                    List<PredictedEventIntervalEntity> rows = resp.predicted_events().stream()
                            .filter(ev -> Double.isFinite(ev.onset_rel_s())
                                    && Double.isFinite(ev.offset_rel_s())
                                    && Double.isFinite(ev.peak_prob())
                                    && Double.isFinite(ev.mean_prob())
                                    && ev.onset_rel_s() >= 0.0
                                    && ev.offset_rel_s() > ev.onset_rel_s())
                            .map(ev -> new PredictedEventIntervalEntity(
                                    run,
                                    ev.onset_rel_s(),
                                    ev.offset_rel_s(),
                                    (float) Math.max(0.0, Math.min(1.0, ev.peak_prob())),
                                    (float) Math.max(0.0, Math.min(1.0, ev.mean_prob())),
                                    "MULTIMODAL".equals(ev.modality_mode()) || "AUDIO_ONLY".equals(ev.modality_mode())
                            ))
                            .toList();
                    if (!rows.isEmpty()) {
                        eventRepository.saveAllAndFlush(rows);
                    }
                }

                run.markSucceeded(
                        terminal,
                        resp.calibrator_sha256(),
                        hystJson,
                        reasonsJson,
                        outputNpzUri,
                        resp.output_npz_sha256(),
                        (float) resp.abstain_pct(),
                        (float) resp.effective_audio_pct(),
                        (float) resp.valid_phys_pct(),
                        (float) resp.mean_gate_phys(),
                        (float) resp.mean_gate_audio(),
                        (float) resp.max_gate_audio_observed(),
                        (float) resp.event_rate_per_valid_hour()
                );
                runRepository.save(run);

                lockedSession.setLifecycleStatus(DomainEnums.SessionLifecycleStatus.READY);
                sessionRepository.save(lockedSession);
                auditService.record(
                        null,
                        terminal == DomainEnums.JobStatus.COMPLETED ? "RUN_COMPLETED" : "RUN_ABSTAINED_FULL",
                        "run:" + runId,
                        DomainEnums.AuditOutcome.ALLOW
                );
            });
        } catch (ApiExceptions.ApiProblemException ex) {
            markRunFailed(runId, ex.getErrorCode());
        } catch (Exception ex) {
            TelemetryLog.warn(log, "ASYNC_INFERENCE_FAILED", "error", "ASYNC_INFERENCE_EXECUTION_ERROR");
            markRunFailed(runId, "ASYNC_INFERENCE_EXECUTION_ERROR");
        } finally {
            org.slf4j.MDC.remove(RequestCorrelation.MDC_KEY);
        }
        });
    }

    public List<ApiDtos.PredictionRunResponse> listRuns(UUID sessionId, Authentication auth) {
        List<ApiDtos.PredictionRunResponse> items = readTx.execute(status -> {
            if (!sessionRepository.existsById(sessionId)) {
                throw new ApiExceptions.ResourceNotFoundException("SESSION_NOT_FOUND", "Recording session not found.");
            }
            return runRepository.findAllBySession_SessionIdOrderByCreatedAtDesc(sessionId).stream()
                    .map(r -> toRunResponse(
                            r,
                            r.getModelVersion().getModelTag(),
                            r.getModelVersion().getBundleSha256(),
                            r.getSession().getPatient().getCohortOrigin()
                    ))
                    .toList();
        });
        auditService.recordIndependent(auth, "RUN_LIST", "session:" + sessionId, DomainEnums.AuditOutcome.ALLOW);
        return items;
    }

    public ApiDtos.PredictionRunResponse getRun(UUID sessionId, UUID runId, Authentication auth) {
        ApiDtos.PredictionRunResponse resp = readTx.execute(status -> {
            PredictionRunEntity run = runRepository.findByRunIdAndSession_SessionId(runId, sessionId)
                    .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("RUN_NOT_FOUND", "Prediction run not found for session."));
            return toRunResponse(
                    run,
                    run.getModelVersion().getModelTag(),
                    run.getModelVersion().getBundleSha256(),
                    run.getSession().getPatient().getCohortOrigin()
            );
        });
        auditService.recordIndependent(auth, "RUN_READ", "run:" + runId, DomainEnums.AuditOutcome.ALLOW);
        return resp;
    }

    public List<ApiDtos.PredictedEventResponse> getRunEvents(UUID sessionId, UUID runId, Authentication auth) {
        List<ApiDtos.PredictedEventResponse> resp = readTx.execute(status -> {
            PredictionRunEntity run = runRepository.findByRunIdAndSession_SessionId(runId, sessionId)
                    .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("RUN_NOT_FOUND", "Prediction run not found for session."));
            return eventRepository.findAllByRun_RunIdOrderByOnsetRelSAsc(run.getRunId()).stream()
                    .map(ev -> new ApiDtos.PredictedEventResponse(
                            ev.getIntervalId(),
                            runId,
                            ev.getOnsetRelS(),
                            ev.getOffsetRelS(),
                            Math.round((ev.getOffsetRelS() - ev.getOnsetRelS()) * 1000.0) / 1000.0,
                            ev.getPeakProb(),
                            ev.getMeanProb(),
                            ev.isUsedAudioBranch()
                    ))
                    .toList();
        });
        auditService.recordIndependent(auth, "RUN_EVENTS_READ", "run:" + runId, DomainEnums.AuditOutcome.ALLOW);
        return resp;
    }

    public ApiDtos.TimelineSliceApiResponse getRunTimeline(
            UUID sessionId,
            UUID runId,
            double startS,
            Double endS,
            int downsampleFactor,
            Authentication auth
    ) {
        if (!Double.isFinite(startS) || startS < 0.0) {
            throw new ApiExceptions.InvalidRequestException("INVALID_TIME_RANGE", "startS must be finite and >= 0.0.");
        }
        if (endS != null && (!Double.isFinite(endS) || endS <= startS)) {
            throw new ApiExceptions.InvalidRequestException("INVALID_TIME_RANGE", "endS must be finite and > startS.");
        }
        if (downsampleFactor < 1 || downsampleFactor > 60) {
            throw new ApiExceptions.InvalidRequestException("INVALID_DOWNSAMPLE", "downsampleFactor must be within [1, 60].");
        }

        record TimelineContext(
                DomainEnums.JobStatus jobStatus,
                String outputNpzKey,
                String outputNpzSha256,
                DomainEnums.CohortOrigin cohortOrigin,
                String modelTag,
                String bundleSha256,
                UUID qualityAssessmentId,
                DomainEnums.SyncContract syncContractUsed
        ) {}
        TimelineContext tlCtx = readTx.execute(status -> {
            PredictionRunEntity run = runRepository.findByRunIdAndSession_SessionId(runId, sessionId)
                    .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("RUN_NOT_FOUND", "Prediction run not found for session."));
            return new TimelineContext(
                    run.getJobStatus(),
                    run.getOutputNpzKey(),
                    run.getOutputNpzSha256(),
                    run.getSession().getPatient().getCohortOrigin(),
                    run.getModelVersion().getModelTag(),
                    run.getModelVersion().getBundleSha256(),
                    run.getQualityAssessmentId(),
                    run.getSyncContractUsed()
            );
        });

        if (tlCtx.jobStatus() != DomainEnums.JobStatus.COMPLETED
                && tlCtx.jobStatus() != DomainEnums.JobStatus.ABSTAINED_FULL) {
            throw new ApiExceptions.ConflictException("RUN_NOT_TERMINAL", "Timeline unavailable until run completes.");
        }
        if (tlCtx.outputNpzKey() == null || tlCtx.outputNpzSha256() == null) {
            throw new ApiExceptions.StorageFailureException("Run lacks verified timeline artifact.");
        }
        if (!blobStorage.verifySha256(tlCtx.outputNpzKey(), tlCtx.outputNpzSha256())) {
            auditService.recordIndependent(auth, "RUN_TIMELINE_CHECKSUM_FAIL", "run:" + runId, DomainEnums.AuditOutcome.ERROR);
            throw new ApiExceptions.ChecksumMismatchException("Inference timeline artifact failed SHA-256 verification.");
        }

        FastApiInferenceClient.FastApiTimelineSliceResponse slice = fastApiClient.timelineSlice(
                new FastApiInferenceClient.FastApiTimelineSliceRequest(
                        runId,
                        tlCtx.outputNpzKey(),
                        tlCtx.outputNpzSha256(),
                        startS,
                        endS,
                        downsampleFactor
                )
        );
        auditService.recordIndependent(auth, "RUN_TIMELINE_READ", "run:" + runId, DomainEnums.AuditOutcome.ALLOW);
        return new ApiDtos.TimelineSliceApiResponse(
                slice.run_id(),
                sessionId,
                SessionService.toProvenance(tlCtx.cohortOrigin()),
                SessionService.toProvenanceLabel(tlCtx.cohortOrigin()),
                tlCtx.modelTag(),
                tlCtx.bundleSha256(),
                tlCtx.qualityAssessmentId(),
                tlCtx.syncContractUsed(),
                tlCtx.outputNpzSha256(),
                slice.n_points(),
                slice.start_s(),
                slice.end_s(),
                slice.downsample_factor(),
                slice.t_rel_s(),
                slice.spo2_1hz(),
                slice.prob_1hz(),
                slice.abstain_mask(),
                slice.gate_phys(),
                slice.gate_audio(),
                slice.phys_mask_effective(),
                slice.audio_mask_effective(),
                slice.research_disclaimer()
        );
    }

    private ModelVersionEntity resolveActiveModelVersion(String requestedTag) {
        ModelVersionEntity entity;
        if (requestedTag != null && !requestedTag.isBlank()) {
            entity = modelVersionRepository.findByModelTag(requestedTag.trim())
                    .orElseThrow(() -> new ApiExceptions.InvalidRequestException(
                            "UNKNOWN_MODEL_TAG", "Requested modelTag is not registered."
                    ));
            if (!entity.isActiveForResearch()) {
                throw new ApiExceptions.InferenceNotReadyException(
                        "Requested model version is not active for research runtime inference."
                );
            }
        } else {
            entity = modelVersionRepository.findFirstByActiveForResearchTrueOrderByCreatedAtDesc()
                    .orElseThrow(() -> new ApiExceptions.InferenceNotReadyException(
                            "No active qualified model version is registered."
                    ));
        }
        return entity;
    }

    private void verifyAndEnforceAudioAdmissionBudget(
            StreamAssetRef audio,
            StreamAssetRef spo2,
            double slope,
            double interceptS,
            Authentication auth,
            String opLabel,
            String checksumAuditAction,
            UUID sessionId
    ) {
        if (audio == null) {
            verifyAssetDigestsWithAudit(null, spo2, auth, checksumAuditAction, sessionId);
            return;
        }
        StreamValidator.FinalizationStreamMetrics wavMeta;
        StreamValidator.FinalizationStreamMetrics spo2Meta = null;
        try {
            wavMeta = blobStorage.inspectVerifiedAsset(
                    audio.storageKey(),
                    audio.sha256Hex(),
                    path -> streamValidator.inspectForFinalization(DomainEnums.StreamKind.RAW_AUDIO_WAV, path)
            );
            if (spo2 != null) {
                spo2Meta = blobStorage.inspectVerifiedAsset(
                        spo2.storageKey(),
                        spo2.sha256Hex(),
                        path -> streamValidator.inspectForFinalization(DomainEnums.StreamKind.SPO2_1HZ_CSV, path)
                );
            }
        } catch (ApiExceptions.ChecksumMismatchException ex) {
            auditService.recordIndependent(auth, checksumAuditAction, "session:" + sessionId, DomainEnums.AuditOutcome.ERROR);
            throw ex;
        }

        long frameCount = wavMeta.wavFrameCount() != null
                ? wavMeta.wavFrameCount()
                : Math.round(wavMeta.wavDurationSeconds() * wavMeta.sampleRateHz());
        long estRaw4kSamples = (frameCount * CANONICAL_AUDIO_SR_HZ + wavMeta.sampleRateHz() - 1L) / wavMeta.sampleRateHz();
        long nSpo2 = (spo2Meta != null && spo2Meta.csvLastTimestampS() != null)
                ? Math.max(1L, (long) Math.ceil(spo2Meta.csvLastTimestampS()) + 1L)
                : 0L;
        long nCsvRows = (spo2Meta != null && spo2Meta.csvRowCount() != null) ? spo2Meta.csvRowCount() : 0L;
        double wavDurS = wavMeta.wavDurationSeconds() != null
                ? wavMeta.wavDurationSeconds()
                : (double) frameCount / (double) wavMeta.sampleRateHz();
        double mappedEndS = interceptS + slope * wavDurS;
        if (!Double.isFinite(mappedEndS)) {
            throw new ApiExceptions.InvalidRequestException("INVALID_SYNC_PARAMS", "Non-finite mapped audio bounds.");
        }
        long audioEnd1hz = mappedEndS > 0.0
                ? Math.max(1L, (long) Math.floor(mappedEndS + 1e-12))
                : 0L;
        long nTarget1hz = nSpo2 > 0L
                ? Math.max(nSpo2, audioEnd1hz)
                : Math.max(1L, audioEnd1hz);

        if (nTarget1hz > (long) MAX_DURATION_SECONDS) {
            throw new ApiExceptions.InvalidRequestException(
                    "INVALID_AUDIO_DURATION",
                    "Audio timeline exceeds 172800s maximum limit."
            );
        }

        long maxSamples = appProperties.inference().effectiveMaxProcessedAudioSamples();
        int maxBudgetMb = appProperties.inference().effectiveMaxAudioMemoryBudgetMb();
        long budgetBytes = (long) maxBudgetMb * 1024L * 1024L;
        long processedSamples = nTarget1hz * CANONICAL_AUDIO_SR_HZ;
        long estMemBytes = Math.max(
                estRaw4kSamples * 2L + processedSamples * 4L + 76L * 1024L * 1024L,
                nTarget1hz * 160_000L + 256L * 1024L * 1024L
        );

        if (estRaw4kSamples > maxSamples || processedSamples > maxSamples || estMemBytes > budgetBytes) {
            auditService.recordIndependent(auth, opLabel + "_AUDIO_BUDGET_REJECT", "session:" + sessionId, DomainEnums.AuditOutcome.DENY);
            throw new ApiExceptions.ApiProblemException(
                    HttpStatus.CONTENT_TOO_LARGE,
                    "AUDIO_WORKLOAD_EXCEEDS_BUDGET",
                    String.format(
                            Locale.ROOT,
                            "Audio workload rejected pre-allocation: target_samples=%d (raw_4k=%d, cap=%d), est_mem_mb=%.1f (budget_mb=%d).",
                            processedSamples, estRaw4kSamples, maxSamples, estMemBytes / (1024.0 * 1024.0), maxBudgetMb
                    )
            );
        }

        double a0 = interceptS;
        double a1 = interceptS + slope * wavMeta.wavDurationSeconds();
        if (!Double.isFinite(a0) || !Double.isFinite(a1)) {
            throw new ApiExceptions.InvalidRequestException("INVALID_SYNC_PARAMS", "Non-finite mapped audio bounds.");
        }
        double overlapS = Math.max(0.0, Math.min((double) nTarget1hz, a1) - Math.max(0.0, a0));
        double spo2OverlapS = nSpo2 > 0L
                ? Math.max(0.0, Math.min((double) nSpo2, a1) - Math.max(0.0, a0))
                : overlapS;
        double coverageRatio = overlapS / (double) nTarget1hz;
        double minCoverage = appProperties.inference().effectiveMinAudioCoverageRatioForLongTimeline();
        double minSpo2Density = appProperties.inference().effectiveMinSpo2DensityForLongAudio();

        if (overlapS <= 0.0 || spo2OverlapS <= 0.0) {
            auditService.recordIndependent(auth, opLabel + "_AUDIO_SPARSE_REJECT", "session:" + sessionId, DomainEnums.AuditOutcome.DENY);
            throw new ApiExceptions.ApiProblemException(
                    HttpStatus.UNPROCESSABLE_CONTENT,
                    "AUDIO_TIMELINE_SPARSE_OR_DISJOINT",
                    "Mapped audio interval has zero positive overlap with target 1 Hz timeline."
            );
        }
        if (nTarget1hz > LONG_TIMELINE_COVERAGE_THRESHOLD_S && coverageRatio < minCoverage) {
            auditService.recordIndependent(auth, opLabel + "_AUDIO_SPARSE_REJECT", "session:" + sessionId, DomainEnums.AuditOutcome.DENY);
            throw new ApiExceptions.ApiProblemException(
                    HttpStatus.UNPROCESSABLE_CONTENT,
                    "AUDIO_TIMELINE_SPARSE_OR_DISJOINT",
                    String.format(
                            Locale.ROOT,
                            "Audio coverage ratio %.4f over %ds timeline is below minimum threshold %.4f.",
                            coverageRatio, nTarget1hz, minCoverage
                    )
            );
        }
        if (nSpo2 > LONG_TIMELINE_COVERAGE_THRESHOLD_S) {
            double spo2Density = (double) nCsvRows / (double) nSpo2;
            if (spo2Density < minSpo2Density) {
                auditService.recordIndependent(auth, opLabel + "_AUDIO_SPARSE_REJECT", "session:" + sessionId, DomainEnums.AuditOutcome.DENY);
                throw new ApiExceptions.ApiProblemException(
                        HttpStatus.UNPROCESSABLE_CONTENT,
                        "AUDIO_TIMELINE_SPARSE_OR_DISJOINT",
                        String.format(
                                Locale.ROOT,
                                "SpO2 CSV density %.4f over %ds timeline is too sparse for audio pairing (minimum %.4f).",
                                spo2Density, nSpo2, minSpo2Density
                        )
                );
            }
        }
    }

    private void verifyAssetDigestsWithAudit(
            StreamAssetRef audio,
            StreamAssetRef spo2,
            Authentication auth,
            String auditAction,
            UUID sessionId
    ) {
        try {
            if (audio != null && !blobStorage.verifySha256(audio.storageKey(), audio.sha256Hex())) {
                throw new ApiExceptions.ChecksumMismatchException("Stored audio WAV failed SHA-256 verification.");
            }
            if (spo2 != null && !blobStorage.verifySha256(spo2.storageKey(), spo2.sha256Hex())) {
                throw new ApiExceptions.ChecksumMismatchException("Stored SpO2 CSV failed SHA-256 verification.");
            }
        } catch (ApiExceptions.ChecksumMismatchException ex) {
            auditService.recordIndependent(auth, auditAction, "session:" + sessionId, DomainEnums.AuditOutcome.ERROR);
            throw ex;
        }
    }

    private void updateRunStage(UUID runId, DomainEnums.JobStatus stage) {
        writeTx.executeWithoutResult(status -> runRepository.findById(runId).ifPresent(run -> {
            if (!TERMINAL_JOB_STATUSES.contains(run.getJobStatus())) {
                run.setJobStatus(stage);
                runRepository.save(run);
            }
        }));
    }

    private void markRunFailed(UUID runId, String errorCode) {
        writeTx.executeWithoutResult(status -> runRepository.findById(runId).ifPresent(run -> {
            if (!TERMINAL_JOB_STATUSES.contains(run.getJobStatus())) {
                run.markFailed(errorCode);
                runRepository.save(run);
                auditService.record(null, "RUN_FAILED", "run:" + runId, DomainEnums.AuditOutcome.ERROR);
            }
        }));
    }

    private String normalizeQcProfile(String raw) {
        if (raw == null || raw.isBlank()) {
            return "R6_Composite_Hardened6B";
        }
        if (!ALLOWED_QC_PROFILES.contains(raw.trim())) {
            throw new ApiExceptions.InvalidRequestException("INVALID_QC_PROFILE", "Unsupported qcRuleProfile: " + raw);
        }
        return raw.trim();
    }

    private String serializeJson(Object value, String fallback) {
        if (value == null) {
            return fallback;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            return fallback;
        }
    }

    private JsonNode parseJsonTree(String rawJson, String fallback) {
        try {
            return objectMapper.readTree(rawJson != null && !rawJson.isBlank() ? rawJson : fallback);
        } catch (Exception ex) {
            return objectMapper.createObjectNode();
        }
    }

    private record SessionEligibilitySnapshot(
            Instant purgedAt,
            DomainEnums.SessionLifecycleStatus lifecycleStatus,
            DomainEnums.CohortOrigin cohortOrigin,
            DomainEnums.SyncContract syncContract,
            Double durationSeconds,
            Double syncSlope,
            Double syncInterceptS,
            Instant finalizedAt
    ) {
        static SessionEligibilitySnapshot from(RecordingSessionEntity session) {
            return new SessionEligibilitySnapshot(
                    session.getPurgedAt(),
                    session.getLifecycleStatus(),
                    session.getPatient() != null ? session.getPatient().getCohortOrigin() : null,
                    session.getSyncContract(),
                    session.getDurationSeconds(),
                    session.getSyncSlope(),
                    session.getSyncInterceptS(),
                    session.getFinalizedAt()
            );
        }
    }

    private record EligibilityReject(String auditAction, ApiExceptions.ApiProblemException exception) {}

    private static final class InternalDenySignal extends RuntimeException {
        final String auditAction;
        final String targetResource;
        final ApiExceptions.ApiProblemException problem;

        InternalDenySignal(String auditAction, String targetResource, ApiExceptions.ApiProblemException problem) {
            super(problem.getMessage(), problem, false, false);
            this.auditAction = auditAction;
            this.targetResource = targetResource;
            this.problem = problem;
        }
    }

    private Optional<EligibilityReject> checkEligibility(SessionEligibilitySnapshot s, String opLabel) {
        if (s.purgedAt() != null
                || s.lifecycleStatus() == DomainEnums.SessionLifecycleStatus.FAILED
                || s.lifecycleStatus() == DomainEnums.SessionLifecycleStatus.ARCHIVED) {
            return Optional.of(new EligibilityReject(
                    opLabel + "_NOT_ELIGIBLE",
                    new ApiExceptions.ConflictException(
                            "SESSION_NOT_ELIGIBLE",
                            "Purged, failed, or archived sessions cannot run quality assessment or inference."
                    )
            ));
        }
        if (s.cohortOrigin() == DomainEnums.CohortOrigin.MESA) {
            return Optional.of(new EligibilityReject(
                    opLabel + "_COHORT_ON_HOLD",
                    new ApiExceptions.InvalidRequestException(
                            "COHORT_ON_HOLD",
                            "Cohort MESA is currently on hold; quality assessment and inference operations are disabled."
                    )
            ));
        }
        if (s.syncContract() != DomainEnums.SyncContract.CONTRACT_A_RETROSPECTIVE) {
            return Optional.of(new EligibilityReject(
                    opLabel + "_BAD_CONTRACT",
                    new ApiExceptions.InvalidRequestException(
                            "UNAPPROVED_SYNC_CONTRACT",
                            "Runtime quality assessment and inference require CONTRACT_A_RETROSPECTIVE alignment."
                    )
            ));
        }
        Double dur = s.durationSeconds();
        if (dur == null || !Double.isFinite(dur) || dur <= 0.0 || dur > MAX_DURATION_SECONDS) {
            return Optional.of(new EligibilityReject(
                    opLabel + "_INVALID_DURATION",
                    new ApiExceptions.InvalidRequestException(
                            "INVALID_DURATION",
                            "Session durationSeconds must be finite and within (0, 172800]."
                    )
            ));
        }
        if (s.syncSlope() != null
                && (!Double.isFinite(s.syncSlope()) || s.syncSlope() < MIN_SYNC_SLOPE || s.syncSlope() > MAX_SYNC_SLOPE)) {
            return Optional.of(new EligibilityReject(
                    opLabel + "_INVALID_SYNC",
                    new ApiExceptions.InvalidRequestException("INVALID_SYNC_PARAMS", "syncSlope must be finite and within [0.1, 10.0].")
            ));
        }
        if (s.syncInterceptS() != null
                && (!Double.isFinite(s.syncInterceptS()) || Math.abs(s.syncInterceptS()) > MAX_SYNC_INTERCEPT_ABS)) {
            return Optional.of(new EligibilityReject(
                    opLabel + "_INVALID_SYNC",
                    new ApiExceptions.InvalidRequestException("INVALID_SYNC_PARAMS", "syncInterceptS must be finite and within [-172800, 172800].")
            ));
        }
        if (s.finalizedAt() == null) {
            return Optional.of(new EligibilityReject(
                    opLabel + "_UNFINALIZED",
                    new ApiExceptions.ConflictException(
                            "SESSION_NOT_FINALIZED",
                            "Recording session must be finalized before retrospective quality assessment or inference."
                    )
            ));
        }
        return Optional.empty();
    }

    private void requireEligibleOutsideTx(
            SessionEligibilitySnapshot snap,
            String opLabel,
            UUID sessionId,
            Authentication auth
    ) {
        Optional<EligibilityReject> reject = checkEligibility(snap, opLabel);
        if (reject.isPresent()) {
            auditService.recordIndependent(auth, reject.get().auditAction(), "session:" + sessionId, DomainEnums.AuditOutcome.DENY);
            throw reject.get().exception();
        }
    }

    private static boolean isTransientDatabaseFailure(Throwable ex) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof DurableInferenceQueueService.StaleWorkerLeaseException
                    || cur instanceof GpuResourceLeaseService.StaleGpuLeaseException) {
                return false;
            }
            if (cur instanceof DataAccessException
                    || cur instanceof TransactionException
                    || cur instanceof PersistenceException
                    || cur instanceof SQLException) {
                return true;
            }
            cur = cur.getCause() == cur ? null : cur.getCause();
        }
        return false;
    }

    private static boolean isActiveRunConstraintViolation(DataIntegrityViolationException ex) {
        Throwable cur = ex;
        while (cur != null) {
            String msg = cur.getMessage();
            if (msg != null && msg.toLowerCase(Locale.ROOT).contains("uq_prediction_runs_single_active_per_session")) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private ApiDtos.QualityAssessmentResponse toQualityResponse(
            SignalQualityAssessmentEntity q,
            UUID sessionId,
            DomainEnums.CohortOrigin cohortOrigin,
            DomainEnums.SyncContract syncContract
    ) {
        return new ApiDtos.QualityAssessmentResponse(
                q.getQcId(),
                sessionId,
                SessionService.toProvenance(cohortOrigin),
                SessionService.toProvenanceLabel(cohortOrigin),
                syncContract,
                q.getQcSchemaVersion(),
                q.getValidAudioPct(),
                q.getValidSpo2Pct(),
                q.getClippedMaskedPct(),
                parseJsonTree(q.getFeatureQuantilesJson(), "{}"),
                q.getAssessedAt(),
                SessionService.RESEARCH_DISCLAIMER
        );
    }

    private ApiDtos.PredictionRunResponse toRunResponse(
            PredictionRunEntity r,
            String modelTag,
            String bundleSha256,
            DomainEnums.CohortOrigin cohortOrigin
    ) {
        return new ApiDtos.PredictionRunResponse(
                r.getRunId(),
                r.getSession().getSessionId(),
                SessionService.toProvenance(cohortOrigin),
                SessionService.toProvenanceLabel(cohortOrigin),
                modelTag,
                bundleSha256,
                r.getQualityAssessmentId(),
                r.getJobStatus(),
                r.getCalibrationStatus(),
                r.getSyncContractUsed(),
                r.getOperatingRegime(),
                r.getQcRuleProfile(),
                r.isApplyQualitySafetyRules(),
                r.getCalibratorSha256(),
                parseJsonTree(r.getHysteresisConfigJson(), "{}"),
                parseJsonTree(r.getHardQualityMaskedReasonsJson(), "[]"),
                r.getOutputNpzSha256(),
                r.getAbstainPct(),
                r.getAudioActivePct(),
                r.getSpo2ActivePct(),
                r.getMeanGatePhys(),
                r.getMeanGateAudio(),
                r.getMaxGateAudioObserved(),
                r.getEventRatePerValidHour(),
                r.getErrorCode(),
                r.getCreatedAt(),
                r.getCompletedAt(),
                SessionService.RESEARCH_DISCLAIMER
        );
    }
}
