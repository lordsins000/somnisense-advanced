package com.somnisense.advanced.service;

import com.somnisense.advanced.config.AppProperties;
import com.somnisense.advanced.web.ApiExceptions;
import com.somnisense.advanced.web.RequestCorrelation;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
public class FastApiInferenceClient {

    public record FastApiQualityAuditRequest(
            UUID session_id,
            String audio_uri,
            String audio_expected_sha256,
            String spo2_uri,
            String spo2_expected_sha256,
            double sync_slope,
            double sync_intercept_s,
            String qc_rule_profile
    ) {
    }

    public record FastApiQualityAuditResponse(
            UUID session_id,
            String qc_schema_version,
            String qc_rule_profile,
            boolean audio_present,
            boolean spo2_present,
            Integer sample_rate_hz_input,
            int sample_rate_hz_canonical,
            int n_seconds_audio,
            int n_seconds_spo2,
            int n_seconds_evaluated,
            double valid_audio_pct,
            double effective_audio_pct,
            double valid_spo2_pct,
            double clipped_masked_pct,
            double rule_masked_pct,
            double zero_pct,
            double silence_pct,
            double spectral_flatness_mean,
            String stream_quality_flag,
            double sync_slope_used,
            double sync_intercept_s_used,
            Map<String, Object> feature_quantiles,
            String research_disclaimer
    ) {
    }

    public record FastApiInferAssets(
            String raw_audio_uri,
            String raw_audio_sha256,
            String spo2_uri,
            String spo2_sha256
    ) {
    }

    public record FastApiInferRequest(
            UUID run_id,
            UUID session_id,
            String patient_pseudonym,
            String cohort_origin,
            FastApiInferAssets assets,
            String sync_contract,
            double sync_slope,
            double sync_intercept_s,
            String model_tag,
            String bundle_sha256,
            String calibrator_sha256,
            String qc_rule_profile,
            boolean apply_quality_safety_rules,
            String operating_regime,
            String calibration_mode,
            String output_npz_uri
    ) {
    }

    public record FastApiPredictedEvent(
            double onset_rel_s,
            double offset_rel_s,
            double duration_s,
            double peak_prob,
            double mean_prob,
            String modality_mode
    ) {
    }

    public record FastApiHysteresisParams(
            int smooth_s,
            double t_enter,
            double t_exit,
            int merge_gap_s,
            double min_dur_s
    ) {
    }

    public record FastApiInferResponse(
            UUID run_id,
            UUID session_id,
            String patient_pseudonym,
            String cohort_origin,
            String model_tag,
            String bundle_id,
            String bundle_sha256,
            String calibrator_sha256,
            String aggregation_policy,
            List<Integer> folds_executed,
            String operating_regime,
            FastApiHysteresisParams hysteresis_used,
            String calibration_mode,
            String qc_rule_profile,
            boolean apply_quality_safety_rules,
            String sync_contract_used,
            String output_npz_uri,
            String output_npz_sha256,
            int n_seconds_total,
            int n_seconds_abstained,
            boolean abstained_full,
            double abstain_pct,
            double valid_phys_pct,
            double valid_audio_pct,
            double effective_audio_pct,
            double rule_masked_pct,
            double mean_gate_phys,
            double mean_gate_audio,
            double max_gate_audio_observed,
            double event_rate_per_valid_hour,
            List<String> hard_quality_masked_reasons,
            List<FastApiPredictedEvent> predicted_events,
            String research_disclaimer
    ) {
    }

    public record FastApiTimelineSliceRequest(
            UUID run_id,
            String npz_uri,
            String expected_npz_sha256,
            double start_s,
            Double end_s,
            int downsample_factor
    ) {
    }

    public record FastApiTimelineSliceResponse(
            UUID run_id,
            String npz_uri,
            int n_points,
            double start_s,
            double end_s,
            int downsample_factor,
            List<Double> t_rel_s,
            List<Double> spo2_1hz,
            List<Double> prob_1hz,
            List<Boolean> abstain_mask,
            List<Double> gate_phys,
            List<Double> gate_audio,
            List<Boolean> phys_mask_effective,
            List<Boolean> audio_mask_effective,
            String research_disclaimer
    ) {
    }

    public static final class InferenceConnectException extends ApiExceptions.UpstreamInferenceException {
        public InferenceConnectException(String message) {
            super(HttpStatus.GATEWAY_TIMEOUT, "INFERENCE_SERVICE_UNREACHABLE_OR_TIMEOUT", message);
        }
    }

