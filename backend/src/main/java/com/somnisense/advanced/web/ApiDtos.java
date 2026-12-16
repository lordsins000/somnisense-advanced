package com.somnisense.advanced.web;

import com.somnisense.advanced.domain.DomainEnums;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

public final class ApiDtos {

    private ApiDtos() {
    }

    public record CreateSessionRequest(
            @NotBlank
            @Pattern(regexp = "^ADV_[A-Z]+_[0-9]{4,}$", message = "patientPseudonym must match ^ADV_[A-Z]+_[0-9]{4,}$")
            String patientPseudonym,
            @NotNull DomainEnums.CohortOrigin cohortOrigin,
            @NotNull DomainEnums.SyncContract syncContract,
            Double syncSlope,
            Double syncInterceptS,
            @NotNull @DecimalMin("0.0") Double durationSeconds
    ) {
    }

    public record SessionResponse(
            UUID sessionId,
            UUID patientId,
            String patientPseudonym,
            DomainEnums.CohortOrigin cohortOrigin,
            String ownerSubject,
            DomainEnums.SessionLifecycleStatus lifecycleStatus,
            DomainEnums.SyncContract syncContract,
            Double syncSlope,
            Double syncInterceptS,
            Double durationSeconds,
            Instant ingestedAt,
            Instant finalizedAt,
            String researchDisclaimer,
            List<StreamAssetResponse> streams
    ) {
    }

    public record SessionFinalizeResponse(
            UUID sessionId,
            Instant finalizedAt,
            DomainEnums.SessionLifecycleStatus lifecycleStatus,
            DomainEnums.CohortOrigin cohortOrigin,
            String provenance,
            String provenanceLabel,
            DomainEnums.SyncContract syncContract,
            Double durationSeconds,
            boolean idempotentReplay,
            String researchDisclaimer,
            List<StreamAssetResponse> streams
    ) {
    }

    public record StreamAssetResponse(
            UUID assetId,
            UUID sessionId,
            DomainEnums.StreamKind streamKind,
            String sha256Hex,
            Long byteSize,
            Integer sampleRateHz,
            Instant createdAt,
            boolean idempotentReplay,
            boolean checksumVerified
    ) {
    }

    public record AssignReviewerRequest(
            @NotBlank @Size(max = 255) String reviewerSubject
    ) {
    }

    public record ReviewerAssignmentResponse(
            UUID assignmentId,
            UUID sessionId,
            String reviewerSubject,
            Instant assignedAt
    ) {
    }

    public record ModelVersionResponse(
            UUID modelVersionId,
            String modelTag,
            String architecture,
            DomainEnums.CalibrationKind calibrationKind,
            String bundleSha256,
            String calibratorSha256,
            boolean activeForResearch,
            Instant createdAt
    ) {
    }

    public record AuditLogResponse(
            Long auditId,
            String actorSubject,
            String actorRole,
            String actionType,
            String targetResource,
            UUID requestId,
            DomainEnums.AuditOutcome outcome,
            Instant occurredAt
    ) {
    }

    public record QualityCheckRequest(
            String qcRuleProfile
    ) {
    }

    public record QualityAssessmentResponse(
            UUID qcId,
            UUID sessionId,
            String provenance,
            String provenanceLabel,
            DomainEnums.SyncContract syncContract,
            String qcSchemaVersion,
            Float validAudioPct,
            Float validSpo2Pct,
            Float clippedMaskedPct,
            JsonNode featureQuantiles,
            Instant assessedAt,
            String researchDisclaimer
    ) {
    }

    public record CreateRunRequest(
            String modelTag,
            DomainEnums.OperatingRegime operatingRegime,
            DomainEnums.CalibrationStatus calibrationMode,
            String qcRuleProfile,
            Boolean applyQualitySafetyRules
    ) {
    }

    public record PredictionRunResponse(
            UUID runId,
            UUID sessionId,
            String provenance,
            String provenanceLabel,
            String modelTag,
            String bundleSha256,
            UUID qualityAssessmentId,
            DomainEnums.JobStatus jobStatus,
            DomainEnums.CalibrationStatus calibrationStatus,
            DomainEnums.SyncContract syncContractUsed,
            DomainEnums.OperatingRegime operatingRegime,
            String qcRuleProfile,
            boolean applyQualitySafetyRules,
            String calibratorSha256,
            JsonNode hysteresisConfig,
            JsonNode hardQualityMaskedReasons,
            String outputNpzSha256,
            Float abstainPct,
            Float audioActivePct,
            Float spo2ActivePct,
            Float meanGatePhys,
            Float meanGateAudio,
            Float maxGateAudioObserved,
            Float eventRatePerValidHour,
            String errorCode,
            Instant createdAt,
            Instant completedAt,
            String researchDisclaimer
    ) {
    }

