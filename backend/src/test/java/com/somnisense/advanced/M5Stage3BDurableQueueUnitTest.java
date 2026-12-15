package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.somnisense.advanced.config.AppProperties;
import com.somnisense.advanced.service.DurableInferenceQueueService;
import com.somnisense.advanced.service.FastApiInferenceClient;
import com.somnisense.advanced.service.InferenceRetryPolicy;
import com.somnisense.advanced.storage.BlobStoragePort;
import com.somnisense.advanced.storage.LocalFilesystemBlobStorageAdapter;
import com.somnisense.advanced.web.ApiExceptions;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;

class M5Stage3BDurableQueueUnitTest {

    @TempDir
    Path tempDir;

    @Test
    void stagingPathAvoidsDotStagingAndIncludesAttemptFencingAndLeaseToken() {
        UUID tenantId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID modelId = UUID.randomUUID();
        UUID leaseToken = UUID.randomUUID();

        var lease = new DurableInferenceQueueService.ClaimedRunLease(
                tenantId, runId, sessionId, modelId, "worker-1", leaseToken, 3L, 2, 3, Instant.now().plusSeconds(60)
        );

        String stagingKey = lease.stagingOutputNpzKey();
        String canonicalKey = lease.canonicalOutputNpzKey();

        assertThat(stagingKey).doesNotContain(".staging");
        assertThat(stagingKey).isEqualTo("sessions/" + sessionId + "/runs/" + runId + "/attempts/2_3_" + leaseToken + ".npz");
        assertThat(canonicalKey).isEqualTo("sessions/" + sessionId + "/runs/" + runId + "/published/2_3_" + leaseToken + ".npz");
        assertThat(canonicalKey).isNotEqualTo(stagingKey);

        UUID nextToken = UUID.randomUUID();
        var nextAttemptLease = new DurableInferenceQueueService.ClaimedRunLease(
                tenantId, runId, sessionId, modelId, "worker-2", nextToken, 4L, 3, 3, Instant.now().plusSeconds(60)
        );
        assertThat(nextAttemptLease.canonicalOutputNpzKey())
                .isEqualTo("sessions/" + sessionId + "/runs/" + runId + "/published/3_4_" + nextToken + ".npz")
                .isNotEqualTo(canonicalKey);
    }

    @Test
    void retryClassificationDistinguishesTransientFromNonRetryableFailures() {
        InferenceRetryPolicy policy = new InferenceRetryPolicy(java.time.Clock.systemUTC(), bound -> 0L);
        assertThat(policy.classify(new FastApiInferenceClient.InferenceConnectException("connect refused"),
                InferenceRetryPolicy.ExecutionPhase.REQUEST_SENT))
                .isEqualTo(InferenceRetryPolicy.FailureClass.TRANSIENT);
        assertThat(policy.classify(
                new ApiExceptions.UpstreamInferenceException(HttpStatus.SERVICE_UNAVAILABLE, "INFERENCE_UNAVAILABLE", "down"),
                InferenceRetryPolicy.ExecutionPhase.RESPONSE_RECEIVED))
                .isEqualTo(InferenceRetryPolicy.FailureClass.AMBIGUOUS);
        assertThat(policy.classify(new org.springframework.web.client.ResourceAccessException("transport"),
                InferenceRetryPolicy.ExecutionPhase.REQUEST_SENT))
                .isEqualTo(InferenceRetryPolicy.FailureClass.AMBIGUOUS);
        assertThat(policy.classify(new java.util.concurrent.TimeoutException("timed out"),
                InferenceRetryPolicy.ExecutionPhase.REQUEST_SENT))
                .isEqualTo(InferenceRetryPolicy.FailureClass.AMBIGUOUS);

        assertThat(policy.classify(
                new ApiExceptions.UpstreamInferenceException(HttpStatus.BAD_GATEWAY, "INFERENCE_AUTH_FAILED", "bad token"),
                InferenceRetryPolicy.ExecutionPhase.RESPONSE_RECEIVED))
                .isEqualTo(InferenceRetryPolicy.FailureClass.PERMANENT);
        assertThat(policy.classify(
                new ApiExceptions.UpstreamInferenceException(HttpStatus.BAD_GATEWAY, "UPSTREAM_RESPONSE_MISMATCH", "mismatch"),
                InferenceRetryPolicy.ExecutionPhase.RESPONSE_RECEIVED))
                .isEqualTo(InferenceRetryPolicy.FailureClass.PERMANENT);
        assertThat(policy.classify(new ApiExceptions.ChecksumMismatchException("bad sha"),
                InferenceRetryPolicy.ExecutionPhase.RESPONSE_RECEIVED))
                .isEqualTo(InferenceRetryPolicy.FailureClass.PERMANENT);
        assertThat(policy.classify(new ApiExceptions.InvalidStreamException("corrupt audio"),
                InferenceRetryPolicy.ExecutionPhase.RESPONSE_RECEIVED))
                .isEqualTo(InferenceRetryPolicy.FailureClass.PERMANENT);
        assertThat(policy.classify(new DurableInferenceQueueService.StaleWorkerLeaseException("fenced"),
                InferenceRetryPolicy.ExecutionPhase.OWNERSHIP_UNCERTAIN))
                .isEqualTo(InferenceRetryPolicy.FailureClass.PERMANENT);
    }

    @Test
    void promoteVerifiedBlobPromotesAtomicallyOnlyWhenChecksumMatches() throws Exception {
        AppProperties props = new AppProperties(
                new AppProperties.StorageProperties(tempDir.toAbsolutePath().toString(), 4096L, 4096L),
                null, null, null
        );
        LocalFilesystemBlobStorageAdapter storage = new LocalFilesystemBlobStorageAdapter(props);
        byte[] payload = "synthetic-npz-payload".getBytes(StandardCharsets.UTF_8);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));

        BlobStoragePort.StagedBlob staged = storage.stageValidatedStream(
                new ByteArrayInputStream(payload), 4096, path -> 4000
        );
        String stagingKey = "sessions/" + UUID.randomUUID() + "/runs/" + UUID.randomUUID() + "/attempts/1_1_" + UUID.randomUUID() + ".npz";
        String canonicalKey = "sessions/" + UUID.randomUUID() + "/runs/" + UUID.randomUUID() + ".npz";
        storage.commitStagedBlob(staged, stagingKey);

        assertThatThrownBy(() -> storage.promoteVerifiedBlob(stagingKey, canonicalKey, "0".repeat(64)))
                .isInstanceOf(ApiExceptions.ChecksumMismatchException.class);
        assertThat(storage.exists(canonicalKey)).isFalse();
        assertThat(storage.exists(stagingKey)).isTrue();

        storage.promoteVerifiedBlob(stagingKey, canonicalKey, sha);
        assertThat(storage.exists(canonicalKey)).isTrue();
        assertThat(storage.verifySha256(canonicalKey, sha)).isTrue();
        assertThat(storage.exists(stagingKey)).isFalse();
    }
}
