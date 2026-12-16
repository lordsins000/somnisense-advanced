package com.somnisense.advanced.storage;

import com.somnisense.advanced.config.AppProperties;
import com.somnisense.advanced.web.ApiExceptions;
import com.somnisense.advanced.service.OperationalMetrics;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.CopyOption;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;

@Component
public class LocalFilesystemBlobStorageAdapter implements BlobStoragePort {

    @FunctionalInterface
    interface AtomicMoveOperation {
        Path move(Path source, Path target, CopyOption... options) throws IOException;
    }

    private static final Pattern SAFE_KEY_PATTERN = Pattern.compile("^[a-zA-Z0-9_\\-./]+$");

    private final Path storageRoot;
    private final Path stagingDir;
    private final AtomicMoveOperation atomicMoveOperation;
    private volatile OperationalMetrics operationalMetrics;

    @Autowired
    public LocalFilesystemBlobStorageAdapter(AppProperties props) {
        this(props, Files::move);
    }

    LocalFilesystemBlobStorageAdapter(AppProperties props, AtomicMoveOperation atomicMoveOperation) {
        this.atomicMoveOperation = atomicMoveOperation;
        try {
            String configuredRoot = props.storage().root();
            if (configuredRoot == null || configuredRoot.isBlank()) {
                throw new IllegalStateException("SOMNISENSE_STORAGE_ROOT must not be blank");
            }
            Path rawRoot = AppProperties.resolvePortablePath(configuredRoot);
            Files.createDirectories(rawRoot);
            this.storageRoot = rawRoot.toRealPath();
            this.stagingDir = this.storageRoot.resolve(".staging");
            Files.createDirectories(this.stagingDir);
        } catch (IOException ex) {
            throw new IllegalStateException("Unable to initialize storage root", ex);
        }
    }

    @Autowired(required = false)
    public void setOperationalMetrics(OperationalMetrics operationalMetrics) {
        this.operationalMetrics = operationalMetrics;
    }

