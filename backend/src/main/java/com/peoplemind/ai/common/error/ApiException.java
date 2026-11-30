package com.peoplemind.ai.common.error;

import java.util.List;
import org.springframework.http.HttpStatus;

/**
 * Business / API error with a stable, safe {@code errorCode}. The message is shown to clients, so it
 * must never contain other-tenant identifiers, stack traces or secrets.
 */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String errorCode;
    private final transient List<Violation> violations;

    public ApiException(HttpStatus status, String errorCode, String safeMessage) {
        this(status, errorCode, safeMessage, List.of());
    }

    public ApiException(HttpStatus status, String errorCode, String safeMessage, List<Violation> violations) {
        super(safeMessage);
        this.status = status;
        this.errorCode = errorCode;
        this.violations = List.copyOf(violations);
    }

    public HttpStatus status() {
        return status;
    }

    public String errorCode() {
        return errorCode;
    }

    public List<Violation> violations() {
        return violations;
    }

    /** 404 for missing resources and for resources of another tenant alike (no existence oracle). */
    public static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "Resource not found");
    }

    public static ApiException forbidden() {
        return new ApiException(HttpStatus.FORBIDDEN, "ACCESS_DENIED", "Operation not permitted");
    }

    public static ApiException versionConflict() {
        return new ApiException(HttpStatus.CONFLICT, "VERSION_CONFLICT", "The resource was modified; reload and retry");
    }

    public static ApiException badRequest(String code, String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, code, message);
    }

    public record Violation(String field, String code) {
    }
}
