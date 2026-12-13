package com.somnisense.advanced.web;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(ApiExceptions.ApiProblemException.class)
    public ProblemDetail handleApiProblem(ApiExceptions.ApiProblemException ex, HttpServletRequest req) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(ex.getStatus(), ex.getMessage());
        pd.setTitle(ex.getErrorCode());
        pd.setProperty("errorCode", ex.getErrorCode());
        pd.setInstance(safeInstanceUri(req));
        return pd;
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ProblemDetail handleValidation(MethodArgumentNotValidException ex, HttpServletRequest req) {
        String msg = ex.getBindingResult().getFieldErrors().stream()
                .map(fe -> fe.getField() + ": " + fe.getDefaultMessage())
                .findFirst()
                .orElse("Request validation failed");
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, msg);
        pd.setTitle("VALIDATION_ERROR");
        pd.setProperty("errorCode", "VALIDATION_ERROR");
        pd.setInstance(safeInstanceUri(req));
        return pd;
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class, MissingServletRequestPartException.class})
    public ProblemDetail handleBadPayload(Exception ex, HttpServletRequest req) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Malformed request parameter or payload.");
        pd.setTitle("MALFORMED_REQUEST");
        pd.setProperty("errorCode", "MALFORMED_REQUEST");
        pd.setInstance(safeInstanceUri(req));
        return pd;
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ProblemDetail handleMaxUpload(MaxUploadSizeExceededException ex, HttpServletRequest req) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.CONTENT_TOO_LARGE, "Uploaded asset exceeds maximum allowed size.");
        pd.setTitle("STREAM_TOO_LARGE");
        pd.setProperty("errorCode", "STREAM_TOO_LARGE");
        pd.setInstance(safeInstanceUri(req));
        return pd;
    }

    @ExceptionHandler(AccessDeniedException.class)
    public void rethrowAccessDenied(AccessDeniedException ex) {
        throw ex;
    }

    @ExceptionHandler(Exception.class)
    public ProblemDetail handleUnexpected(Exception ex, HttpServletRequest req) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "An unexpected internal error occurred."
        );
        pd.setTitle("INTERNAL_ERROR");
        pd.setProperty("errorCode", "INTERNAL_ERROR");
        pd.setInstance(safeInstanceUri(req));
        return pd;
    }

    private static URI safeInstanceUri(HttpServletRequest req) {
        String raw = req != null ? req.getRequestURI() : null;
        if (raw == null || raw.isBlank()) {
            return URI.create("/");
        }
        try {
            return URI.create(raw);
        } catch (IllegalArgumentException ex) {
            return URI.create("/invalid-uri");
        }
    }
}
