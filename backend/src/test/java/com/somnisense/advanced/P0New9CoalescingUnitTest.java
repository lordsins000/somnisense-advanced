package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.somnisense.advanced.config.AppProperties;
import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.ModelVersionEntity;
import com.somnisense.advanced.domain.PatientEntity;
import com.somnisense.advanced.domain.PredictionRunEntity;
import com.somnisense.advanced.domain.RecordingSessionEntity;
import com.somnisense.advanced.domain.SignalQualityAssessmentEntity;
import com.somnisense.advanced.domain.StreamAssetEntity;
import com.somnisense.advanced.repository.ModelVersionRepository;
import com.somnisense.advanced.repository.PredictedEventIntervalRepository;
import com.somnisense.advanced.repository.PredictionRunRepository;
import com.somnisense.advanced.repository.RecordingSessionRepository;
import com.somnisense.advanced.repository.SignalQualityAssessmentRepository;
import com.somnisense.advanced.repository.StreamAssetRepository;
import com.somnisense.advanced.security.DbContextHolder;
import com.somnisense.advanced.security.DbExecutionContext;
import com.somnisense.advanced.service.AuditService;
import com.somnisense.advanced.service.DurableInferenceQueueService;
import com.somnisense.advanced.service.FastApiInferenceClient;
import com.somnisense.advanced.service.GpuResourceLeaseService;
import com.somnisense.advanced.service.InferenceOrchestrationService;
import com.somnisense.advanced.service.StreamValidator;
import com.somnisense.advanced.storage.BlobStoragePort;
import com.somnisense.advanced.storage.LocalFilesystemBlobStorageAdapter;
import com.somnisense.advanced.web.ApiDtos;
import com.somnisense.advanced.web.ApiExceptions;
import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.task.TaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import tools.jackson.databind.ObjectMapper;

/**
 * Deterministic unit tests for P0 NEW-9 tenant-level queue dispatch coalescing:
 * - Single queued/running drain task per tenant across burst dispatches
 * - Zero lost signals on enqueue-during-drain-exit race
 * - Executor saturation deferral (QUEUED preserved, zero EXECUTOR_QUEUE_FULL) & bounded recovery
 * - Executor shutdown survival + startup recovery resumption
 * - Legacy non-durable path preservation (still throws 503 EXECUTOR_QUEUE_FULL)
 */
class P0New9CoalescingUnitTest {

    @TempDir
    Path tempDir;

    private static final class UnitHarness {
        final RecordingSessionRepository sessionRepo = mock(RecordingSessionRepository.class);
        final StreamAssetRepository streamRepo = mock(StreamAssetRepository.class);
        final SignalQualityAssessmentRepository qcRepo = mock(SignalQualityAssessmentRepository.class);
        final ModelVersionRepository modelRepo = mock(ModelVersionRepository.class);
        final PredictionRunRepository runRepo = mock(PredictionRunRepository.class);
        final PredictedEventIntervalRepository eventRepo = mock(PredictedEventIntervalRepository.class);
        final AuditService auditService = mock(AuditService.class);
        final FastApiInferenceClient fastApiClient = mock(FastApiInferenceClient.class);
        final DurableInferenceQueueService queueService = mock(DurableInferenceQueueService.class);
        final Map<UUID, PredictionRunEntity> savedRuns = new ConcurrentHashMap<>();
        final List<PredictionRunEntity> saveHistory = Collections.synchronizedList(new ArrayList<>());
        final LocalFilesystemBlobStorageAdapter blobStorage;
        final AppProperties props;
        final InferenceOrchestrationService service;

