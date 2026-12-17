package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.somnisense.advanced.config.AppProperties;
import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.PatientEntity;
import com.somnisense.advanced.domain.RecordingSessionEntity;
import com.somnisense.advanced.domain.SignalQualityAssessmentEntity;
import com.somnisense.advanced.domain.StreamAssetEntity;
import com.somnisense.advanced.repository.ModelVersionRepository;
import com.somnisense.advanced.repository.PredictedEventIntervalRepository;
import com.somnisense.advanced.repository.PredictionRunRepository;
import com.somnisense.advanced.repository.RecordingSessionRepository;
import com.somnisense.advanced.repository.SessionTenantMapRepository;
import com.somnisense.advanced.repository.SignalQualityAssessmentRepository;
import com.somnisense.advanced.repository.StreamAssetRepository;
import com.somnisense.advanced.repository.TenantRepository;
import com.somnisense.advanced.service.AuditService;
import com.somnisense.advanced.service.FastApiInferenceClient;
import com.somnisense.advanced.service.InferenceOrchestrationService;
import com.somnisense.advanced.service.StreamValidator;
import com.somnisense.advanced.storage.BlobStoragePort;
import com.somnisense.advanced.storage.LocalFilesystemBlobStorageAdapter;
import com.somnisense.advanced.web.ApiDtos;
import com.somnisense.advanced.web.ApiExceptions;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.ObjectMapper;

class WorkstreamBTimestampSyncTest {

    @TempDir
    Path tempDir;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final StreamValidator streamValidator = new StreamValidator(objectMapper);

    private static byte[] buildPcm16Wav(int sampleRateHz, int frameCount) throws Exception {
        byte[] pcm = new byte[frameCount * 2];
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteBuffer hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        hdr.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        hdr.putInt(36 + pcm.length);
        hdr.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        hdr.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        hdr.putInt(16);
        hdr.putShort((short) 1);
        hdr.putShort((short) 1);
        hdr.putInt(sampleRateHz);
        hdr.putInt(sampleRateHz * 2);
        hdr.putShort((short) 2);
        hdr.putShort((short) 16);
        hdr.put("data".getBytes(StandardCharsets.US_ASCII));
        hdr.putInt(pcm.length);
        out.write(hdr.array());
        out.write(pcm);
        return out.toByteArray();
    }

    @Test
    void uploadAndFinalizationEnforceConsistentStrictCsvTimestampContract() throws Exception {
        // 1. Duplicate timestamps rejected consistently at upload for both SPO2_1HZ_CSV and HR_1HZ_CSV
        Path dupSpo2 = tempDir.resolve("dup_spo2.csv");
        Files.writeString(dupSpo2, "t_rel_s,spo2_pct\n0.0,98.0\n1.0,97.0\n1.0,96.0\n", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> streamValidator.validateAndExtractSampleRateHz(DomainEnums.StreamKind.SPO2_1HZ_CSV, dupSpo2))
                .isInstanceOf(ApiExceptions.InvalidStreamException.class);
        assertThatThrownBy(() -> streamValidator.inspectForFinalization(DomainEnums.StreamKind.SPO2_1HZ_CSV, dupSpo2))
                .isInstanceOf(ApiExceptions.InvalidStreamException.class);

        Path dupHr = tempDir.resolve("dup_hr.csv");
        Files.writeString(dupHr, "t_rel_s,hr_bpm\n0.0,70.0\n2.0,71.0\n2.0,72.0\n", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> streamValidator.validateAndExtractSampleRateHz(DomainEnums.StreamKind.HR_1HZ_CSV, dupHr))
                .isInstanceOf(ApiExceptions.InvalidStreamException.class);

        // 2. SPO2_1HZ_CSV rejects numeric header & >172799.0 timestamps identically at upload and finalization
        Path numericHeader = tempDir.resolve("no_hdr.csv");
        Files.writeString(numericHeader, "0.0,98.0\n1.0,97.0\n", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> streamValidator.validateAndExtractSampleRateHz(DomainEnums.StreamKind.SPO2_1HZ_CSV, numericHeader))
                .isInstanceOf(ApiExceptions.InvalidStreamException.class);

        Path over172799 = tempDir.resolve("over_cap.csv");
        Files.writeString(over172799, "t_rel_s,spo2_pct\n0.0,98.0\n172800.0,97.0\n", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> streamValidator.validateAndExtractSampleRateHz(DomainEnums.StreamKind.SPO2_1HZ_CSV, over172799))
                .isInstanceOf(ApiExceptions.InvalidStreamException.class);

        // 3. Valid strictly increasing timestamps with gaps, subseconds, missing tokens, and boundary 172799.0 accepted
        Path validSpo2 = tempDir.resolve("valid_spo2.csv");
        Files.writeString(validSpo2, "t_rel_s,spo2_pct\n0.0,98.0\n0.25,97.5\n0.75,-\n5.0,nan\n172799.0,96.0\n", StandardCharsets.UTF_8);
        assertThat(streamValidator.validateAndExtractSampleRateHz(DomainEnums.StreamKind.SPO2_1HZ_CSV, validSpo2)).isEqualTo(1);
        var metrics = streamValidator.inspectForFinalization(DomainEnums.StreamKind.SPO2_1HZ_CSV, validSpo2);
        assertThat(metrics.csvFirstTimestampS()).isEqualTo(0.0);
        assertThat(metrics.csvLastTimestampS()).isEqualTo(172_799.0);
        assertThat(metrics.csvRowCount()).isEqualTo(5L);

        // 4. Final partial-second WAV (5.5s @ 4kHz) accepted cleanly
        Path partialWav = tempDir.resolve("partial.wav");
        Files.write(partialWav, buildPcm16Wav(4000, 22_000));
        var wavMetrics = streamValidator.inspectForFinalization(DomainEnums.StreamKind.RAW_AUDIO_WAV, partialWav);
        assertThat(wavMetrics.wavDurationSeconds()).isEqualTo(5.5);
    }