    public record PredictedEventResponse(
            UUID intervalId,
            UUID runId,
            Double onsetRelS,
            Double offsetRelS,
            Double durationS,
            Float peakProb,
            Float meanProb,
            boolean usedAudioBranch
    ) {
    }

    public record TimelineSliceApiResponse(
            UUID runId,
            UUID sessionId,
            String provenance,
            String provenanceLabel,
            String modelTag,
            String bundleSha256,
            UUID qualityAssessmentId,
            DomainEnums.SyncContract syncContractUsed,
            String outputNpzSha256,
            int nPoints,
            double startS,
            double endS,
            int downsampleFactor,
            List<Double> tRelS,
            List<Double> spo21hz,
            List<Double> prob1hz,
            List<Boolean> abstainMask,
            List<Double> gatePhys,
            List<Double> gateAudio,
            List<Boolean> physMaskEffective,
            List<Boolean> audioMaskEffective,
            String researchDisclaimer
    ) {
    }

    public record InitPlaybackRequest(
            Double speed
    ) {
    }

    public record ControlPlaybackRequest(
            @NotBlank String action,
            Double targetS,
            Double speed
    ) {
    }

    public record WindowReadRequest(
            @NotNull @DecimalMin(value = "0.0", inclusive = false) Double windowS,
            @DecimalMin("0.0") Double startS,
            Boolean includeAudio,
            Boolean includeSpo2,
            @Min(1) @Max(480000) Integer maxFrames,
            @Min(1) @Max(10000) Integer maxRows
    ) {
    }

    public record WavMetaPublicDto(
            int sampleRateHz,
            int channels,
            int bitsPerSample,
            long frameCount,
            double durationS,
            String sha256Hex
    ) {
    }

    public record CsvMetaPublicDto(
            List<String> columnNames,
            int columnCount,
            long rowCount,
            long validSpo2Count,
            long missingSpo2Count,
            double firstTimestampS,
            double lastTimestampS,
            String sha256Hex
    ) {
    }

    public record PlaybackStateResponse(
            UUID playbackId,
            UUID sessionId,
            String provenance,
            String provenanceLabel,
            DomainEnums.SyncContract syncContract,
            String state,
            double positionS,
            double durationS,
            double speed,
            boolean hasAudio,
            boolean hasSpo2,
            WavMetaPublicDto wav,
            CsvMetaPublicDto csv,
            String volatileInstanceNotice,
            String researchDisclaimer
    ) {
    }

    public record AudioWindowPublicDto(
            double startS,
            double endS,
            long startFrame,
            long frameCount,
            int sampleRateHz,
            int channels,
            String sourceSha256,
            String pcm16Base64
    ) {
    }

    public record Spo2RowPublicDto(
            double timestampS,
            Double spo2,
            List<Double> extraValues
    ) {
    }

    public record Spo2WindowPublicDto(
            double startS,
            double endS,
            List<Spo2RowPublicDto> rows,
            String sourceSha256
    ) {
    }

    public record PlaybackWindowResponse(
            UUID playbackId,
            UUID sessionId,
            String provenanceLabel,
            double positionS,
            String state,
            AudioWindowPublicDto audio,
            Spo2WindowPublicDto spo2,
            String researchDisclaimer
    ) {
    }

    public record TenantResponse(
            UUID tenantId,
            String tenantSlug,
            String displayName,
            DomainEnums.TenantStatus tenantStatus,
            Instant createdAt
    ) {
    }

    public record CreateTenantRequest(
            @jakarta.validation.constraints.NotBlank @jakarta.validation.constraints.Pattern(regexp = "^[a-z0-9][a-z0-9_-]{1,63}$") String tenantSlug,
            @jakarta.validation.constraints.NotBlank String displayName
    ) {
    }

    public record TenantMembershipResponse(
            UUID membershipId,
            UUID tenantId,
            String tenantSlug,
            UUID userId,
            DomainEnums.TenantRole tenantRole,
            DomainEnums.MembershipStatus membershipStatus,
            Instant createdAt
    ) {
    }

    public record UserAccountResponse(
            UUID userId,
            String oidcIssuer,
            String oidcSubject,
            String displayName,
            DomainEnums.AccountStatus accountStatus,
            Instant activatedAt,
            Instant suspendedAt,
            Instant createdAt
    ) {
    }

