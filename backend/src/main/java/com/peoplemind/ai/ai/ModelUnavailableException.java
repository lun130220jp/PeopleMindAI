package com.peoplemind.ai.ai;

/** A model could not be used (unreachable, timeout, capacity). The message is safe to show. */
public class ModelUnavailableException extends RuntimeException {

    private final String errorCode;

    public ModelUnavailableException(String errorCode, String safeMessage, Throwable cause) {
        super(safeMessage, cause);
        this.errorCode = errorCode;
    }

    public ModelUnavailableException(String errorCode, String safeMessage) {
        this(errorCode, safeMessage, null);
    }

    public String errorCode() {
        return errorCode;
    }
}
