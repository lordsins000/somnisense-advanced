package com.somnisense.advanced.web;

import org.springframework.http.HttpStatus;

public final class ApiExceptions {

    private ApiExceptions() {
    }

    public static class ApiProblemException extends RuntimeException {
        private final HttpStatus status;
        private final String errorCode;

        public ApiProblemException(HttpStatus status, String errorCode, String message) {
            super(message);
            this.status = status;
            this.errorCode = errorCode;
        }

        public HttpStatus getStatus() { return status; }
        public String getErrorCode() { return errorCode; }
    }

    public static class ResourceNotFoundException extends ApiProblemException {
        public ResourceNotFoundException(String errorCode, String message) {
            super(HttpStatus.NOT_FOUND, errorCode, message);
        }
    }

    public static class InvalidStreamException extends ApiProblemException {
        public InvalidStreamException(String message) {
            super(HttpStatus.BAD_REQUEST, "INVALID_STREAM_FORMAT", message);
        }
    }

    public static class InvalidRequestException extends ApiProblemException {
        public InvalidRequestException(String errorCode, String message) {
            super(HttpStatus.BAD_REQUEST, errorCode, message);
        }
    }

    public static class ConflictException extends ApiProblemException {
        public ConflictException(String errorCode, String message) {
            super(HttpStatus.CONFLICT, errorCode, message);
        }
    }

    public static class PayloadTooLargeException extends ApiProblemException {
        public PayloadTooLargeException(String message) {
            super(HttpStatus.CONTENT_TOO_LARGE, "STREAM_TOO_LARGE", message);
        }
    }

    public static class ChecksumMismatchException extends ApiProblemException {
        public ChecksumMismatchException(String message) {
            super(HttpStatus.INTERNAL_SERVER_ERROR, "STORAGE_CHECKSUM_MISMATCH", message);
        }
    }

    public static class StorageFailureException extends ApiProblemException {
        public StorageFailureException(String message) {
            super(HttpStatus.INTERNAL_SERVER_ERROR, "STORAGE_IO_ERROR", message);
        }
    }

    public static class InferenceNotReadyException extends ApiProblemException {
        public InferenceNotReadyException(String message) {
            super(HttpStatus.NOT_IMPLEMENTED, "INFERENCE_SERVICE_M1B_PENDING", message);
        }
    }

    public static class UpstreamInferenceException extends ApiProblemException {
        public UpstreamInferenceException(HttpStatus status, String errorCode, String message) {
            super(status, errorCode, message);
        }
    }
}