    @Override
    public StagedBlob stageValidatedStream(
            InputStream inputStream,
            long maxBytes,
            ValidatedMetaExtractor validator
    ) {
        Path tmp = null;
        boolean handedOff = false;
        boolean success = false;
        long total = 0L;
        long started = System.nanoTime();
        try {
            rejectAnySymlinkBetweenRootAnd(stagingDir);
            tmp = Files.createTempFile(stagingDir, "ingest_", ".tmp");
            MessageDigest md = sha256Digest();
            byte[] buf = new byte[65536];
            try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                int read;
                while ((read = inputStream.read(buf)) != -1) {
                    total += read;
                    if (total > maxBytes) {
                        throw new ApiExceptions.PayloadTooLargeException("Stream exceeds maximum allowed byte limit.");
                    }
                    md.update(buf, 0, read);
                    ByteBuffer bb = ByteBuffer.wrap(buf, 0, read);
                    while (bb.hasRemaining()) {
                        channel.write(bb);
                    }
                }
                channel.force(true);
            }
            if (total <= 0L) {
                throw new ApiExceptions.InvalidStreamException("Stream payload must not be empty.");
            }
            int sampleRateHz = validator.validateAndExtractSampleRateHz(tmp);
            String sha256 = HexFormat.of().formatHex(md.digest());
            handedOff = true;
            success = true;
            return new StagedBlob(tmp, sha256, total, sampleRateHz);
        } catch (ApiExceptions.ApiProblemException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new ApiExceptions.StorageFailureException("Failed to stage stream asset securely.");
        } finally {
            if (operationalMetrics != null) operationalMetrics.storage("stage", java.time.Duration.ofNanos(System.nanoTime() - started), total, success);
            if (!handedOff && tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                }
            }
        }
    }

    @Override
    public void commitStagedBlob(StagedBlob staged, String logicalKey) {
        long started = System.nanoTime();
        boolean success = false;
        Path target = resolveSafeContainedPath(logicalKey);
        Path parent = target.getParent();
        try {
            if (parent != null) {
                Files.createDirectories(parent);
                rejectAnySymlinkBetweenRootAnd(parent);
            }
            moveAtomically(staged.stagedPath(), target);
            success = true;
        } catch (ApiExceptions.ApiProblemException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new ApiExceptions.StorageFailureException("Failed to commit validated stream asset.");
        } finally {
            if (operationalMetrics != null) operationalMetrics.storage("commit", java.time.Duration.ofNanos(System.nanoTime() - started), staged == null ? 0L : staged.byteSize(), success);
        }
    }

    @Override
    public void discardStagedBlob(StagedBlob staged) {
        if (staged != null && staged.stagedPath() != null) {
            try {
                Files.deleteIfExists(staged.stagedPath());
            } catch (IOException ignored) {
            }
        }
    }

    @Override
    public void deleteCommittedBlob(String logicalKey) {
        if (logicalKey == null || logicalKey.isBlank()) {
            return;
        }
        long started = System.nanoTime();
        boolean success = false;
        try {
            Path target = resolveSafeContainedPath(logicalKey);
            Files.deleteIfExists(target);
            success = true;
        } catch (RuntimeException | IOException ignored) {
        } finally {
            if (operationalMetrics != null) operationalMetrics.storage("delete", java.time.Duration.ofNanos(System.nanoTime() - started), 0L, success);
        }
    }

    @Override
    public void promoteVerifiedBlob(String sourceLogicalKey, String targetLogicalKey, String expectedSha256Hex) {
        long started = System.nanoTime();
        boolean success = false;
        if (!verifySha256(sourceLogicalKey, expectedSha256Hex)) {
            if (operationalMetrics != null) operationalMetrics.storage("promote", java.time.Duration.ofNanos(System.nanoTime() - started), 0L, false);
            throw new ApiExceptions.ChecksumMismatchException("Staged artifact failed SHA-256 verification before promotion.");
        }
        Path source = resolveSafeContainedPath(sourceLogicalKey);
        Path target = resolveSafeContainedPath(targetLogicalKey);
        try {
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
                rejectAnySymlinkBetweenRootAnd(target.getParent());
            }
            moveAtomically(source, target);
            success = true;
        } catch (IOException ex) {
            throw new ApiExceptions.StorageFailureException("Failed to promote verified artifact into canonical location.");
        } finally {
            if (operationalMetrics != null) operationalMetrics.storage("promote", java.time.Duration.ofNanos(System.nanoTime() - started), 0L, success);
        }
    }

    @Override
    public boolean verifySha256(String logicalKey, String expectedSha256Hex) {
        long started = System.nanoTime();
        boolean result = false;
        try {
            result = verifySha256Internal(logicalKey, expectedSha256Hex);
            return result;
        } finally {
            if (operationalMetrics != null) operationalMetrics.storage("verify", java.time.Duration.ofNanos(System.nanoTime() - started), 0L, result);
        }
    }

    private boolean verifySha256Internal(String logicalKey, String expectedSha256Hex) {
        if (expectedSha256Hex == null || expectedSha256Hex.isBlank()) {
            return false;
        }
        Path target = resolveSafeContainedPath(logicalKey);
        if (Files.isSymbolicLink(target) || !Files.isRegularFile(target)) {
            return false;
        }
        try (InputStream in = Files.newInputStream(target, StandardOpenOption.READ)) {
            MessageDigest md = sha256Digest();
            byte[] buf = new byte[65536];
            int read;
            while ((read = in.read(buf)) != -1) {
                md.update(buf, 0, read);
            }
            byte[] actual = md.digest();
            byte[] expected = HexFormat.of().parseHex(expectedSha256Hex.toLowerCase());
            return MessageDigest.isEqual(actual, expected);
        } catch (IOException | IllegalArgumentException ex) {
            return false;
        }
    }

    @Override
    public InputStream openReadStream(String logicalKey, String expectedSha256Hex) {
        long started = System.nanoTime();
        boolean success = false;
        try {
            if (!verifySha256(logicalKey, expectedSha256Hex)) {
                throw new ApiExceptions.ChecksumMismatchException("Stored asset failed SHA-256 verification.");
            }
            Path target = resolveSafeContainedPath(logicalKey);
            InputStream stream = Files.newInputStream(target, StandardOpenOption.READ);
            success = true;
            return stream;
        } catch (IOException ex) {
            throw new ApiExceptions.StorageFailureException("Unable to open verified stream asset.");
        } finally {
            if (operationalMetrics != null) operationalMetrics.storage("read", java.time.Duration.ofNanos(System.nanoTime() - started), 0L, success);
        }
    }

    @Override
    public boolean exists(String logicalKey) {
        long started = System.nanoTime();
        boolean success = false;
        try {
            Path target = resolveSafeContainedPath(logicalKey);
            boolean exists = !Files.isSymbolicLink(target) && Files.isRegularFile(target);
            success = true;
            return exists;
        } finally {
            if (operationalMetrics != null) operationalMetrics.storage("exists", java.time.Duration.ofNanos(System.nanoTime() - started), 0L, success);
        }
    }

    @Override
    public <T> T inspectVerifiedAsset(String logicalKey, String expectedSha256Hex, Function<Path, T> inspector) {
        long started = System.nanoTime();
        boolean success = false;
        try {
            if (!verifySha256(logicalKey, expectedSha256Hex)) {
                throw new ApiExceptions.ChecksumMismatchException("Stored asset failed SHA-256 verification.");
            }
            Path target = resolveSafeContainedPath(logicalKey);
            T result = inspector.apply(target);
            success = true;
            return result;
        } finally {
            if (operationalMetrics != null) operationalMetrics.storage("inspect", java.time.Duration.ofNanos(System.nanoTime() - started), 0L, success);
        }
    }

    public Path resolveSafeContainedPath(String logicalKey) {
        if (logicalKey == null || logicalKey.isBlank()) {
            throw new ApiExceptions.InvalidStreamException("Storage key must not be blank.");
        }
        if (logicalKey.startsWith("/") || logicalKey.startsWith("\\") || logicalKey.contains(":")
                || logicalKey.contains("..") || !SAFE_KEY_PATTERN.matcher(logicalKey).matches()) {
            throw new ApiExceptions.InvalidStreamException("Rejected malformed logical storage key.");
        }
        for (String segment : logicalKey.split("/")) {
            if (segment.isEmpty() || ".".equals(segment) || ".staging".equals(segment)) {
                throw new ApiExceptions.InvalidStreamException("Rejected reserved or empty path segment in storage key.");
            }
        }
        Path resolved = storageRoot.resolve(logicalKey).normalize();
        if (!resolved.startsWith(storageRoot) || resolved.equals(storageRoot)) {
            throw new ApiExceptions.InvalidStreamException("Storage key escapes root directory.");
        }
        try {
            if (resolved.getParent() != null) {
                rejectAnySymlinkBetweenRootAnd(resolved.getParent());
            }
        } catch (IOException ex) {
            throw new ApiExceptions.StorageFailureException("Failed to verify storage path containment.");
        }
        if (Files.isSymbolicLink(resolved)) {
            throw new ApiExceptions.InvalidStreamException("Symlink targets are prohibited in storage.");
        }
        return resolved;
    }

    private void rejectAnySymlinkBetweenRootAnd(Path dir) throws IOException {
        Path cur = dir;
        while (cur != null && !cur.equals(storageRoot)) {
            if (Files.isSymbolicLink(cur)) {
                throw new ApiExceptions.InvalidStreamException("Symlink directory segments are prohibited.");
            }
            cur = cur.getParent();
        }
    }

    private static final int MAX_ATOMIC_MOVE_CONTENTION_ATTEMPTS = 24;
    private static final long INITIAL_CONTENTION_BACKOFF_MS = 2L;
    private static final long MAX_CONTENTION_BACKOFF_MS = 20L;

    private void moveAtomically(Path src, Path dst) throws IOException {
        long delayMs = INITIAL_CONTENTION_BACKOFF_MS;
        for (int attempt = 1; attempt <= MAX_ATOMIC_MOVE_CONTENTION_ATTEMPTS; attempt++) {
            try {
                atomicMoveOperation.move(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                syncDirectoryBestEffort(dst.getParent());
                return;
            } catch (AtomicMoveNotSupportedException | NoSuchFileException nonRetryable) {
                throw nonRetryable;
            } catch (FileSystemException ex) {
                if (!isTransientWindowsReplacementContention(ex, dst) || attempt == MAX_ATOMIC_MOVE_CONTENTION_ATTEMPTS) {
                    throw ex;
                }
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw ex;
                }
                delayMs = Math.min(MAX_CONTENTION_BACKOFF_MS, delayMs * 2L);
            }
        }
    }

    private static boolean isTransientWindowsReplacementContention(FileSystemException ex, Path dst) {
        return Files.exists(dst) && (ex instanceof AccessDeniedException || ex.getClass() == FileSystemException.class);
    }

    private static void syncDirectoryBestEffort(Path dir) {
        if (dir == null) {
            return;
        }
        try (FileChannel dirChannel = FileChannel.open(dir, StandardOpenOption.READ)) {
            dirChannel.force(true);
        } catch (IOException | UnsupportedOperationException ignored) {
            // Directory fsync is supported on POSIX filesystems (Linux ext4/xfs) and ignored on Windows NTFS.
        }
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    public static String buildLogicalKey(UUID sessionId, UUID assetId, String streamKindName) {
        return "sessions/" + sessionId + "/streams/" + assetId + "_" + streamKindName;
    }
}
