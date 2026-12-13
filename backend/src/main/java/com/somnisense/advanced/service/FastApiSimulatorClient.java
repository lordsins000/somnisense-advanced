package com.somnisense.advanced.service;

import com.somnisense.advanced.config.SimulatorProperties;
import com.somnisense.advanced.web.ApiExceptions;
import com.somnisense.advanced.web.RequestCorrelation;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
public class FastApiSimulatorClient {

    public record InternalAssetSpec(
            String storage_key,
            String sha256_hex
    ) {
    }

    public record InternalInspectRequest(
            UUID session_id,
            String provenance,
            String sync_contract,
            Double sync_slope,
            Double sync_intercept_s,
            double duration_seconds,
            InternalAssetSpec audio,
            InternalAssetSpec spo2
    ) {
    }

    public record InternalWavMeta(
            int sample_rate_hz,
            int channels,
            int bits_per_sample,
            long frame_count,
            double duration_s,
            String sha256_hex
    ) {
    }

    public record InternalCsvMeta(
            List<String> column_names,
            int column_count,
            long row_count,
            long valid_spo2_count,
            long missing_spo2_count,
            double first_timestamp_s,
            double last_timestamp_s,
            String sha256_hex
    ) {
    }

    public record InternalInspectResponse(
            UUID session_id,
            boolean valid,
            InternalWavMeta wav,
            InternalCsvMeta csv,
            String research_disclaimer
    ) {
    }

    public record InternalInitPlaybackRequest(
            UUID session_id,
            boolean finalized,
            Instant finalized_at,
            String provenance,
            String sync_contract,
            Double sync_slope,
            Double sync_intercept_s,
            double duration_seconds,
            double speed,
            String actor_subject,
            InternalAssetSpec audio,
            InternalAssetSpec spo2
    ) {
    }

    public record InternalPlaybackStateResponse(
            UUID playback_id,
            UUID session_id,
            String provenance,
            String provenance_label,
            String sync_contract,
            String state,
            double position_s,
            double duration_s,
            double speed,
            boolean has_audio,
            boolean has_spo2,
            InternalWavMeta wav,
            InternalCsvMeta csv,
            String volatile_instance_notice,
            String research_disclaimer
    ) {
    }

    public record InternalControlPlaybackRequest(
            UUID session_id,
            String actor_subject,
            String action,
            Double target_s,
            Double speed
    ) {
    }

    public record InternalWindowReadRequest(
            UUID session_id,
            String actor_subject,
            double window_s,
            Double start_s,
            boolean include_audio,
            boolean include_spo2,
            Integer max_frames,
            Integer max_rows
    ) {
    }

    public record InternalAudioWindow(
            double start_s,
            double end_s,
            long start_frame,
            long frame_count,
            int sample_rate_hz,
            int channels,
            String source_sha256,
            String pcm16_base64
    ) {
    }

    public record InternalSpo2Row(
            double timestamp_s,
            Double spo2,
            List<Double> extra_values
    ) {
    }

    public record InternalSpo2Window(
            double start_s,
            double end_s,
            List<InternalSpo2Row> rows,
            String source_sha256
    ) {
    }

    public record InternalWindowReadResponse(
            UUID playback_id,
            UUID session_id,
            String provenance_label,
            double position_s,
            String state,
            InternalAudioWindow audio,
            InternalSpo2Window spo2,
            String research_disclaimer
    ) {
    }

    private final RestClient restClient;
    private final SimulatorProperties props;
    private final ObjectMapper objectMapper;

    public FastApiSimulatorClient(
            @Qualifier("simulatorRestClient") RestClient restClient,
            SimulatorProperties props,
            ObjectMapper objectMapper
    ) {
        this.restClient = restClient;
        this.props = props;
        this.objectMapper = objectMapper;
    }

    public InternalInspectResponse inspect(InternalInspectRequest req) {
        return postInternal("/internal/v1/inspect", req, InternalInspectResponse.class);
    }

    public InternalPlaybackStateResponse initPlayback(InternalInitPlaybackRequest req) {
        return postInternal("/internal/v1/playbacks", req, InternalPlaybackStateResponse.class);
    }

    public InternalPlaybackStateResponse getPlaybackState(UUID playbackId, UUID sessionId, String actorSubject) {
        String token = requireEnabledAndToken();
        try {
            InternalPlaybackStateResponse res = restClient.get()
                    .uri(uriBuilder -> uriBuilder
                            .path("/internal/v1/playbacks/{playbackId}")
                            .queryParam("session_id", sessionId)
                            .queryParam("actor_subject", actorSubject)
                            .build(playbackId))
                    .header("X-Internal-Service-Token", token)
                    .header(RequestCorrelation.HEADER, RequestCorrelation.currentOrCreate())
                    .retrieve()
                    .body(InternalPlaybackStateResponse.class);
            if (res == null) {
                throw emptyResponse();
            }
            return res;
        } catch (RestClientResponseException ex) {
            throw mapUpstreamError(ex);
        } catch (ResourceAccessException ex) {
            throw unreachableTimeout();
        }
    }