        UnitHarness(Path root, TaskExecutor executor, boolean attachDurableQueue) throws Exception {
            this.props = new AppProperties(
                    new AppProperties.StorageProperties(root.toAbsolutePath().toString(), 4_000_000L, 1_000_000L),
                    new AppProperties.SecurityProperties(true, "unit-local-jwt-secret-0123456789abcdef"),
                    new AppProperties.AsyncProperties(1, 1, 2, 300),
                    new AppProperties.InferenceProperties(true, "http://127.0.0.1:8090", "unit-token-0123456789abcdef", 5, 120)
            );
            this.blobStorage = new LocalFilesystemBlobStorageAdapter(props);
            this.service = new InferenceOrchestrationService(
                    sessionRepo,
                    streamRepo,
                    qcRepo,
                    modelRepo,
                    runRepo,
                    eventRepo,
                    blobStorage,
                    new StreamValidator(new ObjectMapper()),
                    fastApiClient,
                    auditService,
                    props,
                    new ObjectMapper(),
                    executor,
                    new NoOpTxManager(),
                    null,
                    null
            );
            if (attachDurableQueue) {
                this.service.setDurableQueueService(queueService);
            }
            this.service.setBusyRetryBackoffMillis(15L, 30L);

            lenient().when(runRepo.save(any())).thenAnswer(inv -> recordSavedRun(inv.getArgument(0)));
            lenient().when(runRepo.saveAndFlush(any())).thenAnswer(inv -> recordSavedRun(inv.getArgument(0)));
            lenient().when(runRepo.findById(any())).thenAnswer(inv -> Optional.ofNullable(savedRuns.get(inv.getArgument(0))));
            lenient().when(runRepo.existsBySession_SessionIdAndJobStatusIn(any(), any())).thenReturn(false);

            ModelVersionEntity mv = new ModelVersionEntity(
                    "P6B_Hardened6B_DualPath_PlattCal_v1",
                    "DualPath",
                    DomainEnums.CalibrationKind.platt,
                    "a".repeat(64),
                    "b".repeat(64),
                    "models/manifest.json",
                    true
            );
            ReflectionTestUtils.setField(mv, "modelVersionId", UUID.randomUUID());
            lenient().when(modelRepo.findFirstByActiveForResearchTrueOrderByCreatedAtDesc()).thenReturn(Optional.of(mv));
            lenient().when(modelRepo.findByModelTag(any())).thenReturn(Optional.of(mv));
            lenient().when(fastApiClient.isInferenceServiceReady()).thenReturn(true);
        }

        private PredictionRunEntity recordSavedRun(PredictionRunEntity entity) {
            if (entity.getRunId() == null) {
                ReflectionTestUtils.setField(entity, "runId", UUID.randomUUID());
            }
            savedRuns.put(entity.getRunId(), entity);
            saveHistory.add(entity);
            return entity;
        }