    public record UserAccountDetailResponse(
            UUID userId,
            String oidcIssuer,
            String oidcSubject,
            String displayName,
            DomainEnums.AccountStatus accountStatus,
            List<DomainEnums.PlatformRoleName> platformRoles,
            List<TenantMembershipResponse> tenantMemberships,
            Instant activatedAt,
            Instant suspendedAt,
            Instant createdAt
    ) {
    }

    public record AccountStatusUpdateRequest(
            @jakarta.validation.constraints.NotNull DomainEnums.AccountStatus accountStatus
    ) {
    }

    public record GrantTenantMembershipRequest(
            @jakarta.validation.constraints.NotNull UUID userId,
            @jakarta.validation.constraints.NotNull DomainEnums.TenantRole tenantRole
    ) {
    }

    public record PatientUserLinkResponse(
            UUID linkId,
            UUID patientId,
            UUID userId,
            DomainEnums.LinkStatus linkStatus,
            Instant createdAt
    ) {
    }

    public record ProvisionUserRequest(
            @NotBlank @Size(max = 512) String oidcIssuer,
            @NotBlank @Size(max = 255) String oidcSubject,
            @Size(max = 255) String displayName
    ) {
    }

    public record AdminReviewerAssignmentResponse(
            UUID assignmentId,
            UUID sessionId,
            String patientPseudonym,
            String ownerSubject,
            String reviewerSubject,
            Instant assignedAt
    ) {
    }

    public record CreatePatientRequest(
            @NotBlank
            @Pattern(regexp = "^ADV_[A-Z]+_[0-9]{4,}$", message = "patientPseudonym must match ^ADV_[A-Z]+_[0-9]{4,}$")
            String patientPseudonym,
            @NotNull DomainEnums.CohortOrigin cohortOrigin
    ) {
    }

    public record PatientRecordResponse(
            UUID patientId,
            UUID tenantId,
            String patientPseudonym,
            DomainEnums.CohortOrigin cohortOrigin,
            String provenance,
            boolean portalEligible,
            Instant createdAt,
            String researchDisclaimer
    ) {
    }

    public record AdminPatientUserLinkDetailResponse(
            UUID linkId,
            UUID patientId,
            String patientPseudonym,
            DomainEnums.CohortOrigin cohortOrigin,
            UUID userId,
            String oidcIssuer,
            String oidcSubject,
            String displayName,
            DomainEnums.LinkStatus linkStatus,
            Instant createdAt,
            Instant updatedAt
    ) {
    }

    public record RecordPatientConsentRequest(
            @NotNull DomainEnums.ConsentEventType eventType,
            @NotBlank @Size(max = 64) String policyVersion,
            UUID userId
    ) {
    }

    public record WithdrawPatientConsentRequest(
            @Size(max = 64) String policyVersion
    ) {
    }

    public record PatientConsentEventResponse(
            UUID consentEventId,
            UUID tenantId,
            UUID patientId,
            UUID userId,
            DomainEnums.ConsentScope consentScope,
            DomainEnums.ConsentEventType eventType,
            String policyVersion,
            String actorSubject,
            UUID requestId,
            Instant occurredAt
    ) {
    }

    public record PatientConsentStatusResponse(
            UUID tenantId,
            UUID patientId,
            UUID userId,
            boolean linked,
            DomainEnums.ConsentScope consentScope,
            String effectiveStatus,
            String latestPolicyVersion,
            Instant lastUpdatedAt,
            List<PatientConsentEventResponse> history,
            String nonClinicalDisclaimer
    ) {
    }

    public record PatientRunSummaryResponse(
            UUID runId,
            DomainEnums.JobStatus jobStatus,
            DomainEnums.OperatingRegime operatingRegime,
            DomainEnums.CalibrationStatus calibrationStatus,
            DomainEnums.SyncContract syncContractUsed,
            Float abstainPct,
            Float eventRatePerValidHour,
            Instant createdAt,
            Instant completedAt,
            String nonClinicalNotice
    ) {
    }

    public record PatientSessionSummaryResponse(
            UUID sessionId,
            DomainEnums.SessionLifecycleStatus lifecycleStatus,
            DomainEnums.SyncContract syncContract,
            Double durationSeconds,
            Instant ingestedAt,
            Instant finalizedAt,
            List<PatientRunSummaryResponse> runs,
            String nonClinicalNotice
    ) {
    }

    public record PatientPortalSummaryResponse(
            UUID tenantId,
            UUID patientId,
            String patientPseudonym,
            DomainEnums.ConsentScope consentScope,
            String consentPolicyVersion,
            Instant consentGrantedAt,
            int sessionCount,
            List<PatientSessionSummaryResponse> sessions,
            String nonClinicalDisclaimer,
            String prototypeNotice
    ) {
    }
}
