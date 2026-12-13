package com.somnisense.advanced.config;

import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

@ConfigurationProperties(prefix = "somnisense")
public record AppProperties(
        StorageProperties storage,
        SecurityProperties security,
        AsyncProperties async,
        InferenceProperties inference
) {
    /**
     * Resolve a configured path consistently across working directories (repo root vs backend/ subdir).
     * Absolute paths are normalized directly; relative paths anchor to the repository root when running
     * inside the backend/ module directory.
     */
    public static Path resolvePortablePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalStateException("Configured storage/bundle path must not be blank.");
        }
        Path candidate = Path.of(rawPath.trim());
        if (candidate.isAbsolute()) {
            return candidate.normalize();
        }
        Path cwd = Path.of("").toAbsolutePath().normalize();
        Path workspaceRoot = cwd;
        if (cwd.getFileName() != null
                && "backend".equals(cwd.getFileName().toString())
                && Files.isRegularFile(cwd.resolve("pom.xml"))
                && Files.isDirectory(cwd.resolve("../inference_service"))) {
            workspaceRoot = cwd.getParent().normalize();
        }
        return workspaceRoot.resolve(candidate).normalize();
    }
    public record StorageProperties(
            String root,
            long maxAudioBytes,
            long maxTextAssetBytes
    ) {
    }

    public record SecurityProperties(
            boolean localDevAuthEnabled,
            String localJwtSecret
    ) {
    }

    public record AsyncProperties(
            int corePoolSize,
            int maxPoolSize,
            int queueCapacity,
            int runTimeoutSeconds
    ) {
    }

    public record InferenceProperties(
            boolean enabled,
            String baseUrl,
            String internalServiceToken,
            int connectTimeoutSeconds,
            int requestTimeoutSeconds,
            Long maxProcessedAudioSamples,
            Integer maxAudioMemoryBudgetMb,
            Double minAudioCoverageRatioForLongTimeline,
            Double minSpo2DensityForLongAudio,
            String runtimeBundlesRoot
    ) {
        @ConstructorBinding
        public InferenceProperties {
        }

        public InferenceProperties(
                boolean enabled,
                String baseUrl,
                String internalServiceToken,
                int connectTimeoutSeconds,
                int requestTimeoutSeconds,
                Long maxProcessedAudioSamples,
                Integer maxAudioMemoryBudgetMb,
                Double minAudioCoverageRatioForLongTimeline,
                Double minSpo2DensityForLongAudio
        ) {
            this(enabled, baseUrl, internalServiceToken, connectTimeoutSeconds, requestTimeoutSeconds,
                    maxProcessedAudioSamples, maxAudioMemoryBudgetMb, minAudioCoverageRatioForLongTimeline,
                    minSpo2DensityForLongAudio, "./data/runtime_bundles");
        }

        public InferenceProperties(
                boolean enabled,
                String baseUrl,
                String internalServiceToken,
                int connectTimeoutSeconds,
                int requestTimeoutSeconds
        ) {
            this(enabled, baseUrl, internalServiceToken, connectTimeoutSeconds, requestTimeoutSeconds,
                    144_000_000L, 6144, 0.05, 0.01, "./data/runtime_bundles");
        }

        public String effectiveRuntimeBundlesRoot() {
            return runtimeBundlesRoot != null && !runtimeBundlesRoot.isBlank()
                    ? runtimeBundlesRoot : "./data/runtime_bundles";
        }

        public Path resolvedRuntimeBundlesRoot() {
            return resolvePortablePath(effectiveRuntimeBundlesRoot());
        }

        public long effectiveMaxProcessedAudioSamples() {
            return maxProcessedAudioSamples != null && maxProcessedAudioSamples > 0
                    ? maxProcessedAudioSamples : 144_000_000L;
        }

        public int effectiveMaxAudioMemoryBudgetMb() {
            return maxAudioMemoryBudgetMb != null && maxAudioMemoryBudgetMb > 0
                    ? maxAudioMemoryBudgetMb : 6144;
        }

        public double effectiveMinAudioCoverageRatioForLongTimeline() {
            return minAudioCoverageRatioForLongTimeline != null
                    && Double.isFinite(minAudioCoverageRatioForLongTimeline)
                    && minAudioCoverageRatioForLongTimeline >= 0.0
                    && minAudioCoverageRatioForLongTimeline <= 1.0
                    ? minAudioCoverageRatioForLongTimeline : 0.05;
        }

        public double effectiveMinSpo2DensityForLongAudio() {
            return minSpo2DensityForLongAudio != null
                    && Double.isFinite(minSpo2DensityForLongAudio)
                    && minSpo2DensityForLongAudio >= 0.0
                    && minSpo2DensityForLongAudio <= 1.0
                    ? minSpo2DensityForLongAudio : 0.01;
        }
    }
}