        UUID registerSessionWithAssets(UUID tenantId, String pseudonym) throws Exception {
            UUID patientId = UUID.randomUUID();
            UUID sessionId = UUID.randomUUID();
            PatientEntity patient = new PatientEntity(pseudonym, DomainEnums.CohortOrigin.APSAA_V2, tenantId);
            ReflectionTestUtils.setField(patient, "patientId", patientId);

            RecordingSessionEntity session = new RecordingSessionEntity(
                    patient,
                    "unit_res",
                    DomainEnums.SyncContract.CONTRACT_A_RETROSPECTIVE,
                    1.0,
                    0.0,
                    60.0,
                    tenantId
            );
            ReflectionTestUtils.setField(session, "sessionId", sessionId);
            session.setLifecycleStatus(DomainEnums.SessionLifecycleStatus.SYNC_AUDITED);
            session.setFinalizedAt(Instant.now());

            byte[] wavBytes = buildValidPcm16Wav(4000, 1);
            String wavKey = "sessions/" + sessionId + "/audio.wav";
            BlobStoragePort.StagedBlob stagedWav = blobStorage.stageValidatedStream(
                    new ByteArrayInputStream(wavBytes), wavBytes.length + 1024L, p -> 4000);
            blobStorage.commitStagedBlob(stagedWav, wavKey);
            String wavSha = sha256(wavBytes);
            StreamAssetEntity wavAsset = new StreamAssetEntity(
                    session, DomainEnums.StreamKind.RAW_AUDIO_WAV, wavKey, wavSha, (long) wavBytes.length, 4000);
            ReflectionTestUtils.setField(wavAsset, "assetId", UUID.randomUUID());

            byte[] csvBytes = "t_rel_s,spo2_pct\n0,97.0\n1,96.0\n".getBytes(StandardCharsets.UTF_8);
            String csvKey = "sessions/" + sessionId + "/spo2.csv";
            BlobStoragePort.StagedBlob stagedCsv = blobStorage.stageValidatedStream(
                    new ByteArrayInputStream(csvBytes), csvBytes.length + 1024L, p -> 1);
            blobStorage.commitStagedBlob(stagedCsv, csvKey);
            String csvSha = sha256(csvBytes);
            StreamAssetEntity csvAsset = new StreamAssetEntity(
                    session, DomainEnums.StreamKind.SPO2_1HZ_CSV, csvKey, csvSha, (long) csvBytes.length, 1);
            ReflectionTestUtils.setField(csvAsset, "assetId", UUID.randomUUID());

            SignalQualityAssessmentEntity qc = new SignalQualityAssessmentEntity(
                    session, "phase6b_qc_24_v1", 100.0f, 100.0f, 0.0f, "{}");
            ReflectionTestUtils.setField(qc, "qcId", UUID.randomUUID());

            lenient().when(sessionRepo.findById(sessionId)).thenReturn(Optional.of(session));
            lenient().when(sessionRepo.findWithPatientBySessionId(sessionId)).thenReturn(Optional.of(session));
            lenient().when(sessionRepo.findLockedBySessionId(sessionId)).thenReturn(Optional.of(session));
            lenient().when(streamRepo.findAllBySession_SessionIdOrderByCreatedAtAsc(sessionId))
                    .thenReturn(List.of(wavAsset, csvAsset));
            lenient().when(streamRepo.findBySession_SessionIdAndStreamKind(sessionId, DomainEnums.StreamKind.RAW_AUDIO_WAV))
                    .thenReturn(Optional.of(wavAsset));
            lenient().when(streamRepo.findBySession_SessionIdAndStreamKind(sessionId, DomainEnums.StreamKind.SPO2_1HZ_CSV))
                    .thenReturn(Optional.of(csvAsset));
            lenient().when(qcRepo.findFirstBySession_SessionIdOrderByAssessedAtDescQcIdDesc(sessionId))
                    .thenReturn(Optional.of(qc));
            return sessionId;
        }
    }

