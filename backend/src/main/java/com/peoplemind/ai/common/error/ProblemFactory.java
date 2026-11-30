package com.peoplemind.ai.common.error;

import java.net.URI;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;

/** Builds RFC 9457 Problem Details with the mandatory safe {@code errorCode} and {@code traceId}. */
@Component
public class ProblemFactory {

    private final TraceIds traceIds;

    public ProblemFactory(TraceIds traceIds) {
        this.traceIds = traceIds;
    }

    public ProblemDetail create(HttpStatus status, String errorCode, String detail, List<ApiException.Violation> violations) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(status, detail);
        p.setType(URI.create("urn:peoplemind:error:" + errorCode.toLowerCase()));
        p.setTitle(status.getReasonPhrase());
        p.setProperty("errorCode", errorCode);
        p.setProperty("traceId", traceIds.current());
        if (violations != null && !violations.isEmpty()) {
            p.setProperty("violations", violations.stream()
                    .map(v -> Map.of("field", v.field(), "code", v.code())).toList());
        }
        return p;
    }
}
