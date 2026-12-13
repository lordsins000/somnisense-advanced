package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.somnisense.advanced.config.AppProperties;
import com.somnisense.advanced.storage.BlobStoragePort;
import com.somnisense.advanced.storage.LocalFilesystemBlobStorageAdapter;
import com.somnisense.advanced.web.ApiExceptions;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FilesystemBlobStorageContractTest {

    @TempDir Path root;

    private LocalFilesystemBlobStorageAdapter adapter() {
        return new LocalFilesystemBlobStorageAdapter(new AppProperties(
                new AppProperties.StorageProperties(root.toString(), 1024, 1024), null, null, null));
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @Test
    void acceptsContainedLogicalKeysAndRejectsTraversalAndReservedSegments() {
        var storage = adapter();
        assertThat(storage.resolveSafeContainedPath("sessions/a/streams/audio.wav"))
                .isEqualTo(root.resolve("sessions/a/streams/audio.wav"));
        for (String key : new String[]{"../escape", "sessions/../../escape", "/absolute", "C:/drive",
                "sessions//empty", "sessions/./dot", "sessions/.staging/file"}) {
            assertThatThrownBy(() -> storage.resolveSafeContainedPath(key))
                    .isInstanceOf(ApiExceptions.InvalidStreamException.class);
        }
    }

    @Test
    void rejectsSymlinkFileAndDirectoryWhenSupported() throws Exception {
        var storage = adapter();
        Path outside = root.getParent().resolve("outside-" + UUID.randomUUID());
        Files.writeString(outside, "outside");
        Path link = root.resolve("file-link");
        try {
            Files.createSymbolicLink(link, outside);
            assertThatThrownBy(() -> storage.resolveSafeContainedPath("file-link"))
                    .isInstanceOf(ApiExceptions.InvalidStreamException.class);
            Path dirLink = root.resolve("dir-link");
            Files.createSymbolicLink(dirLink, outside.getParent());
            assertThatThrownBy(() -> storage.resolveSafeContainedPath("dir-link/outside-" + outside.getFileName().toString().substring("outside-".length())))
                    .isInstanceOf(ApiExceptions.InvalidStreamException.class);
        } catch (UnsupportedOperationException | IOException | SecurityException ex) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "Symlinks unavailable in this test environment: " + ex.getClass().getSimpleName());
        } finally {
            Files.deleteIfExists(link);
            Files.deleteIfExists(root.resolve("dir-link"));
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void stageRecordsExactSizeAndDigestAndRejectsOversizeOrInterruptedInput() throws Exception {
        var storage = adapter();
        byte[] payload = "validated-stream".getBytes(StandardCharsets.UTF_8);
        BlobStoragePort.StagedBlob staged = storage.stageValidatedStream(
                new ByteArrayInputStream(payload), 1024, ignored -> 4000);
        assertThat(staged.byteSize()).isEqualTo(payload.length);
        assertThat(staged.sha256Hex()).isEqualTo(sha256(payload));
        assertThat(staged.sampleRateHz()).isEqualTo(4000);
        assertThat(Files.size(staged.stagedPath())).isEqualTo(payload.length);
        storage.discardStagedBlob(staged);
        assertThat(Files.exists(staged.stagedPath())).isFalse();

        assertThatThrownBy(() -> storage.stageValidatedStream(new ByteArrayInputStream(payload), 2, ignored -> 4000))
                .isInstanceOf(ApiExceptions.PayloadTooLargeException.class);
        InputStream interrupted = new InputStream() {
            private boolean sent;
            @Override public int read() throws IOException {
                if (!sent) { sent = true; return 'x'; }
                throw new IOException("injected read failure");
            }
        };
        assertThatThrownBy(() -> storage.stageValidatedStream(interrupted, 1024, ignored -> 4000))
                .isInstanceOf(ApiExceptions.StorageFailureException.class);
        try (var files = Files.list(root.resolve(".staging"))) {
            assertThat(files).isEmpty();
        }
    }

    @Test
    void commitAndPromotionAreInvisibleUntilCommitAndPreserveOnlyVerifiedCompleteBytes() throws Exception {
        var storage = adapter();
        byte[] payload = "complete-canonical-payload".getBytes(StandardCharsets.UTF_8);
        String digest = sha256(payload);
        String staging = "sessions/" + UUID.randomUUID() + "/runs/" + UUID.randomUUID() + "/attempts/a.npz";
        String canonical = "sessions/" + UUID.randomUUID() + "/runs/" + UUID.randomUUID() + ".npz";
        BlobStoragePort.StagedBlob staged = storage.stageValidatedStream(new ByteArrayInputStream(payload), 1024, ignored -> 4000);
        assertThat(storage.exists(staging)).isFalse();
        storage.commitStagedBlob(staged, staging);
        assertThat(storage.verifySha256(staging, digest)).isTrue();
        assertThat(storage.exists(canonical)).isFalse();
        assertThatThrownBy(() -> storage.promoteVerifiedBlob(staging, canonical, "0".repeat(64)))
                .isInstanceOf(ApiExceptions.ChecksumMismatchException.class);
        assertThat(storage.exists(canonical)).isFalse();
        assertThat(storage.exists(staging)).isTrue();
        storage.promoteVerifiedBlob(staging, canonical, digest);
        assertThat(storage.exists(staging)).isFalse();
        assertThat(storage.verifySha256(canonical, digest)).isTrue();
        assertThat(Files.readAllBytes(storage.resolveSafeContainedPath(canonical))).containsExactly(payload);
    }

    @Test
    void detectsTamperingAndVerifiedRetryReplacesCanonicalArtifactWithWholeBytes() throws Exception {
        var storage = adapter();
        byte[] payload = "trusted".getBytes(StandardCharsets.UTF_8);
        String digest = sha256(payload);
        String key = "sessions/" + UUID.randomUUID() + "/streams/asset";
        var staged = storage.stageValidatedStream(new ByteArrayInputStream(payload), 1024, ignored -> 1);
        storage.commitStagedBlob(staged, key);
        assertThat(storage.verifySha256(key, digest)).isTrue();
        Files.writeString(storage.resolveSafeContainedPath(key), "tampered");
        assertThat(storage.verifySha256(key, digest)).isFalse();
        assertThatThrownBy(() -> storage.openReadStream(key, digest))
                .isInstanceOf(ApiExceptions.ChecksumMismatchException.class);

        String target = "sessions/" + UUID.randomUUID() + "/runs/canonical.npz";
        var retry = storage.stageValidatedStream(new ByteArrayInputStream(payload), 1024, ignored -> 1);
        String retryKey = "sessions/" + UUID.randomUUID() + "/runs/attempts/retry.npz";
        storage.commitStagedBlob(retry, retryKey);
        storage.promoteVerifiedBlob(retryKey, target, digest);
        var duplicate = storage.stageValidatedStream(new ByteArrayInputStream("replacement".getBytes(StandardCharsets.UTF_8)), 1024, ignored -> 1);
        String duplicateKey = "sessions/" + UUID.randomUUID() + "/runs/attempts/duplicate.npz";
        storage.commitStagedBlob(duplicate, duplicateKey);
        storage.promoteVerifiedBlob(duplicateKey, target, sha256("replacement".getBytes(StandardCharsets.UTF_8)));
        assertThat(Files.readAllBytes(storage.resolveSafeContainedPath(target))).containsExactly("replacement".getBytes(StandardCharsets.UTF_8));
    }
}