    @Test
    void coalescesBurstSignalsToAtMostOneQueuedOrRunningTaskPerTenant() throws Exception {
        UUID tenantId = UUID.randomUUID();
        ThreadPoolTaskExecutor realExecutor = new ThreadPoolTaskExecutor();
        realExecutor.setCorePoolSize(1);
        realExecutor.setMaxPoolSize(1);
        realExecutor.setQueueCapacity(2);
        realExecutor.setThreadNamePrefix("unit-coalesce-");
        realExecutor.initialize();

        AtomicInteger submittedTasks = new AtomicInteger();
        TaskExecutor countingExecutor = runnable -> {
            submittedTasks.incrementAndGet();
            realExecutor.execute(runnable);
        };

        try {
            UnitHarness h = new UnitHarness(tempDir, countingExecutor, true);
            List<UUID> sessionIds = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                sessionIds.add(h.registerSessionWithAssets(tenantId, "ADV_UNIT_" + (10000 + i)));
            }

            // Phase A: hold the single executor thread busy so submitted task stays QUEUED (`taskQueued == true`)
            CountDownLatch holdExecutor = new CountDownLatch(1);
            CountDownLatch executorBusy = new CountDownLatch(1);
            realExecutor.execute(() -> {
                executorBusy.countDown();
                await(holdExecutor, 5);
            });
            assertThat(executorBusy.await(5, TimeUnit.SECONDS)).isTrue();

            CountDownLatch inDrain = new CountDownLatch(1);
            CountDownLatch releaseDrain = new CountDownLatch(1);
            AtomicInteger claimCheckCount = new AtomicInteger();
            when(h.queueService.hasClaimableQueuedRuns(tenantId)).thenAnswer(inv -> {
                int c = claimCheckCount.incrementAndGet();
                if (c == 1) {
                    inDrain.countDown();
                    await(releaseDrain, 5);
                }
                return false;
            });
            when(h.queueService.findNextDelayedRetryWait(tenantId)).thenReturn(Optional.empty());

            // 10 enqueues arrive while `taskQueued == true`
            Authentication auth = researcherAuth("unit_res");
            for (int i = 0; i < 10; i++) {
                UUID sid = sessionIds.get(i);
                var resp = DbContextHolder.runWithContext(
                        DbExecutionContext.authenticatedUser(tenantId, UUID.randomUUID(), "unit_res",
                                Set.of("ROLE_researcher_analyst"), "somnisense-local-dev", "unit_res"),
                        () -> h.service.enqueueRun(sid, null, auth)
                );
                assertThat(resp.jobStatus()).isEqualTo(DomainEnums.JobStatus.QUEUED);
            }
            assertThat(submittedTasks.get()).isEqualTo(1);

            // Release executor blocker so the single queued drain task enters `draining == true`
            holdExecutor.countDown();
            assertThat(inDrain.await(5, TimeUnit.SECONDS)).isTrue();

            // Phase B: 10 more enqueues arrive concurrently while `draining == true`
            for (int i = 10; i < 20; i++) {
                UUID sid = sessionIds.get(i);
                var resp = DbContextHolder.runWithContext(
                        DbExecutionContext.authenticatedUser(tenantId, UUID.randomUUID(), "unit_res",
                                Set.of("ROLE_researcher_analyst"), "somnisense-local-dev", "unit_res"),
                        () -> h.service.enqueueRun(sid, null, auth)
                );
                assertThat(resp.jobStatus()).isEqualTo(DomainEnums.JobStatus.QUEUED);
            }
            // Zero additional submissions while queued or actively draining
            assertThat(submittedTasks.get()).isEqualTo(1);

            releaseDrain.countDown();
            waitUntil(() -> claimCheckCount.get() >= 2, 5000);
            // Verify still exactly 1 task submitted across all 20 enqueues, and the drain re-checked rerunRequested cleanly
            assertThat(submittedTasks.get()).isEqualTo(1);
            assertThat(claimCheckCount.get()).isGreaterThanOrEqualTo(2);
        } finally {
            realExecutor.shutdown();
        }
    }

    @Test
    void enqueueDuringDrainExitRaceNeverLosesSignalOrDuplicatesDispatch() throws Exception {
        UUID tenantId = UUID.randomUUID();
        ExecutorService singleExec = Executors.newSingleThreadExecutor();
        AtomicInteger submittedTasks = new AtomicInteger();
        TaskExecutor countingExecutor = runnable -> {
            submittedTasks.incrementAndGet();
            singleExec.execute(runnable);
        };

        try {
            UnitHarness h = new UnitHarness(tempDir, countingExecutor, true);
            UUID sid1 = h.registerSessionWithAssets(tenantId, "ADV_RACE_10001");
            UUID sid2 = h.registerSessionWithAssets(tenantId, "ADV_RACE_10002");

            CountDownLatch inExitWindow = new CountDownLatch(1);
            CountDownLatch releaseExitWindow = new CountDownLatch(1);
            AtomicBoolean run2Claimed = new AtomicBoolean(false);
            AtomicInteger hasClaimablePass = new AtomicInteger();

            // Pass 1 sees no claimable work (simulating Run 1 already finished cleanly), then pauses in findNextDelayedRetryWait
            // right before the `synchronized (slot)` exit check. Pass 2 (after rerunRequested) returns true and claims Run 2.
            when(h.queueService.hasClaimableQueuedRuns(tenantId)).thenAnswer(inv -> hasClaimablePass.incrementAndGet() == 2);
            when(h.queueService.findNextDelayedRetryWait(tenantId)).thenAnswer(inv -> {
                if (hasClaimablePass.get() == 1) {
                    inExitWindow.countDown();
                    await(releaseExitWindow, 5);
                }
                return Optional.empty();
            });
            when(h.queueService.claimNextQueuedRun(eq(tenantId), any(), any())).thenAnswer(inv -> {
                run2Claimed.set(true);
                return Optional.empty();
            });

            Authentication auth = researcherAuth("race_res");
            DbContextHolder.runWithContext(
                    DbExecutionContext.authenticatedUser(tenantId, UUID.randomUUID(), "race_res",
                            Set.of("ROLE_researcher_analyst"), "somnisense-local-dev", "race_res"),
                    () -> h.service.enqueueRun(sid1, null, auth)
            );

            // Thread 1 now sits right between `hasClaimableQueuedRuns == false` and clearing `slot.draining`
            assertThat(inExitWindow.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(submittedTasks.get()).isEqualTo(1);

            // Thread 2 enqueues Run 2 right inside the drain-exit race window
            var resp2 = DbContextHolder.runWithContext(
                    DbExecutionContext.authenticatedUser(tenantId, UUID.randomUUID(), "race_res",
                            Set.of("ROLE_researcher_analyst"), "somnisense-local-dev", "race_res"),
                    () -> h.service.enqueueRun(sid2, null, auth)
            );
            assertThat(resp2.jobStatus()).isEqualTo(DomainEnums.JobStatus.QUEUED);
            // Must coalesce into `slot.rerunRequested = true` without a redundant executor task
            assertThat(submittedTasks.get()).isEqualTo(1);

            // Unblock Thread 1 exit check -> must loop instead of exiting and drain Run 2!
            releaseExitWindow.countDown();
            waitUntil(run2Claimed::get, 5000);
            assertThat(run2Claimed.get()).isTrue();
            assertThat(submittedTasks.get()).isEqualTo(1);
        } finally {
            singleExec.shutdownNow();
        }
    }

    @Test
    void executorRejectionDefersDurableEnqueueWithoutFailingRunAndRecoversViaBoundedReschedule() throws Exception {
        UUID tenantId = UUID.randomUUID();
        ExecutorService backing = Executors.newSingleThreadExecutor();
        AtomicInteger attempt = new AtomicInteger();
        CountDownLatch drained = new CountDownLatch(1);
        TaskExecutor flakyExecutor = runnable -> {
            if (attempt.incrementAndGet() == 1) {
                throw new TaskRejectedException("Bounded executor saturated");
            }
            backing.execute(runnable);
        };

        try {
            UnitHarness h = new UnitHarness(tempDir, flakyExecutor, true);
            UUID sid = h.registerSessionWithAssets(tenantId, "ADV_DEFER_10001");
            when(h.queueService.hasClaimableQueuedRuns(tenantId)).thenAnswer(inv -> {
                drained.countDown();
                return false;
            });
            when(h.queueService.findNextDelayedRetryWait(tenantId)).thenReturn(Optional.empty());

            Authentication auth = researcherAuth("defer_res");
            var resp = DbContextHolder.runWithContext(
                    DbExecutionContext.authenticatedUser(tenantId, UUID.randomUUID(), "defer_res",
                            Set.of("ROLE_researcher_analyst"), "somnisense-local-dev", "defer_res"),
                    () -> h.service.enqueueRun(sid, null, auth)
            );

            assertThat(resp.jobStatus()).isEqualTo(DomainEnums.JobStatus.QUEUED);
            assertThat(drained.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(attempt.get()).isEqualTo(2);
            assertThat(h.saveHistory).allSatisfy(run -> {
                assertThat(run.getJobStatus()).isEqualTo(DomainEnums.JobStatus.QUEUED);
                assertThat(run.getErrorCode()).isNull();
            });
        } finally {
            backing.shutdownNow();
        }
    }

    @Test
    void executorShutdownRejectionExhaustsSafelyAndStartupRecoveryResumesQueuedRun() throws Exception {
        UUID tenantId = UUID.randomUUID();
        AtomicBoolean shuttingDown = new AtomicBoolean(true);
        AtomicInteger rejections = new AtomicInteger();
        ExecutorService backing = Executors.newSingleThreadExecutor();
        TaskExecutor shuttableExecutor = runnable -> {
            if (shuttingDown.get()) {
                rejections.incrementAndGet();
                throw new TaskRejectedException("Executor shutting down");
            }
            backing.execute(runnable);
        };

        try {
            UnitHarness h = new UnitHarness(tempDir, shuttableExecutor, true);
            h.service.setBusyRetryBackoffMillis(5L, 10L);
            UUID sid = h.registerSessionWithAssets(tenantId, "ADV_SHUT_10001");

            Authentication auth = researcherAuth("shut_res");
            var resp = DbContextHolder.runWithContext(
                    DbExecutionContext.authenticatedUser(tenantId, UUID.randomUUID(), "shut_res",
                            Set.of("ROLE_researcher_analyst"), "somnisense-local-dev", "shut_res"),
                    () -> h.service.enqueueRun(sid, null, auth)
            );
            assertThat(resp.jobStatus()).isEqualTo(DomainEnums.JobStatus.QUEUED);

            // Wait for initial rejection + 8 bounded reschedules (= 9 total attempts, capped — no infinite loop)
            waitUntil(() -> rejections.get() >= 9, 5000);
            Thread.sleep(100L);
            assertThat(rejections.get()).isEqualTo(9);
            assertThat(h.saveHistory).allSatisfy(run -> {
                assertThat(run.getJobStatus()).isEqualTo(DomainEnums.JobStatus.QUEUED);
                assertThat(run.getErrorCode()).isNull();
            });

            // Simulate process restart / fresh startup recovery once executor is healthy again
            shuttingDown.set(false);
            CountDownLatch recoveredAndDrained = new CountDownLatch(1);
            when(h.queueService.discoverActiveTenants()).thenReturn(List.of(tenantId));
            when(h.queueService.recoverTenantRuns(tenantId))
                    .thenReturn(new DurableInferenceQueueService.RecoverySummary(1, 0, 0));
            when(h.queueService.hasClaimableQueuedRuns(tenantId)).thenAnswer(inv -> {
                recoveredAndDrained.countDown();
                return false;
            });
            when(h.queueService.findNextDelayedRetryWait(tenantId)).thenReturn(Optional.empty());

            h.service.executeIdempotentRecoveryPass();
            assertThat(recoveredAndDrained.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            backing.shutdownNow();
        }
    }

    @Test
    void legacyNonDurablePathStillMarksRunFailedExecutorQueueFullAndThrows503() throws Exception {
        UUID tenantId = UUID.randomUUID();
        TaskExecutor rejectingExecutor = runnable -> {
            throw new TaskRejectedException("Legacy saturation");
        };

        UnitHarness h = new UnitHarness(tempDir, rejectingExecutor, false);
        UUID sid = h.registerSessionWithAssets(tenantId, "ADV_LEG_10001");
        Authentication auth = researcherAuth("legacy_res");

        assertThatThrownBy(() -> DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(tenantId, UUID.randomUUID(), "legacy_res",
                        Set.of("ROLE_researcher_analyst"), "somnisense-local-dev", "legacy_res"),
                () -> h.service.enqueueRun(sid, null, auth)
        ))
                .isInstanceOf(ApiExceptions.UpstreamInferenceException.class)
                .satisfies(ex -> {
                    var up = (ApiExceptions.UpstreamInferenceException) ex;
                    assertThat(up.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(up.getErrorCode()).isEqualTo("EXECUTOR_QUEUE_FULL");
                });

        verify(h.runRepo, atLeastOnce()).save(any());
        assertThat(h.savedRuns.values())
                .hasSize(1)
                .allSatisfy(run -> {
                    assertThat(run.getJobStatus()).isEqualTo(DomainEnums.JobStatus.FAILED);
                    assertThat(run.getErrorCode()).isEqualTo("EXECUTOR_QUEUE_FULL");
                });
        verify(h.queueService, never()).discoverActiveTenants();
    }

    @Test
    void gpuBusyExitPreservesConcurrentRescheduleTimerWakeupWhenTimerFiresBeforeDrainingCleared() throws Exception {
        UUID tenantId = UUID.randomUUID();
        ExecutorService singleExec = Executors.newSingleThreadExecutor();
        TaskExecutor exec = singleExec::execute;

        try {
            UnitHarness h = new UnitHarness(tempDir, exec, true);
            GpuResourceLeaseService gpuLease = mock(GpuResourceLeaseService.class);
            h.service.setGpuLeaseService(gpuLease);
            h.service.setBusyRetryBackoffMillis(120L, 120L);

            UUID sid1 = h.registerSessionWithAssets(tenantId, "ADV_GPUW_10001");
            UUID sid2 = h.registerSessionWithAssets(tenantId, "ADV_GPUW_10002");

            CountDownLatch inSecondGpuBusy = new CountDownLatch(1);
            CountDownLatch releaseSecondGpuBusy = new CountDownLatch(1);
            CountDownLatch thirdTryReached = new CountDownLatch(1);
            AtomicInteger tryCount = new AtomicInteger();

            when(h.queueService.hasClaimableQueuedRuns(tenantId)).thenReturn(true, true, true, false);
            when(h.queueService.findNextDelayedRetryWait(tenantId)).thenReturn(Optional.empty());
            when(h.queueService.claimNextQueuedRun(eq(tenantId), any(), any())).thenReturn(Optional.empty());
            when(gpuLease.tryAcquire(eq(tenantId), any(), any())).thenAnswer(inv -> {
                int c = tryCount.incrementAndGet();
                if (c == 1) {
                    // Drain 1 defers GPU_LEASE_BUSY and leaves busy-reschedule timer #1 pending (~40ms)
                    return Optional.empty();
                }
                if (c == 2) {
                    // Drain 2 (triggered by enqueueRun #2 before timer #1 fires) pauses until timer #1 fires!
                    inSecondGpuBusy.countDown();
                    await(releaseSecondGpuBusy, 5);
                    return Optional.empty();
                }
                thirdTryReached.countDown();
                return Optional.of(new GpuResourceLeaseService.GpuLeaseHandle(
                        tenantId, "unit-owner", UUID.randomUUID(), c, Instant.now(), Instant.now().plusSeconds(60)));
            });

            Authentication auth = researcherAuth("gpu_race_res");
            // 1. Trigger Drain 1 -> GPU_LEASE_BUSY schedules timer #1 (~40ms)
            DbContextHolder.runWithContext(
                    DbExecutionContext.authenticatedUser(tenantId, UUID.randomUUID(), "gpu_race_res",
                            Set.of("ROLE_researcher_analyst"), "somnisense-local-dev", "gpu_race_res"),
                    () -> h.service.enqueueRun(sid1, null, auth)
            );
            waitUntil(() -> tryCount.get() >= 1, 5000);

            // 2. Immediately enqueue Run #2 before timer #1 fires -> enters Drain 2 while timer #1 is pending
            DbContextHolder.runWithContext(
                    DbExecutionContext.authenticatedUser(tenantId, UUID.randomUUID(), "gpu_race_res",
                            Set.of("ROLE_researcher_analyst"), "somnisense-local-dev", "gpu_race_res"),
                    () -> h.service.enqueueRun(sid2, null, auth)
            );
            assertThat(inSecondGpuBusy.await(5, TimeUnit.SECONDS)).isTrue();

            // 3. Sleep past timer #1 delay (120ms) so timer #1 fires while Drain 2 is still in tryAcquire (sets rerunRequested=true)
            Thread.sleep(180L);
            releaseSecondGpuBusy.countDown();

            // 4. Drain 2 clears slot.draining BEFORE rescheduling and observes rerunRequested == true -> schedules timer #2 -> try #3 runs!
            assertThat(thirdTryReached.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(tryCount.get()).isGreaterThanOrEqualTo(3);
            h.service.shutdownHeartbeatScheduler();
        } finally {
            singleExec.shutdownNow();
        }
    }

    @Test
    void tenGpuBusyDefersFollowedByExecutorRejectionDoesNotHitRejectionCapAndRecovers() throws Exception {
        UUID tenantId = UUID.randomUUID();
        ExecutorService backing = Executors.newSingleThreadExecutor();
        AtomicBoolean rejectOnce = new AtomicBoolean(false);
        AtomicInteger rejections = new AtomicInteger();
        AtomicInteger submissions = new AtomicInteger();
        TaskExecutor selectiveExecutor = runnable -> {
            if (rejectOnce.compareAndSet(true, false)) {
                rejections.incrementAndGet();
                throw new TaskRejectedException("Transient executor saturation after 10 GPU-busy defers");
            }
            submissions.incrementAndGet();
            backing.execute(runnable);
        };

        try {
            UnitHarness h = new UnitHarness(tempDir, selectiveExecutor, true);
            GpuResourceLeaseService gpuLease = mock(GpuResourceLeaseService.class);
            h.service.setGpuLeaseService(gpuLease);
            h.service.setBusyRetryBackoffMillis(25L, 25L);

            UUID sid = h.registerSessionWithAssets(tenantId, "ADV_CONFL_10001");
            CountDownLatch completedPass = new CountDownLatch(1);
            AtomicInteger tryCount = new AtomicInteger();

            when(h.queueService.hasClaimableQueuedRuns(tenantId)).thenReturn(true);
            when(h.queueService.findNextDelayedRetryWait(tenantId)).thenReturn(Optional.empty());
            when(h.queueService.claimNextQueuedRun(eq(tenantId), any(), any())).thenAnswer(inv -> {
                completedPass.countDown();
                return Optional.empty();
            });
            when(gpuLease.tryAcquire(eq(tenantId), any(), any())).thenAnswer(inv -> {
                int c = tryCount.incrementAndGet();
                if (c == 10) {
                    // Right after 10th GPU-busy defer schedules dispatch #11, arm 1 transient TaskRejectedException
                    rejectOnce.set(true);
                }
                if (c <= 10) {
                    return Optional.empty();
                }
                return Optional.of(new GpuResourceLeaseService.GpuLeaseHandle(
                        tenantId, "unit-owner", UUID.randomUUID(), c, Instant.now(), Instant.now().plusSeconds(60)));
            });

            Authentication auth = researcherAuth("confl_res");
            DbContextHolder.runWithContext(
                    DbExecutionContext.authenticatedUser(tenantId, UUID.randomUUID(), "confl_res",
                            Set.of("ROLE_researcher_analyst"), "somnisense-local-dev", "confl_res"),
                    () -> h.service.enqueueRun(sid, null, auth)
            );

            assertThat(completedPass.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(rejections.get()).isEqualTo(1);
            assertThat(tryCount.get()).isGreaterThanOrEqualTo(11);
            assertThat(submissions.get()).isGreaterThanOrEqualTo(11);
            h.service.shutdownHeartbeatScheduler();
        } finally {
            backing.shutdownNow();
        }
    }

    private static Authentication researcherAuth(String subject) {
        return new UsernamePasswordAuthenticationToken(
                subject, "n/a", List.of(new SimpleGrantedAuthority("ROLE_researcher_analyst")));
    }

    private static void await(CountDownLatch latch, long timeoutSeconds) {
        try {
            if (!latch.await(timeoutSeconds, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out awaiting latch");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition, long timeoutMillis)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10L);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private static byte[] buildValidPcm16Wav(int sampleRate, int seconds) {
        int nSamples = sampleRate * seconds;
        int dataSize = nSamples * 2;
        ByteBuffer buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(36 + dataSize);
        buf.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        buf.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(16);
        buf.putShort((short) 1);
        buf.putShort((short) 1);
        buf.putInt(sampleRate);
        buf.putInt(sampleRate * 2);
        buf.putShort((short) 2);
        buf.putShort((short) 16);
        buf.put("data".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(dataSize);
        for (int i = 0; i < nSamples; i++) {
            buf.putShort((short) (Math.sin(2.0 * Math.PI * 220.0 * i / sampleRate) * 4000));
        }
        return buf.array();
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static final class NoOpTxManager extends AbstractPlatformTransactionManager {
        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }
    }
}
