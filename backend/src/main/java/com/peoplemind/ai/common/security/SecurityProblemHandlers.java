package com.peoplemind.ai.common.security;

import com.peoplemind.ai.common.error.TraceIds;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Problem Details (RFC 9457) for 401 / 403 raised inside the security filter chain. */
@Component
public class SecurityProblemHandlers {

    private final TraceIds traceIds;
    private final JsonMapper json = JsonMapper.builder().build();

    public SecurityProblemHandlers(TraceIds traceIds) {
        this.traceIds = traceIds;
    }

    public AuthenticationEntryPoint entryPoint() {
        return (request, response, ex) -> {
            response.setHeader("WWW-Authenticate", "Bearer");
            write(response, HttpStatus.UNAUTHORIZED, "AUTHENTICATION_REQUIRED", "Missing, invalid or expired token");
        };
    }

    public AccessDeniedHandler accessDenied() {
        return (request, response, ex) -> write(response, HttpStatus.FORBIDDEN, "ACCESS_DENIED", "Operation not permitted");
    }

    public void write(HttpServletResponse response, HttpStatus status, String code, String detail) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "urn:peoplemind:error:" + code.toLowerCase());
        body.put("title", status.getReasonPhrase());
        body.put("status", status.value());
        body.put("detail", detail);
        body.put("errorCode", code);
        body.put("traceId", traceIds.current());
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.getWriter().write(json.writeValueAsString(body));
    }
}