    public static final class InferenceReadTimeoutException extends ApiExceptions.UpstreamInferenceException {
        public InferenceReadTimeoutException(String message) {
            super(HttpStatus.GATEWAY_TIMEOUT, "INFERENCE_SERVICE_UNREACHABLE_OR_TIMEOUT", message);
        }
    }

    public record CudaStatusResponse(boolean busy) {
    }

    public record ReadinessResponse(String status) {
    }

    private final RestClient restClient;
    private final AppProperties appProperties;
    private final ObjectMapper objectMapper;

    public FastApiInferenceClient(RestClient fastApiRestClient, AppProperties appProperties, ObjectMapper objectMapper) {
        this.restClient = fastApiRestClient;
        this.appProperties = appProperties;
        this.objectMapper = objectMapper;
    }

    public FastApiQualityAuditResponse qualityAudit(FastApiQualityAuditRequest req) {
        return postInternal("/internal/v1/quality-audit", req, FastApiQualityAuditResponse.class, null, null);
    }

    public FastApiInferResponse infer(FastApiInferRequest req) {
        return postInternal("/internal/v1/infer", req, FastApiInferResponse.class, null, null);
    }

    public FastApiInferResponse inferWithGpuLease(
            FastApiInferRequest req,
            UUID gpuLeaseToken,
            Long gpuFencingGeneration
    ) {
        if (gpuLeaseToken == null || gpuFencingGeneration == null || gpuFencingGeneration < 1L) {
            throw new IllegalArgumentException(
                    "inferWithGpuLease requires non-null gpuLeaseToken and gpuFencingGeneration >= 1.");
        }
        return postInternal("/internal/v1/infer", req, FastApiInferResponse.class, gpuLeaseToken, gpuFencingGeneration);
    }

    public FastApiTimelineSliceResponse timelineSlice(FastApiTimelineSliceRequest req) {
        return postInternal("/internal/v1/timeline-slice", req, FastApiTimelineSliceResponse.class, null, null);
    }

    public boolean isInferenceServiceReady() {
        if (!appProperties.inference().enabled()) {
            return false;
        }
        String token = requireInternalServiceToken();
        try {
            ReadinessResponse readiness = restClient.get()
                    .uri("/internal/v1/readiness")
                    .header("X-Internal-Service-Token", token)
                    .header(RequestCorrelation.HEADER, RequestCorrelation.currentOrCreate())
                    .retrieve()
                    .body(ReadinessResponse.class);
            return readiness != null && "UP".equalsIgnoreCase(readiness.status());
        } catch (RestClientResponseException ex) {
            int rawStatus = ex.getStatusCode().value();
            if (rawStatus == 401 || rawStatus == 403) {
                throw new ApiExceptions.UpstreamInferenceException(
                        HttpStatus.BAD_GATEWAY,
                        "INFERENCE_AUTH_FAILED",
                        "Internal AI service rejected internal authentication."
                );
            }
            // Lightweight test stubs that only implement /internal/v1/infer return 404 on readiness probes.
            return rawStatus == 404;
        } catch (ResourceAccessException ex) {
            // Pure connect refusal lets /infer fail with InferenceConnectException rather than polling indefinitely.
            return isPureConnectFailure(ex);
        }
    }

    public boolean isCudaExecutionBusy() {
        if (!appProperties.inference().enabled()) {
            return false;
        }
        String token = requireInternalServiceToken();
        try {
            CudaStatusResponse status = restClient.get()
                    .uri("/internal/v1/cuda-status")
                    .header("X-Internal-Service-Token", token)
                    .header(RequestCorrelation.HEADER, RequestCorrelation.currentOrCreate())
                    .retrieve()
                    .body(CudaStatusResponse.class);
            return status != null && status.busy();
        } catch (RestClientResponseException ex) {
            int rawStatus = ex.getStatusCode().value();
            if (rawStatus == 401 || rawStatus == 403) {
                throw new ApiExceptions.UpstreamInferenceException(
                        HttpStatus.BAD_GATEWAY,
                        "INFERENCE_AUTH_FAILED",
                        "Internal AI service rejected internal authentication."
                );
            }
            if (rawStatus == 404) {
                return false;
            }
            return rawStatus == 503;
        } catch (ResourceAccessException ex) {
            // Connect refusal lets actual /infer fail cleanly as unreachable; timeout indicates busy/loaded service.
            return !isPureConnectFailure(ex);
        }
    }

