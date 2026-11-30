package com.peoplemind.ai.knowledge;

import com.peoplemind.ai.common.error.ApiException;
import org.springframework.http.HttpStatus;

/**
 * A file failed validation or parsing. The error code is stable and safe; the message never echoes file content.
 * At upload time it is returned as a Problem Details response; during ingestion the code is stored on the version.
 */
public class DocumentRejectedException extends ApiException {

    public DocumentRejectedException(HttpStatus status, String errorCode, String safeMessage) {
        super(status, errorCode, safeMessage);
    }

    static DocumentRejectedException unsupported(String code, String message) {
        return new DocumentRejectedException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, code, message);
    }

    static DocumentRejectedException invalid(String code, String message) {
        return new DocumentRejectedException(HttpStatus.UNPROCESSABLE_CONTENT, code, message);
    }
}