    @Test
    @SuppressWarnings("unchecked")
    void audioOnlyAdmissionAppliesSyncSlopeAndInterceptBeforeBudgetAndDisjointChecks() throws Exception {
        Path storageRoot = tempDir.resolve("storage");
        AppProperties props = new AppProperties(
                new AppProperties.StorageProperties(storageRoot.toString(), 2_000_000_000L, 500_000_000L),
                new AppProperties.SecurityProperties(false, "unit-jwt-secret-0123456789abcdef0123456789"),
                new AppProperties.AsyncProperties(1, 1, 4, 300),
                new AppProperties.InferenceProperties(true, "http://127.0.0.1:8090", "token-0123456789abcdef0123456789", 1, 120)
        );
        LocalFilesystemBlobStorageAdapter storage = new LocalFilesystemBlobStorageAdapter(props);

        // Stage a 10-second 4kHz WAV
        byte[] wavBytes = buildPcm16Wav(4000, 40_000);
        BlobStoragePort.StagedBlob stagedWav = storage.stageValidatedStream(
                new ByteArrayInputStream(wavBytes),
                8_000_000L,
                path -> streamValidator.validateAndExtractSampleRateHz(DomainEnums.StreamKind.RAW_AUDIO_WAV, path)
        );
        UUID sessionId = UUID.randomUUID();
        String wavKey = LocalFilesystemBlobStorageAdapter.buildLogicalKey(sessionId, UUID.randomUUID(), "RAW_AUDIO_WAV");
        storage.commitStagedBlob(stagedWav, wavKey);

        UUID tenantId = UUID.randomUUID();
        PatientEntity patient = new PatientEntity("ADV_SDB_0099", DomainEnums.CohortOrigin.SCIENCEDB_19070, tenantId);
        RecordingSessionEntity session = new RecordingSessionEntity(
                patient, "res-1", DomainEnums.SyncContract.CONTRACT_A_RETROSPECTIVE, 1.0, -15.0, 10.0, tenantId);
        ReflectionTestUtils.setField(session, "sessionId", sessionId);
        session.setLifecycleStatus(DomainEnums.SessionLifecycleStatus.STREAM_VALIDATED);
        ReflectionTestUtils.setField(session, "finalizedAt", Instant.now());

        StreamAssetEntity wavAsset = new StreamAssetEntity(
                session, DomainEnums.StreamKind.RAW_AUDIO_WAV, wavKey, stagedWav.sha256Hex(), stagedWav.byteSize(), 4000);

        RecordingSessionRepository sessionRepo = mock(RecordingSessionRepository.class);
        StreamAssetRepository assetRepo = mock(StreamAssetRepository.class);
        SignalQualityAssessmentRepository qcRepo = mock(SignalQualityAssessmentRepository.class);
        FastApiInferenceClient fastApiClient = mock(FastApiInferenceClient.class);
        AuditService audit = mock(AuditService.class);
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(sessionRepo.findWithPatientBySessionId(sessionId)).thenReturn(Optional.of(session));
        when(sessionRepo.findLockedBySessionId(sessionId)).thenReturn(Optional.of(session));
        when(assetRepo.findAllBySession_SessionIdOrderByCreatedAtAsc(sessionId)).thenReturn(List.of(wavAsset));

        InferenceOrchestrationService service = new InferenceOrchestrationService(
                sessionRepo,
                assetRepo,
                qcRepo,
                mock(ModelVersionRepository.class),
                mock(PredictionRunRepository.class),
                mock(PredictedEventIntervalRepository.class),
                storage,
                streamValidator,
                fastApiClient,
                audit,
                props,
                objectMapper,
                new SyncTaskExecutor(),
                txManager,
                mock(ObjectProvider.class),
                mock(ObjectProvider.class)
        );
        var auth = new UsernamePasswordAuthenticationToken("res-1", "n/a", List.of(new SimpleGrantedAuthority("ROLE_researcher_analyst")));

        try {
            // 1. Negative intercept shifting 10s WAV to [-15, -5) is rejected at admission (422 AUDIO_TIMELINE_SPARSE_OR_DISJOINT)
            assertThatThrownBy(() -> service.triggerQualityCheck(sessionId, new ApiDtos.QualityCheckRequest("R6_Composite_Hardened6B"), auth))
                    .isInstanceOf(ApiExceptions.ApiProblemException.class)
                    .satisfies(ex -> {
                        var problem = (ApiExceptions.ApiProblemException) ex;
                        assertThat(problem.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
                        assertThat(problem.getErrorCode()).isEqualTo("AUDIO_TIMELINE_SPARSE_OR_DISJOINT");
                    });

            // 2. Intercept +172795.0 with 10s WAV -> mapped_end_s = 172805s > 172800s -> rejected INVALID_AUDIO_DURATION
            ReflectionTestUtils.setField(session, "syncInterceptS", 172_795.0);
            assertThatThrownBy(() -> service.triggerQualityCheck(sessionId, new ApiDtos.QualityCheckRequest("R6_Composite_Hardened6B"), auth))
                    .isInstanceOf(ApiExceptions.InvalidRequestException.class)
                    .extracting(ex -> ((ApiExceptions.ApiProblemException) ex).getErrorCode())
                    .isEqualTo("INVALID_AUDIO_DURATION");

            // 3. Slope=1.5, intercept=5.0 with 10s WAV -> mapped_end_s = 20s <= 172800 -> passes admission and dispatches QC
            ReflectionTestUtils.setField(session, "syncSlope", 1.5);
            ReflectionTestUtils.setField(session, "syncInterceptS", 5.0);
            when(fastApiClient.qualityAudit(any())).thenReturn(new FastApiInferenceClient.FastApiQualityAuditResponse(
                    sessionId, "phase6b_qc_24_v1", "R6_Composite_Hardened6B", true, false, 4000, 4000,
                    10, 0, 20, 75.0, 75.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.5, "OK", 1.5, 5.0, Map.of(),
                    "NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY"
            ));
            when(qcRepo.save(any(SignalQualityAssessmentEntity.class))).thenAnswer(inv -> inv.getArgument(0));

            var resp = service.triggerQualityCheck(sessionId, new ApiDtos.QualityCheckRequest("R6_Composite_Hardened6B"), auth);
            assertThat(resp.validAudioPct()).isEqualTo(75.0f);
            verify(fastApiClient).qualityAudit(any());

            // 4. P3-A Asymmetric audio > SpO2 (60s WAV + 10s SpO2): canonical timeline uses max(10, 60)=60s, NOT truncated 10s.
            byte[] wav60Bytes = buildPcm16Wav(4000, 60 * 4000);
            BlobStoragePort.StagedBlob stagedWav60 = storage.stageValidatedStream(
                    new ByteArrayInputStream(wav60Bytes),
                    8_000_000L,
                    path -> streamValidator.validateAndExtractSampleRateHz(DomainEnums.StreamKind.RAW_AUDIO_WAV, path)
            );
            String wav60Key = LocalFilesystemBlobStorageAdapter.buildLogicalKey(sessionId, UUID.randomUUID(), "RAW_AUDIO_WAV");
            storage.commitStagedBlob(stagedWav60, wav60Key);
            StreamAssetEntity wav60Asset = new StreamAssetEntity(
                    session, DomainEnums.StreamKind.RAW_AUDIO_WAV, wav60Key, stagedWav60.sha256Hex(), stagedWav60.byteSize(), 4000);

            byte[] spo2Csv10 = "t_rel_s,spo2\n0,97.0\n9,96.0\n".getBytes(StandardCharsets.UTF_8);
            BlobStoragePort.StagedBlob stagedSpo2 = storage.stageValidatedStream(
                    new ByteArrayInputStream(spo2Csv10),
                    1_000_000L,
                    path -> streamValidator.validateAndExtractSampleRateHz(DomainEnums.StreamKind.SPO2_1HZ_CSV, path)
            );
            String spo2Key = LocalFilesystemBlobStorageAdapter.buildLogicalKey(sessionId, UUID.randomUUID(), "SPO2_1HZ_CSV");
            storage.commitStagedBlob(stagedSpo2, spo2Key);
            StreamAssetEntity spo2Asset = new StreamAssetEntity(
                    session, DomainEnums.StreamKind.SPO2_1HZ_CSV, spo2Key, stagedSpo2.sha256Hex(), stagedSpo2.byteSize(), 1);

            ReflectionTestUtils.setField(session, "syncSlope", 1.0);
            ReflectionTestUtils.setField(session, "syncInterceptS", 0.0);
            when(assetRepo.findAllBySession_SessionIdOrderByCreatedAtAsc(sessionId)).thenReturn(List.of(wav60Asset, spo2Asset));

            AppProperties limitedProps = new AppProperties(
                    props.storage(),
                    props.security(),
                    props.async(),
                    new AppProperties.InferenceProperties(true, "http://127.0.0.1:8090", "token-0123456789abcdef0123456789",
                            1, 120, 50L * 4000L, 6144, 0.05, 0.01)
            );
            InferenceOrchestrationService boundedService = new InferenceOrchestrationService(
                    sessionRepo,
                    assetRepo,
                    qcRepo,
                    mock(ModelVersionRepository.class),
                    mock(PredictionRunRepository.class),
                    mock(PredictedEventIntervalRepository.class),
                    storage,
                    streamValidator,
                    fastApiClient,
                    audit,
                    limitedProps,
                    objectMapper,
                    new SyncTaskExecutor(),
                    txManager,
                    mock(ObjectProvider.class),
                    mock(ObjectProvider.class)
            );
            try {
                // 60s WAV + 10s SpO2 requires 240,000 samples > 200,000 limit -> rejected pre-dispatch (never hidden by nSpo2=10)
                assertThatThrownBy(() -> boundedService.triggerQualityCheck(sessionId, new ApiDtos.QualityCheckRequest("R6_Composite_Hardened6B"), auth))
                        .isInstanceOf(ApiExceptions.ApiProblemException.class)
                        .satisfies(ex -> {
                            var problem = (ApiExceptions.ApiProblemException) ex;
                            assertThat(problem.getStatus()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE);
                            assertThat(problem.getErrorCode()).isEqualTo("AUDIO_WORKLOAD_EXCEEDS_BUDGET");
                        });

                // 5. Positive intercept (+50.0) making 10s WAV disjoint from 10s SpO2 [0..10) fails closed 422
                when(assetRepo.findAllBySession_SessionIdOrderByCreatedAtAsc(sessionId)).thenReturn(List.of(wavAsset, spo2Asset));
                ReflectionTestUtils.setField(session, "syncInterceptS", 50.0);
                assertThatThrownBy(() -> service.triggerQualityCheck(sessionId, new ApiDtos.QualityCheckRequest("R6_Composite_Hardened6B"), auth))
                        .isInstanceOf(ApiExceptions.ApiProblemException.class)
                        .satisfies(ex -> assertThat(((ApiExceptions.ApiProblemException) ex).getErrorCode())
                                .isEqualTo("AUDIO_TIMELINE_SPARSE_OR_DISJOINT"));

                // 6. Positive intercept (+5.0) overlapping SpO2 [0..10) and extending audio to 15s (60,000 samples <= 200,000) passes
                ReflectionTestUtils.setField(session, "syncInterceptS", 5.0);
                var respExtended = boundedService.triggerQualityCheck(sessionId, new ApiDtos.QualityCheckRequest("R6_Composite_Hardened6B"), auth);
                assertThat(respExtended.validAudioPct()).isEqualTo(75.0f);
            } finally {
                boundedService.shutdownHeartbeatScheduler();
            }
        } finally {
            service.shutdownHeartbeatScheduler();
        }
    }
}