    public InternalPlaybackStateResponse controlPlayback(UUID playbackId, InternalControlPlaybackRequest req) {
        return postInternal("/internal/v1/playbacks/" + playbackId + "/control", req, InternalPlaybackStateResponse.class);
    }

    public InternalWindowReadResponse readWindow(UUID playbackId, InternalWindowReadRequest req) {
        return postInternal("/internal/v1/playbacks/" + playbackId + "/window", req, InternalWindowReadResponse.class);
    }

    public void deletePlayback(UUID playbackId, UUID sessionId, String actorSubject) {
        String token = requireEnabledAndToken();
        try {
            restClient.delete()
                    .uri(uriBuilder -> uriBuilder
                            .path("/internal/v1/playbacks/{playbackId}")
                            .queryParam("session_id", sessionId)
                            .queryParam("actor_subject", actorSubject)
                            .build(playbackId))
                    .header("X-Internal-Service-Token", token)
                    .header(RequestCorrelation.HEADER, RequestCorrelation.currentOrCreate())
                    .retrieve()
                    .toBodilessEntity();
        } catch (RestClientResponseException ex) {
            throw mapUpstreamError(ex);
        } catch (ResourceAccessException ex) {
            throw unreachableTimeout();
        }
    }

    private <T> T postInternal(String path, Object body, Class<T> responseType) {
        String token = requireEnabledAndToken();
        try {
            T result = restClient.post()
                    .uri(path)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-Internal-Service-Token", token)
                    .header(RequestCorrelation.HEADER, RequestCorrelation.currentOrCreate())
                    .body(body)
                    .retrieve()
                    .body(responseType);
            if (result == null) {
                throw emptyResponse();
            }
            return result;
        } catch (RestClientResponseException ex) {
            throw mapUpstreamError(ex);
        } catch (ResourceAccessException ex) {
            throw unreachableTimeout();
        }
    }

    private String requireEnabledAndToken() {
        if (!props.enabled()) {
            throw new ApiExceptions.ApiProblemException(
                    HttpStatus.NOT_IMPLEMENTED,
                    "SIMULATOR_SERVICE_DISABLED",
                    "Internal simulator service integration is disabled."
            );
        }
        String token = props.simulatorServiceToken();
        if (token == null || token.trim().length() < 16) {
            throw new ApiExceptions.UpstreamInferenceException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "SIMULATOR_TOKEN_UNCONFIGURED",
                    "Internal simulator service credential is not configured."
            );
        }
        return token.trim();
    }

    private ApiExceptions.UpstreamInferenceException mapUpstreamError(RestClientResponseException ex) {
        int codeVal = ex.getStatusCode().value();
        if (codeVal == 401 || codeVal == 403) {
            return new ApiExceptions.UpstreamInferenceException(
                    HttpStatus.BAD_GATEWAY,
                    "SIMULATOR_AUTH_FAILED",
                    "Internal simulator service rejected internal authentication."
            );
        }
        String code = extractSafeErrorCode(ex.getResponseBodyAsString());
        HttpStatus status = switch (codeVal) {
            case 400, 422 -> HttpStatus.BAD_REQUEST;
            case 404 -> HttpStatus.NOT_FOUND;
            case 409 -> HttpStatus.CONFLICT;
            case 501 -> HttpStatus.NOT_IMPLEMENTED;
            case 503 -> HttpStatus.SERVICE_UNAVAILABLE;
            default -> HttpStatus.BAD_GATEWAY;
        };
        return new ApiExceptions.UpstreamInferenceException(
                status,
                code,
                "Internal simulator service rejected or failed execution (" + code + ")."
        );
    }

    private static ApiExceptions.UpstreamInferenceException emptyResponse() {
        return new ApiExceptions.UpstreamInferenceException(
                HttpStatus.BAD_GATEWAY,
                "UPSTREAM_EMPTY_RESPONSE",
                "Internal simulator service returned an empty response body."
        );
    }

    private static ApiExceptions.UpstreamInferenceException unreachableTimeout() {
        return new ApiExceptions.UpstreamInferenceException(
                HttpStatus.GATEWAY_TIMEOUT,
                "SIMULATOR_SERVICE_UNREACHABLE_OR_TIMEOUT",
                "Internal simulator service timed out or is unavailable."
        );
    }

    private String extractSafeErrorCode(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            return "UPSTREAM_SIMULATOR_ERROR";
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
        return "UPSTREAM_SIMULATOR_ERROR";
    }
}