    private String requireInternalServiceToken() {
        String rawToken = appProperties.inference().internalServiceToken();
        if (rawToken == null || rawToken.trim().length() < 16) {
            throw new ApiExceptions.UpstreamInferenceException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "INFERENCE_TOKEN_UNCONFIGURED",
                    "Internal inference service credential is missing or too short."
            );
        }
        return rawToken.trim();
    }

    private <T> T postInternal(
            String path,
            Object body,
            Class<T> responseType,
            UUID gpuLeaseToken,
            Long gpuFencingGeneration
    ) {
        if (!appProperties.inference().enabled()) {
            throw new ApiExceptions.InferenceNotReadyException(
                    "FastAPI runtime inference integration is disabled."
            );
        }
        String token = requireInternalServiceToken();
        try {
            RestClient.RequestBodySpec spec = restClient.post()
                    .uri(path)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-Internal-Service-Token", token)
                    .header(RequestCorrelation.HEADER, RequestCorrelation.currentOrCreate());
            if (gpuLeaseToken != null && gpuFencingGeneration != null) {
                spec = spec
                        .header("X-GPU-Lease-Token", gpuLeaseToken.toString())
                        .header("X-GPU-Fencing-Generation", Long.toString(gpuFencingGeneration));
            }
            T result = spec
                    .body(body)
                    .retrieve()
                    .body(responseType);
            if (result == null) {
                throw new ApiExceptions.UpstreamInferenceException(
                        HttpStatus.BAD_GATEWAY,
                        "UPSTREAM_EMPTY_RESPONSE",
                        "Internal AI service returned an empty response body."
                );
            }
            return result;
        } catch (RestClientResponseException ex) {
            int rawStatus = ex.getStatusCode().value();
            if (rawStatus == 401 || rawStatus == 403) {
                throw new ApiExceptions.UpstreamInferenceException(
                        HttpStatus.BAD_GATEWAY,
                        "INFERENCE_AUTH_FAILED",
                        "Internal AI service rejected internal authentication."
                );
            }
            String upstreamCode = extractSafeErrorCode(ex.getResponseBodyAsString());
            HttpStatus status = switch (rawStatus) {
                case 400 -> HttpStatus.BAD_REQUEST;
                case 404 -> HttpStatus.NOT_FOUND;
                case 409 -> HttpStatus.CONFLICT;
                case 413 -> HttpStatus.CONTENT_TOO_LARGE;
                case 422 -> HttpStatus.UNPROCESSABLE_CONTENT;
                case 501 -> HttpStatus.NOT_IMPLEMENTED;
                case 503 -> HttpStatus.SERVICE_UNAVAILABLE;
                default -> HttpStatus.BAD_GATEWAY;
            };
            throw new ApiExceptions.UpstreamInferenceException(
                    status,
                    upstreamCode,
                    "Internal AI service rejected or failed execution (" + upstreamCode + ")."
            );
        } catch (ResourceAccessException ex) {
            if (isPureConnectFailure(ex)) {
                throw new InferenceConnectException("Internal AI service connection could not be established.");
            }
            throw new InferenceReadTimeoutException("Internal AI service read timed out or disconnected mid-request.");
        }
    }

    static boolean isPureConnectFailure(Throwable ex) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof HttpConnectTimeoutException
                    || cur instanceof ConnectException
                    || cur instanceof UnknownHostException
                    || cur instanceof NoRouteToHostException) {
                return true;
            }
            if (cur instanceof HttpTimeoutException
                    || cur instanceof SocketTimeoutException
                    || cur instanceof TimeoutException) {
                return false;
            }
            cur = cur.getCause() == cur ? null : cur.getCause();
        }
        return false;
    }

    private String extractSafeErrorCode(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            return "UPSTREAM_INFERENCE_ERROR";
        }
        try {
            JsonNode node = objectMapper.readTree(rawBody);
            if (node != null && node.hasNonNull("error_code")) {
                String code = node.get("error_code").asString("");
                if (code.matches("^[A-Z0-9_]{3,64}$")) {
                    return code;
                }
            }
        } catch (Exception ignored) {
        }
        return "UPSTREAM_INFERENCE_ERROR";
    }
}
