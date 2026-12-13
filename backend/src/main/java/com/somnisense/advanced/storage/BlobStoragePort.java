package com.somnisense.advanced.storage;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.function.Function;

public interface BlobStoragePort {

    @FunctionalInterface
    interface ValidatedMetaExtractor {
        int validateAndExtractSampleRateHz(Path stagedFile);
    }

    record StagedBlob(Path stagedPath, String sha256Hex, long byteSize, int sampleRateHz) {
    }

    StagedBlob stageValidatedStream(
            InputStream inputStream,
            long maxBytes,
            ValidatedMetaExtractor validator
    );

    void commitStagedBlob(StagedBlob staged, String logicalKey);

    void discardStagedBlob(StagedBlob staged);

    void deleteCommittedBlob(String logicalKey);

    void promoteVerifiedBlob(String sourceLogicalKey, String targetLogicalKey, String expectedSha256Hex);

    boolean verifySha256(String logicalKey, String expectedSha256Hex);

    InputStream openReadStream(String logicalKey, String expectedSha256Hex);

    boolean exists(String logicalKey);

    <T> T inspectVerifiedAsset(String logicalKey, String expectedSha256Hex, Function<Path, T> inspector);
}
