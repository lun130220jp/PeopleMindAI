package com.peoplemind.ai.common.error;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authorization.AuthorizationDeniedException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Maps every error to RFC 9457 Problem Details. Unexpected exceptions are logged server-side (class name and
 * trace id only, no request content) and returned as a generic 500 without stack traces.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private final ProblemFactory problems;

    public GlobalExceptionHandler(ProblemFactory problems) {
        this.problems = problems;
    }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ProblemDetail> api(ApiException e) {
        return respond(e.status(), e.errorCode(), e.getMessage(), e.violations());
    }

    @ExceptionHandler(com.peoplemind.ai.identity.AuthService.RateLimitedException.class)
    ResponseEntity<ProblemDetail> rateLimited(com.peoplemind.ai.identity.AuthService.RateLimitedException e) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", Long.toString(e.retryAfterSeconds()))
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problems.create(HttpStatus.TOO_MANY_REQUESTS, e.errorCode(), e.getMessage(), List.of()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ProblemDetail> invalid(MethodArgumentNotValidException e) {
        List<ApiException.Violation> violations = e.getBindingResult().getFieldErrors().stream()
                .map(f -> new ApiException.Violation(f.getField(), f.getCode() == null ? "INVALID" : f.getCode().toUpperCase()))
                .toList();
        return respond(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Request validation failed", violations);
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    ResponseEntity<ProblemDetail> invalidParams(HandlerMethodValidationException e) {
        return respond(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Request validation failed", List.of());
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class, MissingRequestHeaderException.class})
    ResponseEntity<ProblemDetail> unreadable(Exception e) {
        return respond(HttpStatus.BAD_REQUEST, "MALFORMED_REQUEST", "Malformed or unsupported request", List.of());
    }

    /** Multipart limit (spring.servlet.multipart) reached before the controller runs. */
    @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
    ResponseEntity<ProblemDetail> tooLarge(Exception e) {
        return respond(HttpStatus.CONTENT_TOO_LARGE, "FILE_TOO_LARGE", "The file exceeds the maximum upload size", List.of());
    }

    @ExceptionHandler({org.springframework.web.multipart.MultipartException.class,
            org.springframework.web.multipart.support.MissingServletRequestPartException.class})
    ResponseEntity<ProblemDetail> multipart(Exception e) {
        return respond(HttpStatus.BAD_REQUEST, "MALFORMED_REQUEST", "Malformed or unsupported request", List.of());
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    ResponseEntity<ProblemDetail> mediaType(Exception e) {
        return respond(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE", "Unsupported content type", List.of());
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<ProblemDetail> method(Exception e) {
        return respond(HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED", "Method not allowed", List.of());
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<ProblemDetail> noResource(Exception e) {
        return respond(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "Resource not found", List.of());
    }

    @ExceptionHandler({AccessDeniedException.class, AuthorizationDeniedException.class})
    ResponseEntity<ProblemDetail> denied(Exception e) {
        return respond(HttpStatus.FORBIDDEN, "ACCESS_DENIED", "Operation not permitted", List.of());
    }

    @ExceptionHandler(CannotAcquireLockException.class)
    ResponseEntity<ProblemDetail> lock(Exception e) {
        return respond(HttpStatus.CONFLICT, "CONCURRENT_MODIFICATION", "The resource is being modified; retry", List.of());
    }

    /** Constraint violations that slipped past service validation: never leak the constraint text. */
    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<ProblemDetail> integrity(DataIntegrityViolationException e) {
        ResponseEntity<ProblemDetail> response = respond(HttpStatus.CONFLICT, "CONSTRAINT_VIOLATION",
                "The request conflicts with existing data", List.of());
        log.warn("data integrity violation traceId={} type={}", response.getBody().getProperties().get("traceId"),
                e.getClass().getSimpleName());
        return response;
    }

    /** PostgreSQL unavailable: fail closed. */
    @ExceptionHandler(DataAccessResourceFailureException.class)
    ResponseEntity<ProblemDetail> database(Exception e) {
        log.error("database unavailable: {}", e.getClass().getSimpleName());
        return respond(HttpStatus.SERVICE_UNAVAILABLE, "DATABASE_UNAVAILABLE", "Service temporarily unavailable", List.of());
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> unexpected(Exception e) {
        ProblemDetail p = problems.create(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "Unexpected error", List.of());
        // Exception messages can echo request values (personal data), so ERROR logs only the type and the throwing
        // frames; the full throwable is available at DEBUG for local troubleshooting.
        log.error("unexpected error traceId={} type={} at={}", p.getProperties().get("traceId"), e.getClass().getName(),
                frames(e));
        log.debug("unexpected error detail traceId={}", p.getProperties().get("traceId"), e);
        return ResponseEntity.status(500).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(p);
    }

    /** Type and top frames of the exception and its root cause, without any message text. */
    static String frames(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        StringBuilder sb = new StringBuilder();
        StackTraceElement[] st = e.getStackTrace();
        for (int i = 0; i < Math.min(5, st.length); i++) {
            sb.append(i == 0 ? "" : " < ").append(st[i]);
        }
        if (root != e) {
            sb.append(" | root=").append(root.getClass().getName());
            StackTraceElement[] rs = root.getStackTrace();
            if (rs.length > 0) {
                sb.append(" at ").append(rs[0]);
            }
        }
        return sb.toString();
    }

    private ResponseEntity<ProblemDetail> respond(HttpStatus status, String code, String detail,
            List<ApiException.Violation> violations) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problems.create(status, code, detail, violations));
    }
}
